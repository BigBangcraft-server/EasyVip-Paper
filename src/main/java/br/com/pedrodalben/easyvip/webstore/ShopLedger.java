package br.com.pedrodalben.easyvip.webstore;

import br.com.pedrodalben.easyvip.persistence.SqlDatabaseManager;
import br.com.pedrodalben.easyvip.config.EasyVipConfig;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.sql.*;
import java.util.*;

/** Durable state for paid codes; uncertain game effects are never replayed automatically. */
public final class ShopLedger {
    private ShopLedger() {}

    public static void initialize() throws SQLException {
        SqlDatabaseManager.withConnection(conn -> { createTables(conn); return null; });
    }

    public static void createTables(Connection conn) throws SQLException {
            PaidVipActivation.createTable(conn);
            try (Statement statement = conn.createStatement()) {
                statement.execute("""
                    CREATE TABLE IF NOT EXISTS easyvip_shop_requests (
                        request_id VARCHAR(36) PRIMARY KEY, origin_server_id VARCHAR(255) NOT NULL, player_uuid VARCHAR(36) NOT NULL,
                        player_name VARCHAR(32) NOT NULL, auth_method VARCHAR(16) NOT NULL,
                        sku VARCHAR(128) NOT NULL, state_json MEDIUMTEXT,
                        created_at BIGINT NOT NULL, checked_at BIGINT NOT NULL DEFAULT 0, polling BOOLEAN NOT NULL DEFAULT TRUE
                    )
                    """);
                statement.execute("""
                    CREATE TABLE IF NOT EXISTS easyvip_shop_keys (
                        line_item_id VARCHAR(36) PRIMARY KEY, origin_server_id VARCHAR(255) NOT NULL, key_code VARCHAR(255) UNIQUE,
                        player_uuid VARCHAR(36), order_number VARCHAR(255),
                        state VARCHAR(32) NOT NULL DEFAULT 'pending', applying_at BIGINT,
                        receipt_acked BOOLEAN NOT NULL DEFAULT FALSE,
                        revocation_result VARCHAR(32), revocation_acked BOOLEAN NOT NULL DEFAULT FALSE
                    )
                    """);
            }
    }

    public static void register(Connection conn, String line, String code, String uuid, String order) throws SQLException {
        try (PreparedStatement find = conn.prepareStatement("SELECT state,key_code,player_uuid,order_number,origin_server_id FROM easyvip_shop_keys WHERE line_item_id=? FOR UPDATE")) {
            find.setString(1, line);
            try (ResultSet rows = find.executeQuery()) {
                if (rows.next()) {
                    if ("revoked".equals(rows.getString(1))) throw new SQLException("purchase_revoked");
                    if (!Objects.equals(code, rows.getString(2)) || !Objects.equals(uuid, rows.getString(3)) || !Objects.equals(order, rows.getString(4)) || !EasyVipConfig.fulfillment.serverId.equals(rows.getString(5))) throw new SQLException("paid_key_conflict");
                    return;
                }
            }
        }
        try (PreparedStatement insert = conn.prepareStatement("INSERT INTO easyvip_shop_keys (line_item_id,key_code,player_uuid,order_number,origin_server_id) VALUES (?,?,?,?,?)")) {
            insert.setString(1, line); insert.setString(2, code); insert.setString(3, uuid); insert.setString(4, order); insert.setString(5, EasyVipConfig.fulfillment.serverId); insert.executeUpdate();
        }
    }

    public static boolean isShopKey(Connection conn, String code) throws SQLException {
        try (PreparedStatement query = conn.prepareStatement("SELECT 1 FROM easyvip_shop_keys WHERE key_code=?")) {
            query.setString(1, code);
            try (ResultSet rows = query.executeQuery()) { return rows.next(); }
        }
    }

    public static boolean isShopKey(String code) {
        return SqlDatabaseManager.withConnection(conn -> isShopKey(conn, code));
    }

