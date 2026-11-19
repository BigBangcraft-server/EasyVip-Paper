package br.com.pedrodalben.easyvip.webstore;

import br.com.pedrodalben.easyvip.config.EasyVipConfig;
import br.com.pedrodalben.easyvip.model.KeyRecord;
import br.com.pedrodalben.easyvip.persistence.SqlDatabaseManager;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.junit.jupiter.api.*;
import java.util.*;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;

class ShopLedgerTest {
    private UUID player;
    private Map<String, EasyVipConfig.VipTierDefinition> originalTiers;
    private String originalServer;

    @AfterEach void restoreConfig() {
        EasyVipConfig.tiers.list.clear(); EasyVipConfig.tiers.list.putAll(originalTiers);
        EasyVipConfig.fulfillment.serverId = originalServer;
    }

    @BeforeEach void setup() {
        originalTiers = new HashMap<>(EasyVipConfig.tiers.list);
        originalServer = EasyVipConfig.fulfillment.serverId;
        EasyVipConfig.fulfillment.serverId = "shop-test";
        SqlDatabaseManager.initialize("jdbc:h2:mem:shop_" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "", "");
        EasyVipConfig.tiers.list.clear();
        for (int priority = 1; priority <= 2; priority++) {
            var tier = new EasyVipConfig.VipTierDefinition(); tier.id = "tier" + priority; tier.priority = priority;
            EasyVipConfig.tiers.list.put(tier.id, tier);
        }
        player = UUID.randomUUID();
    }

    private String key(String tier) throws Exception {
        String code = "PAID-" + UUID.randomUUID().toString().replace("-", "").toUpperCase(Locale.ROOT);
        String line = UUID.randomUUID().toString();
        KeyRecord record = new KeyRecord(); record.setCode(code); record.setType("vip"); record.setTierId(tier);
        record.setDuration("30d"); record.setMaxUses(1); record.setBoundPlayerUuid(player);
        SqlDatabaseManager.withConnection(conn -> {
            boolean previous = conn.getAutoCommit(); conn.setAutoCommit(false);
            try {
                SqlDatabaseManager.insertKeyRecord(conn, record);
                ShopLedger.register(conn, line, code, player.toString(), "BBS-TEST");
                conn.commit();
            } catch (Exception error) { conn.rollback(); throw error; }
            finally { conn.setAutoCommit(previous); }
            return null;
        });
        JsonObject item = new JsonObject(); item.addProperty("line_item_id", line); item.addProperty("code_ready", true); item.addProperty("status", "ready");
        JsonObject purchase = new JsonObject(); purchase.addProperty("request_id", UUID.randomUUID().toString()); purchase.addProperty("minecraft_uuid", player.toString());
        purchase.addProperty("status", "paid"); purchase.addProperty("email_sent", true);
        JsonArray items = new JsonArray(); items.add(item); purchase.add("items", items); ShopLedger.update(purchase);
        return code;
    }

    @Test void commitsVipAndCodeTogetherAndNeverAddsTimeTwice() throws Exception {
        String code = key("tier1");
        assertTrue(ShopLedger.activateVip(code, player, "SyntheticPlayer"));
        long expiry = SqlDatabaseManager.getPlayerVips(player).getVips().get("tier1").getExpiryTime();
        assertTrue(expiry > System.currentTimeMillis() + TimeUnit.DAYS.toMillis(29));
        assertFalse(ShopLedger.activateVip(code, player, "SyntheticPlayer"));
        assertEquals(expiry, SqlDatabaseManager.getPlayerVips(player).getVips().get("tier1").getExpiryTime());
        assertEquals(1, SqlDatabaseManager.getKey(code).getUsedCount());
        assertNull(ShopLedger.code(player, "BBS-TEST"));
    }

    @Test void recordsSeparateConfiguredDeliveriesForTwoPurchasesOfTheSameTier() throws Exception {
        EasyVipConfig.tiers.list.get("tier1").commands.activate = List.of("customplugin grant %player%");
        String first = key("tier1");
        String second = key("tier1");
        assertTrue(ShopLedger.activateVip(first, player, "SyntheticPlayer"));
        assertFalse(ShopLedger.activateVip(first, player, "SyntheticPlayer"));
        assertTrue(ShopLedger.activateVip(second, player, "SyntheticPlayer"));
        assertFalse(SqlDatabaseManager.getPlayerVips(player).getVips().get("tier1").isPendingActivateActions());

        assertTrue(PaidVipActivation.transition(line(first), "pending", "dispatching"));
        assertFalse(PaidVipActivation.transition(line(first), "pending", "dispatching"));
        assertTrue(PaidVipActivation.transition(line(first), "dispatching", "dispatched"));
        assertTrue(PaidVipActivation.transition(line(second), "pending", "dispatching"));
        assertFalse(PaidVipActivation.transition(line(first), "pending", "dispatching"));
    }

