package br.com.pedrodalben.easyvip.reward;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import br.com.pedrodalben.easyvip.config.EasyVipConfig;

/**
 * Regras do bônus de mcMMO por tier VIP e dos kits.
 *
 * Nada de valores/tiers/kits fixos aqui: tudo vem do tiers.toml
 * (`mcmmo_xp`, `activation_kit`, `daily_kit`) e a lista de habilidades vem da
 * API do mcMMO (SkillAPI.getNonChildSkills, equivalente ao `addxp all`).
 */
public final class McmmoBonusRules {

    private McmmoBonusRules() {
    }

    public static String canonicalSkill(String skill) {
        return skill == null ? "" : skill.trim().toUpperCase(java.util.Locale.ROOT);
    }

    public static EasyVipConfig.VipTierDefinition tier(String tierId) {
        return tierId == null ? null : EasyVipConfig.tiers.list.get(tierId);
    }

    /** XP-alvo por habilidade para o tier; 0 quando não configurado. */
    public static int xpFor(String tierId) {
        var def = tier(tierId);
        return def == null ? 0 : Math.max(0, def.mcmmoXp);
    }

    public static int priorityOf(String tierId) {
        var def = tier(tierId);
        return def == null ? 0 : def.priority;
    }

    public static int delta(int grantedXp, int targetXp) {
        if (targetXp <= 0) {
            return 0;
        }
        return Math.max(0, targetXp - Math.max(0, grantedXp));
    }

    /** Tiers com kit de ativação configurado. */
    public static List<String> kitTiers() {
        List<String> out = new ArrayList<>();
        for (var def : EasyVipConfig.tiers.list.values()) {
            if (def.activationKit != null && !def.activationKit.isBlank()) {
                out.add(def.id);
            }
        }
        return out;
    }

    public static boolean isKitTier(String tierId) {
        var def = tier(tierId);
        return def != null && def.activationKit != null && !def.activationKit.isBlank();
    }

    public static String activationKit(String tierId) {
        var def = tier(tierId);
        return def == null || def.activationKit == null || def.activationKit.isBlank()
                ? null : def.activationKit;
    }

    /** Kits diários configurados (nome do kit -> tier). */
    public static Map<String, String> dailyKits() {
        Map<String, String> out = new LinkedHashMap<>();
        for (var def : EasyVipConfig.tiers.list.values()) {
            if (def.dailyKit != null && !def.dailyKit.isBlank()) {
                out.put(def.dailyKit, def.id);
            }
        }
        return out;
    }

    public static List<String> dailyKitTiers() {
        return new ArrayList<>(dailyKits().keySet());
    }

    public static String vipTierForDailyKit(String dailyKit) {
        return dailyKit == null ? null : dailyKits().get(dailyKit);
    }

    public static String dailyKitForVipTier(String vipTier) {
        var def = tier(vipTier);
        return def == null || def.dailyKit == null || def.dailyKit.isBlank() ? null : def.dailyKit;
    }

    public static boolean isDailyKit(String dailyKit) {
        return dailyKit != null && dailyKits().containsKey(dailyKit);
    }

    public static long dailyCooldownMillis() {
        long seconds = EasyVipConfig.tiers.defaults.dailyCooldownSeconds;
        return (seconds <= 0 ? 86400L : seconds) * 1000L;
    }

    public static String skillListPt() {
        List<String> skills = McmmoApi.eligibleSkills();
        return skills.isEmpty() ? "habilidades elegíveis" : String.join(", ", skills);
    }

    /** Mapa habilidade -> XP-alvo; usado para diagnóstico/testes. */
    public static Map<String, Integer> targetBySkill(String tierId) {
        int target = xpFor(tierId);
        Map<String, Integer> out = new LinkedHashMap<>();
        if (target <= 0) {
            return out;
        }
        for (String skill : McmmoApi.eligibleSkills()) {
            out.put(canonicalSkill(skill), target);
        }
        return out;
    }

    /** "12h e 30min" / "1 dia e 2h" / "45min" (arredonda para cima em minutos). */
    public static String formatRemaining(long millis) {
        if (millis <= 0) {
            return "agora";
        }
        long totalMinutes = Math.max(1L, (millis + 59_999L) / 60_000L);
        long days = totalMinutes / (24L * 60L);
        long hours = (totalMinutes % (24L * 60L)) / 60L;
        long minutes = totalMinutes % 60L;
        if (days > 0) {
            StringBuilder sb = new StringBuilder();
            sb.append(days).append(days == 1 ? " dia" : " dias");
            if (hours > 0) {
                sb.append(" e ").append(hours).append("h");
            }
            return sb.toString();
        }
        if (hours > 0) {
            StringBuilder sb = new StringBuilder();
            sb.append(hours).append('h');
            if (minutes > 0) {
                sb.append(" e ").append(minutes).append("min");
            }
            return sb.toString();
        }
        return minutes + "min";
    }

    public static String formatXp(int xp) {
        return String.format(java.util.Locale.ROOT, "%,d", xp).replace(',', '.');
    }
}
