package br.com.pedrodalben.easyvip.service;

import br.com.pedrodalben.easyvip.action.ActionContext;
import br.com.pedrodalben.easyvip.action.ActionExecutor;
import br.com.pedrodalben.easyvip.config.EasyVipConfig;
import br.com.pedrodalben.easyvip.delivery.DeliveryClaim;
import br.com.pedrodalben.easyvip.delivery.DeliveryLedger;
import br.com.pedrodalben.easyvip.delivery.DeliveryPolicy;
import br.com.pedrodalben.easyvip.delivery.DeliveryRequest;
import br.com.pedrodalben.easyvip.model.KeyRecord;
import br.com.pedrodalben.easyvip.persistence.PersistenceManager;
import br.com.pedrodalben.easyvip.persistence.SqlDatabaseManager;
import br.com.pedrodalben.easyvip.platform.TextUtil;
import br.com.pedrodalben.easyvip.util.DurationParser;
import br.com.pedrodalben.easyvip.util.KeySecurity;
import br.com.pedrodalben.easyvip.util.UniqueCodeGenerator;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.persistence.PersistentDataType;

import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CompletionStage;
import java.util.function.Function;

public final class KeyService {
    private static final DeliveryLedger DELIVERY_LEDGER = DeliveryLedger.sql();

    private static final Cache<UUID, PendingConfirmation> confirmations = Caffeine.newBuilder()
            .maximumSize(10_000)
            .build();
    private static final Cache<UUID, ConcurrentHashMap<CommandThrottleType, Long>> commandCooldowns = Caffeine.newBuilder()
            .maximumSize(100_000)
            .build();
    // Bounded lock striping keeps JSON compatibility synchronization finite.
    private static final Object[] KEY_LOCKS = new Object[256];

    static {
        Arrays.setAll(KEY_LOCKS, ignored -> new Object());
    }

    private static final int MAX_GENERATION_ATTEMPTS = 1000;

    private enum CommandThrottleType {
        USE,
        CONFIRM
    }

    private KeyService() {
    }

    public static class PendingConfirmation {
        public final String code;
        public final long timestamp;

        public PendingConfirmation(String code) {
            this.code = code;
            this.timestamp = System.currentTimeMillis();
        }

        public boolean isExpired() {
            return System.currentTimeMillis() - timestamp > (EasyVipConfig.common.confirmTimeoutSeconds * 1000L);
        }
    }

    public enum RedeemResult {
        SUCCESS,
        INVALID_KEY,
        EXPIRED,
        NO_USES_LEFT,
        ON_COOLDOWN,
        ALREADY_USED,
        BOUND_TO_OTHER,
        CONFIRMATION_REQUIRED,
        ERROR
    }

    public static String generateRandomCode() {
        return UniqueCodeGenerator.generateCandidate(
                EasyVipConfig.common.keyCharset,
                EasyVipConfig.common.keyLength,
                EasyVipConfig.common.keyPrefix
        );
    }

    public static KeyRecord generateVipKey(String tierId, String durationStr, int maxUses, UUID boundPlayer, long expiryTime, List<Map<String, Object>> actions) {
        KeyRecord record = createVipKeyRecord(tierId, durationStr, maxUses, boundPlayer, expiryTime, actions);
        insertUnique(record);
        PersistenceManager.log("System", "generate_vip_key", "Generated VIP key "
                + KeySecurity.describeKeyForLog(record.getCode()) + " for tier " + tierId);
        return record;
    }

    public static KeyRecord generateRewardKey(String rewardKeyId, int maxUses, UUID boundPlayer, long expiryTime, List<Map<String, Object>> actions) {
        KeyRecord record = createRewardKeyRecord(rewardKeyId, maxUses, boundPlayer, expiryTime, actions);
        insertUnique(record);
        PersistenceManager.log("System", "generate_reward_key", "Generated Reward key "
                + KeySecurity.describeKeyForLog(record.getCode()) + " of definition " + rewardKeyId);
        return record;
    }

    public static KeyRecord generateCustomKey(List<Map<String, Object>> actions, int maxUses, UUID boundPlayer, long expiryTime) {
        KeyRecord record = createCustomKeyRecord(actions, maxUses, boundPlayer, expiryTime);
        insertUnique(record);
        PersistenceManager.log("System", "generate_custom_key", "Generated Custom key "
                + KeySecurity.describeKeyForLog(record.getCode()) + " with " + actions.size() + " actions");
        return record;
    }

    public static KeyRecord createVipKeyRecord(String tierId, String durationStr, int maxUses, UUID boundPlayer, long expiryTime, List<Map<String, Object>> actions) {
        if (maxUses <= 0) {
            throw new IllegalArgumentException("maxUses must be greater than 0");
        }
        if (tierId == null || tierId.isBlank()) {
            throw new IllegalArgumentException("tierId cannot be empty");
        }
        if (!EasyVipConfig.tiers.list.containsKey(tierId)) {
            throw new IllegalArgumentException("Unknown VIP tier: " + tierId);
        }
        long duration = DurationParser.parseDurationMillis(durationStr);
        if (duration == 0 || (duration < 0 && duration != -1)) {
            throw new IllegalArgumentException("Invalid VIP duration: " + durationStr);
        }
        if (expiryTime < -1) {
            throw new IllegalArgumentException("Invalid key expiry time");
        }

        KeyRecord record = new KeyRecord();
        record.setType("vip");
        record.setTierId(tierId);
        record.setDuration(durationStr);
        record.setMaxUses(maxUses);
        record.setBoundPlayerUuid(boundPlayer);
        record.setCreatedTime(System.currentTimeMillis());
        record.setExpiryTime(expiryTime);
        if (actions != null) {
            record.setActions(actions);
        }
        return record;
    }

    public static KeyRecord createRewardKeyRecord(String rewardKeyId, int maxUses, UUID boundPlayer, long expiryTime, List<Map<String, Object>> actions) {
        if (maxUses <= 0) {
            throw new IllegalArgumentException("maxUses must be greater than 0");
        }
        if (rewardKeyId == null || rewardKeyId.isBlank()) {
            throw new IllegalArgumentException("rewardKeyId cannot be empty");
        }
        if (!EasyVipConfig.rewardKeys.list.containsKey(rewardKeyId)) {
            throw new IllegalArgumentException("Unknown reward key: " + rewardKeyId);
        }
        if (expiryTime < -1) {
            throw new IllegalArgumentException("Invalid key expiry time");
        }

        KeyRecord record = new KeyRecord();
        record.setType("reward");
        record.setRewardKeyId(rewardKeyId);
        record.setMaxUses(maxUses);
        record.setBoundPlayerUuid(boundPlayer);
        record.setCreatedTime(System.currentTimeMillis());
        record.setExpiryTime(expiryTime);
        if (actions != null) {
            record.setActions(actions);
        }
        return record;
    }

