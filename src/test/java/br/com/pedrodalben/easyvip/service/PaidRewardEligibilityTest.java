package br.com.pedrodalben.easyvip.service;

import br.com.pedrodalben.easyvip.config.EasyVipConfig;
import br.com.pedrodalben.easyvip.model.KeyRecord;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class PaidRewardEligibilityTest {
    @Test void checksKnownRestrictionsBeforeAcquiringTheDurableRewardClaim() {
        String id = "paid-eligibility-test";
        var previous = EasyVipConfig.rewardKeys.list.get(id);
        var allowed = EasyVipConfig.common.allowedDimensions; var denied = EasyVipConfig.common.denyDimensions;
        try {
            EasyVipConfig.common.allowedDimensions = new ArrayList<>(); EasyVipConfig.common.denyDimensions = new ArrayList<>();
            var reward = new EasyVipConfig.RewardKeyDefinition(); reward.id = id;
            reward.actions = List.of(Map.of("type", "message", "message", "synthetic")); reward.consumeOnUse = true;
            reward.allowedDimensions.add("minecraft:overworld"); EasyVipConfig.rewardKeys.list.put(id, reward);
            var record = new KeyRecord(); record.setType("reward"); record.setRewardKeyId(id); UUID uuid = UUID.randomUUID();
            assertFalse(KeyService.paidRewardEligible(record, uuid, "minecraft:the_nether"));
            assertTrue(KeyService.paidRewardEligible(record, uuid, "minecraft:overworld"));
            reward.cooldownSeconds = 60; record.getLastUsedAtBy().put(uuid, System.currentTimeMillis());
            assertFalse(KeyService.paidRewardEligible(record, uuid, "minecraft:overworld"));
            record.getLastUsedAtBy().clear(); reward.actions = List.of();
            assertFalse(KeyService.paidRewardEligible(record, uuid, "minecraft:overworld"));
            assertEquals(0, record.getUsedCount());
        } finally {
            EasyVipConfig.common.allowedDimensions = allowed; EasyVipConfig.common.denyDimensions = denied;
            if (previous == null) EasyVipConfig.rewardKeys.list.remove(id); else EasyVipConfig.rewardKeys.list.put(id, previous);
        }
    }
}
