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
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.bukkit.Bukkit;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;

import br.com.pedrodalben.easyvip.persistence.SqlDatabaseManager;

/**
 * Histórico permanente e idempotente das concessões de XP de mcMMO.
 *
 * Uma linha por (jogador, habilidade, alvo de XP). Estados:
 *   PENDING    — reservado; a chamada ao mcMMO pode ter acontecido (crash no meio)
 *   APPLIED    — concedido (applied_xp = total acumulado por habilidade)
 *   FAILED     — a API NÃO foi chamada (perfil indisponível); retry é seguro
 *   AMBIGUOUS  — a API foi chamada, mas o resultado não pôde ser verificado;
 *                NUNCA é reexecutada automaticamente (revisão manual)
 *   SUPERSEDED — tentativa antiga de alvo menor, substituída por uma concessão maior
 *
 * SQL (easyvip) é a fonte de verdade quando o EasyVip está em modo SQL; caso
 * contrário, o histórico vai para data/mcmmo_grants.json. O arquivo é separado
 * da vigência do VIP e nunca é apagado por expiração/renovação.
 */
public final class McmmoGrantStore {

    public static final String PENDING = "PENDING";
    public static final String APPLIED = "APPLIED";
    public static final String FAILED = "FAILED";
    public static final String AMBIGUOUS = "AMBIGUOUS";
    public static final String SUPERSEDED = "SUPERSEDED";
    /** Habilidade indisponível/desabilitada: não conta como concessão nem bloqueia. */
    public static final String SKIPPED = "SKIPPED";

    public enum Reservation { RESERVED, ALREADY_GRANTED, BLOCKED_UNRESOLVED, ERROR }

    /** Linha do histórico (Gson-friendly: campos públicos, sem record). */
    public static final class Row {
        public String player;
        public String skill;
        public int target;
        public String status;
        public int applied;
        public String tier;
        public String source;
        public boolean notified;
        public String note;
        public long created;
        public long updated;

        public UUID playerUuid() {
            try {
                return UUID.fromString(player);
            } catch (RuntimeException error) {
                return null;
            }
        }
    }

    private static final Gson GSON = new GsonBuilder().create();
    private static final Object JSON_LOCK = new Object();
    private static final List<Row> JSON_ROWS = new ArrayList<>();
    private static Path jsonFile;
    private static volatile boolean sqlMode;

    private McmmoGrantStore() {
    }

    public static synchronized void init(Path dataDir) {
        sqlMode = SqlDatabaseManager.isInitialized();
        jsonFile = dataDir.resolve("mcmmo_grants.json");
        synchronized (JSON_LOCK) {
            JSON_ROWS.clear();
            if (!sqlMode) {
                loadJson();
            }
        }
        if (sqlMode) {
            try {
                SqlDatabaseManager.withConnection(conn -> {
                    try (Statement stmt = conn.createStatement()) {
                        stmt.execute("""
                            CREATE TABLE IF NOT EXISTS easyvip_mcmmo_grants (
                                player_uuid VARCHAR(36) NOT NULL,
                                skill VARCHAR(32) NOT NULL,
                                target_xp INT NOT NULL,
                                status VARCHAR(24) NOT NULL,
                                applied_xp INT NOT NULL DEFAULT 0,
                                tier_id VARCHAR(64) NOT NULL DEFAULT '',
                                source VARCHAR(64) NOT NULL DEFAULT 'activation',
                                notified BOOLEAN NOT NULL DEFAULT FALSE,
                                note VARCHAR(255) DEFAULT NULL,
                                created_at BIGINT NOT NULL,
                                updated_at BIGINT NOT NULL,
                                PRIMARY KEY (player_uuid, skill, target_xp),
                                INDEX ix_easyvip_mcmmo_status (player_uuid, status)
                            )
                        """);
                    }
                    return null;
                });
            } catch (RuntimeException error) {
                Bukkit.getLogger().severe("[EasyVip-Rewards] Falha ao criar easyvip_mcmmo_grants: "
                        + error.getMessage() + " — bônus de mcMMO ficará bloqueado (fail-closed).");
            }
        }
    }

    public static boolean isSqlMode() {
        return sqlMode;
    }

    // ─── Leitura ─────────────────────────────────────────────

