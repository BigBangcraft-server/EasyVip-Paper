package br.com.pedrodalben.easyvip.command;

import br.com.pedrodalben.easyvip.paper.EasyVipPaperPlugin;
import br.com.pedrodalben.easyvip.webstore.PixBitmap;
import org.bukkit.GameMode;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.MapMeta;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/** Paper 26.3. A client-side map and inventory projection, never a real map in the world. */
final class PrivatePixMap {
    private record View(Player player, int slot, String order, long until) {}
    private static final Map<UUID, View> OPEN = new ConcurrentHashMap<>();

    private PrivatePixMap() {}

    static boolean open(Player player, String order, byte[] colors, long expires) {
        close(player, null);
        View view = new View(player, player.getInventory().getHeldItemSlot(), order, expires);
        if (!valid(view)) return false;
        try {
            var map = new ItemStack(Material.FILLED_MAP);
            var meta = (MapMeta) map.getItemMeta();
            meta.setMapId(PixBitmap.MAP_ID);
            map.setItemMeta(meta);
            Object filled = Packets.slot(view.slot, map);
            Object empty = Packets.slot(40, new ItemStack(Material.AIR));
            OPEN.put(player.getUniqueId(), view);
            Packets.send(player, Packets.map(colors));
            Packets.send(player, filled);
            Packets.send(player, empty);
            player.getScheduler().runAtFixedRate(EasyVipPaperPlugin.getInstance(), task -> {
                if (OPEN.get(player.getUniqueId()) != view) task.cancel();
                else if (!valid(view)) { close(player, null); task.cancel(); }
            }, () -> OPEN.remove(player.getUniqueId(), view), 1, 1);
            return true;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError error) {
            close(player, null);
            return false;
        }
    }

    private static boolean valid(View v) {
        Player p = v.player;
        return p.isOnline() && !p.isDead() && !p.isSneaking() && p.getGameMode() != GameMode.CREATIVE
            && p.getGameMode() != GameMode.SPECTATOR && p.getInventory().getHeldItemSlot() == v.slot
            && System.currentTimeMillis() < v.until && p.getOpenInventory().getType() == org.bukkit.event.inventory.InventoryType.CRAFTING;
    }

    static void close(Player player, String order) {
        View view = OPEN.get(player.getUniqueId());
        if (view == null || view.player != player || order != null && !order.equals(view.order)) return;
        if (!OPEN.remove(player.getUniqueId(), view) || !player.isOnline()) return;
        try { Packets.send(player, Packets.map(new byte[16384])); }
        catch (ReflectiveOperationException | RuntimeException | LinkageError ignored) { }
        player.updateInventory();
    }

    static void clear() {
        for (View view : List.copyOf(OPEN.values())) close(view.player, null);
    }

    // Mojang-mapped packets are isolated here. Missing support disables only the display.
    private static final class Packets {
        private static final String GAME = "net.minecraft.network.protocol.game.";
        private static final String MAPS = "net.minecraft.world.level.saveddata.maps.";

        static Object slot(int index, ItemStack stack) throws ReflectiveOperationException {
            Object nms = Class.forName("org.bukkit.craftbukkit.inventory.CraftItemStack")
                .getMethod("asNMSCopy", ItemStack.class).invoke(null, stack);
            return Class.forName(GAME + "ClientboundSetPlayerInventoryPacket")
                .getConstructor(int.class, Class.forName("net.minecraft.world.item.ItemStack")).newInstance(index, nms);
        }

        static Object map(byte[] colors) throws ReflectiveOperationException {
            Class<?> id = Class.forName(MAPS + "MapId");
            Class<?> patch = Class.forName(MAPS + "MapItemSavedData$MapPatch");
            Object pixels = patch.getConstructor(int.class, int.class, int.class, int.class, byte[].class)
                .newInstance(0, 0, 128, 128, colors);
            return Class.forName(GAME + "ClientboundMapItemDataPacket")
                .getConstructor(id, byte.class, boolean.class, Collection.class, patch)
                .newInstance(id.getConstructor(int.class).newInstance(PixBitmap.MAP_ID), (byte) 0, true, List.of(), pixels);
        }

        static void send(Player player, Object packet) throws ReflectiveOperationException {
            Object handle = player.getClass().getMethod("getHandle").invoke(player);
            Object connection = handle.getClass().getField("connection").get(handle);
            connection.getClass().getMethod("send", Class.forName("net.minecraft.network.protocol.Packet")).invoke(connection, packet);
        }
    }
}