    public static KeyRecord createCustomKeyRecord(List<Map<String, Object>> actions, int maxUses, UUID boundPlayer, long expiryTime) {
        if (maxUses <= 0) {
            throw new IllegalArgumentException("maxUses must be greater than 0");
        }
        if (actions == null || actions.isEmpty()) {
            throw new IllegalArgumentException("custom key actions cannot be empty");
        }
        if (expiryTime < -1) {
            throw new IllegalArgumentException("Invalid key expiry time");
        }

        KeyRecord record = new KeyRecord();
        record.setType("custom");
        record.setMaxUses(maxUses);
        record.setBoundPlayerUuid(boundPlayer);
        record.setCreatedTime(System.currentTimeMillis());
        record.setExpiryTime(expiryTime);
        record.setActions(actions);
        return record;
    }

    private static void insertUnique(KeyRecord record) {
        for (int attempt = 0; attempt < MAX_GENERATION_ATTEMPTS; attempt++) {
            record.setCode(UniqueCodeGenerator.generateCandidate(
                    EasyVipConfig.common.keyCharset,
                    EasyVipConfig.common.keyLength,
                    EasyVipConfig.common.keyPrefix
            ));
            KeyRecord existing = PersistenceManager.putKeyIfAbsent(record);
            if (existing == null) {
                return;
            }
        }
        throw new IllegalStateException("Could not generate a unique key code after " + MAX_GENERATION_ATTEMPTS + " attempts");
    }

    public static RedeemResult redeemKey(Player player, String rawCode, boolean bypassConfirm) {
        return redeemKey(player, rawCode, bypassConfirm, CommandThrottleType.USE, true, null);
    }

    public static RedeemResult redeemKey(Player player, String rawCode, boolean bypassConfirm, CommandThrottleType throttleType) {
        return redeemKey(player, rawCode, bypassConfirm, throttleType, true, null);
    }

    public static RedeemResult redeemPhysicalKey(Player player, String rawCode, String instanceId) {
        return redeemKey(player, rawCode, false, CommandThrottleType.USE, true, instanceId);
    }

    /** Non-blocking Paper/Folia entry point; Bukkit effects are marshalled to the player scheduler. */
    public static CompletionStage<RedeemResult> redeemKeyAsync(org.bukkit.plugin.Plugin plugin, Player player,
                                                                String rawCode, boolean bypassConfirm) {
        return redeemKeyAsync(plugin, player, rawCode, bypassConfirm, CommandThrottleType.USE, true, null);
    }

    /** Non-blocking physical-key entry point used by the interaction listener. */
    public static CompletionStage<RedeemResult> redeemPhysicalKeyAsync(org.bukkit.plugin.Plugin plugin,
                                                                         Player player, String rawCode,
                                                                         String instanceId) {
        return redeemKeyAsync(plugin, player, rawCode, false, CommandThrottleType.USE, true, instanceId);
    }

    /** Non-blocking confirmation entry point used by the command adapter. */
    public static CompletionStage<RedeemResult> confirmPendingAsync(org.bukkit.plugin.Plugin plugin, Player player) {
        if (plugin == null || player == null) {
            return CompletableFuture.completedFuture(confirmPending(player));
        }
        UUID uuid = player.getUniqueId();
        PendingConfirmation pending = confirmations.getIfPresent(uuid);
        if (pending == null || pending.isExpired()) {
            confirmations.invalidate(uuid);
            return CompletableFuture.completedFuture(RedeemResult.INVALID_KEY);
        }
        return redeemKeyAsync(plugin, player, pending.code, true, CommandThrottleType.CONFIRM, true, null);
    }

    private record AsyncKeyClaim(RedeemResult result, KeyRecord record, String claimId,
                                  DeliveryClaim delivery, boolean consumesUse, UUID uuid,
                                  String playerName, String code, String physicalInstanceId) {
    }

    private static CompletionStage<RedeemResult> redeemKeyAsync(org.bukkit.plugin.Plugin plugin, Player player,
                                                                 String rawCode, boolean bypassConfirm,
                                                                 CommandThrottleType throttleType,
                                                                 boolean applyCooldown, String physicalInstanceId) {
        if (!PersistenceManager.isSqlMode() || player == null) return redeemKeyAsyncUnchecked(plugin, player, rawCode, bypassConfirm, throttleType, applyCooldown, physicalInstanceId);
        String code = normalizeCode(rawCode); UUID uuid = player.getUniqueId(); String name = player.getName();
        boolean authenticated = br.com.pedrodalben.easyvip.command.ShopCommands.authentication(player) != null;
        if (applyCooldown && isOnCooldown(uuid, throttleType)) return java.util.concurrent.CompletableFuture.completedFuture(RedeemResult.ON_COOLDOWN);
        if (EasyVipConfig.common.confirmBeforeUse && !bypassConfirm) {
            return PersistenceManager.executeAsync(() -> requestConfirmation(code, uuid, physicalInstanceId));
        }
        String dimension = player.getWorld() == null ? "" : getDimensionId(player);
        boolean allowedDimension = player.getWorld() != null && isDimensionAllowed(dimension, EasyVipConfig.common.allowedDimensions, EasyVipConfig.common.denyDimensions);
        return PersistenceManager.executeAsync(() -> {
            try {
                if (!br.com.pedrodalben.easyvip.webstore.ShopLedger.isShopKey(code)) return "legacy";
                if (!authenticated || !allowedDimension || preflightCheck(PersistenceManager.getKey(code), uuid, physicalInstanceId) != null) return "blocked";
                if ("vip".equalsIgnoreCase(PersistenceManager.getKey(code).getType())) return br.com.pedrodalben.easyvip.webstore.ShopLedger.activateVip(code, uuid, name) ? "vip" : "blocked";
                if (!paidRewardEligible(PersistenceManager.getKey(code), uuid, dimension)) return "blocked";
                return br.com.pedrodalben.easyvip.webstore.ShopLedger.begin(code, uuid);
            } catch (java.sql.SQLException | RuntimeException error) { return "blocked"; }
        }).thenCompose(state -> {
            if (state.equals("legacy")) return redeemKeyAsyncUnchecked(plugin, player, rawCode, true, throttleType, applyCooldown, physicalInstanceId);
            if (state.equals("vip")) {
                confirmations.invalidate(uuid);
                if (applyCooldown) markCooldown(uuid, throttleType);
                return VipService.handlePlayerJoinAsync(plugin, player).handle((ignored, error) -> RedeemResult.SUCCESS);
            }
            if (!state.equals("acquired")) return java.util.concurrent.CompletableFuture.completedFuture(RedeemResult.ERROR);
            return redeemKeyAsyncUnchecked(plugin, player, code, true, throttleType, applyCooldown, physicalInstanceId)
                .handle((result, error) -> error == null ? result : RedeemResult.ERROR)
                .thenCompose(result -> PersistenceManager.executeAsync(() -> {
                    try { br.com.pedrodalben.easyvip.webstore.ShopLedger.finish(code, result == RedeemResult.SUCCESS); }
                    catch (java.sql.SQLException error) { return RedeemResult.ERROR; }
                    return result;
                }));
        });
    }

