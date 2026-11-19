package br.com.pedrodalben.easyvip.reward;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import org.bukkit.Bukkit;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;

import br.com.pedrodalben.easyvip.persistence.SqlDatabaseManager;

/**
 * Cooldown COMPARTILHADO dos kits diários (24 horas corridas).
 *
 * O PlayerKits 2 só tem cooldown por kit. Este ledger é a autoridade única:
 * um único carimbo por jogador, válido para os três kits (diario_estelar,
 * diario_cosmico, diario_bigbang). Upgrade/renovação não zeram o carimbo e
 * dias sem login não acumulam resgates.
 *
 * A gravação acontece ANTES dos itens (ação `execute_before_items` do PK2):
 * um crash no meio nunca duplica o kit (o jogador perde o dia e o admin pode
 * compensar com `/kit give` + `/easyvip admin dailyreset <player>`).
 */
public final class DailyKitLedger {

    public enum Reservation { RESERVED, COOLDOWN, ERROR }

    public static final class Claim {
        public String player;
        public long lastClaimAt;
        public String tierId;
        public String claimId;
        public long updatedAt;

        public UUID playerUuid() {
            try {
                return UUID.fromString(player);
            } catch (RuntimeException error) {
                return null;
            }
        }
    }

    private static final Gson GSON = new GsonBuilder().create();
    private static final Map<UUID, Claim> CACHE = new ConcurrentHashMap<>();
    private static final Object LOCK = new Object();
    private static Path jsonFile;
    private static volatile boolean sqlMode;
    /** Fail-closed: se o ledger não pôde ser lido/gravado, nenhum kit diário é liberado. */
    private static volatile boolean available = true;

    private DailyKitLedger() {
    }

    public static synchronized void init(Path dataDir) {
        sqlMode = SqlDatabaseManager.isInitialized();
        jsonFile = dataDir.resolve("daily_kit_history.json");
        CACHE.clear();
        available = true;
        if (sqlMode) {
            try {
                SqlDatabaseManager.withConnection(conn -> {
                    try (Statement stmt = conn.createStatement()) {
                        stmt.execute("""
                            CREATE TABLE IF NOT EXISTS easyvip_daily_kit_claims (
                                player_uuid VARCHAR(36) NOT NULL PRIMARY KEY,
                                last_claim_at BIGINT NOT NULL,
                                tier_id VARCHAR(64) NOT NULL DEFAULT '',
                                claim_id VARCHAR(64) NOT NULL DEFAULT '',
                                updated_at BIGINT NOT NULL
                            )
                        """);
                    }
                    try (Statement stmt = conn.createStatement();
                         ResultSet rs = stmt.executeQuery(
                                 "SELECT player_uuid, last_claim_at, tier_id, claim_id, updated_at "
                                         + "FROM easyvip_daily_kit_claims")) {
                        while (rs.next()) {
                            Claim claim = readClaim(rs);
                            UUID uuid = claim.playerUuid();
                            if (uuid != null) {
                                CACHE.put(uuid, claim);
                            }
                        }
                    }
                    return null;
                });
            } catch (RuntimeException error) {
                available = false;
                Bukkit.getLogger().severe("[EasyVip-Rewards] Falha ao preparar easyvip_daily_kit_claims: "
                        + error.getMessage() + " — kits diários ficarão bloqueados (fail-closed).");
            }
        } else {
            loadJson();
        }
    }

    /** False quando o ledger não está disponível: o gate do PlayerKits2 fecha. */
    public static boolean isAvailable() {
        return available;
    }

    public static boolean isReady(UUID player) {
        if (player == null || !available) {
            return false;
        }
        Claim claim = CACHE.get(player);
        return claim == null || claim.lastClaimAt <= 0L
                || System.currentTimeMillis() - claim.lastClaimAt >= McmmoBonusRules.dailyCooldownMillis();
    }

