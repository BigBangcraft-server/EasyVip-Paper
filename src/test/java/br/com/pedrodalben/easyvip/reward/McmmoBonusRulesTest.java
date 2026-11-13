package br.com.pedrodalben.easyvip.reward;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Matriz de XP e regra de upgrade (delta), sem tocar em Bukkit. */
class McmmoBonusRulesTest {

    @Test
    void xpTargetsMatchDecision() {
        assertEquals(20_000, McmmoBonusRules.xpFor("vip_estelar"));
        assertEquals(40_000, McmmoBonusRules.xpFor("vip_cosmico"));
        assertEquals(80_000, McmmoBonusRules.xpFor("vip_bigbang"));
        assertEquals(0, McmmoBonusRules.xpFor("vip_desconhecido"));
        assertEquals(0, McmmoBonusRules.xpFor(null));
    }

    @Test
    void upgradeDeltasAreCumulativeNotDuplicate() {
        // primeira ativação
        assertEquals(20_000, McmmoBonusRules.delta(0, 20_000));
        // Estelar -> Cósmico: só +20.000
        assertEquals(20_000, McmmoBonusRules.delta(20_000, 40_000));
        // Cósmico -> BigBang: só +40.000
        assertEquals(40_000, McmmoBonusRules.delta(40_000, 80_000));
        // Estelar -> BigBang direto: só +60.000
        assertEquals(60_000, McmmoBonusRules.delta(20_000, 80_000));
        // renovação / reativação / downgrade: nada
        assertEquals(0, McmmoBonusRules.delta(20_000, 20_000));
        assertEquals(0, McmmoBonusRules.delta(80_000, 20_000));
        assertEquals(0, McmmoBonusRules.delta(80_000, 80_000));
    }

    @Test
    void dailyKitMappingIsOneToOne() {
        assertEquals("vip_estelar", McmmoBonusRules.vipTierForDailyKit("diario_estelar"));
        assertEquals("vip_cosmico", McmmoBonusRules.vipTierForDailyKit("diario_cosmico"));
        assertEquals("vip_bigbang", McmmoBonusRules.vipTierForDailyKit("diario_bigbang"));
        assertEquals("diario_cosmico", McmmoBonusRules.dailyKitForVipTier("vip_cosmico"));
        assertEquals(3, McmmoBonusRules.DAILY_KIT_TIERS.size());
        assertEquals(3, McmmoBonusRules.DAILY_KIT_TO_TIER.size());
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