    private static CompletionStage<RedeemResult> redeemKeyAsyncUnchecked(org.bukkit.plugin.Plugin plugin, Player player,
                                                                 String rawCode, boolean bypassConfirm,
                                                                 CommandThrottleType throttleType,
                                                                 boolean applyCooldown, String physicalInstanceId) {
        if (plugin == null || player == null) {
            return CompletableFuture.completedFuture(
                    redeemKey(player, rawCode, bypassConfirm, throttleType, applyCooldown, physicalInstanceId));
        }

        String code = normalizeCode(rawCode);
        UUID uuid = player.getUniqueId();
        String playerName = player.getName();
        if (applyCooldown && isOnCooldown(uuid, throttleType)) {
            return CompletableFuture.completedFuture(RedeemResult.ON_COOLDOWN);
        }
        if (EasyVipConfig.common.confirmBeforeUse && !bypassConfirm) {
            return PersistenceManager.executeAsync(() -> requestConfirmation(code, uuid, physicalInstanceId));
        }

        CompletionStage<AsyncKeyClaim> prepared = PersistenceManager.executeAsync(() ->
                PersistenceManager.isSqlMode()
                        ? prepareSqlClaim(code, uuid, playerName, physicalInstanceId)
                        : prepareJsonClaim(code, uuid, playerName, physicalInstanceId));
        return prepared.thenCompose(claim -> finishAsyncKeyClaim(plugin, player, claim, throttleType, applyCooldown));
    }

    private static AsyncKeyClaim prepareSqlClaim(String code, UUID uuid, String playerName, String physicalInstanceId) {
        KeyRecord preflightRecord = PersistenceManager.getKey(code);
        RedeemResult preflight = preflightCheck(preflightRecord, uuid, physicalInstanceId);
        if (preflight != null) {
            return new AsyncKeyClaim(preflight, preflightRecord, null, null, false, uuid, playerName, code, physicalInstanceId);
        }
        boolean consumesUse = !("reward".equalsIgnoreCase(preflightRecord.getType())
                && !isRewardConsumeOnUse(preflightRecord));
        SqlDatabaseManager.KeyClaimResult claim = SqlDatabaseManager.claimKey(
                code, uuid, physicalInstanceId, consumesUse, UUID.randomUUID().toString(),
                System.currentTimeMillis(), 30_000L);
        RedeemResult failure = mapClaimStatus(claim.status());
        if (failure != null || claim.record() == null || claim.claimId() == null) {
            return new AsyncKeyClaim(failure == null ? RedeemResult.ERROR : failure, claim.record(),
                    claim.claimId(), null, consumesUse, uuid, playerName, code, physicalInstanceId);
        }
        DeliveryClaim delivery = claimDelivery(claim.record(), uuid, physicalInstanceId, claim.claimId(), consumesUse);
        if (!delivery.delivered() && !delivery.acquired()) {
            return new AsyncKeyClaim(RedeemResult.ERROR, claim.record(), claim.claimId(), delivery,
                    consumesUse, uuid, playerName, code, physicalInstanceId);
        }
        return new AsyncKeyClaim(null, claim.record(), claim.claimId(), delivery, consumesUse,
                uuid, playerName, code, physicalInstanceId);
    }

    private static AsyncKeyClaim prepareJsonClaim(String code, UUID uuid, String playerName, String physicalInstanceId) {
        KeyRecord record = PersistenceManager.getKey(code);
        RedeemResult preflight = preflightCheck(record, uuid, physicalInstanceId);
        return new AsyncKeyClaim(preflight, record, null, null,
                record != null && !("reward".equalsIgnoreCase(record.getType()) && !isRewardConsumeOnUse(record)),
                uuid, playerName, code, physicalInstanceId);
    }

    private static CompletionStage<RedeemResult> finishAsyncKeyClaim(org.bukkit.plugin.Plugin plugin, Player player,
                                                                       AsyncKeyClaim claim,
                                                                       CommandThrottleType throttleType,
                                                                       boolean applyCooldown) {
        if (claim.result() != null) {
            return CompletableFuture.completedFuture(claim.result());
        }
        Map<String, String> context = new HashMap<>();
        context.put("player", claim.playerName());
        context.put("player_uuid", claim.uuid().toString());

        CompletionStage<Boolean> effect;
        if ("vip".equalsIgnoreCase(claim.record().getType())) {
            effect = VipService.runOnServerAsync(plugin, player, () ->
                    isDimensionAllowed(getDimensionId(player), EasyVipConfig.common.allowedDimensions,
                            EasyVipConfig.common.denyDimensions)).thenCompose(allowed -> {
                if (!allowed) return CompletableFuture.completedFuture(false);
                return VipService.addVipAsync(plugin, claim.uuid(), claim.playerName(), claim.record().getTierId(),
                        claim.record().getDuration(), claim.playerName(), false);
            });
        } else {
            effect = executeKeyRewardAsync(plugin, player, claim.record(), context);
        }

        return effect.handle((success, error) -> error == null && Boolean.TRUE.equals(success))
                .thenCompose(success -> PersistenceManager.executeAsync(() ->
                        finalizeAsyncKeyClaim(claim, success, throttleType, applyCooldown)));
    }