    /** Total de XP já concedido por habilidade (MAX applied_xp das linhas APPLIED). */
    public static Map<String, Integer> appliedXp(UUID player) {
        if (player == null) {
            return Map.of();
        }
        if (sqlMode) {
            try {
                return SqlDatabaseManager.withConnection(conn -> {
                    Map<String, Integer> out = new LinkedHashMap<>();
                    try (PreparedStatement ps = conn.prepareStatement(
                            "SELECT skill, MAX(applied_xp) FROM easyvip_mcmmo_grants "
                                    + "WHERE player_uuid = ? AND status = ? GROUP BY skill")) {
                        ps.setString(1, player.toString());
                        ps.setString(2, APPLIED);
                        try (ResultSet rs = ps.executeQuery()) {
                            while (rs.next()) {
                                out.put(rs.getString(1).toUpperCase(java.util.Locale.ROOT), rs.getInt(2));
                            }
                        }
                    }
                    return out;
                });
            } catch (RuntimeException error) {
                logSql("appliedXp", error);
                return Map.of();
            }
        }
        synchronized (JSON_LOCK) {
            Map<String, Integer> out = new LinkedHashMap<>();
            for (Row row : JSON_ROWS) {
                if (row.player.equals(player.toString()) && APPLIED.equals(row.status)) {
                    out.merge(row.skill.toUpperCase(java.util.Locale.ROOT), row.applied, Math::max);
                }
            }
            return out;
        }
    }

    public static int appliedXp(UUID player, String skill) {
        return appliedXp(player).getOrDefault(
                skill == null ? "" : skill.toUpperCase(java.util.Locale.ROOT), 0);
    }

    public static boolean hasUnresolved(UUID player) {
        return !unresolved(player).isEmpty();
    }

    public static List<Row> unresolved(UUID player) {
        return rows(player).stream()
                .filter(row -> PENDING.equals(row.status) || AMBIGUOUS.equals(row.status))
                .toList();
    }

    public static List<Row> unnotified(UUID player) {
        if (player == null) {
            return List.of();
        }
        if (sqlMode) {
            try {
                return SqlDatabaseManager.withConnection(conn -> {
                    List<Row> out = new ArrayList<>();
                    try (PreparedStatement ps = conn.prepareStatement(
                            "SELECT * FROM easyvip_mcmmo_grants WHERE player_uuid = ? "
                                    + "AND status = ? AND notified = FALSE ORDER BY updated_at")) {
                        ps.setString(1, player.toString());
                        ps.setString(2, APPLIED);
                        try (ResultSet rs = ps.executeQuery()) {
                            while (rs.next()) {
                                out.add(readRow(rs));
                            }
                        }
                    }
                    return out;
                });
            } catch (RuntimeException error) {
                logSql("unnotified", error);
                return List.of();
            }
        }
        synchronized (JSON_LOCK) {
            return JSON_ROWS.stream()
                    .filter(row -> row.player.equals(player.toString())
                            && APPLIED.equals(row.status) && !row.notified)
                    .toList();
        }
    }

    public static List<Row> rows(UUID player) {
        if (player == null) {
            return List.of();
        }
        if (sqlMode) {
            try {
                return SqlDatabaseManager.withConnection(conn -> {
                    List<Row> out = new ArrayList<>();
                    try (PreparedStatement ps = conn.prepareStatement(
                            "SELECT * FROM easyvip_mcmmo_grants WHERE player_uuid = ? "
                                    + "ORDER BY skill, target_xp")) {
                        ps.setString(1, player.toString());
                        try (ResultSet rs = ps.executeQuery()) {
                            while (rs.next()) {
                                out.add(readRow(rs));
                            }
                        }
                    }
                    return out;
                });
            } catch (RuntimeException error) {
                logSql("rows", error);
                return List.of();
            }
        }
        synchronized (JSON_LOCK) {
            return JSON_ROWS.stream()
                    .filter(row -> row.player.equals(player.toString()))
                    .sorted((a, b) -> {
                        int bySkill = a.skill.compareToIgnoreCase(b.skill);
                        return bySkill != 0 ? bySkill : Integer.compare(a.target, b.target);
                    })
                    .toList();
        }
    }

