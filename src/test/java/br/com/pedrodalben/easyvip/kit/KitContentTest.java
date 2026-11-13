package br.com.pedrodalben.easyvip.kit;

import java.util.Map;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Contrato da ponte PlayerKits 2 + bônus de mcMMO em XP (etapa 8). */
class KitContentTest {

    @Test
    void mcmmoBonusXpMatchesDecision() {
        assertEquals(20_000, KitContent.mcmmoBonusXp("vip_estelar").get("Mining"));
        assertEquals(40_000, KitContent.mcmmoBonusXp("vip_cosmico").get("Mining"));
        assertEquals(80_000, KitContent.mcmmoBonusXp("vip_bigbang").get("Mining"));
        assertEquals(5, KitContent.mcmmoBonusXp("vip_bigbang").size());
        assertTrue(KitContent.mcmmoBonusXp("vip_desconhecido").isEmpty());
    }

    @Test
    void cooldownsAreCorrect() {
        assertEquals(30L * 24 * 60 * 60 * 1000, KitContent.COOLDOWN_MILLIS);
        assertEquals(2592000L, KitContent.COOLDOWN_SECONDS);
        assertEquals(24L * 60 * 60 * 1000, KitContent.DAILY_COOLDOWN_MILLIS);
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
