package br.com.pedrodalben.easyvip.kit;

import java.util.List;
import java.util.Map;

/**
 * Contrato dos kits VIP (migrado para o PlayerKits 2 na fase 4).
 *
 * O PlayerKits 2 é dono do CONTEÚDO dos kits (plugins/PlayerKits/kits/*.yml).
 * O EasyVIP mantém apenas:
 *  - os alvos de mcMMO por tier (diferencial permanente por conta);
 *  - o cooldown global compartilhado (30 dias desde o último kit concluído);
 *  - o gate de elegibilidade (placeholder %easyvip_*% usado nos extra_requirements do PK2).
 */
public final class KitContent {

    public static final long COOLDOWN_MILLIS = 30L * 24L * 60L * 60L * 1000L;
    public static final long COOLDOWN_SECONDS = 30L * 24L * 60L * 60L;

    public static final List<String> KIT_TIERS = List.of("vip_estelar", "vip_cosmico", "vip_bigbang");
    public static final List<String> MCMMO_SKILLS = List.of("Mining", "Woodcutting", "Excavation", "Herbalism", "Fishing");

    private KitContent() {
    }

    /** XP de mcMMO por skill para o maior tier já recebido (histórico permanente). */
    public static Map<String, Integer> mcmmoXpTarget(String tierId) {
        return switch (tierId) {
            case "vip_estelar" -> Map.of("Mining", 5_000, "Woodcutting", 5_000, "Excavation", 5_000, "Herbalism", 5_000, "Fishing", 5_000);
            case "vip_cosmico" -> Map.of("Mining", 15_000, "Woodcutting", 15_000, "Excavation", 15_000, "Herbalism", 15_000, "Fishing", 15_000);
            case "vip_bigbang" -> Map.of("Mining", 30_000, "Woodcutting", 30_000, "Excavation", 30_000, "Herbalism", 30_000, "Fishing", 30_000);
            default -> Map.of();
        };
    }
}