    public static Set<UUID> knownPlayers() {
        if (sqlMode) {
            try {
                return SqlDatabaseManager.withConnection(conn -> {
                    Set<UUID> out = new LinkedHashSet<>();
                    try (Statement stmt = conn.createStatement();
                         ResultSet rs = stmt.executeQuery(
                                 "SELECT DISTINCT player_uuid FROM easyvip_mcmmo_grants")) {
                        while (rs.next()) {
                            try {
                                out.add(UUID.fromString(rs.getString(1)));
                            } catch (RuntimeException ignored) {
                            }
                        }
                    }
                    return out;
                });
            } catch (RuntimeException error) {
                logSql("knownPlayers", error);
                return Set.of();
            }
        }
        synchronized (JSON_LOCK) {
            Set<UUID> out = new LinkedHashSet<>();
            for (Row row : JSON_ROWS) {
                UUID uuid = row.playerUuid();
                if (uuid != null) {
                    out.add(uuid);
                }
            }
            return out;
        }
    }

    // ─── Escrita ─────────────────────────────────────────────

    /**
     * Reserva a concessão do alvo. Só retorna RESERVED quando é seguro chamar
     * a API do mcMMO (linha nova ou tentativa FAILED anterior).
     */
    public static Reservation reserve(UUID player, String skill, int targetXp,
                                      String tierId, String source) {
        if (player == null || skill == null || targetXp <= 0) {
            return Reservation.ERROR;
        }
        // Fail-closed: qualquer linha PENDING/AMBIGUOUS do jogador bloqueia
        // novas concessões até revisão manual (nunca duplica por suposição).
        if (hasUnresolved(player)) {
            return Reservation.BLOCKED_UNRESOLVED;
        }
        long now = System.currentTimeMillis();
        if (sqlMode) {
            try {
                int affected = SqlDatabaseManager.withConnection(conn -> {
                    try (PreparedStatement ps = conn.prepareStatement("""
                            INSERT INTO easyvip_mcmmo_grants
                                (player_uuid, skill, target_xp, status, applied_xp, tier_id,
                                 source, notified, created_at, updated_at)
                            VALUES (?, ?, ?, ?, 0, ?, ?, FALSE, ?, ?)
                            ON DUPLICATE KEY UPDATE
                                updated_at = IF(status = ?, ?, updated_at),
                                tier_id = IF(status = ?, ?, tier_id),
                                source = IF(status = ?, ?, source),
                                status = IF(status = ?, ?, status)
                            """)) {
                        ps.setString(1, player.toString());
                        ps.setString(2, skill);
                        ps.setInt(3, targetXp);
                        ps.setString(4, PENDING);
                        ps.setString(5, safe(tierId));
                        ps.setString(6, safe(source));
                        ps.setLong(7, now);
                        ps.setLong(8, now);
                        ps.setString(9, FAILED);
                        ps.setLong(10, now);
                        ps.setString(11, FAILED);
                        ps.setString(12, safe(tierId));
                        ps.setString(13, FAILED);
                        ps.setString(14, safe(source));
                        ps.setString(15, FAILED);
                        ps.setString(16, PENDING);
                        return ps.executeUpdate();
                    }
                });
                if (affected == 1 || affected == 2) {
                    return Reservation.RESERVED;
                }
                Row existing = find(player, skill, targetXp);
                if (existing == null) {
                    return Reservation.ERROR;
                }
                if (APPLIED.equals(existing.status) || SKIPPED.equals(existing.status)) {
                    return Reservation.ALREADY_GRANTED;
                }
                return Reservation.BLOCKED_UNRESOLVED;
            } catch (RuntimeException error) {
                logSql("reserve", error);
                return Reservation.ERROR;
            }
        }
        synchronized (JSON_LOCK) {
            Row existing = findLocked(player, skill, targetXp);
            if (existing == null) {
                Row row = new Row();
                row.player = player.toString();
                row.skill = skill;
                row.target = targetXp;
                row.status = PENDING;
                row.applied = 0;
                row.tier = safe(tierId);
                row.source = safe(source);
                row.created = now;
                row.updated = now;
                JSON_ROWS.add(row);
                saveJson();
                return Reservation.RESERVED;
            }
            if (APPLIED.equals(existing.status) || SKIPPED.equals(existing.status)) {
                return Reservation.ALREADY_GRANTED;
            }
            if (FAILED.equals(existing.status) || SUPERSEDED.equals(existing.status)) {
                existing.status = PENDING;
                existing.tier = safe(tierId);
                existing.source = safe(source);
                existing.updated = now;
                saveJson();
                return Reservation.RESERVED;
            }
            return Reservation.BLOCKED_UNRESOLVED;
        }
    }

