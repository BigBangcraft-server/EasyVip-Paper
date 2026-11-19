package br.com.pedrodalben.easyvip.webstore;

import br.com.pedrodalben.easyvip.config.EasyVipConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Map;
import com.google.gson.JsonObject;

import static org.junit.jupiter.api.Assertions.*;

class ShopConfigurationTest {
    @TempDir Path directory;

    @Test void overridesMessagesOnReloadAndKeepsDefaultsForMissingEntries() throws Exception {
        try {
            Files.writeString(directory.resolve("shop_messages.yml"), "email_sent: 'Seu código chegou!'\nstatus:\n  expired: 'Sem pagamento'\n");
            ShopMessages.load(directory);
            assertEquals("Seu código chegou!", ShopMessages.message("email_sent"));
            assertEquals("Sem pagamento", ShopMessages.message("status.expired"));
            assertEquals("BBS-TEST: Sem pagamento.", ShopMessages.message("order_status",
                    "order", "BBS-TEST", "status", ShopMessages.message("status.expired")));
        } finally {
            ShopMessages.load(Files.createDirectory(directory.resolve("defaults")));
        }
    }

    @Test void recognizesConfiguredEmailAliasInProtectiveLogFilter() {
        var configuration = EasyVipConfig.webstore;
        try {
            configuration.loadShopCommands(Map.of("email", "contato"));
            assertEquals("/easyvip contato", configuration.shopCommand("email"));
            assertEquals("email", configuration.resolveShopCommand("email"));
            assertTrue(SensitiveCommandLogFilter.sensitive("Player issued server command: /easyvip:easyvip contato a@example.invalid"));
            assertFalse(SensitiveCommandLogFilter.sensitive("Player used /easyvip compras"));
            assertThrows(IllegalArgumentException.class, () -> configuration.loadShopCommands(Map.of("comprar", "confirm")));
            assertThrows(IllegalArgumentException.class, () -> configuration.loadShopCommands(Map.of("comprar", "loja", "compras", "loja")));
        } finally {
            configuration.loadShopCommands(null);
        }
    }

    @Test void hidesStalePaymentLinksAtTheExactDeadline() {
        var purchase = new JsonObject();
        var deadline = Instant.parse("2026-11-17T21:00:00-03:00");
        purchase.addProperty("expires_at", "2026-11-17T21:00:00-03:00");
        assertTrue(ShopService.withinPaymentDeadline(purchase, deadline.minusMillis(1)));
        assertFalse(ShopService.withinPaymentDeadline(purchase, deadline));
        purchase.remove("expires_at");
        assertFalse(ShopService.withinPaymentDeadline(purchase, deadline));
    }
}
