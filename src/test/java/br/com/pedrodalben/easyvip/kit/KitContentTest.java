package br.com.pedrodalben.easyvip.kit;

import java.util.Map;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Contrato da ponte PlayerKits 2 (fase 4): cooldown global + mcMMO diferencial. */
class KitContentTest {

    @Test
    void mcmmoTargetsMatchMatrix() {
        assertEquals(25, KitContent.mcmmoTarget("vip_estelar").values().stream().mapToInt(Integer::intValue).sum());
        assertEquals(75, KitContent.mcmmoTarget("vip_cosmico").values().stream().mapToInt(Integer::intValue).sum());
        assertEquals(150, KitContent.mcmmoTarget("vip_bigbang").values().stream().mapToInt(Integer::intValue).sum());
        assertTrue(KitContent.mcmmoTarget("vip_desconhecido").isEmpty());
    }

    @Test
    void cooldownIsThirtyDays() {
        assertEquals(30L * 24 * 60 * 60 * 1000, KitContent.COOLDOWN_MILLIS);
        assertEquals(2592000L, KitContent.COOLDOWN_SECONDS);
    }

    @Test
    void historyJsonRoundTrip() {
        var h = new KitBridge.PlayerKitHistory();
        h.tierId = "vip_cosmico";
        h.lastClaimAt = 123456789L;
        h.mcmmoGranted.put("Mining", 15L);
        h.mcmmoGranted.put("Fishing", 15L);
        Map<String, KitBridge.PlayerKitHistory> data = new java.util.HashMap<>();
        data.put("56bae3ea-8546-4f06-a04a-fe3d5a29965a", h);
        var parsed = KitBridge.parseJson(KitBridge.toJson(data));
        var back = parsed.get("56bae3ea-8546-4f06-a04a-fe3d5a29965a");
        assertEquals("vip_cosmico", back.tierId);
        assertEquals(123456789L, back.lastClaimAt);
        assertEquals(15L, back.mcmmoGranted.get("Mining"));
        assertEquals(15L, back.mcmmoGranted.get("Fishing"));
    }

    @Test
    void kitReadyHonorsCooldown() {
        var h = new KitBridge.PlayerKitHistory();
        h.tierId = "vip_estelar";
        h.lastClaimAt = System.currentTimeMillis() - (KitContent.COOLDOWN_MILLIS - 1000);
        var data = Map.of("a", h);
        var parsed = KitBridge.parseJson(KitBridge.toJson(data));
        long elapsed = System.currentTimeMillis() - parsed.get("a").lastClaimAt;
        assertFalse(elapsed >= KitContent.COOLDOWN_MILLIS);
    }
}