    /** Marca a concessão como aplicada; appliedXp é o total acumulado. */
    public static void complete(UUID player, String skill, int targetXp, int appliedXp,
                                boolean notified, String note) {
        long now = System.currentTimeMillis();
        int applied = Math.max(0, appliedXp);
        if (sqlMode) {
            try {
                SqlDatabaseManager.withConnection(conn -> {
                    try (PreparedStatement ps = conn.prepareStatement(
                            "UPDATE easyvip_mcmmo_grants SET status = ?, applied_xp = ?, "
                                    + "notified = ?, note = ?, updated_at = ? "
                                    + "WHERE player_uuid = ? AND skill = ? AND target_xp = ?")) {
                        ps.setString(1, APPLIED);
                        ps.setInt(2, applied);
                        ps.setBoolean(3, notified);
                        ps.setString(4, note);
                        ps.setLong(5, now);
                        ps.setString(6, player.toString());
                        ps.setString(7, skill);
                        ps.setInt(8, targetXp);
                        ps.executeUpdate();
                    }
                    try (PreparedStatement ps = conn.prepareStatement(
                            "UPDATE easyvip_mcmmo_grants SET status = ?, updated_at = ? "
                                    + "WHERE player_uuid = ? AND skill = ? AND target_xp < ? AND status = ?")) {
                        ps.setString(1, SUPERSEDED);
                        ps.setLong(2, now);
                        ps.setString(3, player.toString());
                        ps.setString(4, skill);
                        ps.setInt(5, targetXp);
                        ps.setString(6, FAILED);
                        ps.executeUpdate();
                    }
                    return null;
                });
                return;
            } catch (RuntimeException error) {
                logSql("complete", error);
                return;
            }
        }
        synchronized (JSON_LOCK) {
            Row row = findLocked(player, skill, targetXp);
            if (row != null) {
                row.status = APPLIED;
                row.applied = applied;
                row.notified = notified;
                row.note = note;
                row.updated = now;
            }
            for (Row other : JSON_ROWS) {
                if (other.player.equals(player.toString()) && other.skill.equals(skill)
                        && other.target < targetXp && FAILED.equals(other.status)) {
                    other.status = SUPERSEDED;
                    other.updated = now;
                }
            }
            saveJson();
        }
    }

    /** A API não foi chamada (perfil indisponível); retry seguro. */
    public static void fail(UUID player, String skill, int targetXp, int appliedXp, String note) {
        updateStatus(player, skill, targetXp, FAILED, appliedXp, note);
    }

    /** A API foi chamada, mas o resultado não pôde ser verificado. Nunca reexecutar sozinho. */
    public static void markAmbiguous(UUID player, String skill, int targetXp, int appliedXp, String note) {
        updateStatus(player, skill, targetXp, AMBIGUOUS, appliedXp, note);
    }

    private static void updateStatus(UUID player, String skill, int targetXp,
                                     String status, int appliedXp, String note) {
        long now = System.currentTimeMillis();
        int applied = Math.max(0, appliedXp);
        if (sqlMode) {
            try {
                SqlDatabaseManager.withConnection(conn -> {
                    try (PreparedStatement ps = conn.prepareStatement(
                            "UPDATE easyvip_mcmmo_grants SET status = ?, applied_xp = ?, "
                                    + "note = ?, updated_at = ? WHERE player_uuid = ? AND skill = ? "
                                    + "AND target_xp = ?")) {
                        ps.setString(1, status);
                        ps.setInt(2, applied);
                        ps.setString(3, truncate(note));
                        ps.setLong(4, now);
                        ps.setString(5, player.toString());
                        ps.setString(6, skill);
                        ps.setInt(7, targetXp);
                        ps.executeUpdate();
                    }
                    return null;
                });
                return;
            } catch (RuntimeException error) {
                logSql("updateStatus", error);
                return;
            }
        }
        synchronized (JSON_LOCK) {
            Row row = findLocked(player, skill, targetXp);
            if (row != null) {
                row.status = status;
                row.applied = applied;
                row.note = truncate(note);
                row.updated = now;
                saveJson();
            }
        }
    }

