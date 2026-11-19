package br.com.pedrodalben.easyvip.reward;

import java.nio.file.Path;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Cooldown compartilhado de 24h dos kits diários (modo JSON). */
class DailyKitLedgerTest {

    @TempDir
    Path dir;

    @BeforeEach
    void setup() {
        br.com.pedrodalben.easyvip.config.EasyVipConfig.tiers.defaults.dailyCooldownSeconds = 86_400;
        DailyKitLedger.resetForTests(dir);
        DailyKitLedger.clearCacheForTests();
    }

    @Test
    void firstClaimIsAvailableImmediately() {
        UUID uuid = UUID.randomUUID();
        assertTrue(DailyKitLedger.isReady(uuid));
        assertEquals(DailyKitLedger.Reservation.RESERVED,
                DailyKitLedger.reserve(uuid, "vip_estelar", "claim-1"));
        assertFalse(DailyKitLedger.isReady(uuid));
    }

    @Test
    void cooldownIsSharedBetweenAllDailyKits() {
        UUID uuid = UUID.randomUUID();
        assertEquals(DailyKitLedger.Reservation.RESERVED,
                DailyKitLedger.reserve(uuid, "vip_estelar", "claim-1"));
        assertEquals(DailyKitLedger.Reservation.COOLDOWN,
                DailyKitLedger.reserve(uuid, "vip_cosmico", "claim-2"));
        assertEquals(DailyKitLedger.Reservation.COOLDOWN,
                DailyKitLedger.reserve(uuid, "vip_bigbang", "claim-3"));
    }

    @Test
    void upgradeDoesNotResetTheClock() {
        UUID uuid = UUID.randomUUID();
        DailyKitLedger.reserve(uuid, "vip_estelar", "claim-1");
        long next = DailyKitLedger.nextClaimAt(uuid);
        assertTrue(next > System.currentTimeMillis());
        // upgrade/renewal não tocam no ledger; a próxima tentativa continua bloqueada
        assertEquals(DailyKitLedger.Reservation.COOLDOWN,
                DailyKitLedger.reserve(uuid, "vip_bigbang", "claim-2"));
        assertEquals(next, DailyKitLedger.nextClaimAt(uuid));
    }

    @Test
    void cooldownExpiresAfterTwentyFourHours() {
        UUID uuid = UUID.randomUUID();
        DailyKitLedger.putForTests(uuid,
                System.currentTimeMillis() - McmmoBonusRules.dailyCooldownMillis() + 60_000L,
                "vip_cosmico", "old");
        assertFalse(DailyKitLedger.isReady(uuid));

        DailyKitLedger.putForTests(uuid,
                System.currentTimeMillis() - McmmoBonusRules.dailyCooldownMillis() - 1_000L,
                "vip_cosmico", "old");
        assertTrue(DailyKitLedger.isReady(uuid));
        assertEquals(DailyKitLedger.Reservation.RESERVED,
                DailyKitLedger.reserve(uuid, "vip_bigbang", "new"));
    }

    @Test
    void adminResetReleasesTheClaim() {
        UUID uuid = UUID.randomUUID();
        DailyKitLedger.reserve(uuid, "vip_estelar", "claim-1");
        assertFalse(DailyKitLedger.isReady(uuid));
        assertTrue(DailyKitLedger.reset(uuid));
        assertTrue(DailyKitLedger.isReady(uuid));
        assertEquals(DailyKitLedger.Reservation.RESERVED,
                DailyKitLedger.reserve(uuid, "vip_cosmico", "claim-2"));
    }

    @Test
    void claimsArePerPlayer() {
        UUID a = UUID.randomUUID();
        UUID b = UUID.randomUUID();
        DailyKitLedger.reserve(a, "vip_estelar", "claim-a");
        assertFalse(DailyKitLedger.isReady(a));
        assertTrue(DailyKitLedger.isReady(b));
    }
}
