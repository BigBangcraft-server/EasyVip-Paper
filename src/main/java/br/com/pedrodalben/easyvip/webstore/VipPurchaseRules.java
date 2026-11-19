package br.com.pedrodalben.easyvip.webstore;

import br.com.pedrodalben.easyvip.config.EasyVipConfig;
import br.com.pedrodalben.easyvip.model.PlayerVipRecord;
import br.com.pedrodalben.easyvip.model.PlayerVipRegistry;

/** Commercial packages extend purchased time; administrative tier changes remain separate. */
public final class VipPurchaseRules {
    private VipPurchaseRules() {}

    public static void apply(PlayerVipRegistry registry, String tierId, long duration, long now) {
        var target = EasyVipConfig.tiers.list.get(tierId);
        if (target == null || duration <= 0) throw new IllegalArgumentException("invalid_vip_purchase");
        var purchased = registry.getVips().get(tierId);
        long expiresAt = purchased == null || purchased.getExpiryTime() != -1 && purchased.getExpiryTime() <= now
                ? now : purchased.getExpiryTime();
        long end = expiresAt == -1 ? -1 : Math.addExact(expiresAt, duration);
        if (purchased == null || purchased.getExpiryTime() != -1 && purchased.getExpiryTime() <= now) {
            purchased = new PlayerVipRecord(tierId, now, end, false, true);
            registry.getVips().put(tierId, purchased);
        } else {
            purchased.setExpiryTime(end);
            purchased.setPendingActivateActions(true);
        }
        PlayerVipRecord active = null;
        for (var record : registry.getVips().values()) {
            if (record.isActive() && (record.getExpiryTime() == -1 || record.getExpiryTime() > now)) active = record;
        }
        var activeTier = active == null ? null : EasyVipConfig.tiers.list.get(active.getTierId());
        if (activeTier == null || target.priority > activeTier.priority) {
            if (active != null) active.setActive(false);
            purchased.setActive(true);
        }
    }
}
