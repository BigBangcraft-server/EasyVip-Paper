package br.com.pedrodalben.easyvip.reward;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import br.com.pedrodalben.easyvip.config.EasyVipConfig;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Matriz de XP e regra de upgrade (delta) lidas do tiers.toml (config). */
class McmmoBonusRulesTest {

    @BeforeAll
    static void setup() {
        EasyVipConfig.tiers.list.clear();
        add("vip_estelar", 10, 20_000, "ativacao_estelar", "diario_estelar");
        add("vip_cosmico", 20, 40_000, "ativacao_cosmico", "diario_cosmico");
        add("vip_bigbang", 30, 80_000, "ativacao_bigbang", "diario_bigbang");
        EasyVipConfig.tiers.defaults.dailyCooldownSeconds = 86_400;
    }

    private static void add(String id, int priority, int xp, String activationKit, String dailyKit) {
        var def = new EasyVipConfig.VipTierDefinition();
        def.id = id;
        def.displayName = id;
        def.priority = priority;
        def.mcmmoXp = xp;
        def.activationKit = activationKit;
        def.dailyKit = dailyKit;
        EasyVipConfig.tiers.list.put(id, def);
    }

    @Test
    void xpTargetsComeFromConfig() {
        assertEquals(20_000, McmmoBonusRules.xpFor("vip_estelar"));
        assertEquals(40_000, McmmoBonusRules.xpFor("vip_cosmico"));
        assertEquals(80_000, McmmoBonusRules.xpFor("vip_bigbang"));
        assertEquals(0, McmmoBonusRules.xpFor("vip_desconhecido"));
        assertEquals(0, McmmoBonusRules.xpFor(null));
    }

    @Test
    void upgradeDeltasAreCumulativeNotDuplicate() {
        assertEquals(20_000, McmmoBonusRules.delta(0, 20_000));
        assertEquals(20_000, McmmoBonusRules.delta(20_000, 40_000));
        assertEquals(40_000, McmmoBonusRules.delta(40_000, 80_000));
        assertEquals(60_000, McmmoBonusRules.delta(20_000, 80_000));
        assertEquals(0, McmmoBonusRules.delta(20_000, 20_000));
        assertEquals(0, McmmoBonusRules.delta(80_000, 20_000));
        assertEquals(0, McmmoBonusRules.delta(80_000, 80_000));
    }

    @Test
    void dailyKitMappingComesFromConfig() {
        assertEquals("vip_estelar", McmmoBonusRules.vipTierForDailyKit("diario_estelar"));
        assertEquals("vip_cosmico", McmmoBonusRules.vipTierForDailyKit("diario_cosmico"));
        assertEquals("vip_bigbang", McmmoBonusRules.vipTierForDailyKit("diario_bigbang"));
        assertEquals("diario_cosmico", McmmoBonusRules.dailyKitForVipTier("vip_cosmico"));
        assertEquals(3, McmmoBonusRules.dailyKitTiers().size());
        assertEquals(3, McmmoBonusRules.dailyKits().size());
        assertTrue(McmmoBonusRules.isKitTier("vip_bigbang"));
    }

    @Test
    void remainingTimeIsHumanReadable() {
        long hour = 60L * 60L * 1000L;
        assertEquals("12h e 30min", McmmoBonusRules.formatRemaining(12 * hour + 30 * 60_000L));
        assertEquals("45min", McmmoBonusRules.formatRemaining(45 * 60_000L));
        assertEquals("1 dia e 2h", McmmoBonusRules.formatRemaining(26 * hour));
        assertEquals("agora", McmmoBonusRules.formatRemaining(0));
    }

    @Test
    void xpFormattingIsPtBr() {
        assertEquals("20.000", McmmoBonusRules.formatXp(20_000));
        assertEquals("80.000", McmmoBonusRules.formatXp(80_000));
    }
}