    public static boolean allowsConfirmation(String code, UUID player) {
        return SqlDatabaseManager.withConnection(conn -> {
            try (PreparedStatement query = conn.prepareStatement("""
                    SELECT state, player_uuid, origin_server_id
                    FROM easyvip_shop_keys WHERE key_code=?
                    """)) {
                query.setString(1, code);
                try (ResultSet row = query.executeQuery()) {
                    return !row.next() || ("ready".equals(row.getString("state"))
                            && player.toString().equals(row.getString("player_uuid"))
                            && EasyVipConfig.fulfillment.serverId.equals(row.getString("origin_server_id")));
                }
            }
        });
    }

    public static void remember(String requestId, UUID uuid, String name, String auth, String sku) throws SQLException {
        SqlDatabaseManager.withConnection(conn -> {
            try (PreparedStatement insert = conn.prepareStatement("INSERT INTO easyvip_shop_requests (request_id,player_uuid,player_name,auth_method,sku,created_at,origin_server_id) VALUES (?,?,?,?,?,?,?)")) {
                insert.setString(1, requestId); insert.setString(2, uuid.toString()); insert.setString(3, name);
                insert.setString(4, auth); insert.setString(5, sku); insert.setLong(6, System.currentTimeMillis()); insert.setString(7, EasyVipConfig.fulfillment.serverId); insert.executeUpdate();
            }
            return null;
        });
    }

    // Only a fresh, signed response may offer a charge. Old snapshots can
    // refer to a cancelled preference after another session switches methods.
    private static JsonObject historySnapshot(JsonObject purchase) {
        JsonObject snapshot = purchase.deepCopy();
        for (String key : java.util.List.of("checkout_url", "switch_to", "pix_ready", "map_bits", "pix_payload")) {
            snapshot.remove(key);
        }
        return snapshot;
    }

    public static void update(JsonObject purchase) throws SQLException { update(purchase.get("request_id").getAsString(), purchase); }

    public static void update(String localRequest, JsonObject purchase) throws SQLException {
        boolean terminal = java.util.Set.of("cancelled", "expired", "refunded", "chargeback_review", "revoked", "under_review", "failed").contains(purchase.get("status").getAsString());
        boolean codeReady = false;
        for (var value : purchase.getAsJsonArray("items")) if (value.getAsJsonObject().get("code_ready").getAsBoolean()) codeReady = true;
        boolean polling = !terminal && !(codeReady && purchase.get("email_sent").getAsBoolean());
        SqlDatabaseManager.withConnection(conn -> {
            try (PreparedStatement update = conn.prepareStatement("UPDATE easyvip_shop_requests SET state_json=?,checked_at=?,polling=? WHERE request_id=? AND player_uuid=? AND origin_server_id=?")) {
                update.setString(1, historySnapshot(purchase).toString()); update.setLong(2, System.currentTimeMillis());
                update.setBoolean(3, polling); update.setString(4, localRequest); update.setString(5, purchase.get("minecraft_uuid").getAsString()); update.setString(6, EasyVipConfig.fulfillment.serverId);
                update.executeUpdate();
            }
            if (purchase.has("items")) for (var value : purchase.getAsJsonArray("items")) {
                var item = value.getAsJsonObject();
                if (!item.get("code_ready").getAsBoolean() || !"ready".equals(item.get("status").getAsString())) continue;
                try (PreparedStatement ready = conn.prepareStatement("UPDATE easyvip_shop_keys SET state='ready' WHERE line_item_id=? AND player_uuid=? AND origin_server_id=? AND state='pending'")) {
                    ready.setString(1, item.get("line_item_id").getAsString()); ready.setString(2, purchase.get("minecraft_uuid").getAsString()); ready.setString(3, EasyVipConfig.fulfillment.serverId); ready.executeUpdate();
                }
            }
            return null;
        });
        for (var value : purchase.getAsJsonArray("items")) {
            var item = value.getAsJsonObject();
            if ("revoked".equals(item.get("status").getAsString())) revoke(item.get("line_item_id").getAsString());
        }
    }

