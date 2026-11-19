package br.com.pedrodalben.easyvip.kit;

import java.util.List;
import java.util.Map;

import br.com.pedrodalben.easyvip.reward.McmmoBonusRules;

/**
 * Contrato dos kits VIP e diários.
 *
 * O PlayerKits 2 é dono do CONTEÚDO dos kits (plugins/PlayerKits2/kits/*.yml).
 * O EasyVIP mantém:
 *  - a matriz de NÍVEIS de mcMMO por tier (histórico permanente por conta);
 *  - o cooldown global de 30 dias do kit de ativação;
 *  - o cooldown COMPARTILHADO de 24h dos kits diários;
 *  - o gate de elegibilidade (%easyvip_*%) usado nos extra_requirements do PK2.
 */
public final class KitContent {

    public static final long COOLDOWN_MILLIS = 30L * 24L * 60L * 60L * 1000L;
    public static final long COOLDOWN_SECONDS = 30L * 24L * 60L * 60L;

    // Listas de tiers/kits e cooldowns vêm do tiers.toml (McmmoBonusRules).

    private KitContent() {
    }

    // Conteúdo dos kits NÃO fica aqui: é definido apenas em
    // plugins/PlayerKits2/kits/*.yml (fonte única). O EasyVIP não reconstrói
    // itens nem mantém uma segunda cópia da matriz de conteúdo.
}