    /**
     * Regrava uma concessão forçada por admin (ex.: após /mcmmo:skillreset).
     * Mantém o histórico idempotente: o alvo fica APPLIED e o total nunca diminui.
     */
    public static void recordForced(UUID player, String skill, int targetXp, String tierId,
                                    String source, String note) {
        long now = System.currentTimeMillis();
        if (sqlMode) {
            try {
                SqlDatabaseManager.withConnection(conn -> {
                    try (PreparedStatement ps = conn.prepareStatement("""
                            INSERT INTO easyvip_mcmmo_grants
                                (player_uuid, skill, target_xp, status, applied_xp, tier_id,
                                 source, notified, note, created_at, updated_at)
                            VALUES (?, ?, ?, ?, ?, ?, ?, FALSE, ?, ?, ?) AS novo
                            ON DUPLICATE KEY UPDATE
                                status = ?,
                                applied_xp = GREATEST(easyvip_mcmmo_grants.applied_xp, novo.applied_xp),
                                tier_id = novo.tier_id,
                                source = novo.source,
                                note = novo.note,
                                notified = FALSE,
                                updated_at = novo.updated_at
                            """)) {
                        ps.setString(1, player.toString());
                        ps.setString(2, skill);
                        ps.setInt(3, targetXp);
                        ps.setString(4, APPLIED);
                        ps.setInt(5, targetXp);
                        ps.setString(6, safe(tierId));
                        ps.setString(7, safe(source));
                        ps.setString(8, truncate(note));
                        ps.setLong(9, now);
                        ps.setLong(10, now);
                        ps.setString(11, APPLIED);
                        ps.executeUpdate();
                    }
                    return null;
                });
                return;
            } catch (RuntimeException error) {
                logSql("recordForced", error);
                return;
            }
        }
        synchronized (JSON_LOCK) {
            Row row = findLocked(player, skill, targetXp);
            if (row == null) {
                row = new Row();
                row.player = player.toString();
                row.skill = skill;
                row.target = targetXp;
                row.created = now;
                JSON_ROWS.add(row);
            }
            row.status = APPLIED;
            row.applied = Math.max(row.applied, targetXp);
            row.tier = safe(tierId);
            row.source = safe(source);
            row.note = truncate(note);
            row.notified = false;
            row.updated = now;
            saveJson();
        }
    }

    /** Marca a habilidade como indisponível sem bloquear o jogador. */
    public static void skip(UUID player, String skill, int targetXp, int appliedXp, String note) {
        updateStatus(player, skill, targetXp, SKIPPED, appliedXp, note);
    }

    /**
     * Migração do benefício antigo (5 skills) para o ALL: marca as habilidades
     * que ainda não têm histórico no valor acumulado do jogador, SEM conceder XP.
     * Evita retroatividade/deduplicação em ativações futuras.
     */
    public static int seedApplied(UUID player, java.util.List<String> skills, int amount,
                                  String tierId, String note) {
        if (player == null || skills == null || amount <= 0) {
            return 0;
        }
        int seeded = 0;
        long now = System.currentTimeMillis();
        for (String skill : skills) {
            boolean hasAny = rows(player).stream().anyMatch(row -> row.skill.equalsIgnoreCase(skill));
            if (hasAny) {
                continue;
            }
            if (sqlMode) {
                try {
                    SqlDatabaseManager.withConnection(conn -> {
                        try (PreparedStatement ps = conn.prepareStatement(
                                "INSERT INTO easyvip_mcmmo_grants "
                                        + "(player_uuid, skill, target_xp, status, applied_xp, tier_id, "
                                        + "source, notified, note, created_at, updated_at) "
                                        + "VALUES (?, ?, ?, ?, ?, ?, ?, TRUE, ?, ?, ?)")) {
                            ps.setString(1, player.toString());
                            ps.setString(2, skill);
                            ps.setInt(3, amount);
                            ps.setString(4, APPLIED);
                            ps.setInt(5, amount);
                            ps.setString(6, safe(tierId));
                            ps.setString(7, "migration_legacy");
                            ps.setString(8, truncate(note));
                            ps.setLong(9, now);
                            ps.setLong(10, now);
                            ps.executeUpdate();
                        }
                        return null;
                    });
                    seeded++;
                } catch (RuntimeException error) {
                    logSql("seedApplied", error);
                }
            } else {
                synchronized (JSON_LOCK) {
                    Row row = new Row();
                    row.player = player.toString();
                    row.skill = skill;
                    row.target = amount;
                    row.status = APPLIED;
                    row.applied = amount;
                    row.tier = safe(tierId);
                    row.source = "migration_legacy";
                    row.notified = true;
                    row.note = truncate(note);
                    row.created = now;
                    row.updated = now;
                    JSON_ROWS.add(row);
                    saveJson();
                    seeded++;
                }
            }
        }
        return seeded;
    }