    public static List<JsonObject> requests(UUID uuid, int limit) throws SQLException {
        return SqlDatabaseManager.withConnection(conn -> {
            List<JsonObject> result = new ArrayList<>();
            String sql = "SELECT * FROM easyvip_shop_requests WHERE origin_server_id=?" + (uuid == null ? " AND polling=TRUE ORDER BY checked_at,created_at" : " AND player_uuid=? ORDER BY created_at DESC") + " LIMIT ?";
            try (PreparedStatement query = conn.prepareStatement(sql)) {
                query.setString(1, EasyVipConfig.fulfillment.serverId);
                int index = 2;
                if (uuid != null) query.setString(index++, uuid.toString());
                query.setInt(index, limit);
                try (ResultSet rows = query.executeQuery()) {
                    while (rows.next()) {
                        JsonObject entry = new JsonObject();
                        for (String key : List.of("request_id", "player_uuid", "player_name", "auth_method", "sku")) entry.addProperty(key, rows.getString(key));
                        String snapshot = rows.getString("state_json");
                        if (snapshot != null) entry.add("purchase", historySnapshot(JsonParser.parseString(snapshot).getAsJsonObject()));
                        result.add(entry);
                    }
                }
            }
            return result;
        });
    }

    public static void checked(String request) throws SQLException {
        SqlDatabaseManager.withConnection(conn -> {
            try (PreparedStatement update = conn.prepareStatement("UPDATE easyvip_shop_requests SET checked_at=?,polling=(created_at>?) WHERE request_id=?")) {
                update.setLong(1, System.currentTimeMillis()); update.setLong(2, System.currentTimeMillis()-900_000); update.setString(3, request); update.executeUpdate();
            }
            return null;
        });
    }

    public static String code(UUID uuid, String order) throws SQLException {
        return SqlDatabaseManager.withConnection(conn -> {
            try (PreparedStatement query = conn.prepareStatement("SELECT key_code FROM easyvip_shop_keys WHERE player_uuid=? AND order_number=? AND origin_server_id=? AND state='ready'")) {
                query.setString(1, uuid.toString()); query.setString(2, order); query.setString(3, EasyVipConfig.fulfillment.serverId);
                try (ResultSet rows = query.executeQuery()) { return rows.next() ? rows.getString(1) : null; }
            }
        });
    }

    public static String state(UUID uuid, String order) {
        return SqlDatabaseManager.withConnection(conn -> {
            try (PreparedStatement query = conn.prepareStatement("SELECT state FROM easyvip_shop_keys WHERE player_uuid=? AND order_number=? AND origin_server_id=?")) {
                query.setString(1, uuid.toString()); query.setString(2, order); query.setString(3, EasyVipConfig.fulfillment.serverId);
                try (ResultSet rows = query.executeQuery()) { return rows.next() ? rows.getString(1) : "pending"; }
            }
        });
    }

    public static String begin(String code, UUID uuid) throws SQLException {
        return SqlDatabaseManager.withConnection(conn -> {
            try (PreparedStatement update = conn.prepareStatement("UPDATE easyvip_shop_keys SET state='applying',receipt_acked=FALSE,applying_at=? WHERE key_code=? AND player_uuid=? AND origin_server_id=? AND state='ready'")) {
                update.setLong(1, System.currentTimeMillis()); update.setString(2, code); update.setString(3, uuid.toString()); update.setString(4, EasyVipConfig.fulfillment.serverId);
                if (update.executeUpdate() == 1) return "acquired";
            }
            try (PreparedStatement query = conn.prepareStatement("SELECT state FROM easyvip_shop_keys WHERE key_code=?")) {
                query.setString(1, code);
                try (ResultSet rows = query.executeQuery()) { return rows.next() ? "blocked" : "legacy"; }
            }
        });
    }

