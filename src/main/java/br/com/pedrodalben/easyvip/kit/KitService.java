package br.com.pedrodalben.easyvip.kit;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.Plugin;

import br.com.pedrodalben.easyvip.config.EasyVipConfig;
import br.com.pedrodalben.easyvip.persistence.PersistenceManager;
import br.com.pedrodalben.easyvip.persistence.SqlDatabaseManager;
import br.com.pedrodalben.easyvip.platform.TextUtil;
import br.com.pedrodalben.easyvip.util.CommandAllowlist;

/**
 * Kit VIP compartilhado (etapa 3).
 *
 * Regras:
 *  - contador global por jogador entre os tres tiers (30 dias desde a ultima entrega COMPLETA);
 *  - VIP ativo, jogador online, fora de combate, espaco para o kit completo;
 *  - inventario cheio NAO consome o beneficio e nao derruba itens;
 *  - upgrade muda o kit elegivel sem liberar novo resgate; renovacao nao reinicia o contador;
 *  - expiracao nao recolhe itens nem apaga historico;
 *  - efeitos ambiguos ficam RESERVADOS (state AMBIGUOUS_* / PENDING) para reconciliacao
 *    administrativa, nunca repetidos automaticamente.
 */
public final class KitService {

    public static final String PREFIX = "§7[§eEasyVip§7] ";
    private static final ZoneId ZONE = ZoneId.of("America/Sao_Paulo");
    private static final DateTimeFormatter FMT = DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm").withZone(ZONE);
    private static Plugin plugin;
    private static boolean schemaReady;

    private KitService() {
    }

    public static void initialize(Plugin owner) {
        plugin = owner;
        schemaReady = false;
        if (!PersistenceManager.isSqlMode() || !SqlDatabaseManager.isInitialized()) {
            return;
        }
        try {
            SqlDatabaseManager.<Object>withConnection(KitService::ensureSchema);
            schemaReady = true;
            owner.getLogger().info("[Kit] Tabelas de kit VIP verificadas (modo SQL).");
        } catch (Exception error) {
            owner.getLogger().severe("[Kit] Falha ao criar schema de kit: " + error.getClass().getSimpleName());
        }
    }

    public static boolean isAvailable() {
        return schemaReady && plugin != null;
    }

    private static Object ensureSchema(Connection conn) throws SQLException {
        try (Statement st = conn.createStatement()) {
            st.execute("""
                    CREATE TABLE IF NOT EXISTS easyvip_kit_claims (
                      claim_id VARCHAR(36) PRIMARY KEY,
                      player_uuid CHAR(36) NOT NULL,
                      player_name VARCHAR(16) NOT NULL,
                      tier_id VARCHAR(32) NOT NULL,
                      kit_version INT NOT NULL,
                      state VARCHAR(24) NOT NULL,
                      reserved_at BIGINT NOT NULL,
                      items_done_at BIGINT NULL,
                      mcmmo_done_at BIGINT NULL,
                      completed_at BIGINT NULL,
                      node VARCHAR(40),
                      INDEX idx_kitclaims_player (player_uuid),
                      INDEX idx_kitclaims_state (state)
                    )""");
            st.execute("""
                    CREATE TABLE IF NOT EXISTS easyvip_kit_active (
                      player_uuid CHAR(36) PRIMARY KEY,
                      claim_id VARCHAR(36) NOT NULL
                    )""");
            st.execute("""
                    CREATE TABLE IF NOT EXISTS easyvip_mcmmo_grants (
                      grant_id VARCHAR(36) PRIMARY KEY,
                      claim_id VARCHAR(36) NOT NULL,
                      player_uuid CHAR(36) NOT NULL,
                      skill VARCHAR(24) NOT NULL,
                      levels INT NOT NULL,
                      state VARCHAR(16) NOT NULL,
                      created_at BIGINT NOT NULL,
                      applied_at BIGINT NULL,
                      INDEX idx_grants_player_skill (player_uuid, skill)
                    )""");
        }
        return null;
    }

