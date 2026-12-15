package br.com.pedrodalben.easyvip.webstore;

import java.util.Base64;

/** Decode the signed Store bitmap. No payment string, file or image decoder on the server. */
public final class PixBitmap {
    private PixBitmap() {}
    public static final int MAP_ID = 0x7ffffe42;
    public static byte[] colors(String encoded) {
        if (encoded == null || encoded.length() != 2732) throw new IllegalArgumentException("pix_map_size");
        byte[] packed = Base64.getDecoder().decode(encoded);
        if (packed.length != 2048) throw new IllegalArgumentException("pix_map_size");
        byte[] colors = new byte[128 * 128];
        for (int i = 0; i < colors.length; i++) {
            colors[i] = (byte) ((packed[i / 8] & (128 >>> (i % 8))) == 0 ? 34 : 119);
        }
        return colors;
    }
}