    /** Remove o histórico do jogador (teste/compensação explícita). */
    public static int clearPlayer(UUID player) {
        if (player == null) {
            return 0;
        }
        int before = rows(player).size();
        if (sqlMode) {
            try {
                SqlDatabaseManager.withConnection(conn -> {
                    try (PreparedStatement ps = conn.prepareStatement(
                            "DELETE FROM easyvip_mcmmo_grants WHERE player_uuid = ?")) {
                        ps.setString(1, player.toString());
                        ps.executeUpdate();
                    }
                    return null;
                });
            } catch (RuntimeException error) {
                logSql("clearPlayer", error);
                return 0;
            }
        } else {
            synchronized (JSON_LOCK) {
                JSON_ROWS.removeIf(row -> row.player.equals(player.toString()));
                saveJson();
            }
        }
        return before;
    }

    public static int markNotified(UUID player) {
        if (player == null) {
            return 0;
        }
        if (sqlMode) {
            try {
                return SqlDatabaseManager.withConnection(conn -> {
                    try (PreparedStatement ps = conn.prepareStatement(
                            "UPDATE easyvip_mcmmo_grants SET notified = TRUE "
                                    + "WHERE player_uuid = ? AND status = ? AND notified = FALSE")) {
                        ps.setString(1, player.toString());
                        ps.setString(2, APPLIED);
                        return ps.executeUpdate();
                    }
                });
            } catch (RuntimeException error) {
                logSql("markNotified", error);
                return 0;
            }
        }
        synchronized (JSON_LOCK) {
            int changed = 0;
            for (Row row : JSON_ROWS) {
                if (row.player.equals(player.toString()) && APPLIED.equals(row.status) && !row.notified) {
                    row.notified = true;
                    changed++;
                }
            }
            if (changed > 0) {
                saveJson();
            }
            return changed;
        }
    }

    /**
     * Resolve manualmente linhas PENDING/AMBIGUOUS de uma habilidade.
     * applied=true assume que o mcMMO recebeu o XP; applied=false libera retry.
     */
    public static int resolve(UUID player, String skill, boolean applied, String operator) {
        final String skillKey = skill == null ? "" : skill.toUpperCase(java.util.Locale.ROOT);
        long now = System.currentTimeMillis();
        String note = "resolvido por " + safe(operator) + " em " + now
                + (applied ? " como CONCEDIDO" : " como NAO CONCEDIDO");
        if (sqlMode) {
            try {
                return SqlDatabaseManager.withConnection(conn -> {
                    int changed;
                    try (PreparedStatement ps = conn.prepareStatement(
                            "UPDATE easyvip_mcmmo_grants SET status = ?, applied_xp = "
                                    + "IF(?, target_xp, 0), notified = FALSE, note = ?, updated_at = ? "
                                    + "WHERE player_uuid = ? AND skill = ? AND status IN (?, ?)")) {
                        ps.setString(1, applied ? APPLIED : FAILED);
                        ps.setBoolean(2, applied);
                        ps.setString(3, truncate(note));
                        ps.setLong(4, now);
                        ps.setString(5, player.toString());
                        ps.setString(6, skillKey);
                        ps.setString(7, PENDING);
                        ps.setString(8, AMBIGUOUS);
                        changed = ps.executeUpdate();
                    }
                    return changed;
                });
            } catch (RuntimeException error) {
                logSql("resolve", error);
                return 0;
            }
        }
        synchronized (JSON_LOCK) {
            int changed = 0;
            for (Row row : JSON_ROWS) {
                if (row.player.equals(player.toString()) && row.skill.equalsIgnoreCase(skillKey)
                        && (PENDING.equals(row.status) || AMBIGUOUS.equals(row.status))) {
                    row.status = applied ? APPLIED : FAILED;
                    row.applied = applied ? row.target : 0;
                    row.notified = false;
                    row.note = truncate(note);
                    row.updated = now;
                    changed++;
                }
            }
            if (changed > 0) {
                saveJson();
            }
            return changed;
        }
    }

