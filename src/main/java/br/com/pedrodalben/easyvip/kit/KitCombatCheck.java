package br.com.pedrodalben.easyvip.kit;

import com.github.sirblobman.combatlogx.api.ICombatLogX;
import com.github.sirblobman.combatlogx.api.manager.ICombatManager;

import org.bukkit.Bukkit;
import org.bukkit.entity.Player;

/** Consulta de combate via CombatLogX (classe isolada: só é carregada se o plugin existir). */
final class KitCombatCheck {

    private KitCombatCheck() {
    }

    static boolean isInCombat(Player player) {
        try {
            var plugin = Bukkit.getPluginManager().getPlugin("CombatLogX");
            if (plugin == null) {
                return false;
            }
            ICombatLogX combatLogX = (ICombatLogX) plugin;
            ICombatManager manager = combatLogX.getCombatManager();
            return manager != null && manager.isInCombat(player);
        } catch (Throwable error) {
            return false;
        }
    }
}