    @Test void keepsSeparateVipTermsWhenBuyingHigherAndLowerTiers() throws Exception {
        ShopLedger.activateVip(key("tier1"), player, "SyntheticPlayer");
        long first = SqlDatabaseManager.getPlayerVips(player).getVips().get("tier1").getExpiryTime();
        ShopLedger.activateVip(key("tier1"), player, "SyntheticPlayer");
        long renewed = SqlDatabaseManager.getPlayerVips(player).getVips().get("tier1").getExpiryTime();
        assertEquals(first + TimeUnit.DAYS.toMillis(30), renewed);
        ShopLedger.activateVip(key("tier2"), player, "SyntheticPlayer");
        long higher = SqlDatabaseManager.getPlayerVips(player).getVips().get("tier2").getExpiryTime();
        assertTrue(higher > System.currentTimeMillis() + TimeUnit.DAYS.toMillis(29));
        assertEquals(renewed, SqlDatabaseManager.getPlayerVips(player).getVips().get("tier1").getExpiryTime());
        String lower = key("tier1");
        assertTrue(ShopLedger.activateVip(lower, player, "SyntheticPlayer"));
        assertEquals(1, SqlDatabaseManager.getKey(lower).getUsedCount());
        assertEquals(renewed + TimeUnit.DAYS.toMillis(30), SqlDatabaseManager.getPlayerVips(player).getVips().get("tier1").getExpiryTime());
        assertEquals(higher, SqlDatabaseManager.getPlayerVips(player).getVips().get("tier2").getExpiryTime());
    }

    @Test void allowsOnlyOneConcurrentRewardAttempt() throws Exception {
        String code = key("tier1");
        ExecutorService workers = Executors.newFixedThreadPool(8);
        try {
            List<Callable<String>> calls = new ArrayList<>();
            for (int i = 0; i < 8; i++) calls.add(() -> ShopLedger.begin(code, player));
            var results = workers.invokeAll(calls);
            assertEquals(1, results.stream().filter(result -> { try { return "acquired".equals(result.get()); } catch (Exception error) { throw new RuntimeException(error); } }).count());
            assertEquals("blocked", ShopLedger.begin(code, player));
            ShopLedger.finish(code, false);
            assertEquals("blocked", ShopLedger.begin(code, player));
            assertEquals("manual_review", ShopLedger.syncPayload().getAsJsonArray("receipts").get(0).getAsJsonObject().get("status").getAsString());
        } finally { workers.shutdownNow(); }
    }

    @Test void reportsOnlyStaleInFlightRewardsAsUncertain() throws Exception {
        String code = key("tier1");
        assertEquals("acquired", ShopLedger.begin(code, player));
        assertEquals(0, ShopLedger.syncPayload().getAsJsonArray("receipts").size());
        SqlDatabaseManager.withConnection(conn -> {
            try (var update = conn.prepareStatement("UPDATE easyvip_shop_keys SET applying_at=? WHERE key_code=?")) {
                update.setLong(1, System.currentTimeMillis() - 121_000); update.setString(2, code); update.executeUpdate(); return null;
            }
        });
        assertEquals("manual_review", ShopLedger.syncPayload().getAsJsonArray("receipts").get(0).getAsJsonObject().get("status").getAsString());
        assertEquals("blocked", ShopLedger.begin(code, player));
    }

    @Test void doesNotRevealOrConsumeAnotherPlayersCode() throws Exception {
        String code = key("tier1"); UUID other = UUID.randomUUID();
        assertNull(ShopLedger.code(other, "BBS-TEST"));
        assertFalse(ShopLedger.activateVip(code, other, "OtherPlayer"));
        assertEquals("blocked", ShopLedger.begin(code, other));
        assertEquals("acquired", ShopLedger.begin(code, player));
    }