    public static boolean activateVip(String code, UUID uuid, String name) throws SQLException {
        return SqlDatabaseManager.withConnection(conn -> {
            boolean previous = conn.getAutoCommit(); conn.setAutoCommit(false);
            try {
                String lineId;
                try (PreparedStatement query = conn.prepareStatement("SELECT state,player_uuid,line_item_id FROM easyvip_shop_keys WHERE key_code=? AND origin_server_id=? FOR UPDATE")) {
                    query.setString(1, code); query.setString(2, EasyVipConfig.fulfillment.serverId);
                    try (ResultSet rows = query.executeQuery()) {
                        if (!rows.next() || !"ready".equals(rows.getString(1)) || !uuid.toString().equals(rows.getString(2))) { conn.rollback(); return false; }
                        lineId = rows.getString(3);
                    }
                }
                String tier, duration;
                try (PreparedStatement query = conn.prepareStatement("SELECT tier_id,duration FROM easyvip_keys WHERE code=? AND type='vip' AND used_count=0 AND max_uses=1 AND bound_player_uuid=? FOR UPDATE")) {
                    query.setString(1, code); query.setString(2, uuid.toString());
                    try (ResultSet rows = query.executeQuery()) {
                        if (!rows.next()) { conn.rollback(); return false; }
                        tier = rows.getString(1); duration = rows.getString(2);
                    }
                }
                var registry = SqlDatabaseManager.lockPlayerVips(conn, uuid, name);
                registry.setPlayerName(name);
                long durationMs = br.com.pedrodalben.easyvip.util.DurationParser.parseDurationMillis(duration);
                long now = System.currentTimeMillis();
                VipPurchaseRules.apply(registry, tier, durationMs, now);
                PaidVipActivation.enqueue(conn, lineId, uuid, registry.getVips().get(tier), durationMs, now);
                SqlDatabaseManager.updatePlayerVips(conn, uuid, registry);
                JsonArray used = new JsonArray(); used.add(uuid.toString());
                JsonObject lastUse = new JsonObject(); lastUse.addProperty(uuid.toString(), System.currentTimeMillis());
                try (PreparedStatement update = conn.prepareStatement("UPDATE easyvip_keys SET used_count=1,used_by_json=?,last_used_at_by_json=? WHERE code=? AND used_count=0")) {
                    update.setString(1, used.toString()); update.setString(2, lastUse.toString()); update.setString(3, code);
                    if (update.executeUpdate() != 1) throw new SQLException("paid_key_conflict");
                }
                try (PreparedStatement update = conn.prepareStatement("UPDATE easyvip_shop_keys SET state='used',receipt_acked=FALSE WHERE key_code=? AND state='ready'")) {
                    update.setString(1, code);
                    if (update.executeUpdate() != 1) throw new SQLException("paid_key_conflict");
                }
                conn.commit(); return true;
            } catch (SQLException | RuntimeException error) { conn.rollback(); throw error; }
            finally { conn.setAutoCommit(previous); }
        });
    }

    public static void finish(String code, boolean success) throws SQLException {
        SqlDatabaseManager.withConnection(conn -> {
            try (PreparedStatement update = conn.prepareStatement("UPDATE easyvip_shop_keys SET state=?,receipt_acked=FALSE WHERE key_code=? AND state='applying'")) {
                update.setString(1, success ? "used" : "manual_review"); update.setString(2, code); update.executeUpdate();
            }
            return null;
        });
    }

