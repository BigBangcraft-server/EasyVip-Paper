package br.com.pedrodalben.easyvip.reward;

import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryClickEvent;

import br.com.pedrodalben.easyvip.kit.KitBridge;

/**
 * Trava dura no botão "Resgatar kit" da tela de requisitos do PlayerKits 2.
 *
 * O PlayerKits 2 avalia os `extra_requirements` ao ABRIR a tela, mas o botão
 * verde chama `giveKit` com `requirementsSatisfied=true` e NÃO reavalia nada.
 * Sem esta trava, um VIP com o kit já recebido/cooldown/em combate ainda
 * conseguia clicar em "Resgatar" e receber de novo.
 */
public final class KitClaimGuard implements Listener {

    private static final String TITLE_PREFIX = "✦ BigBangCraft | Requisitos | ";
    private static final int BUY_YES_SLOT = 16;

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onRequirementsClick(InventoryClickEvent event) {
        if (!(event.getWhoClicked() instanceof Player player)) {
            return;
        }
        if (event.getRawSlot() != BUY_YES_SLOT) {
            return;
        }
        String title = event.getView().getTitle();
        if (title == null || !title.startsWith(TITLE_PREFIX)) {
            return;
        }
        String kit = title.substring(TITLE_PREFIX.length()).trim();
        if (kit.isEmpty()) {
            return;
        }
        String reason = denyReason(player, kit);
        if (reason == null) {
            return;
        }
        event.setCancelled(true);
        player.closeInventory();
        player.sendMessage(reason);
        Bukkit.getLogger().info("[EasyVip-Rewards] Claim bloqueado: " + player.getName()
                + " kit=" + kit + " motivo=" + reason.replaceAll("§.", ""));
    }

    /** null = pode resgatar; texto = motivo do bloqueio. */
    static String denyReason(Player player, String kit) {
        if (player == null || kit == null) {
            return "§cNão foi possível validar o kit.";
        }
        String activeTier = KitBridge.activeVipTier(player.getUniqueId());

        if (McmmoBonusRules.isKitTier(kit)) {
            if (!kit.equals(activeTier)) {
                return "§cVocê precisa do VIP ativo correspondente para resgatar este kit.";
            }
            if (KitBridge.inCombat(player)) {
                return "§cVocê está em combate e não pode resgatar o kit.";
            }
            if (!KitBridge.activationReady(player.getUniqueId())) {
                return "§cVocê já recebeu este kit de ativação.";
            }
            return null;
        }

        if (McmmoBonusRules.isDailyKit(kit)) {
            String requiredTier = McmmoBonusRules.vipTierForDailyKit(kit);
            if (requiredTier == null || !requiredTier.equals(activeTier)) {
                return "§cVocê precisa de um VIP ativo para resgatar este kit.";
            }
            if (KitBridge.inCombat(player)) {
                return "§cVocê está em combate e não pode resgatar o kit diário.";
            }
            if (!DailyKitLedger.isReady(player.getUniqueId())) {
                long next = DailyKitLedger.nextClaimAt(player.getUniqueId());
                return "§cVocê já resgatou seu kit diário. Aguarde §e"
                        + McmmoBonusRules.formatRemaining(next - System.currentTimeMillis()) + "§c.";
            }
            return null;
        }

        if ("noob".equalsIgnoreCase(kit) && KitBridge.inCombat(player)) {
            return "§cVocê não pode resgatar kits durante o combate.";
        }
        return null;
    }
}