    private static RedeemResult finalizeAsyncKeyClaim(AsyncKeyClaim claim, boolean success,
                                                       CommandThrottleType throttleType, boolean applyCooldown) {
        if (!success) {
            if (claim.delivery() != null) {
                DELIVERY_LEDGER.fail(claim.delivery().deliveryId(), claim.uuid(), EasyVipConfig.network.nodeId,
                        "action_failed", java.time.Clock.systemUTC());
            }
            if (claim.claimId() != null) {
                SqlDatabaseManager.releaseKeyClaim(claim.claimId(), "action_failed");
            }
            return RedeemResult.ERROR;
        }
        if (claim.delivery() != null && !claim.delivery().delivered()
                && !DELIVERY_LEDGER.complete(claim.delivery().deliveryId(), claim.uuid(),
                EasyVipConfig.network.nodeId, java.time.Clock.systemUTC())) {
            return RedeemResult.ERROR;
        }
        if (claim.claimId() != null && !SqlDatabaseManager.completeKeyClaim(
                claim.claimId(), claim.uuid(), claim.consumesUse(), System.currentTimeMillis())) {
            return RedeemResult.ERROR;
        }
        if (claim.claimId() == null) {
            // JSON is a compatibility fallback; SQL mode is the distributed authority.
            KeyRecord current = PersistenceManager.getKey(claim.code());
            if (current == null || preflightCheck(current, claim.uuid(), claim.physicalInstanceId()) != null) {
                return RedeemResult.ERROR;
            }
            consumeRecord(current, claim.uuid(), claim.physicalInstanceId());
            PersistenceManager.putKey(current);
        }
        if (applyCooldown) markCooldown(claim.uuid(), throttleType);
        confirmations.invalidate(claim.uuid());
        PersistenceManager.log(claim.playerName(), "redeem_key",
                "Redeemed key " + KeySecurity.describeKeyForLog(claim.code()));
        return RedeemResult.SUCCESS;
    }

    private static RedeemResult redeemKey(Player player, String rawCode, boolean bypassConfirm, CommandThrottleType throttleType, boolean applyCooldown, String physicalInstanceId) {
        String code = normalizeCode(rawCode);
        if (!PersistenceManager.isSqlMode()) return redeemKeyUnchecked(player, rawCode, bypassConfirm, throttleType, applyCooldown, physicalInstanceId);
        try {
            if (!br.com.pedrodalben.easyvip.webstore.ShopLedger.isShopKey(code)) return redeemKeyUnchecked(player, rawCode, bypassConfirm, throttleType, applyCooldown, physicalInstanceId);
            UUID uuid = player.getUniqueId();
            if (br.com.pedrodalben.easyvip.command.ShopCommands.authentication(player) == null) return RedeemResult.ERROR;
            if (applyCooldown && isOnCooldown(uuid, throttleType)) return RedeemResult.ON_COOLDOWN;
            if (EasyVipConfig.common.confirmBeforeUse && !bypassConfirm) return requestConfirmation(code, uuid, physicalInstanceId);
            KeyRecord record = PersistenceManager.getKey(code);
            RedeemResult failure = preflightCheck(record, uuid, physicalInstanceId);
            if (failure != null) return failure;
            if ("vip".equalsIgnoreCase(record.getType())) {
                if (!isDimensionAllowed(getDimensionId(player), EasyVipConfig.common.allowedDimensions, EasyVipConfig.common.denyDimensions)) return RedeemResult.ERROR;
                if (!br.com.pedrodalben.easyvip.webstore.ShopLedger.activateVip(code, uuid, player.getName())) return RedeemResult.ERROR;
                confirmations.invalidate(uuid);
                if (applyCooldown) markCooldown(uuid, throttleType);
                VipService.handlePlayerJoinAsync(br.com.pedrodalben.easyvip.paper.EasyVipPaperPlugin.getInstance(), player);
                return RedeemResult.SUCCESS;
            }
            if (!paidRewardEligible(record, uuid, getDimensionId(player))) return RedeemResult.ERROR;
            if (!"acquired".equals(br.com.pedrodalben.easyvip.webstore.ShopLedger.begin(code, uuid))) return RedeemResult.ERROR;
            RedeemResult result = RedeemResult.ERROR;
            try {
                result = redeemKeyUnchecked(player, code, true, throttleType, applyCooldown, physicalInstanceId);
                return result;
            } finally { br.com.pedrodalben.easyvip.webstore.ShopLedger.finish(code, result == RedeemResult.SUCCESS); }
        } catch (java.sql.SQLException | RuntimeException error) { return RedeemResult.ERROR; }
    }

    static boolean paidRewardEligible(KeyRecord record, UUID uuid, String dimension) {
        var reward = EasyVipConfig.rewardKeys.list.get(record.getRewardKeyId());
        if (reward == null || !reward.consumeOnUse || !isDimensionAllowed(dimension, EasyVipConfig.common.allowedDimensions, EasyVipConfig.common.denyDimensions)) return false;
        if (!reward.allowedDimensions.isEmpty() && !isDimensionAllowed(dimension, reward.allowedDimensions, Collections.emptyList())) return false;
        var actions = record.getActions();
        if ((actions == null || actions.isEmpty()) && reward.actions.isEmpty()) return false;
        Long lastUse = record.getLastUsedAtBy().get(uuid);
        return reward.cooldownSeconds <= 0 || lastUse == null || System.currentTimeMillis() - lastUse >= reward.cooldownSeconds * 1000L;
    }

    private static RedeemResult redeemKeyUnchecked(Player player, String rawCode, boolean bypassConfirm, CommandThrottleType throttleType, boolean applyCooldown, String physicalInstanceId) {
        String code = normalizeCode(rawCode);
        UUID uuid = player.getUniqueId();
        String playerName = player.getName();

        if (applyCooldown && isOnCooldown(uuid, throttleType)) {
            return RedeemResult.ON_COOLDOWN;
        }

        if (EasyVipConfig.common.confirmBeforeUse && !bypassConfirm) {
            return requestConfirmation(code, uuid, physicalInstanceId);
        }

        if (PersistenceManager.isSqlMode()) {
            return redeemKeySql(player, code, uuid, playerName, throttleType, applyCooldown, physicalInstanceId);
        }

        Object lock = keyLock(code);
        synchronized (lock) {
            KeyRecord record = PersistenceManager.getKey(code);
            RedeemResult preflight = preflightCheck(record, uuid, physicalInstanceId);
            if (preflight != null) {
                return preflight;
            }

            Map<String, String> ctx = new HashMap<>();
            ctx.put("player", playerName);
            ctx.put("player_uuid", uuid.toString());

            boolean success = executeKeyReward(player, record, ctx);
            if (!success) {
                return RedeemResult.ERROR;
            }

            consumeRecord(record, uuid, physicalInstanceId);
            PersistenceManager.putKey(record);
            if (applyCooldown) {
                markCooldown(uuid, throttleType);
            }
            confirmations.invalidate(uuid);
            PersistenceManager.log(playerName, "redeem_key", "Redeemed key "
                    + KeySecurity.describeKeyForLog(code));
            return RedeemResult.SUCCESS;
        }
    }