    // ─── Internos ────────────────────────────────────────────

    private static Row find(UUID player, String skill, int targetXp) {
        if (sqlMode) {
            try {
                return SqlDatabaseManager.withConnection(conn -> {
                    try (PreparedStatement ps = conn.prepareStatement(
                            "SELECT * FROM easyvip_mcmmo_grants WHERE player_uuid = ? AND skill = ? "
                                    + "AND target_xp = ?")) {
                        ps.setString(1, player.toString());
                        ps.setString(2, skill);
                        ps.setInt(3, targetXp);
                        try (ResultSet rs = ps.executeQuery()) {
                            return rs.next() ? readRow(rs) : null;
                        }
                    }
                });
            } catch (RuntimeException error) {
                logSql("find", error);
                return null;
            }
        }
        synchronized (JSON_LOCK) {
            return findLocked(player, skill, targetXp);
        }
    }

    private static Row findLocked(UUID player, String skill, int targetXp) {
        for (Row row : JSON_ROWS) {
            if (row.player.equals(player.toString()) && row.skill.equalsIgnoreCase(skill)
                    && row.target == targetXp) {
                return row;
            }
        }
        return null;
    }

    private static Row readRow(ResultSet rs) throws SQLException {
        Row row = new Row();
        row.player = rs.getString("player_uuid");
        row.skill = rs.getString("skill");
        row.target = rs.getInt("target_xp");
        row.status = rs.getString("status");
        row.applied = rs.getInt("applied_xp");
        row.tier = rs.getString("tier_id");
        row.source = rs.getString("source");
        row.notified = rs.getBoolean("notified");
        row.note = rs.getString("note");
        row.created = rs.getLong("created_at");
        row.updated = rs.getLong("updated_at");
        return row;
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
            List<Row> loaded = GSON.fromJson(json, new TypeToken<List<Row>>() { }.getType());
            if (loaded != null) {
                JSON_ROWS.addAll(loaded);
            }
        } catch (IOException | RuntimeException error) {
            Bukkit.getLogger().warning("[EasyVip-Rewards] Falha ao ler mcmmo_grants.json: "
                    + error.getClass().getSimpleName() + " — histórico mcMMO vazio (não conceder automaticamente).");
            JSON_ROWS.clear();
        }
    }

    private static void saveJson() {
        if (jsonFile == null) {
            return;
        }
        try {
            Files.createDirectories(jsonFile.getParent());
            Path temp = jsonFile.resolveSibling("mcmmo_grants.json.tmp");
            Path backup = jsonFile.resolveSibling("mcmmo_grants.json.bak");
            Files.writeString(temp, GSON.toJson(JSON_ROWS));
            if (Files.exists(jsonFile)) {
                Files.copy(jsonFile, backup, StandardCopyOption.REPLACE_EXISTING);
            }
            Files.move(temp, jsonFile, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException error) {
            Bukkit.getLogger().severe("[EasyVip-Rewards] Falha ao salvar mcmmo_grants.json: "
                    + error.getClass().getSimpleName());
        }
    }

    private static String safe(String value) {
        return value == null ? "" : value;
    }

    private static String truncate(String value) {
        if (value == null) {
            return null;
        }
        return value.length() <= 250 ? value : value.substring(0, 250);
    }

    private static void logSql(String operation, Throwable error) {
        Bukkit.getLogger().severe("[EasyVip-Rewards] SQL mcMMO " + operation + " falhou: "
                + error.getClass().getSimpleName());
    }

    /** Apenas para testes unitários/diagnóstico: não usar em produção. */
    static List<Row> snapshot() {
        synchronized (JSON_LOCK) {
            return List.copyOf(JSON_ROWS);
        }
    }

    /** Apenas para testes unitários do modo JSON. */
    static void resetForTests(Path dataDir) {
        synchronized (JSON_LOCK) {
            JSON_ROWS.clear();
            jsonFile = dataDir == null ? null : dataDir.resolve("mcmmo_grants.json");
            sqlMode = false;
        }
    }
}
