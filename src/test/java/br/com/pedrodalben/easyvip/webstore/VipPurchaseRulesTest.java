package br.com.pedrodalben.easyvip.webstore;

import br.com.pedrodalben.easyvip.config.EasyVipConfig;
import br.com.pedrodalben.easyvip.model.PlayerVipRecord;
import br.com.pedrodalben.easyvip.model.PlayerVipRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class VipPurchaseRulesTest {
    private final Map<String, EasyVipConfig.VipTierDefinition> saved = new LinkedHashMap<>();
    private final long now = 1000000000000L;
    private final long month = 30L * 86400000L;
    @BeforeEach void setup() {
        saved.putAll(EasyVipConfig.tiers.list);
        for (int i=1; i<=3; i++) {
            var tier = new EasyVipConfig.VipTierDefinition();
            tier.id="test"+i; tier.priority=i*10;
            EasyVipConfig.tiers.list.put(tier.id,tier);
        }
    }
    @AfterEach void restore() { EasyVipConfig.tiers.list.clear(); EasyVipConfig.tiers.list.putAll(saved); }
    private PlayerVipRegistry registry() { return new PlayerVipRegistry(UUID.randomUUID()); }

    @Test void firstPurchasePersistsPendingOfflineActivation() {
        var registry=registry(); VipPurchaseRules.apply(registry,"test1",month,now);
        var record=registry.getVips().get("test1");
        assertEquals(now+month,record.getExpiryTime());
        assertTrue(record.isActive()); assertTrue(record.isPendingActivateActions());
    }
    @Test void renewalAddsThirtyDaysToCurrentExpiry() {
        var registry=registry(); VipPurchaseRules.apply(registry,"test1",month,now);
        VipPurchaseRules.apply(registry,"test1",month,now+1000);
        assertEquals(now+month*2,registry.getVips().get("test1").getExpiryTime());
    }
    @Test void expiredVipStartsFromNow() {
        var registry=registry(); registry.getVips().put("test1",new PlayerVipRecord("test1",now-month,now-1,true,false));
        VipPurchaseRules.apply(registry,"test1",month,now);
        assertEquals(now+month,registry.getVips().get("test1").getExpiryTime());
    }
    @Test void upgradeKeepsBothIndependentExpirations() {
        var registry=registry(); VipPurchaseRules.apply(registry,"test1",month,now);
        VipPurchaseRules.apply(registry,"test3",month,now+1000);
        assertEquals(now+1000+month,registry.getVips().get("test3").getExpiryTime());
        assertEquals(now+month,registry.getVips().get("test1").getExpiryTime());
        assertFalse(registry.getVips().get("test1").isActive());
        assertTrue(registry.getVips().get("test3").isActive());
    }
    @Test void lowerTierPurchasePreservesHigherVipAndStartsOwnTerm() {
        var registry=registry(); VipPurchaseRules.apply(registry,"test3",month,now);
        VipPurchaseRules.apply(registry,"test1",month,now+1000);
        assertEquals(now+month,registry.getVips().get("test3").getExpiryTime());
        assertEquals(now+1000+month,registry.getVips().get("test1").getExpiryTime());
        assertTrue(registry.getVips().get("test3").isActive());
        assertFalse(registry.getVips().get("test1").isActive());
        VipPurchaseRules.apply(registry,"test1",month,now+2000);
        assertEquals(now+1000+month*2,registry.getVips().get("test1").getExpiryTime());
        assertEquals(now+month,registry.getVips().get("test3").getExpiryTime());
    }
    @Test void rejectsInvalidDurationAndTier() {
        assertThrows(IllegalArgumentException.class,()->VipPurchaseRules.apply(registry(),"test1",0,now));
        assertThrows(IllegalArgumentException.class,()->VipPurchaseRules.apply(registry(),"unknown",month,now));
    }
    @Test void permanentHigherTierDoesNotMakeLowerTierPermanent() {
        var registry=registry();
        registry.getVips().put("test3", new PlayerVipRecord("test3",now-month,-1,true,false));
        VipPurchaseRules.apply(registry,"test1",month,now);
        assertEquals(-1,registry.getVips().get("test3").getExpiryTime());
        assertEquals(now+month,registry.getVips().get("test1").getExpiryTime());
        assertTrue(registry.getVips().get("test3").isActive());
    }
}