    /** Tier ativo de maior prioridade (VIP vigente). Null se nenhum VIP vigente. */
    public static String activeVipTier(UUID uuid) {
        long now = System.currentTimeMillis();
        try {
            var registry = PersistenceManager.getPlayerVips(uuid);
            if (registry == null || registry.getVips() == null || registry.getVips().isEmpty()) {
                return null;
            }
            String best = null;
            int bestPriority = Integer.MIN_VALUE;
            for (var entry : registry.getVips().values()) {
                if (!entry.isActive()) continue;
                if (entry.getExpiryTime() != -1 && entry.getExpiryTime() <= now) continue;
                var def = EasyVipConfig.tiers.list.get(entry.getTierId());
                if (def == null) continue;
                if (!KitContent.KIT_TIERS.contains(entry.getTierId())) continue;
                if (def.priority > bestPriority) {
                    bestPriority = def.priority;
                    best = entry.getTierId();
                }
            }
            return best;
        } catch (Exception error) {
            return null;
        }
    }

    /** Entrada do comando /easyvip kit (jogador). Sempre true se tratado. */
    public static boolean handleKitCommand(Player player) {
        if (!isAvailable()) {
            TextUtil.sendMessage(player, PREFIX + "§cSistema de kit indisponível (modo SQL necessário).");
            return true;
        }
        UUID uuid = player.getUniqueId();

        Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> {
            String tier = activeVipTier(uuid);
            if (tier == null) {
                sendMessageMain(player, PREFIX + "§cVocê precisa de um VIP ativo (Estelar, Cósmico ou BigBang) para resgatar o kit.");
                return;
            }

            Long lastCompleted = null;
            String activeClaim = null;
            try {
                lastCompleted = SqlDatabaseManager.<Long>withConnection(conn -> lastCompletedKit(conn, uuid));
                activeClaim = SqlDatabaseManager.<String>withConnection(conn -> findActiveClaim(conn, uuid));
            } catch (Exception error) {
                sendMessageMain(player, PREFIX + "§cErro de banco ao consultar o kit. Tente novamente.");
                return;
            }

            if (activeClaim != null) {
                sendMessageMain(player, PREFIX + "§eVocê já tem um resgate em andamento (" + activeClaim.substring(0, 8) + "...). Fale com a administração se ficou travado.");
                return;
            }
            if (lastCompleted != null && System.currentTimeMillis() - lastCompleted < KitContent.COOLDOWN_MILLIS) {
                long readyAt = lastCompleted + KitContent.COOLDOWN_MILLIS;
                sendMessageMain(player, PREFIX + "§ePróximo kit liberado em " + FMT.format(Instant.ofEpochMilli(readyAt)) + " (horário de Brasília).");
                return;
            }

            // Reserva atômica
            String claimId = UUID.randomUUID().toString();
            long now = System.currentTimeMillis();
            Boolean reserved;
            try {
                reserved = SqlDatabaseManager.<Boolean>withConnection(conn -> reserve(conn, claimId, uuid, player.getName(), tier, now));
            } catch (Exception error) {
                sendMessageMain(player, PREFIX + "§cErro de banco ao reservar o kit. Tente novamente.");
                return;
            }
            if (reserved == null || !reserved) {
                sendMessageMain(player, PREFIX + "§cResgate já em andamento para sua conta.");
                return;
            }

            Bukkit.getScheduler().runTask(plugin, () -> deliver(player, claimId, tier));
        });
        return true;
    }

    /** Entrega no main thread: combate, espaco, itens, mcMMO. */
    private static void deliver(Player player, String claimId, String tierId) {
        if (!player.isOnline()) {
            markState(claimId, "MCMMO_HELD");
            clearActive(player.getUniqueId());
            TextUtil.sendMessage(player, PREFIX + "§eKit reservado; fique online para receber (fale com a administração se necessário).");
            return;
        }
        if (KitCombatCheck.isInCombat(player)) {
            releaseReservation(player.getUniqueId(), claimId);
            TextUtil.sendMessage(player, PREFIX + "§cVocê está em combate. Resgate o kit fora de combate (não consumiu o benefício).");
            return;
        }

        List<ItemStack> kit = KitContent.kitItems(tierId);
        var inv = player.getInventory();

        // espaco: slots livres de armazenamento (36) para stacks nao-empilháveis entre si
        int free = 0;
        for (ItemStack content : inv.getStorageContents()) {
            if (content == null || content.getType().isAir()) free++;
        }
        int needed = kit.size();
        if (free < needed) {
            releaseReservation(player.getUniqueId(), claimId);
            TextUtil.sendMessage(player, PREFIX + "§cInventário sem espaço para o kit completo (" + needed + " posições, " + free + " livres). Libere espaço e tente de novo — nada foi consumido.");
            return;
        }

        // entrega dos itens (sem drop)
        for (ItemStack stack : kit) {
            var leftover = inv.addItem(stack);
            if (!leftover.isEmpty()) {
                // corrida improvavel (ex.: outro plugin ocupou slots): mantem reservado para reconciliacao
                markState(claimId, "AMBIGUOUS_ITEMS");
                TextUtil.sendMessage(player, PREFIX + "§eEstado do kit ambíguo após entrega parcial. Fale com a administração — nada será reenviado automaticamente.");
                return;
            }
        }
        markItemsDone(claimId);

        // mcMMO diferencial (por habilidade, com reserva antes do comando)
        Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> {
            List<Map.Entry<String, Integer>> toApply;
            try {
                SqlDatabaseManager.<Void>withConnection(conn -> {
                    prepareMcmmoGrants(conn, claimId, player.getUniqueId(), tierId);
                    return null;
                });
                toApply = SqlDatabaseManager.withConnection(conn -> pendingMcmmoGrants(conn, claimId));
            } catch (Exception error) {
                Bukkit.getScheduler().runTask(plugin, () -> markState(claimId, "MCMMO_HELD"));
                return;
            }
            final List<Map.Entry<String, Integer>> grants = toApply;
            Bukkit.getScheduler().runTask(plugin, () -> applyMcmmoGrants(player, claimId, grants));
        });
    }

    /** Aplica as linhas PENDING (uma por habilidade), marcando APPLIED apos o comando. */
    private static void applyMcmmoGrants(Player player, String claimId, List<Map.Entry<String, Integer>> grants) {
        if (!player.isOnline()) {
            markState(claimId, "MCMMO_HELD");
            clearActive(player.getUniqueId());
            return;
        }
        boolean allOk = true;
        for (var entry : grants) {
            boolean ok = dispatchMcmmoAddLevels(player.getName(), entry.getKey(), entry.getValue());
            if (ok) {
                markGrantApplied(claimId, entry.getKey());
            } else {
                allOk = false;
            }
        }
        if (allOk) {
            completeClaim(claimId);
            long now = System.currentTimeMillis();
            TextUtil.sendMessage(player, PREFIX + "§aKit do VIP entregue e registrado. Próximo kit liberado em "
                    + FMT.format(Instant.ofEpochMilli(now + KitContent.COOLDOWN_MILLIS)) + " (horário de Brasília).");
            clearActive(player.getUniqueId());
        } else {
            markState(claimId, "MCMMO_HELD");
            clearActive(player.getUniqueId());
            TextUtil.sendMessage(player, PREFIX + "§eKit entregue; parte do mcMMO ficou pendente de reconciliação. Fale com a administração.");
        }
    }

    private static boolean dispatchMcmmoAddLevels(String playerName, String skill, int levels) {
        if (Bukkit.getPluginManager().getPlugin("mcMMO") == null) {
            return false;
        }
        String first = "addlevels " + playerName + " " + skill + " " + levels;
        if (dispatchAllowed(first)) {
            return true;
        }
        String second = "mcmmo addlevels " + playerName + " " + skill + " " + levels;
        return dispatchAllowed(second);
    }

    private static boolean dispatchAllowed(String command) {
        String normalized = CommandAllowlist.normalize(command);
        if (normalized == null) {
            return false;
        }
        if (!br.com.pedrodalben.easyvip.action.ActionExecutor.isCommandAllowed(normalized)) {
            Bukkit.getLogger().warning("[EasyVip-Kit] Comando fora da allowlist: " + normalized);
            return false;
        }
        try {
            return Bukkit.dispatchCommand(Bukkit.getConsoleSender(), normalized);
        } catch (Throwable error) {
            Bukkit.getLogger().warning("[EasyVip-Kit] Falha ao despachar: " + normalized + " (" + error.getClass().getSimpleName() + ")");
            return false;
        }
    }

    // ─── SQL helpers ───────────────────────────────────────────

    private static Long lastCompletedKit(Connection conn, UUID uuid) throws SQLException {
        try (var ps = conn.prepareStatement(
                "SELECT MAX(completed_at) FROM easyvip_kit_claims WHERE player_uuid = ? AND state = 'COMPLETED'")) {
            ps.setString(1, uuid.toString());
            try (var rs = ps.executeQuery()) {
                return rs.next() ? (rs.getObject(1) == null ? null : rs.getLong(1)) : null;
            }
        }
    }

    private static String findActiveClaim(Connection conn, UUID uuid) throws SQLException {
        try (var ps = conn.prepareStatement("SELECT claim_id FROM easyvip_kit_active WHERE player_uuid = ?")) {
            ps.setString(1, uuid.toString());
            try (var rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        }
    }

    /** Reserva atômica: claim + linha ativa (PK = player_uuid impede duas reservas). */
    private static Boolean reserve(Connection conn, String claimId, UUID uuid, String name, String tier, long now) throws SQLException {
        conn.setAutoCommit(false);
        try {
            try (var ps = conn.prepareStatement(
                    "INSERT INTO easyvip_kit_claims (claim_id, player_uuid, player_name, tier_id, kit_version, state, reserved_at, node) VALUES (?,?,?,?,?,?,?,?)")) {
                ps.setString(1, claimId);
                ps.setString(2, uuid.toString());
                ps.setString(3, name);
                ps.setString(4, tier);
                ps.setInt(5, KitContent.KIT_VERSION);
                ps.setString(6, "ACTIVE");
                ps.setLong(7, now);
                ps.setString(8, EasyVipConfig.network.nodeId);
                ps.executeUpdate();
            }
            try (var ps = conn.prepareStatement(
                    "INSERT INTO easyvip_kit_active (player_uuid, claim_id) VALUES (?,?)")) {
                ps.setString(1, uuid.toString());
                ps.setString(2, claimId);
                ps.executeUpdate();
            }
            conn.commit();
            return true;
        } catch (SQLException error) {
            conn.rollback();
            if (isDuplicate(error)) {
                return false;
            }
            throw error;
        } finally {
            conn.setAutoCommit(true);
        }
    }

    private static void releaseReservation(UUID uuid, String claimId) {
        try {
            SqlDatabaseManager.<Void>withConnection(conn -> {
                conn.setAutoCommit(false);
                try (var del = conn.prepareStatement("DELETE FROM easyvip_kit_active WHERE player_uuid = ? AND claim_id = ?")) {
                    del.setString(1, uuid.toString());
                    del.setString(2, claimId);
                    del.executeUpdate();
                }
                try (var up = conn.prepareStatement("UPDATE easyvip_kit_claims SET state='FAILED', completed_at=? WHERE claim_id=? AND state='ACTIVE'")) {
                    up.setLong(1, System.currentTimeMillis());
                    up.setString(2, claimId);
                    up.executeUpdate();
                }
                conn.commit();
                return null;
            });
        } catch (Exception error) {
            Bukkit.getLogger().warning("[EasyVip-Kit] Falha ao liberar reserva " + claimId + ": " + error.getClass().getSimpleName());
        }
    }

    private static void clearActive(UUID uuid) {
        try {
            SqlDatabaseManager.<Void>withConnection(conn -> {
                try (var ps = conn.prepareStatement("DELETE FROM easyvip_kit_active WHERE player_uuid = ?")) {
                    ps.setString(1, uuid.toString());
                    ps.executeUpdate();
                }
                return null;
            });
        } catch (Exception error) {
            Bukkit.getLogger().warning("[EasyVip-Kit] Falha ao limpar reserva ativa: " + error.getClass().getSimpleName());
        }
    }

    private static void markState(String claimId, String state) {
        try {
            SqlDatabaseManager.<Void>withConnection(conn -> {
                try (var ps = conn.prepareStatement("UPDATE easyvip_kit_claims SET state=? WHERE claim_id=?")) {
                    ps.setString(1, state);
                    ps.setString(2, claimId);
                    ps.executeUpdate();
                }
                return null;
            });
        } catch (Exception error) {
            Bukkit.getLogger().warning("[EasyVip-Kit] Falha ao marcar estado " + state + " de " + claimId);
        }
    }

    private static void markItemsDone(String claimId) {
        try {
            SqlDatabaseManager.<Void>withConnection(conn -> {
                try (var ps = conn.prepareStatement("UPDATE easyvip_kit_claims SET state='ITEMS_DONE', items_done_at=? WHERE claim_id=?")) {
                    ps.setLong(1, System.currentTimeMillis());
                    ps.setString(2, claimId);
                    ps.executeUpdate();
                }
                return null;
            });
        } catch (Exception error) {
            Bukkit.getLogger().warning("[EasyVip-Kit] Falha ao marcar itens entregues de " + claimId);
        }
    }

    private static void completeClaim(String claimId) {
        try {
            SqlDatabaseManager.<Void>withConnection(conn -> {
                try (var ps = conn.prepareStatement("UPDATE easyvip_kit_claims SET state='COMPLETED', mcmmo_done_at=?, completed_at=? WHERE claim_id=?")) {
                    long now = System.currentTimeMillis();
                    ps.setLong(1, now);
                    ps.setLong(2, now);
                    ps.setString(3, claimId);
                    ps.executeUpdate();
                }
                return null;
            });
        } catch (Exception error) {
            Bukkit.getLogger().warning("[EasyVip-Kit] Falha ao concluir claim " + claimId);
        }
    }

    /** Cria linhas PENDING apenas da diferenca (cap do tier - somatorio historico aplicado). */
    private static void prepareMcmmoGrants(Connection conn, String claimId, UUID uuid, String tierId) throws SQLException {
        var targets = KitContent.mcmmoTarget(tierId);
        try (var pending = conn.prepareStatement(
                "INSERT INTO easyvip_mcmmo_grants (grant_id, claim_id, player_uuid, skill, levels, state, created_at) VALUES (?,?,?,?,?, 'PENDING', ?)")) {
            for (var entry : targets.entrySet()) {
                long grantedSoFar;
                try (var ps = conn.prepareStatement(
                        "SELECT COALESCE(SUM(levels),0) FROM easyvip_mcmmo_grants WHERE player_uuid = ? AND skill = ? AND state = 'APPLIED'")) {
                    ps.setString(1, uuid.toString());
                    ps.setString(2, entry.getKey());
                    try (var rs = ps.executeQuery()) {
                        grantedSoFar = rs.next() ? rs.getLong(1) : 0L;
                    }
                }
                long delta = entry.getValue() - grantedSoFar;
                if (delta <= 0) {
                    continue;
                }
                pending.setString(1, UUID.randomUUID().toString());
                pending.setString(2, claimId);
                pending.setString(3, uuid.toString());
                pending.setString(4, entry.getKey());
                pending.setInt(5, (int) Math.min(delta, Integer.MAX_VALUE));
                pending.setLong(6, System.currentTimeMillis());
                pending.executeUpdate();
            }
        }
    }

    private static List<Map.Entry<String, Integer>> pendingMcmmoGrants(Connection conn, String claimId) throws SQLException {
        var out = new LinkedHashMap<String, Integer>();
        try (var ps = conn.prepareStatement(
                "SELECT skill, levels FROM easyvip_mcmmo_grants WHERE claim_id = ? AND state = 'PENDING' ORDER BY skill")) {
            ps.setString(1, claimId);
            try (var rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.put(rs.getString(1), rs.getInt(2));
                }
            }
        }
        return new ArrayList<>(out.entrySet());
    }

    private static void markGrantApplied(String claimId, String skill) {
        try {
            SqlDatabaseManager.<Void>withConnection(conn -> {
                try (var ps = conn.prepareStatement("UPDATE easyvip_mcmmo_grants SET state='APPLIED', applied_at=? WHERE claim_id=? AND skill=? AND state='PENDING'")) {
                    ps.setLong(1, System.currentTimeMillis());
                    ps.setString(2, claimId);
                    ps.setString(3, skill);
                    ps.executeUpdate();
                }
                return null;
            });
        } catch (Exception error) {
            Bukkit.getLogger().warning("[EasyVip-Kit] Falha ao marcar grant APPLIED " + claimId + "/" + skill);
        }
    }

    // ─── Reconciliacao e admin ─────────────────────────────────

    /** Reconciliacao no login: reserva ativa ou grants pendentes ficam held, nunca repetidos. */
    public static void reconcileOnJoin(Player player) {
        if (!isAvailable()) {
            return;
        }
        UUID uuid = player.getUniqueId();
        try {
            SqlDatabaseManager.<Void>withConnection(conn -> {
                String claim = findActiveClaim(conn, uuid);
                if (claim != null) {
                    try (var ps = conn.prepareStatement("SELECT state, items_done_at FROM easyvip_kit_claims WHERE claim_id = ?")) {
                        ps.setString(1, claim);
                        try (var rs = ps.executeQuery()) {
                            if (rs.next()) {
                                String state = rs.getString("state");
                                long itemsAt = rs.getLong("items_done_at");
                                if ("ACTIVE".equals(state) && itemsAt == 0) {
                                    try (var up = conn.prepareStatement("UPDATE easyvip_kit_claims SET state='AMBIGUOUS_ITEMS' WHERE claim_id=?")) {
                                        up.setString(1, claim);
                                        up.executeUpdate();
                                    }
                                }
                            }
                        }
                    }
                    try (var del = conn.prepareStatement("DELETE FROM easyvip_kit_active WHERE player_uuid = ?")) {
                        del.setString(1, uuid.toString());
                        del.executeUpdate();
                    }
                }
                return null;
            });
        } catch (Exception error) {
            Bukkit.getLogger().warning("[EasyVip-Kit] Reconciliacao de login falhou: " + error.getClass().getSimpleName());
        }
    }

    /** Resumo administrativo (texto). */
    public static String kitInfo(UUID uuid) {
        if (!isAvailable()) {
            return "§cSistema de kit indisponível (modo SQL necessário).";
        }
        StringBuilder sb = new StringBuilder();
        try {
            SqlDatabaseManager.<Void>withConnection(conn -> {
                try (var ps = conn.prepareStatement(
                        "SELECT claim_id, tier_id, kit_version, state, reserved_at, completed_at FROM easyvip_kit_claims WHERE player_uuid=? ORDER BY reserved_at DESC LIMIT 10")) {
                    ps.setString(1, uuid.toString());
                    try (var rs = ps.executeQuery()) {
                        while (rs.next()) {
                            sb.append("§7claim ").append(rs.getString("claim_id"), 0, 8).append(" §f")
                                    .append(rs.getString("tier_id")).append(" v").append(rs.getInt("kit_version"))
                                    .append(" §7").append(rs.getString("state")).append(" §7reservado ")
                                    .append(FMT.format(Instant.ofEpochMilli(rs.getLong("reserved_at"))));
                            long done = rs.getLong("completed_at");
                            if (done > 0) sb.append(" §aconcluído ").append(FMT.format(Instant.ofEpochMilli(done)));
                            sb.append('\n');
                        }
                    }
                }
                try (var ps = conn.prepareStatement(
                        "SELECT skill, SUM(levels) FROM easyvip_mcmmo_grants WHERE player_uuid=? AND state='APPLIED' GROUP BY skill")) {
                    ps.setString(1, uuid.toString());
                    try (var rs = ps.executeQuery()) {
                        while (rs.next()) {
                            sb.append("§bmcMMO ").append(rs.getString(1)).append(" +").append(rs.getInt(2)).append('\n');
                        }
                    }
                }
                return null;
            });
        } catch (Exception error) {
            return "§cErro de banco ao consultar kit.";
        }
        if (sb.isEmpty()) {
            return "§7Sem resgates registrados.";
        }
        return sb.toString().stripTrailing();
    }

    /** Re-tentativa administrativa de grants PENDING de um claim (após verificação manual). */
    public static String kitRetry(String claimId) {
        if (!isAvailable()) {
            return "§cSistema de kit indisponível.";
        }
        var result = new StringBuilder();
        try {
            String name = playerNameOf(claimId);
            if (name == null) {
                return "§cClaim não encontrado.";
            }
            var pending = SqlDatabaseManager.withConnection(conn -> pendingMcmmoGrants(conn, claimId));
            if (pending.isEmpty()) {
                return "§7Nenhum grant PENDING para " + claimId + ".";
            }
            for (var entry : pending) {
                boolean ok = dispatchMcmmoAddLevels(name, entry.getKey(), entry.getValue());
                if (ok) {
                    markGrantApplied(claimId, entry.getKey());
                    result.append("§a").append(entry.getKey()).append(" +").append(entry.getValue()).append(" aplicado. ");
                } else {
                    result.append("§c").append(entry.getKey()).append(" falhou (held). ");
                }
            }
            var remaining = SqlDatabaseManager.withConnection(conn -> pendingMcmmoGrants(conn, claimId));
            if (remaining.isEmpty()) {
                completeClaim(claimId);
                result.append("§aClaim concluído.");
            } else {
                markState(claimId, "MCMMO_HELD");
            }
        } catch (Exception error) {
            return "§cErro de banco em kitRetry: " + error.getClass().getSimpleName();
        }
        return result.toString();
    }

    private static String playerNameOf(String claimId) {
        try {
            return SqlDatabaseManager.<String>withConnection(conn -> {
                try (var ps = conn.prepareStatement("SELECT player_name FROM easyvip_kit_claims WHERE claim_id=?")) {
                    ps.setString(1, claimId);
                    try (var rs = ps.executeQuery()) {
                        return rs.next() ? rs.getString(1) : null;
                    }
                }
            });
        } catch (Exception error) {
            return null;
        }
    }

    /** Cancela uma reserva ativa/ambigua (nao reenvia nada). */
    public static String kitCancel(String claimId) {
        if (!isAvailable()) {
            return "§cSistema de kit indisponível.";
        }
        try {
            SqlDatabaseManager.<Void>withConnection(conn -> {
                conn.setAutoCommit(false);
                try (var sel = conn.prepareStatement("SELECT player_uuid FROM easyvip_kit_claims WHERE claim_id=?")) {
                    sel.setString(1, claimId);
                    try (var rs = sel.executeQuery()) {
                        if (rs.next()) {
                            try (var del = conn.prepareStatement("DELETE FROM easyvip_kit_active WHERE player_uuid=?")) {
                                del.setString(1, rs.getString(1));
                                del.executeUpdate();
                            }
                        }
                    }
                }
                try (var up = conn.prepareStatement("UPDATE easyvip_kit_claims SET state='FAILED', completed_at=? WHERE claim_id=? AND state IN ('ACTIVE','AMBIGUOUS_ITEMS')")) {
                    up.setLong(1, System.currentTimeMillis());
                    up.setString(2, claimId);
                    up.executeUpdate();
                }
                conn.commit();
                return null;
            });
            return "§aReserva " + claimId + " cancelada (nada reenviado).";
        } catch (Exception error) {
            return "§cErro ao cancelar: " + error.getClass().getSimpleName();
        }
    }

    private static void sendMessageMain(Player player, String message) {
        if (Bukkit.isPrimaryThread()) {
            TextUtil.sendMessage(player, message);
        } else {
            Bukkit.getScheduler().runTask(plugin, () -> TextUtil.sendMessage(player, message));
        }
    }

    private static boolean isDuplicate(SQLException error) {
        String sqlState = error.getSQLState();
        return "23000".equals(sqlState) || (error.getErrorCode() == 1062) || (error.getErrorCode() == 1022);
    }
}