    private static RedeemResult redeemKeySql(Player player, String code, UUID uuid, String playerName,
                                             CommandThrottleType throttleType, boolean applyCooldown,
                                             String physicalInstanceId) {
        KeyRecord preflightRecord = PersistenceManager.getKey(code);
        RedeemResult preflight = preflightCheck(preflightRecord, uuid, physicalInstanceId);
        if (preflight != null) return preflight;

        boolean consumesUse = !("reward".equalsIgnoreCase(preflightRecord.getType())
                && !isRewardConsumeOnUse(preflightRecord));
        SqlDatabaseManager.KeyClaimResult claim = SqlDatabaseManager.claimKey(
                code, uuid, physicalInstanceId, consumesUse, UUID.randomUUID().toString(),
                System.currentTimeMillis(), 30_000L);
        RedeemResult claimFailure = mapClaimStatus(claim.status());
        if (claimFailure != null) return claimFailure;
        KeyRecord record = claim.record();
        if (record == null || claim.claimId() == null) return RedeemResult.ERROR;

        DeliveryClaim delivery = claimDelivery(record, uuid, physicalInstanceId, claim.claimId(), consumesUse);
        boolean alreadyDelivered = delivery.delivered();
        if (!alreadyDelivered && !delivery.acquired()) return RedeemResult.ERROR;

        Map<String, String> ctx = new HashMap<>();
        ctx.put("player", playerName);
        ctx.put("player_uuid", uuid.toString());
        boolean success = alreadyDelivered;
        if (!alreadyDelivered) {
            try {
                success = executeKeyReward(player, record, ctx);
            } catch (RuntimeException e) {
                success = false;
            }
        }
        if (!success) {
            DELIVERY_LEDGER.fail(delivery.deliveryId(), uuid, EasyVipConfig.network.nodeId,
                    "action_failed", java.time.Clock.systemUTC());
            SqlDatabaseManager.releaseKeyClaim(claim.claimId(), "action_failed");
            return RedeemResult.ERROR;
        }
        if (!alreadyDelivered && !DELIVERY_LEDGER.complete(delivery.deliveryId(), uuid, EasyVipConfig.network.nodeId,
                java.time.Clock.systemUTC())) return RedeemResult.ERROR;
        if (!SqlDatabaseManager.completeKeyClaim(claim.claimId(), uuid, consumesUse, System.currentTimeMillis())) {
            return RedeemResult.ERROR;
        }
        if (applyCooldown) markCooldown(uuid, throttleType);
        confirmations.invalidate(uuid);
        PersistenceManager.log(playerName, "redeem_key", "Redeemed key " + KeySecurity.describeKeyForLog(code));
        return RedeemResult.SUCCESS;
    }

    private static DeliveryClaim claimDelivery(KeyRecord record, UUID playerUuid, String physicalInstanceId,
                                               String claimId, boolean consumesUse) {
        String idempotency = consumesUse
                ? "key-delivery:" + record.getCode() + ":" + playerUuid + ":" +
                (physicalInstanceId == null ? "logical" : physicalInstanceId)
                : "key-delivery:" + claimId;
        DeliveryRequest request = new DeliveryRequest(playerUuid, null, "key:" + record.getCode(),
                "NETWORK", "network", idempotency, DeliveryPolicy.ONCE);
        return DELIVERY_LEDGER.claim(request, EasyVipConfig.network.nodeId, 60_000L, java.time.Clock.systemUTC());
    }

    private static RedeemResult mapClaimStatus(SqlDatabaseManager.KeyClaimStatus status) {
        return switch (status) {
            case CLAIMED -> null;
            case ALREADY_CLAIMED, ALREADY_USED -> RedeemResult.ALREADY_USED;
            case INVALID_KEY -> RedeemResult.INVALID_KEY;
            case EXPIRED -> RedeemResult.EXPIRED;
            case NO_USES_LEFT -> RedeemResult.NO_USES_LEFT;
            case BOUND_TO_OTHER -> RedeemResult.BOUND_TO_OTHER;
            case ERROR -> RedeemResult.ERROR;
        };
    }

    private static String normalizeCode(String rawCode) {
        if (rawCode == null) {
            return "";
        }
        if (EasyVipConfig.common.caseSensitiveKeys) {
            return rawCode.trim();
        }
        return rawCode.trim().toUpperCase(Locale.ROOT);
    }

    private static RedeemResult requestConfirmation(String code, UUID uuid, String physicalInstanceId) {
        RedeemResult failure = preflightCheck(PersistenceManager.getKey(code), uuid, physicalInstanceId);
        if (failure == null && PersistenceManager.isSqlMode()) {
            try {
                if (!br.com.pedrodalben.easyvip.webstore.ShopLedger.allowsConfirmation(code, uuid)) {
                    failure = RedeemResult.INVALID_KEY;
                }
            } catch (RuntimeException error) {
                failure = RedeemResult.ERROR;
            }
        }
        if (failure != null) {
            confirmations.invalidate(uuid);
            return failure;
        }
        confirmations.put(uuid, new PendingConfirmation(code));
        return RedeemResult.CONFIRMATION_REQUIRED;
    }

    private static RedeemResult preflightCheck(KeyRecord record, UUID uuid, String physicalInstanceId) {
        if (record == null) {
            return RedeemResult.INVALID_KEY;
        }
        if (record.isExpired()) {
            return RedeemResult.EXPIRED;
        }
        if (record.isFullyUsed()) {
            return RedeemResult.NO_USES_LEFT;
        }
        if (record.getBoundPlayerUuid() != null && !record.getBoundPlayerUuid().equals(uuid)) {
            return RedeemResult.BOUND_TO_OTHER;
        }

        boolean isRewardNoConsume = "reward".equalsIgnoreCase(record.getType())
                && !isRewardConsumeOnUse(record);
        if (!isRewardNoConsume && record.getUsedBy().contains(uuid)) {
            return RedeemResult.ALREADY_USED;
        }
        if (physicalInstanceId != null && record.isInstanceConsumed(physicalInstanceId)) {
            return RedeemResult.ALREADY_USED;
        }
        return null;
    }

    private static boolean isRewardConsumeOnUse(KeyRecord record) {
        EasyVipConfig.RewardKeyDefinition rkDef = EasyVipConfig.rewardKeys.list.get(record.getRewardKeyId());
        return rkDef == null || rkDef.consumeOnUse;
    }

    private record KeyActionPreparation(List<Map<String, Object>> actions,
                                        Map<String, String> context,
                                        String messageEn,
                                        String messagePt,
                                        String logDetails) {
        boolean valid() {
            return actions != null && !actions.isEmpty();
        }
    }

