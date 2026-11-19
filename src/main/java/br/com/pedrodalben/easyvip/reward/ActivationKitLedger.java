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
import com.google.gson.JsonParser;
import com.google.gson.reflect.TypeToken;

import br.com.pedrodalben.easyvip.persistence.SqlDatabaseManager;

/**
 * Histórico permanente do kit de ATIVAÇÃO por tier.
 *
 * Regra da Etapa 9: cada tier libera o kit UMA vez por jogador. Primeira
 * ativação de um tier nunca beneficiado libera; renovação, reativação e
 * downgrade não liberam de novo; upgrade para tier superior nunca recebido
 * libera o kit daquele tier.
 *
 * Independente do cooldown diário e do antigo cooldown global de 30 dias.
 * Migra o `kit_history.json` legado (um tier/claim) para o histórico por tier.
 */
public final class ActivationKitLedger {

    public static final class Claim {
        public String player;
        public String tier;
        public long deliveredAt;
        public String source;
        public String claimId;
        public String note;

        public UUID playerUuid() {
            try {
                return UUID.fromString(player);
            } catch (RuntimeException error) {
                return null;
            }
        }
    }

    private static final Gson GSON = new GsonBuilder().create();
    private static final Map<String, Claim> CACHE = new ConcurrentHashMap<>(); // uuid|tier
    private static final Object LOCK = new Object();
    private static Path jsonFile;
    private static volatile boolean sqlMode;

    private ActivationKitLedger() {
    }

    public static synchronized void init(Path dataDir, Path legacyKitHistory) {
        sqlMode = SqlDatabaseManager.isInitialized();
        jsonFile = dataDir.resolve("activation_kit_claims.json");
        CACHE.clear();
        if (sqlMode) {
            try {
                SqlDatabaseManager.withConnection(conn -> {
                    try (Statement stmt = conn.createStatement()) {
                        stmt.execute("""
                            CREATE TABLE IF NOT EXISTS easyvip_activation_kit_claims (
                                player_uuid VARCHAR(36) NOT NULL,
                                tier_id VARCHAR(64) NOT NULL,
                                delivered_at BIGINT NOT NULL,
                                source VARCHAR(64) NOT NULL DEFAULT '',
                                claim_id VARCHAR(64) DEFAULT NULL,
                                note VARCHAR(255) DEFAULT NULL,
                                PRIMARY KEY (player_uuid, tier_id)
                            )
                        """);
                    }
                    try (Statement stmt = conn.createStatement();
                         ResultSet rs = stmt.executeQuery(
                                 "SELECT player_uuid, tier_id, delivered_at, source, claim_id, note "
                                         + "FROM easyvip_activation_kit_claims")) {
                        while (rs.next()) {
                            Claim claim = readClaim(rs);
                            UUID uuid = claim.playerUuid();
                            if (uuid != null) {
                                CACHE.put(key(uuid, claim.tier), claim);
                            }
                        }
                    }
                    return null;
                });
            } catch (RuntimeException error) {
                Bukkit.getLogger().severe("[EasyVip-Rewards] Falha ao preparar activation_kit_claims: "
                        + error.getMessage());
            }
        } else {
            loadJson();
        }
        Path marker = dataDir.resolve("activation_kit_migration.done");
        if (!Files.exists(marker)) {
            migrateLegacyHistory(legacyKitHistory);
            try {
                Files.writeString(marker, "migrated=" + System.currentTimeMillis());
            } catch (IOException ignored) {
            }
        }
    }

    public static boolean isClaimed(UUID player, String tier) {
        return player != null && tier != null && CACHE.containsKey(key(player, tier));
    }

    public static java.util.Set<String> claimedTiers(UUID player) {
        java.util.Set<String> out = new java.util.LinkedHashSet<>();
        if (player == null) {
            return out;
        }
        String prefix = player + "|";
        for (String key : CACHE.keySet()) {
            if (key.startsWith(prefix)) {
                out.add(key.substring(prefix.length()));
            }
        }
        return out;
    }

    public static boolean markClaimed(UUID player, String tier, String source, String claimId) {
        if (player == null || tier == null) {
            return false;
        }
        long now = System.currentTimeMillis();
        Claim claim = new Claim();
        claim.player = player.toString();
        claim.tier = tier;
        claim.deliveredAt = now;
        claim.source = source == null ? "" : source;
        claim.claimId = claimId;
        claim.note = null;
        CACHE.put(key(player, tier), claim);
        if (sqlMode) {
            try {
                SqlDatabaseManager.withConnection(conn -> {
                    try (PreparedStatement ps = conn.prepareStatement(
                            "INSERT INTO easyvip_activation_kit_claims "
                                    + "(player_uuid, tier_id, delivered_at, source, claim_id, note) "
                                    + "VALUES (?, ?, ?, ?, ?, ?) "
                                    + "ON DUPLICATE KEY UPDATE delivered_at = VALUES(delivered_at), "
                                    + "source = VALUES(source), claim_id = VALUES(claim_id), note = VALUES(note)")) {
                        ps.setString(1, player.toString());
                        ps.setString(2, tier);
                        ps.setLong(3, now);
                        ps.setString(4, claim.source);
                        ps.setString(5, claimId);
                        ps.setString(6, null);
                        ps.executeUpdate();
                    }
                    return null;
                });
                return true;
            } catch (RuntimeException error) {
                Bukkit.getLogger().severe("[EasyVip-Rewards] Falha ao gravar activation kit "
                        + tier + " de " + player + ": " + error.getClass().getSimpleName());
                return false;
            }
        }
        synchronized (LOCK) {
            saveJson();
        }
        return true;
    }

