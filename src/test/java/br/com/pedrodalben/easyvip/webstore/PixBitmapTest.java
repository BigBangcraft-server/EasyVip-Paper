package br.com.pedrodalben.easyvip.webstore;

import org.junit.jupiter.api.Test;
import java.util.Base64;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;

class PixBitmapTest {
    @Test void decodesSignedBitmapRowMajorAndRejectsInvalidSizes() {
        byte[] packed = new byte[2048];
        packed[0] = (byte) 129;
        packed[16] = (byte) 128;
        byte[] colors = PixBitmap.colors(Base64.getEncoder().encodeToString(packed));
        assertEquals(16384, colors.length);
        assertEquals(119, colors[0]);
        assertEquals(34, colors[1]);
        assertEquals(119, colors[7]);
        assertEquals(119, colors[128]);
        assertThrows(IllegalArgumentException.class, () -> PixBitmap.colors("abc"));
        assertThrows(IllegalArgumentException.class, () -> PixBitmap.colors("a".repeat(2732)));
    }

    @Test void exposesConfigurablePaymentActionsAndPrivateMessages() {
        var config = new WebStoreConfig();
        config.loadShopCommands(Map.of("pagarpix", "lerqr", "trocarpagamento", "trocar"));
        assertEquals("pagarpix", config.resolveShopCommand("lerqr"));
        assertEquals("/easyvip trocar", config.shopCommand("trocarpagamento"));
        assertTrue(ShopMessages.message("pix_display", "price", "R$ 14", "order", "BBS-11", "deadline", "18h").contains("BBS-11"));
    }
}