    /** Validates a reward/custom key off-thread, then executes its actions asynchronously. */
    private static CompletionStage<Boolean> executeKeyRewardAsync(org.bukkit.plugin.Plugin plugin,
                                                                    Player player, KeyRecord record,
                                                                    Map<String, String> context) {
        CompletionStage<String> dimension = VipService.runOnServerAsync(plugin, player,
                () -> getDimensionId(player));
        return dimension.thenCompose(dimensionId -> PersistenceManager.executeAsync(() ->
                        prepareKeyActionReward(record, player.getUniqueId(), dimensionId, context)))
                .thenCompose(preparation -> {
                    if (!preparation.valid()) {
                        CompletionStage<Void> notify = preparation.messageEn() == null
                                ? CompletableFuture.completedFuture(null)
                                : VipService.runOnServerAsync(plugin, player, () -> {
                                    sendNotConsumedMessage(player, preparation.messageEn(), preparation.messagePt(),
                                            preparation.context());
                                    return null;
                                });
                        CompletionStage<Void> audit = PersistenceManager.executeAsync(() -> {
                            PersistenceManager.log(player.getName(), "redeem_key_failed", preparation.logDetails());
                            return null;
                        });
                        return notify.thenCombine(audit, (ignored, ignoredAudit) -> false);
                    }
                    return ActionExecutor.executeAsync(plugin, player, preparation.actions(),
                            preparation.context());
                });
    }

    private static KeyActionPreparation prepareKeyActionReward(KeyRecord record, UUID uuid,
                                                                String dimensionId,
                                                                Map<String, String> baseContext) {
        Map<String, String> context = new HashMap<>(baseContext == null ? Map.of() : baseContext);
        String code = record.getCode();
        if ("reward".equalsIgnoreCase(record.getType())) {
            context.put("reward_key_id", record.getRewardKeyId());
            EasyVipConfig.RewardKeyDefinition reward = EasyVipConfig.rewardKeys.list.get(record.getRewardKeyId());
            if (reward == null) {
                return invalidKeyAction(context,
                        "&cReward not found or invalid. The key was not consumed.",
                        "&cRecompensa não encontrada ou inválida. A chave não foi consumida.",
                        "Reward definition missing for " + KeySecurity.describeKeyForLog(code));
            }
            if (!isDimensionAllowed(dimensionId, EasyVipConfig.common.allowedDimensions,
                    EasyVipConfig.common.denyDimensions)) {
                return invalidKeyAction(context, null, null,
                        "Dimension blocked for " + KeySecurity.describeKeyForLog(code));
            }
            if (!reward.allowedDimensions.isEmpty()
                    && !isDimensionAllowed(dimensionId, reward.allowedDimensions, Collections.emptyList())) {
                return invalidKeyAction(context, null, null,
                        "Reward dimension blocked for " + KeySecurity.describeKeyForLog(code));
            }

            List<Map<String, Object>> actions = record.getActions();
            if (actions == null || actions.isEmpty()) {
                actions = reward.actions;
                context.put("key_display", reward.displayName);
            }
            if (actions == null || actions.isEmpty()) {
                return invalidKeyAction(context,
                        "&cReward not found or invalid. The key was not consumed.",
                        "&cRecompensa não encontrada ou inválida. A chave não foi consumida.",
                        "Reward actions missing for " + KeySecurity.describeKeyForLog(code));
            }
            Long lastUsed = record.getLastUsedAtBy().get(uuid);
            long cooldownMs = reward.cooldownSeconds > 0 ? reward.cooldownSeconds * 1000L : 0L;
            if (cooldownMs > 0 && lastUsed != null
                    && System.currentTimeMillis() - lastUsed < cooldownMs) {
                return invalidKeyAction(context, null, null,
                        "Reward cooldown active for " + KeySecurity.describeKeyForLog(code));
            }
            return new KeyActionPreparation(new ArrayList<>(actions), context, null, null, null);
        }

        if ("custom".equalsIgnoreCase(record.getType())) {
            if (!isDimensionAllowed(dimensionId, EasyVipConfig.common.allowedDimensions,
                    EasyVipConfig.common.denyDimensions)) {
                return invalidKeyAction(context, null, null,
                        "Dimension blocked for " + KeySecurity.describeKeyForLog(code));
            }
            List<Map<String, Object>> actions = record.getActions();
            if (actions == null || actions.isEmpty()) {
                return invalidKeyAction(context,
                        "&cCustom actions not found or invalid. The key was not consumed.",
                        "&cAções customizadas não encontradas ou inválidas. A chave não foi consumida.",
                        "Custom actions missing for " + KeySecurity.describeKeyForLog(code));
            }
            return new KeyActionPreparation(new ArrayList<>(actions), context, null, null, null);
        }

        return invalidKeyAction(context, null, null,
                "Unsupported key type for " + KeySecurity.describeKeyForLog(code));
    }

    private static KeyActionPreparation invalidKeyAction(Map<String, String> context,
                                                          String messageEn, String messagePt,
                                                          String logDetails) {
        return new KeyActionPreparation(List.of(), context, messageEn, messagePt,
                logDetails == null ? "Key action validation failed" : logDetails);
    }

    private static boolean executeKeyReward(Player player, KeyRecord record, Map<String, String> ctx) {
        UUID uuid = player.getUniqueId();
        String dimensionId = getDimensionId(player);
        String code = record.getCode();
        String playerName = ctx.getOrDefault("player", player.getName());

        if (record.getType().equalsIgnoreCase("vip")) {
            EasyVipConfig.VipTierDefinition tierDef = EasyVipConfig.tiers.list.get(record.getTierId());
            String tierDisplay = (tierDef != null) ? tierDef.displayName : record.getTierId();
            ctx.put("tier_id", record.getTierId());
            ctx.put("tier_display", tierDisplay);
            ctx.put("duration", record.getDuration());

            if (!isDimensionAllowed(dimensionId, EasyVipConfig.common.allowedDimensions, EasyVipConfig.common.denyDimensions)) {
                PersistenceManager.log(playerName, "redeem_key_failed", "VIP dimension blocked for "
                        + KeySecurity.describeKeyForLog(code));
                return false;
            }
            return VipService.addVip(uuid, playerName, record.getTierId(), record.getDuration(), playerName, false);
        }

        if (record.getType().equalsIgnoreCase("reward") || record.getType().equalsIgnoreCase("custom")) {
            KeyActionPreparation preparation = prepareKeyActionReward(record, uuid, dimensionId, ctx);
            if (!preparation.valid()) {
                if (preparation.messageEn() != null) {
                    sendNotConsumedMessage(player, preparation.messageEn(), preparation.messagePt(),
                            preparation.context());
                }
                PersistenceManager.log(playerName, "redeem_key_failed", preparation.logDetails());
                return false;
            }
            if (!ActionExecutor.execute(player, preparation.actions(), preparation.context())) {
                String messageEn = record.getType().equalsIgnoreCase("custom")
                        ? "&cError executing custom actions. The key was not consumed."
                        : "&cReward not found or invalid. The key was not consumed.";
                String messagePt = record.getType().equalsIgnoreCase("custom")
                        ? "&cErro ao executar ações customizadas. A chave não foi consumida."
                        : "&cRecompensa não encontrada ou inválida. A chave não foi consumida.";
                sendNotConsumedMessage(player, messageEn, messagePt, preparation.context());
                PersistenceManager.log(playerName, "redeem_key_failed",
                        record.getType().equalsIgnoreCase("custom") ? "Custom actions failed for "
                                + KeySecurity.describeKeyForLog(code) : "Reward actions failed for "
                                + KeySecurity.describeKeyForLog(code));
                return false;
            }
            return true;
        }

        return false;
    }