    @Test void isolatesPaidKeysWhenServersShareTheSameDatabase() throws Exception {
        String code = key("tier1");
        EasyVipConfig.fulfillment.serverId = "other-server";
        assertTrue(ShopLedger.isShopKey(code));
        assertNull(ShopLedger.code(player, "BBS-TEST"));
        assertFalse(ShopLedger.activateVip(code, player, "SyntheticPlayer"));
        assertEquals("blocked", ShopLedger.begin(code, player));
        assertEquals(0, ShopLedger.syncPayload().getAsJsonArray("receipts").size());
        EasyVipConfig.fulfillment.serverId = "shop-test";
        assertTrue(ShopLedger.activateVip(code, player, "SyntheticPlayer"));
    }

    @Test void appliesRefundBlockBeforeUseAndKeepsUncertainAttemptsForReview() throws Exception {
        String code = key("tier1");
        var line = line(code);
        assertTrue(ShopLedger.allowsConfirmation(code, player));
        assertFalse(ShopLedger.allowsConfirmation(code, UUID.randomUUID()));
        assertTrue(ShopLedger.allowsConfirmation("LEGACY-KEY", player));
        assertEquals("revoked", ShopLedger.revoke(line));
        assertFalse(ShopLedger.allowsConfirmation(code, player));
        assertFalse(ShopLedger.activateVip(code, player, "SyntheticPlayer"));
        assertEquals("blocked", ShopLedger.begin(code, player));
        assertNull(ShopLedger.code(player, "BBS-TEST"));
        String second = key("tier1");
        assertEquals("acquired", ShopLedger.begin(second, player));
        assertEquals("manual_review", ShopLedger.revoke(line(second)));
        assertEquals("blocked", ShopLedger.begin(second, player));
    }

    @Test void persistsRevocationEvenIfItArrivesBeforeKeyGeneration() throws Exception {
        String line = UUID.randomUUID().toString();
        assertEquals("revoked", ShopLedger.revoke(line));
        assertThrows(RuntimeException.class, () -> SqlDatabaseManager.withConnection(conn -> {
            ShopLedger.register(conn, line, "NEVER-DELIVER", player.toString(), "BBS-TEST"); return null;
        }));
    }

    @Test void acknowledgesReceiptsOnlyAfterSuccessfulSynchronization() throws Exception {
        String code = key("tier1"); ShopLedger.activateVip(code, player, "SyntheticPlayer");
        JsonObject payload = ShopLedger.syncPayload();
        assertEquals(1, payload.getAsJsonArray("receipts").size());
        assertEquals(1, ShopLedger.syncPayload().getAsJsonArray("receipts").size());
        ShopLedger.acknowledge(payload);
        assertEquals(0, ShopLedger.syncPayload().getAsJsonArray("receipts").size());
    }

    private String line(String code) {
        return SqlDatabaseManager.withConnection(conn -> {
            try (var query = conn.prepareStatement("SELECT line_item_id FROM easyvip_shop_keys WHERE key_code=?")) {
                query.setString(1, code); try (var rows = query.executeQuery()) { assertTrue(rows.next()); return rows.getString(1); }
            }
        });
    }

    @Test void validatesEmailAndCheckoutOriginAndFindsSensitiveCommands() {
        assertTrue(ShopService.validEmail("synthetic+test@example.invalid"));
        assertFalse(ShopService.validEmail("a@example.invalid\r\nBcc: b@example.invalid"));
        assertTrue(ShopService.validCheckoutUrl("https://www.mercadopago.com.br/checkout/v1/redirect?pref_id=synthetic"));
        assertTrue(ShopService.validCheckoutUrl("https://sandbox.mercadopago.com.br/checkout/v1/redirect?pref_id=synthetic"));
        assertFalse(ShopService.validCheckoutUrl("https://www.mercadopago.com.br/checkout/v1/redirect#evil"));
        for (String url : List.of("http://www.mercadopago.com.br/checkout/v1/redirect", "https://www.mercadopago.com.br.evil.invalid/checkout/v1/redirect", "https://user@www.mercadopago.com.br/checkout/v1/redirect", "https://www.mercadopago.com.br/other")) assertFalse(ShopService.validCheckoutUrl(url));
        assertTrue(SensitiveCommandLogFilter.sensitive("SyntheticPlayer issued server command: /easyvip email hidden@example.invalid"));
        assertTrue(SensitiveCommandLogFilter.sensitive("/easyvip:easyvip use HIDDEN-CODE"));
        assertFalse(SensitiveCommandLogFilter.sensitive("/easyvip compras"));
    }
}
