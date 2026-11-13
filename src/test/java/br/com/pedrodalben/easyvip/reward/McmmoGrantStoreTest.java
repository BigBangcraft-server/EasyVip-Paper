package br.com.pedrodalben.easyvip.reward;

import java.nio.file.Path;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Idempotência do histórico de mcMMO no modo JSON (mesma semântica do SQL). */
class McmmoGrantStoreTest {

    @TempDir
    Path dir;

    @BeforeEach
    void setup() {
        McmmoGrantStore.resetForTests(dir);
    }

    @Test
    void reserveCompleteIsIdempotent() {
        UUID uuid = UUID.randomUUID();
        assertEquals(McmmoGrantStore.Reservation.RESERVED,
                McmmoGrantStore.reserve(uuid, "Mining", 20_000, "vip_estelar", "test"));
        McmmoGrantStore.complete(uuid, "Mining", 20_000, 20_000, false, null);

        assertEquals(20_000, McmmoGrantStore.appliedXp(uuid, "Mining"));
        assertEquals(McmmoGrantStore.Reservation.ALREADY_GRANTED,
                McmmoGrantStore.reserve(uuid, "Mining", 20_000, "vip_estelar", "test"));
        assertEquals(20_000, McmmoGrantStore.appliedXp(uuid, "Mining"));
    }

    @Test
    void upgradeReservesOnlyTheNewTarget() {
        UUID uuid = UUID.randomUUID();
        McmmoGrantStore.reserve(uuid, "Mining", 20_000, "vip_estelar", "test");
        McmmoGrantStore.complete(uuid, "Mining", 20_000, 20_000, true, null);

        assertEquals(McmmoGrantStore.Reservation.RESERVED,
                McmmoGrantStore.reserve(uuid, "Mining", 40_000, "vip_cosmico", "test"));
        McmmoGrantStore.complete(uuid, "Mining", 40_000, 40_000, true, null);
        assertEquals(40_000, McmmoGrantStore.appliedXp(uuid, "Mining"));
    }

    @Test
    void failedAttemptCanBeRetriedButPendingBlocks() {
        UUID uuid = UUID.randomUUID();
        assertEquals(McmmoGrantStore.Reservation.RESERVED,
                McmmoGrantStore.reserve(uuid, "Fishing", 20_000, "vip_estelar", "test"));
        McmmoGrantStore.fail(uuid, "Fishing", 20_000, 0, "perfil indisponível");
        assertFalse(McmmoGrantStore.hasUnresolved(uuid));

        assertEquals(McmmoGrantStore.Reservation.RESERVED,
                McmmoGrantStore.reserve(uuid, "Fishing", 20_000, "vip_estelar", "retry"));
        // simula crash: linha continua PENDING
        assertTrue(McmmoGrantStore.hasUnresolved(uuid));
        assertEquals(McmmoGrantStore.Reservation.BLOCKED_UNRESOLVED,
                McmmoGrantStore.reserve(uuid, "Fishing", 40_000, "vip_cosmico", "test"));
    }

    @Test
    void ambiguousRequiresManualResolution() {
        UUID uuid = UUID.randomUUID();
        McmmoGrantStore.reserve(uuid, "Herbalism", 20_000, "vip_estelar", "test");
        McmmoGrantStore.markAmbiguous(uuid, "Herbalism", 20_000, 20_000, "sem verificação");
        assertTrue(McmmoGrantStore.hasUnresolved(uuid));

        assertEquals(0, McmmoGrantStore.appliedXp(uuid, "Herbalism"));
        assertEquals(1, McmmoGrantStore.resolve(uuid, "Herbalism", true, "tester"));
        assertFalse(McmmoGrantStore.hasUnresolved(uuid));
        assertEquals(20_000, McmmoGrantStore.appliedXp(uuid, "Herbalism"));
    }

    @Test
    void higherTargetSupersedesFailedLowerAttempt() {
        UUID uuid = UUID.randomUUID();
        McmmoGrantStore.reserve(uuid, "Mining", 20_000, "vip_estelar", "test");
        McmmoGrantStore.fail(uuid, "Mining", 20_000, 0, "perfil indisponível");
        McmmoGrantStore.reserve(uuid, "Mining", 80_000, "vip_bigbang", "test");
        McmmoGrantStore.complete(uuid, "Mining", 80_000, 80_000, true, null);

        assertEquals(80_000, McmmoGrantStore.appliedXp(uuid, "Mining"));
        assertFalse(McmmoGrantStore.hasUnresolved(uuid));
    }

    @Test
    void appliedTotalsArePerPlayer() {
        UUID a = UUID.randomUUID();
        UUID b = UUID.randomUUID();
        McmmoGrantStore.reserve(a, "Mining", 20_000, "vip_estelar", "test");
        McmmoGrantStore.complete(a, "Mining", 20_000, 20_000, true, null);

        assertEquals(20_000, McmmoGrantStore.appliedXp(a, "Mining"));
        assertEquals(0, McmmoGrantStore.appliedXp(b, "Mining"));
        assertTrue(McmmoGrantStore.appliedXp(b).isEmpty());
    }
}
