package br.com.pedrodalben.easyvip.service;

import br.com.pedrodalben.easyvip.config.EasyVipConfig;
import br.com.pedrodalben.easyvip.model.KeyRecord;
import br.com.pedrodalben.easyvip.persistence.PersistenceManager;
import br.com.pedrodalben.easyvip.webstore.ShopLedger;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.MockedStatic;

import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class KeyConfirmationTest {
    @TempDir Path tempDir;
    private Player player;
    private boolean originalConfirm;

    @BeforeEach void setUp() {
        EasyVipConfig.initialize(tempDir);
        PersistenceManager.initialize(tempDir);
        originalConfirm = EasyVipConfig.common.confirmBeforeUse;
        EasyVipConfig.common.confirmBeforeUse = true;
        player = mock(Player.class);
        when(player.getUniqueId()).thenReturn(UUID.randomUUID());
        when(player.getName()).thenReturn("SyntheticPlayer");
    }

    @AfterEach void tearDown() {
        EasyVipConfig.common.confirmBeforeUse = originalConfirm;
        PersistenceManager.shutdown();
    }

    @Test void unknownCodeIsRejectedBeforeSynchronousConfirmation() {
        assertEquals(KeyService.RedeemResult.INVALID_KEY, KeyService.redeemKey(player, "UNKNOWN", false));
        assertEquals(KeyService.RedeemResult.INVALID_KEY, KeyService.confirmPending(player));
    }

    @Test void asyncConfirmationChecksOwnershipAndDoesNotConsumeAValidKey() {
        var record = new KeyRecord();
        record.setCode("SYNTHETIC-PERSONAL");
        record.setType("vip");
        record.setTierId("vip_estelar");
        record.setDuration("30d");
        record.setMaxUses(1);
        record.setBoundPlayerUuid(UUID.randomUUID());
        PersistenceManager.putKey(record);
        Plugin plugin = mock(Plugin.class);

        assertEquals(KeyService.RedeemResult.BOUND_TO_OTHER,
                KeyService.redeemKeyAsync(plugin, player, record.getCode(), false).toCompletableFuture().join());
        record.setBoundPlayerUuid(player.getUniqueId());
        PersistenceManager.putKey(record);
        assertEquals(KeyService.RedeemResult.CONFIRMATION_REQUIRED,
                KeyService.redeemKeyAsync(plugin, player, record.getCode(), false).toCompletableFuture().join());
        assertEquals(0, PersistenceManager.getKey(record.getCode()).getUsedCount());
    }

    @Test void sqlEntryPointAlsoRejectsUnknownCodesBeforeConfirmation() {
        try (MockedStatic<PersistenceManager> persistence = mockStatic(PersistenceManager.class)) {
            persistence.when(PersistenceManager::isSqlMode).thenReturn(true);
            persistence.when(() -> PersistenceManager.executeAsync(any())).thenAnswer(invocation -> {
                Supplier<?> operation = invocation.getArgument(0);
                return CompletableFuture.completedFuture(operation.get());
            });

            assertEquals(KeyService.RedeemResult.INVALID_KEY,
                    KeyService.redeemKeyAsync(mock(Plugin.class), player, "UNKNOWN", false).toCompletableFuture().join());
        }
    }

    @Test void revokedShopCodeDoesNotCreateAConfirmation() {
        var record = new KeyRecord();
        record.setCode("SYNTHETIC-REVOKED");
        record.setType("vip");
        record.setMaxUses(1);
        record.setBoundPlayerUuid(player.getUniqueId());
        try (MockedStatic<PersistenceManager> persistence = mockStatic(PersistenceManager.class);
             MockedStatic<ShopLedger> ledger = mockStatic(ShopLedger.class)) {
            persistence.when(PersistenceManager::isSqlMode).thenReturn(true);
            persistence.when(() -> PersistenceManager.getKey(record.getCode())).thenReturn(record);
            persistence.when(() -> PersistenceManager.executeAsync(any())).thenAnswer(invocation -> {
                Supplier<?> operation = invocation.getArgument(0);
                return CompletableFuture.completedFuture(operation.get());
            });
            ledger.when(() -> ShopLedger.allowsConfirmation(record.getCode(), player.getUniqueId())).thenReturn(false);

            assertEquals(KeyService.RedeemResult.INVALID_KEY,
                    KeyService.redeemKeyAsync(mock(Plugin.class), player, record.getCode(), false).toCompletableFuture().join());
            assertEquals(KeyService.RedeemResult.INVALID_KEY, KeyService.confirmPending(player));
        }
    }
}
