package br.com.pedrodalben.easyvip.kit;

import java.util.Map;

import org.junit.jupiter.api.Test;

import br.com.pedrodalben.easyvip.config.EasyVipConfig;
import br.com.pedrodalben.easyvip.reward.McmmoBonusRules;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Contrato da ponte PlayerKits 2 + cooldowns (etapa 9). */
class KitContentTest {

    @Test
    void legacyCooldownIsThirtyDays() {
        assertEquals(30L * 24 * 60 * 60 * 1000, KitContent.COOLDOWN_MILLIS);
        assertEquals(2592000L, KitContent.COOLDOWN_SECONDS);
    }

    @Test
    void dailyCooldownComesFromConfig() {
        EasyVipConfig.tiers.defaults.dailyCooldownSeconds = 86_400;
        assertEquals(24L * 60 * 60 * 1000, McmmoBonusRules.dailyCooldownMillis());
    }

    @Test
    void historyJsonRoundTrip() {
        var h = new KitBridge.PlayerKitHistory();
        h.tierId = "vip_cosmico";
        h.lastClaimAt = 123456789L;
        h.mcmmoGranted.put("Mining", 15_000L);
        h.mcmmoGranted.put("Fishing", 15_000L);
        Map<String, KitBridge.PlayerKitHistory> data = new java.util.HashMap<>();
        data.put("56bae3ea-8546-4f06-a04a-fe3d5a29965a", h);
        var parsed = KitBridge.parseJson(KitBridge.toJson(data));
        var back = parsed.get("56bae3ea-8546-4f06-a04a-fe3d5a29965a");
        assertEquals("vip_cosmico", back.tierId);
        assertEquals(123456789L, back.lastClaimAt);
        assertEquals(15_000L, back.mcmmoGranted.get("Mining"));
        assertEquals(15_000L, back.mcmmoGranted.get("Fishing"));
    }

    @Test
    void legacyKitReadyHonorsCooldown() {
        var h = new KitBridge.PlayerKitHistory();
        h.tierId = "vip_estelar";
        h.lastClaimAt = System.currentTimeMillis() - (KitContent.COOLDOWN_MILLIS - 1000);
        var data = Map.of("a", h);
        var parsed = KitBridge.parseJson(KitBridge.toJson(data));
        long elapsed = System.currentTimeMillis() - parsed.get("a").lastClaimAt;
        assertFalse(elapsed >= KitContent.COOLDOWN_MILLIS);
    }
}