    /** epoch ms do próximo resgate, ou 0 quando já está liberado. */
    public static long nextClaimAt(UUID player) {
        if (player == null || isReady(player)) {
            return 0L;
        }
        Claim claim = CACHE.get(player);
        return claim == null ? 0L : claim.lastClaimAt + McmmoBonusRules.dailyCooldownMillis();
    }

    public static Claim claim(UUID player) {
        return player == null ? null : CACHE.get(player);
    }

    public static Reservation reserve(UUID player, String tierId, String claimId) {
        if (player == null) {
            return Reservation.ERROR;
        }
        long now = System.currentTimeMillis();
        if (!sqlMode && !isReady(player)) {
            return Reservation.COOLDOWN;
        }
        if (sqlMode) {
            try {
                return SqlDatabaseManager.withConnection(conn -> {
                    int affected;
                    try (PreparedStatement ps = conn.prepareStatement("""
                            INSERT INTO easyvip_daily_kit_claims
                                (player_uuid, last_claim_at, tier_id, claim_id, updated_at)
                            VALUES (?, ?, ?, ?, ?) AS novo
                            ON DUPLICATE KEY UPDATE
                                updated_at = IF(novo.last_claim_at - easyvip_daily_kit_claims.last_claim_at >= ?, novo.updated_at, easyvip_daily_kit_claims.updated_at),
                                tier_id = IF(novo.last_claim_at - easyvip_daily_kit_claims.last_claim_at >= ?, novo.tier_id, easyvip_daily_kit_claims.tier_id),
                                claim_id = IF(novo.last_claim_at - easyvip_daily_kit_claims.last_claim_at >= ?, novo.claim_id, easyvip_daily_kit_claims.claim_id),
                                last_claim_at = IF(novo.last_claim_at - easyvip_daily_kit_claims.last_claim_at >= ?, novo.last_claim_at, easyvip_daily_kit_claims.last_claim_at)
                            """)) {
                        ps.setString(1, player.toString());
                        ps.setLong(2, now);
                        ps.setString(3, safe(tierId));
                        ps.setString(4, safe(claimId));
                        ps.setLong(5, now);
                        ps.setLong(6, McmmoBonusRules.dailyCooldownMillis());
                        ps.setLong(7, McmmoBonusRules.dailyCooldownMillis());
                        ps.setLong(8, McmmoBonusRules.dailyCooldownMillis());
                        ps.setLong(9, McmmoBonusRules.dailyCooldownMillis());
                        affected = ps.executeUpdate();
                    }
                    Claim stored = null;
                    try (PreparedStatement ps = conn.prepareStatement(
                            "SELECT player_uuid, last_claim_at, tier_id, claim_id, updated_at "
                                    + "FROM easyvip_daily_kit_claims WHERE player_uuid = ?")) {
                        ps.setString(1, player.toString());
                        try (ResultSet rs = ps.executeQuery()) {
                            if (rs.next()) {
                                stored = readClaim(rs);
                            }
                        }
                    }
                    if (stored == null) {
                        return Reservation.ERROR;
                    }
                    CACHE.put(player, stored);
                    if (stored.claimId != null && stored.claimId.equals(safe(claimId))) {
                        return Reservation.RESERVED;
                    }
                    return Reservation.COOLDOWN;
                });
            } catch (RuntimeException error) {
                available = false;
                Bukkit.getLogger().severe("[EasyVip-Rewards] SQL daily reserve falhou: "
                        + error.getClass().getSimpleName()
                        + (error.getMessage() == null ? "" : " — " + error.getMessage())
                        + " — kits diários bloqueados até reinício (fail-closed).");
                return Reservation.ERROR;
            }
        }
        synchronized (LOCK) {
            Claim existing = CACHE.get(player);
            long last = existing == null ? 0L : existing.lastClaimAt;
            if (last > 0L && now - last < McmmoBonusRules.dailyCooldownMillis()) {
                return Reservation.COOLDOWN;
            }
            Claim claim = new Claim();
            claim.player = player.toString();
            claim.lastClaimAt = now;
            claim.tierId = safe(tierId);
            claim.claimId = safe(claimId);
            claim.updatedAt = now;
            CACHE.put(player, claim);
            saveJson();
            return Reservation.RESERVED;
        }
    }

