package br.com.pedrodalben.easyvip.reward;

import java.util.List;
import java.util.UUID;

import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.plugin.Plugin;

import br.com.pedrodalben.easyvip.event.VipActivateEvent;
import br.com.pedrodalben.easyvip.persistence.PersistenceManager;
import br.com.pedrodalben.easyvip.platform.TextUtil;

/**
 * Liga o bônus de mcMMO ao evento de ativação do EasyVIP (não ao resgate do kit)
 * e reconcilia concessões pendentes na reconexão.
 */
public final class VipRewardListener implements Listener {

    private static final long JOIN_RETRY_DELAY_TICKS = 60L;

    private final Plugin plugin;

    public VipRewardListener(Plugin plugin) {
        this.plugin = plugin;
    }

    @EventHandler(priority = EventPriority.NORMAL)
    public void onVipActivate(VipActivateEvent event) {
        UUID uuid = event.getPlayerUuid();
        String name = event.getPlayerName();
        String tier = event.getTierId();
        String source = event.getSource();
        Runnable task = () -> applyActivation(uuid, name, tier, source, 0);
        if (Bukkit.isPrimaryThread() || plugin == null) {
            task.run();
        } else {
            Bukkit.getScheduler().runTask(plugin, task);
        }
    }

    private void applyActivation(UUID uuid, String name, String tier, String source, int attempt) {
        // Caminho preferido: comando nativo do tiers.toml
        // (activate = "easyvip admin mcmmo grant %player% <tier>"), que já é
        // idempotente. O listener fica como fallback para tiers sem comando.
        var definition = br.com.pedrodalben.easyvip.config.EasyVipConfig.tiers.list.get(tier);
        if (definition != null && definition.commands != null
                && definition.commands.activate != null && !definition.commands.activate.isEmpty()) {
            // Modo 100% nativo (tiers.toml): kit give + addxp fazem a entrega.
            // O EasyVip não concede nem entrega nada aqui.
            return;
        }
        VipRewardService.Result result = VipRewardService.grantForTier(uuid, name, tier,
                "activation:" + source + (attempt > 0 ? ":retry" + attempt : ""));
        PersistenceManager.log("easyvip", "mcmmo_bonus",
                "tier=" + tier + " source=" + source + " outcome=" + result.outcome
                        + " applied=" + result.appliedNow + " failed=" + result.failedSkills
                        + " ambiguous=" + result.ambiguousSkills);

        Player player = Bukkit.getPlayer(uuid);
        if (player == null) {
            // Mensagem fica pendente (notified=false) e sai na próxima conexão.
            return;
        }
        String message = VipRewardService.activationMessage(result, name);
        if (message != null) {
            TextUtil.sendMessage(player, message);
        }
        if (!result.appliedNow.isEmpty()) {
            McmmoGrantStore.markNotified(uuid);
        }
        boolean kitDelivered = false;
        if (attempt == 0 && VipRewardService.isKitTier(tier)) {
            kitDelivered = br.com.pedrodalben.easyvip.kit.KitBridge.deliverActivationKit(player, tier);
        }
        if (!kitDelivered && attempt == 0 && VipRewardService.isKitTier(tier)
                && VipRewardService.hasKitAvailable(uuid)
                && !br.com.pedrodalben.easyvip.kit.KitBridge.hasEverClaimed(uuid)) {
            TextUtil.sendMessage(player, VipRewardService.kitAvailableMessage());
        }
        // Perfil do mcMMO pode não estar carregado no instante da ativação.
        // FAILED é retry-safe (a API não foi chamada); tenta 3x em 5s.
        if (plugin != null && !result.failedSkills.isEmpty() && attempt < 3) {
            Bukkit.getScheduler().runTaskLater(plugin,
                    () -> applyActivation(uuid, name, tier, source, attempt + 1), 100L);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerJoin(PlayerJoinEvent event) {
        if (plugin == null) {
            return;
        }
        Player player = event.getPlayer();
        UUID uuid = player.getUniqueId();
        String name = player.getName();
        Bukkit.getScheduler().runTaskLater(plugin, () -> reconcileOnJoin(player, uuid, name),
                JOIN_RETRY_DELAY_TICKS);
        // O perfil do mcMMO pode demorar; tenta converter o XP bancado mais tarde.
        Bukkit.getScheduler().runTaskLater(plugin, () -> flushOnly(player, uuid), 200L);
        Bukkit.getScheduler().runTaskLater(plugin, () -> flushOnly(player, uuid), 400L);
    }

    private void flushOnly(Player player, UUID uuid) {
        if (player.isOnline()) {
            VipRewardService.flushBankedXp(player, uuid);
        }
    }

    private void reconcileOnJoin(Player player, UUID uuid, String name) {
        if (!player.isOnline()) {
            return;
        }
        VipRewardService.Result retry = VipRewardService.retryFailed(uuid, name);
        if (retry != null && !retry.appliedNow.isEmpty()) {
            String message = VipRewardService.activationMessage(retry, name);
            if (message != null) {
                TextUtil.sendMessage(player, message);
            }
            PersistenceManager.log("easyvip", "mcmmo_bonus_login",
                    "tier=" + retry.tierId + " outcome=" + retry.outcome + " applied=" + retry.appliedNow);
        }
        List<String> notices = VipRewardService.consumeJoinNotices(uuid);
        for (String notice : notices) {
            TextUtil.sendMessage(player, notice);
        }
        // Concessões offline ficam bancadas em XP; isso converte em níveis já.
        VipRewardService.flushBankedXp(player, uuid);
        // Ativação offline/pendente: entrega o kit de ativação do tier ativo.
        String activeTier = br.com.pedrodalben.easyvip.kit.KitBridge.activeVipTier(uuid);
        var tier = br.com.pedrodalben.easyvip.config.EasyVipConfig.tiers.list.get(activeTier);
        if (tier != null && tier.commands.activate.isEmpty() && VipRewardService.isKitTier(activeTier)) {
            br.com.pedrodalben.easyvip.kit.KitBridge.deliverActivationKit(player, activeTier);
        }
    }
}
