package br.com.pedrodalben.easyvip.reward;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Regras do bônus de mcMMO por tier VIP e dos kits diários.
 *
 * Bônus em XP por habilidade (decisão do proprietário, 2026-11-13):
 *   Estelar 20.000 · Cósmico 40.000 · BigBang 80.000
 * Equivale a `addxp <jogador> all <valor>` (o mcMMO aplica o valor em cada
 * habilidade não-child; aqui usamos as 5 habilidades de coleta).
 *
 * O total concedido por conta é o do MAIOR tier já recebido. O histórico é
 * permanente e independente da vigência do VIP: expiração, renovação,
 * reativação e downgrade nunca removem nem duplicam XP.
 */
public final class McmmoBonusRules {

    /** Habilidades cobertas pelo diferencial VIP (nomes aceitos pela API do mcMMO). */
    public static final List<String> SKILLS =
            List.of("Mining", "Woodcutting", "Excavation", "Herbalism", "Fishing");

    public static final List<String> VIP_TIERS = List.of("vip_estelar", "vip_cosmico", "vip_bigbang");

    /** Kits diários do PlayerKits 2 e o tier VIP que autoriza cada um. */
    public static final List<String> DAILY_KIT_TIERS =
            List.of("diario_estelar", "diario_cosmico", "diario_bigbang");

    public static final Map<String, String> DAILY_KIT_TO_TIER = Map.of(
            "diario_estelar", "vip_estelar",
            "diario_cosmico", "vip_cosmico",
            "diario_bigbang", "vip_bigbang");

    public static final long DAILY_COOLDOWN_MILLIS = 24L * 60L * 60L * 1000L;

    private static final Map<String, Integer> XP_BY_TIER = Map.of(
            "vip_estelar", 20_000,
            "vip_cosmico", 40_000,
            "vip_bigbang", 80_000);

    private static final Map<String, Integer> PRIORITY_BY_TIER = Map.of(
            "vip_estelar", 10,
            "vip_cosmico", 20,
            "vip_bigbang", 30);

    private McmmoBonusRules() {
    }

    /** XP-alvo por habilidade para o tier; 0 quando o tier não tem bônus. */
    public static int xpFor(String tierId) {
        return tierId == null ? 0 : XP_BY_TIER.getOrDefault(tierId, 0);
    }

    /** Prioridade do tier (maior = mais alto). Usada para achar o maior tier do histórico. */
    public static int priorityOf(String tierId) {
        return tierId == null ? 0 : PRIORITY_BY_TIER.getOrDefault(tierId, 0);
    }

    /** Delta seguro: nunca negativo, nunca reduz XP. */
    public static int delta(int grantedXp, int targetXp) {
        if (targetXp <= 0) {
            return 0;
        }
        return Math.max(0, targetXp - Math.max(0, grantedXp));
    }

    /** Mapa habilidade -> XP-alvo (ordem estável para mensagens). */
    public static Map<String, Integer> targetBySkill(String tierId) {
        int target = xpFor(tierId);
        Map<String, Integer> out = new LinkedHashMap<>();
        if (target <= 0) {
            return out;
        }
        for (String skill : SKILLS) {
            out.put(skill, target);
        }
        return out;
    }

    /** Tier VIP dono de um kit diário, ou null. */
    public static String vipTierForDailyKit(String dailyKit) {
        return dailyKit == null ? null : DAILY_KIT_TO_TIER.get(dailyKit);
    }

    /** Nome do kit diário de um tier VIP, ou null. */
    public static String dailyKitForVipTier(String vipTier) {
        if (vipTier == null) {
            return null;
        }
        for (var entry : DAILY_KIT_TO_TIER.entrySet()) {
            if (entry.getValue().equals(vipTier)) {
                return entry.getKey();
            }
        }
        return null;
    }

    public static boolean isDailyKit(String dailyKit) {
        return dailyKit != null && DAILY_KIT_TO_TIER.containsKey(dailyKit);
    }

    public static String skillListPt() {
        return "Mining, Woodcutting, Excavation, Herbalism e Fishing";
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

    /** 20000 -> "20.000" (pt-BR). */
    public static String formatXp(int xp) {
        return String.format(java.util.Locale.ROOT, "%,d", xp).replace(',', '.');
    }
}
