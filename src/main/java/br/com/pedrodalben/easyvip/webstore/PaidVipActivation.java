package br.com.pedrodalben.easyvip.webstore;

import br.com.pedrodalben.easyvip.config.EasyVipConfig;
import br.com.pedrodalben.easyvip.kit.KitBridge;
import br.com.pedrodalben.easyvip.model.PlayerVipRecord;
import br.com.pedrodalben.easyvip.persistence.PersistenceManager;
import br.com.pedrodalben.easyvip.persistence.SqlDatabaseManager;
import br.com.pedrodalben.easyvip.service.VipService;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import static br.com.pedrodalben.easyvip.webstore.ShopMessages.message;

/** A paid activation has one dispatch attempt, even across reconnects or restarts. */
public final class PaidVipActivation {
    private record Delivery(String id, String tier, long duration, long activatedAt, long expiresAt) {}
    private enum Result { DEFERRED, SENT, REVIEW, NOT_CLAIMED }
    private static final Set<UUID> ACTIVE = ConcurrentHashMap.newKeySet();
    private static final Set<UUID> NOTIFIED = ConcurrentHashMap.newKeySet();
    private static final Set<UUID> OBSERVED = ConcurrentHashMap.newKeySet();

    private PaidVipActivation() {}

    static void createTable(Connection conn) throws SQLException {
        try (var statement = conn.createStatement()) {
            statement.execute("""
                CREATE TABLE IF NOT EXISTS easyvip_paid_vip_activations (
                    line_item_id VARCHAR(36) PRIMARY KEY,
                    server_id VARCHAR(255) NOT NULL,
                    player_uuid VARCHAR(36) NOT NULL,
                    tier_id VARCHAR(64) NOT NULL,
                    duration_ms BIGINT NOT NULL,
                    activated_at BIGINT NOT NULL,
                    expires_at BIGINT NOT NULL,
                    state VARCHAR(16) NOT NULL DEFAULT 'pending'
                )
                """);
        }
    }

    static void enqueue(Connection conn, String lineId, UUID player, PlayerVipRecord vip, long duration, long now)
            throws SQLException {
        var tier = EasyVipConfig.tiers.list.get(vip.getTierId());
        if (tier.commands.activate.isEmpty()) return;
        try (var insert = conn.prepareStatement("""
                INSERT INTO easyvip_paid_vip_activations
                    (line_item_id, server_id, player_uuid, tier_id, duration_ms, activated_at, expires_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?)
                """)) {
            insert.setString(1, lineId);
            insert.setString(2, EasyVipConfig.fulfillment.serverId);
            insert.setString(3, player.toString());
            insert.setString(4, vip.getTierId());
            insert.setLong(5, duration);
            insert.setLong(6, now);
            insert.setLong(7, vip.getExpiryTime());
            insert.executeUpdate();
        }
        vip.setPendingActivateActions(false);
    }

    private static Delivery next(UUID uuid) {
        return SqlDatabaseManager.withConnection(conn -> {
            try (var select = conn.prepareStatement("""
                    SELECT line_item_id, tier_id, duration_ms, activated_at, expires_at
                    FROM easyvip_paid_vip_activations
                    WHERE player_uuid=? AND server_id=? AND state='pending'
                    ORDER BY activated_at, line_item_id LIMIT 1
                    """)) {
                select.setString(1, uuid.toString());
                select.setString(2, EasyVipConfig.fulfillment.serverId);
                try (var row = select.executeQuery()) {
                    return row.next() ? new Delivery(row.getString(1), row.getString(2), row.getLong(3), row.getLong(4), row.getLong(5)) : null;
                }
            }
        });
    }

    static boolean transition(String lineId, String previous, String state) {
        return SqlDatabaseManager.withConnection(conn -> transition(conn, lineId, previous, state));
    }

    static boolean transition(Connection conn, String lineId, String previous, String state) throws SQLException {
        try (var change = conn.prepareStatement("""
                UPDATE easyvip_paid_vip_activations SET state=? WHERE line_item_id=? AND server_id=? AND state=?
                """)) {
            change.setString(1, state);
            change.setString(2, lineId);
            change.setString(3, EasyVipConfig.fulfillment.serverId);
            change.setString(4, previous);
            return change.executeUpdate() == 1;
        }
    }

    public static void forget(UUID uuid) {
        NOTIFIED.remove(uuid);
        OBSERVED.remove(uuid);
    }

    public static void deliver(Plugin plugin, Player player) {
        if (!PersistenceManager.isSqlMode()) return;
        UUID uuid = player.getUniqueId();
        // Give other plugins a polling interval to load the new session before dispatching.
        if (OBSERVED.add(uuid)) return;
        if (!ACTIVE.add(uuid)) return;
        PersistenceManager.executeAsync(() -> next(uuid)).thenCompose(delivery -> {
            if (delivery == null) return java.util.concurrent.CompletableFuture.completedFuture(null);
            var tier = EasyVipConfig.tiers.list.get(delivery.tier());
            return VipService.runOnServerAsync(plugin, player, () -> {
                if (!player.isOnline()) return false;
                if (tier == null) return true;
                String pending = pendingRequirement(player, tier);
                if (pending == null) return true;
                if (NOTIFIED.add(uuid)) player.sendMessage(message(pending, "slots", tier.activationMinFreeSlots));
                return false;
            }).thenCompose(ready -> {
                if (!ready) return java.util.concurrent.CompletableFuture.completedFuture(Result.DEFERRED);
                return PersistenceManager.executeAsync(() -> transition(delivery.id(), "pending", "dispatching"))
                        .thenCompose(claimed -> {
                            if (!claimed) return java.util.concurrent.CompletableFuture.completedFuture(Result.NOT_CLAIMED);
                            return VipService.runOnServerAsync(plugin, player, () -> {
                                if (!player.isOnline()) return Result.DEFERRED;
                                if (tier == null || tier.commands.activate.isEmpty()) return Result.REVIEW;
                                if (pendingRequirement(player, tier) != null) return Result.DEFERRED;
                                return VipService.runPaidActivation(player, tier, delivery.duration(), delivery.activatedAt(),
                                        delivery.expiresAt()) ? Result.SENT : Result.REVIEW;
                            }).handle((result, error) -> error == null ? result : Result.REVIEW)
                                    .thenCompose(result -> PersistenceManager.executeAsync(() -> {
                                        String state = switch (result) {
                                            case DEFERRED -> "pending";
                                            case SENT -> "dispatched";
                                            default -> "review";
                                        };
                                        transition(delivery.id(), "dispatching", state);
                                        if (result != Result.DEFERRED) NOTIFIED.remove(uuid);
                                        plugin.getLogger().info("Paid VIP activation " + delivery.id() + ": " + state);
                                        return result;
                                    }));
                        });
            });
        }).whenComplete((result, error) -> {
            ACTIVE.remove(uuid);
            if (error != null) plugin.getLogger().warning("Paid VIP activation queue: " + error.getClass().getSimpleName());
            if (result == Result.REVIEW) VipService.runOnServerAsync(plugin, player, () -> {
                if (player.isOnline()) player.sendMessage(message("reward_review"));
                return null;
            });
        });
    }

    private static String pendingRequirement(Player player, EasyVipConfig.VipTierDefinition tier) {
        if (tier.activationOutOfCombat && KitBridge.inCombat(player)) return "reward_combat";
        if (tier.activationMinFreeSlots > 0 && Arrays.stream(player.getInventory().getStorageContents())
                .filter(slot -> slot == null || slot.getType().isAir()).count() < tier.activationMinFreeSlots) {
            return "reward_inventory";
        }
        return null;
    }
}