    public static String revoke(String line) throws SQLException {
        return SqlDatabaseManager.withConnection(conn -> {
            boolean previous = conn.getAutoCommit(); conn.setAutoCommit(false);
            try {
                String state = null;
                try (PreparedStatement query = conn.prepareStatement("SELECT state,origin_server_id FROM easyvip_shop_keys WHERE line_item_id=? FOR UPDATE")) {
                    query.setString(1, line);
                    try (ResultSet rows = query.executeQuery()) { if (rows.next()) { if (!EasyVipConfig.fulfillment.serverId.equals(rows.getString(2))) throw new SQLException("server_mismatch"); state = rows.getString(1); } }
                }
                String result = "used".equals(state) ? "used" : "applying".equals(state) || "manual_review".equals(state) ? "manual_review" : "revoked";
                PaidVipActivation.transition(conn, line, "pending", "review");
                if (state == null) {
                    try (PreparedStatement insert = conn.prepareStatement("INSERT INTO easyvip_shop_keys (line_item_id,state,revocation_result,origin_server_id) VALUES (?,'revoked','revoked',?)")) {
                        insert.setString(1, line); insert.setString(2, EasyVipConfig.fulfillment.serverId); insert.executeUpdate();
                    }
                } else {
                    try (PreparedStatement update = conn.prepareStatement("UPDATE easyvip_shop_keys SET state=?,revocation_result=?,revocation_acked=FALSE WHERE line_item_id=?")) {
                        update.setString(1, result); update.setString(2, result); update.setString(3, line); update.executeUpdate();
                    }
                }
                conn.commit(); return result;
            } catch (SQLException error) { conn.rollback(); throw error; }
            finally { conn.setAutoCommit(previous); }
        });
    }

    public static JsonObject syncPayload() throws SQLException {
        return SqlDatabaseManager.withConnection(conn -> {
            JsonObject payload = new JsonObject(); JsonArray receipts = new JsonArray(); JsonArray revocations = new JsonArray();
            try (PreparedStatement query = conn.prepareStatement("SELECT * FROM easyvip_shop_keys WHERE origin_server_id=? AND ((receipt_acked=FALSE AND (state IN ('used','manual_review') OR (state='applying' AND applying_at<?))) OR (revocation_result IS NOT NULL AND revocation_acked=FALSE)) LIMIT 100")) {
                query.setString(1, EasyVipConfig.fulfillment.serverId); query.setLong(2, System.currentTimeMillis() - 120_000);
                try (ResultSet rows = query.executeQuery()) {
                while (rows.next()) {
                    String state = rows.getString("state");
                    if (!rows.getBoolean("receipt_acked") && List.of("used", "manual_review", "applying").contains(state) && rows.getString("player_uuid") != null) {
                        JsonObject receipt = new JsonObject(); receipt.addProperty("line_item_id", rows.getString("line_item_id"));
                        receipt.addProperty("minecraft_uuid", rows.getString("player_uuid")); receipt.addProperty("status", "used".equals(state) ? "used" : "manual_review"); receipts.add(receipt);
                    }
                    if (rows.getString("revocation_result") != null && !rows.getBoolean("revocation_acked")) {
                        JsonObject ack = new JsonObject(); ack.addProperty("line_item_id", rows.getString("line_item_id")); ack.addProperty("result", rows.getString("revocation_result")); revocations.add(ack);
                    }
                }
            }
            }
            payload.add("receipts", receipts); payload.add("revocation_acks", revocations); return payload;
        });
    }

    public static void acknowledge(JsonObject sent) throws SQLException {
        SqlDatabaseManager.withConnection(conn -> {
            for (String kind : List.of("receipts", "revocation_acks")) for (var value : sent.getAsJsonArray(kind)) {
                String column = kind.equals("receipts") ? "receipt_acked" : "revocation_acked";
                try (PreparedStatement update = conn.prepareStatement("UPDATE easyvip_shop_keys SET " + column + "=TRUE WHERE line_item_id=? AND origin_server_id=?")) {
                    update.setString(1, value.getAsJsonObject().get("line_item_id").getAsString()); update.setString(2, EasyVipConfig.fulfillment.serverId); update.executeUpdate();
                }
            }
            return null;
        });
    }
}