    /** Compensação administrativa: libera o resgate diário do jogador. */
    public static boolean reset(UUID player) {
        if (player == null) {
            return false;
        }
        CACHE.remove(player);
        if (sqlMode) {
            try {
                SqlDatabaseManager.withConnection(conn -> {
                    try (PreparedStatement ps = conn.prepareStatement(
                            "DELETE FROM easyvip_daily_kit_claims WHERE player_uuid = ?")) {
                        ps.setString(1, player.toString());
                        ps.executeUpdate();
                    }
                    return null;
                });
                return true;
            } catch (RuntimeException error) {
                Bukkit.getLogger().severe("[EasyVip-Rewards] SQL daily reset falhou: "
                        + error.getClass().getSimpleName());
                return false;
            }
        }
        synchronized (LOCK) {
            saveJson();
        }
        return true;
    }

    private static void loadJson() {
        if (jsonFile == null || !Files.exists(jsonFile)) {
            return;
        }
        try {
            String json = Files.readString(jsonFile);
            if (json.isBlank()) {
                return;
            }
            List<Claim> loaded = GSON.fromJson(json, new TypeToken<List<Claim>>() { }.getType());
            if (loaded == null) {
                return;
            }
            for (Claim claim : loaded) {
                UUID uuid = claim.playerUuid();
                if (uuid != null) {
                    CACHE.put(uuid, claim);
                }
            }
        } catch (IOException | RuntimeException error) {
            Bukkit.getLogger().warning("[EasyVip-Rewards] Falha ao ler daily_kit_history.json: "
                    + error.getClass().getSimpleName() + " — cooldown recomeça (fail-closed).");
        }
    }

    private static void saveJson() {
        if (jsonFile == null) {
            return;
        }
        try {
            Files.createDirectories(jsonFile.getParent());
            Path temp = jsonFile.resolveSibling("daily_kit_history.json.tmp");
            Path backup = jsonFile.resolveSibling("daily_kit_history.json.bak");
            Files.writeString(temp, GSON.toJson(new ArrayList<>(CACHE.values())));
            if (Files.exists(jsonFile)) {
                Files.copy(jsonFile, backup, StandardCopyOption.REPLACE_EXISTING);
            }
            Files.move(temp, jsonFile, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException error) {
            Bukkit.getLogger().severe("[EasyVip-Rewards] Falha ao salvar daily_kit_history.json: "
                    + error.getClass().getSimpleName());
        }
    }

    private static Claim readClaim(ResultSet rs) throws SQLException {
        Claim claim = new Claim();
        claim.player = rs.getString("player_uuid");
        claim.lastClaimAt = rs.getLong("last_claim_at");
        claim.tierId = rs.getString("tier_id");
        claim.claimId = rs.getString("claim_id");
        claim.updatedAt = rs.getLong("updated_at");
        return claim;
    }

    private static String safe(String value) {
        return value == null ? "" : value;
    }

    /** Apenas para testes unitários/diagnóstico. */
    static void resetForTests(Path dataDir) {
        synchronized (LOCK) {
            CACHE.clear();
            jsonFile = dataDir == null ? null : dataDir.resolve("daily_kit_history.json");
            sqlMode = false;
        }
    }

    static void clearCacheForTests() {
        CACHE.clear();
    }

    /** Apenas para testes unitários: injeta um resgate com timestamp controlado. */
    static void putForTests(UUID player, long lastClaimAt, String tierId, String claimId) {
        Claim claim = new Claim();
        claim.player = player.toString();
        claim.lastClaimAt = lastClaimAt;
        claim.tierId = tierId;
        claim.claimId = claimId;
        claim.updatedAt = lastClaimAt;
        CACHE.put(player, claim);
    }
}