    private static String getDimensionId(Player player) {
        if (player == null || player.getWorld() == null) {
            return "minecraft:overworld";
        }
        String worldName = player.getWorld().getName();
        String worldKey = player.getWorld().getKey().toString();
        return worldKey;
    }

    private static void sendNotConsumedMessage(Player player, String en, String pt, Map<String, String> ctx) {
        TextUtil.sendMessage(player, ActionExecutor.resolvePlaceholders(
                EasyVipConfig.messages.prefix + EasyVipConfig.localized(en, pt), ctx));
    }

    private static void consumeRecord(KeyRecord record, UUID uuid, String physicalInstanceId) {
        if ("reward".equalsIgnoreCase(record.getType()) && !isRewardConsumeOnUse(record)) {
            record.getLastUsedAtBy().put(uuid, System.currentTimeMillis());
        } else {
            record.setUsedCount(record.getUsedCount() + 1);
            record.getUsedBy().add(uuid);
            record.getLastUsedAtBy().put(uuid, System.currentTimeMillis());
        }
        if (physicalInstanceId != null) {
            record.markInstanceConsumed(physicalInstanceId);
        }
    }

    private static boolean isOnCooldown(UUID uuid, CommandThrottleType throttleType) {
        long cooldownMs = EasyVipConfig.common.commandCooldownTicks * 50L;
        if (cooldownMs <= 0) {
            return false;
        }

        long now = System.currentTimeMillis();
        ConcurrentHashMap<CommandThrottleType, Long> byType = commandCooldowns.get(uuid,
                ignored -> new ConcurrentHashMap<>());
        Long lastUsed = byType.get(throttleType);
        if (lastUsed == null) {
            return false;
        }
        if (now - lastUsed >= cooldownMs) {
            byType.remove(throttleType, lastUsed);
            if (byType.isEmpty()) {
                commandCooldowns.invalidate(uuid);
            }
            return false;
        }
        return true;
    }

    private static void markCooldown(UUID uuid, CommandThrottleType throttleType) {
        long cooldownMs = EasyVipConfig.common.commandCooldownTicks * 50L;
        if (cooldownMs <= 0) {
            return;
        }
        ConcurrentHashMap<CommandThrottleType, Long> byType = commandCooldowns.get(uuid,
                ignored -> new ConcurrentHashMap<>());
        byType.put(throttleType, System.currentTimeMillis());
    }

    private static boolean isDimensionAllowed(String dimensionId, List<String> allowedList, List<String> denyList) {
        String normalized = dimensionId == null ? "" : dimensionId.toLowerCase(Locale.ROOT);
        for (String entry : denyList) {
            String entryNorm = entry.toLowerCase(Locale.ROOT);
            if (normalized.equals(entryNorm) || normalized.endsWith(":" + entryNorm)) {
                return false;
            }
        }
        if (allowedList == null || allowedList.isEmpty()) {
            return true;
        }
        for (String entry : allowedList) {
            String entryNorm = entry.toLowerCase(Locale.ROOT);
            if (normalized.equals(entryNorm) || normalized.endsWith(":" + entryNorm)) {
                return true;
            }
        }
        return false;
    }

    public static RedeemResult confirmPending(Player player) {
        UUID uuid = player.getUniqueId();
        PendingConfirmation pc = confirmations.getIfPresent(uuid);
        if (pc == null || pc.isExpired()) {
            confirmations.invalidate(uuid);
            return RedeemResult.INVALID_KEY;
        }
        return redeemKey(player, pc.code, true, CommandThrottleType.CONFIRM, true, null);
    }

    // ─── Physical Item Key (PersistentDataContainer) ──────────────────

    private static NamespacedKey getKeyMarkerKey() {
        return new NamespacedKey("easyvip", EasyVipConfig.common.itemKeyMarker.toLowerCase(Locale.ROOT));
    }

    private static NamespacedKey getKeyCodeKey() {
        return new NamespacedKey("easyvip", "easyvip_key");
    }

    private static NamespacedKey getKeyInstanceKey() {
        return new NamespacedKey("easyvip", "easyvip_key_instance");
    }

    public static ItemStack createPhysicalKeyItem(String keyCode) {
        String rawItemId = EasyVipConfig.common.itemKeyItemId;
        String clean = rawItemId.trim().toLowerCase(Locale.ROOT);
        if (clean.startsWith("minecraft:")) {
            clean = clean.substring("minecraft:".length());
        }

        Material material = Material.matchMaterial(clean);
        if (material == null) {
            material = Material.matchMaterial(clean.toUpperCase(Locale.ROOT));
        }
        if (material == null || material.isAir()) {
            material = Material.TRIPWIRE_HOOK;
        }

        ItemStack stack = new ItemStack(material, 1);
        ItemMeta meta = stack.getItemMeta();
        if (meta != null) {
            PersistentDataContainer pdc = meta.getPersistentDataContainer();
            pdc.set(getKeyMarkerKey(), PersistentDataType.BYTE, (byte) 1);
            pdc.set(getKeyCodeKey(), PersistentDataType.STRING, keyCode);
            pdc.set(getKeyInstanceKey(), PersistentDataType.STRING, UUID.randomUUID().toString());

            meta.displayName(TextUtil.toComponent("&6&lChave VIP &7(&e" + keyCode + "&7)"));
            meta.lore(List.of(
                    TextUtil.toComponent("&7Clique com o botão direito"),
                    TextUtil.toComponent("&7para ativar esta chave!")
            ));
            stack.setItemMeta(meta);
        }
        return stack;
    }

