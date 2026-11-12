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

    /** Bônus total de mcMMO por conta para o maior tier já recebido (por habilidade). */
    public static Map<String, Integer> mcmmoTarget(String tierId) {
        return switch (tierId) {
            case "vip_estelar" -> Map.of("Mining", 5, "Woodcutting", 5, "Excavation", 5, "Herbalism", 5, "Fishing", 5);
            case "vip_cosmico" -> Map.of("Mining", 15, "Woodcutting", 15, "Excavation", 15, "Herbalism", 15, "Fishing", 15);
            case "vip_bigbang" -> Map.of("Mining", 30, "Woodcutting", 30, "Excavation", 30, "Herbalism", 30, "Fishing", 30);
            default -> Map.of();
        };
    }
}