    public static boolean reset(UUID player, String tier) {
        if (player == null || tier == null) {
            return false;
        }
        CACHE.remove(key(player, tier));
        if (sqlMode) {
            try {
                SqlDatabaseManager.withConnection(conn -> {
                    try (PreparedStatement ps = conn.prepareStatement(
                            "DELETE FROM easyvip_activation_kit_claims WHERE player_uuid = ? AND tier_id = ?")) {
                        ps.setString(1, player.toString());
                        ps.setString(2, tier);
                        ps.executeUpdate();
                    }
                    return null;
                });
                return true;
            } catch (RuntimeException error) {
                return false;
            }
        }
        synchronized (LOCK) {
            saveJson();
        }
        return true;
    }

    private static void migrateLegacyHistory(Path legacyFile) {
        if (legacyFile == null || !Files.exists(legacyFile)) {
            return;
        }
        try {
            String json = Files.readString(legacyFile);
            if (json.isBlank()) {
                return;
            }
            var root = JsonParser.parseString(json).getAsJsonObject();
            int migrated = 0;
            for (var entry : root.entrySet()) {
                UUID uuid;
                try {
                    uuid = UUID.fromString(entry.getKey());
                } catch (RuntimeException ignored) {
                    continue;
                }
                var obj = entry.getValue().getAsJsonObject();
                String tier = obj.has("tier") && !obj.get("tier").getAsString().isBlank()
                        ? obj.get("tier").getAsString() : null;
                long last = obj.has("last") ? obj.get("last").getAsLong() : 0L;
                if (tier == null || last <= 0L || isClaimed(uuid, tier)) {
                    continue;
                }
                markClaimed(uuid, tier, "legacy_kit_history", null);
                migrated++;
            }
            if (migrated > 0) {
                Bukkit.getLogger().info("[EasyVip-Rewards] Migração kit_history -> activation claims: "
                        + migrated + " registro(s).");
            }
        } catch (IOException | RuntimeException error) {
            Bukkit.getLogger().warning("[EasyVip-Rewards] Falha ao migrar kit_history.json: "
                    + error.getClass().getSimpleName());
        }
    }

    private static void loadJson() {
        if (jsonFile == null || !Files.exists(jsonFile)) {
            return;
        }
        try {
            List<Claim> loaded = GSON.fromJson(Files.readString(jsonFile),
                    new TypeToken<List<Claim>>() { }.getType());
            if (loaded == null) {
                return;
            }
            for (Claim claim : loaded) {
                UUID uuid = claim.playerUuid();
                if (uuid != null) {
                    CACHE.put(key(uuid, claim.tier), claim);
                }
            }
        } catch (IOException | RuntimeException error) {
            Bukkit.getLogger().warning("[EasyVip-Rewards] Falha ao ler activation_kit_claims.json: "
                    + error.getClass().getSimpleName());
        }
    }

    private static void saveJson() {
        if (jsonFile == null) {
            return;
        }
        try {
            Files.createDirectories(jsonFile.getParent());
            Path temp = jsonFile.resolveSibling("activation_kit_claims.json.tmp");
            Path backup = jsonFile.resolveSibling("activation_kit_claims.json.bak");
            Files.writeString(temp, GSON.toJson(new ArrayList<>(CACHE.values())));
            if (Files.exists(jsonFile)) {
                Files.copy(jsonFile, backup, StandardCopyOption.REPLACE_EXISTING);
            }
            Files.move(temp, jsonFile, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException error) {
            Bukkit.getLogger().severe("[EasyVip-Rewards] Falha ao salvar activation_kit_claims.json: "
                    + error.getClass().getSimpleName());
        }
    }

    private static Claim readClaim(ResultSet rs) throws SQLException {
        Claim claim = new Claim();
        claim.player = rs.getString("player_uuid");
        claim.tier = rs.getString("tier_id");
        claim.deliveredAt = rs.getLong("delivered_at");
        claim.source = rs.getString("source");
        claim.claimId = rs.getString("claim_id");
        claim.note = rs.getString("note");
        return claim;
    }

    private static String key(UUID uuid, String tier) {
        return uuid + "|" + tier;
    }

    static void resetForTests(Path dataDir) {
        synchronized (LOCK) {
            CACHE.clear();
            jsonFile = dataDir == null ? null : dataDir.resolve("activation_kit_claims.json");
            sqlMode = false;
        }
    }
}