    public static String getPhysicalKeyInstanceId(ItemStack stack) {
        if (stack == null || stack.getType().isAir() || !stack.hasItemMeta()) {
            return null;
        }
        ItemMeta meta = stack.getItemMeta();
        PersistentDataContainer pdc = meta.getPersistentDataContainer();
        return pdc.get(getKeyInstanceKey(), PersistentDataType.STRING);
    }

    public static String getPhysicalKeyCode(ItemStack stack) {
        if (stack == null || stack.getType().isAir() || !stack.hasItemMeta()) {
            return null;
        }
        ItemMeta meta = stack.getItemMeta();
        PersistentDataContainer pdc = meta.getPersistentDataContainer();
        return pdc.get(getKeyCodeKey(), PersistentDataType.STRING);
    }

    public static boolean isPhysicalKeyItem(ItemStack stack) {
        if (stack == null || stack.getType().isAir() || !stack.hasItemMeta()) {
            return false;
        }

        String rawItemId = EasyVipConfig.common.itemKeyItemId;
        String clean = rawItemId.trim().toLowerCase(Locale.ROOT);
        if (clean.startsWith("minecraft:")) {
            clean = clean.substring("minecraft:".length());
        }
        Material expected = Material.matchMaterial(clean);
        if (expected == null) {
            expected = Material.matchMaterial(clean.toUpperCase(Locale.ROOT));
        }
        if (expected != null && stack.getType() != expected) {
            return false;
        }

        ItemMeta meta = stack.getItemMeta();
        PersistentDataContainer pdc = meta.getPersistentDataContainer();
        Byte marker = pdc.get(getKeyMarkerKey(), PersistentDataType.BYTE);
        String code = pdc.get(getKeyCodeKey(), PersistentDataType.STRING);

        return marker != null && marker == (byte) 1 && code != null && !code.isBlank();
    }

    static RedeemResult redeemRewardKeyForTest(KeyRecord record, UUID uuid, String playerName, String dimensionId, boolean applyCooldown, Function<List<Map<String, Object>>, Boolean> actionRunner) {
        if (record == null || uuid == null) {
            return RedeemResult.ERROR;
        }

        String code = record.getCode();
        Object lock = keyLock(code);
        synchronized (lock) {
            KeyRecord current = PersistenceManager.getKey(code);
            if (current == null) {
                return RedeemResult.INVALID_KEY;
            }

            if (current.isExpired()) {
                return RedeemResult.EXPIRED;
            }

            if (current.isFullyUsed()) {
                return RedeemResult.NO_USES_LEFT;
            }

            if (current.getBoundPlayerUuid() != null && !current.getBoundPlayerUuid().equals(uuid)) {
                return RedeemResult.BOUND_TO_OTHER;
            }

            boolean rewardNoConsume = "reward".equalsIgnoreCase(current.getType())
                    && !isRewardConsumeOnUse(current);
            if (!rewardNoConsume && current.getUsedBy().contains(uuid)) {
                return RedeemResult.ALREADY_USED;
            }

            if (applyCooldown) {
                if (isOnCooldown(uuid, CommandThrottleType.USE)) {
                    return RedeemResult.ON_COOLDOWN;
                }
                EasyVipConfig.RewardKeyDefinition rkDefCooldown = EasyVipConfig.rewardKeys.list.get(current.getRewardKeyId());
                if (rkDefCooldown != null) {
                    Long lastUsed = current.getLastUsedAtBy().get(uuid);
                    long cooldownMs = rkDefCooldown.cooldownSeconds > 0 ? rkDefCooldown.cooldownSeconds * 1000L : 0L;
                    if (cooldownMs > 0 && lastUsed != null && System.currentTimeMillis() - lastUsed < cooldownMs) {
                        return RedeemResult.ON_COOLDOWN;
                    }
                }
            }

            List<Map<String, Object>> actions = current.getActions();
            if ("reward".equalsIgnoreCase(current.getType())) {
                EasyVipConfig.RewardKeyDefinition rkDef = EasyVipConfig.rewardKeys.list.get(current.getRewardKeyId());
                if (rkDef == null) {
                    return RedeemResult.ERROR;
                }

                if (!isDimensionAllowed(dimensionId, EasyVipConfig.common.allowedDimensions, EasyVipConfig.common.denyDimensions)) {
                    return RedeemResult.ERROR;
                }
                if (!rkDef.allowedDimensions.isEmpty() && !isDimensionAllowed(dimensionId, rkDef.allowedDimensions, Collections.emptyList())) {
                    return RedeemResult.ERROR;
                }

                if (actions == null || actions.isEmpty()) {
                    actions = rkDef.actions;
                }
                if (actions == null || actions.isEmpty()) {
                    return RedeemResult.ERROR;
                }

                if (actionRunner == null || !Boolean.TRUE.equals(actionRunner.apply(actions))) {
                    return RedeemResult.ERROR;
                }

                if (rkDef.consumeOnUse) {
                    current.setUsedCount(current.getUsedCount() + 1);
                    current.getUsedBy().add(uuid);
                }
                current.getLastUsedAtBy().put(uuid, System.currentTimeMillis());
                PersistenceManager.putKey(current);
                if (applyCooldown) {
                    markCooldown(uuid, CommandThrottleType.USE);
                }
                return RedeemResult.SUCCESS;
            } else if ("custom".equalsIgnoreCase(current.getType())) {
                if (!isDimensionAllowed(dimensionId, EasyVipConfig.common.allowedDimensions, EasyVipConfig.common.denyDimensions)) {
                    return RedeemResult.ERROR;
                }

                if (actions == null || actions.isEmpty()) {
                    return RedeemResult.ERROR;
                }

                if (actionRunner == null || !Boolean.TRUE.equals(actionRunner.apply(actions))) {
                    return RedeemResult.ERROR;
                }

                current.setUsedCount(current.getUsedCount() + 1);
                current.getUsedBy().add(uuid);
                current.getLastUsedAtBy().put(uuid, System.currentTimeMillis());
                PersistenceManager.putKey(current);
                if (applyCooldown) {
                    markCooldown(uuid, CommandThrottleType.USE);
                }
                return RedeemResult.SUCCESS;
            }

            return RedeemResult.ERROR;
        }
    }

    static boolean isPhysicalKeyPayloadValid(String configuredItemId, String actualItemId, boolean markerPresent, boolean hasKeyValue) {
        if (configuredItemId == null || actualItemId == null) {
            return false;
        }
        if (!configuredItemId.equalsIgnoreCase(actualItemId)) {
            return false;
        }
        return markerPresent && hasKeyValue;
    }

    private static Object keyLock(String code) {
        return KEY_LOCKS[Math.floorMod(code.hashCode(), KEY_LOCKS.length)];
    }
}
