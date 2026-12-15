package br.com.pedrodalben.easyvip.command;

import br.com.pedrodalben.easyvip.webstore.ShopService;
import br.com.pedrodalben.easyvip.service.KeyService;
import br.com.pedrodalben.easyvip.service.VipService;
import br.com.pedrodalben.easyvip.paper.EasyVipPaperPlugin;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import br.com.pedrodalben.easyvip.action.ActionExecutor;
import java.util.UUID;

import static br.com.pedrodalben.easyvip.webstore.ShopMessages.message;

public final class ShopCommands {
    private ShopCommands() {}

    public static void clearMaps() { PrivatePixMap.clear(); }
    public static void hideMap(Player player) { PrivatePixMap.close(player, null); }


    public static String authentication(Player player) {
        if (player == null || !player.isOnline() || Bukkit.getServer() == null) return null;
        if (Bukkit.getOnlineMode()) return "official";
        // BungeeGuard authenticates the proxy; its login gateway controls access to this backend.
        if (Bukkit.getServer().spigot().getConfig().getBoolean("settings.bungeecord")
                && Bukkit.getPluginManager().isPluginEnabled("BungeeGuard")) return "proxy";
        try {
            Class<?> api = Class.forName("org.geysermc.floodgate.api.FloodgateApi");
            Object instance = api.getMethod("getInstance").invoke(null);
            if (Boolean.TRUE.equals(api.getMethod("isFloodgatePlayer", UUID.class).invoke(instance, player.getUniqueId()))) return "proxy";
        } catch (ReflectiveOperationException ignored) { }
        try {
            Class<?> type = Class.forName("io.papermc.paper.configuration.GlobalConfiguration");
            Object configuration = type.getMethod("get").invoke(null);
            Object proxies = type.getField("proxies").get(configuration);
            Object velocity = proxies.getClass().getField("velocity").get(proxies);
            if (velocity.getClass().getField("enabled").getBoolean(velocity) && velocity.getClass().getField("onlineMode").getBoolean(velocity)) return "proxy";
        } catch (ReflectiveOperationException ignored) { }
        return null;
    }

    public static boolean execute(Player player, String... args) { return ShopService.command(audience(player), args); }

    public static void observe(Player player) {
        var plugin = EasyVipPaperPlugin.getInstance();
        if (plugin != null) VipService.runOnServerAsync(plugin, player, () -> {
            var audience = audience(player);
            if (audience.authMethod() != null) {
                br.com.pedrodalben.easyvip.webstore.PaidVipActivation.deliver(plugin, player);
                ShopService.observe(audience);
            }
            return null;
        });
    }

    private static ShopService.Audience audience(Player player) {
        String auth = authentication(player);
        UUID uuid = player.getUniqueId(); String name = player.getName();
        return new ShopService.Audience() {
            public UUID uuid() { return uuid; }
            public String name() { return name; }
            public String authMethod() { return auth; }
            private void onPlayer(Runnable task) {
                var plugin = EasyVipPaperPlugin.getInstance();
                if (plugin == null) return;
                VipService.runOnServerAsync(plugin, player, () -> {
                    if (player.isOnline() && (auth == null || authentication(player) != null)) task.run();
                    return null;
                });
            }
            public void closeMap(String order) { onPlayer(() -> PrivatePixMap.close(player, order)); }
            public void map(String order, byte[] colors, long expires, String info) {
                onPlayer(() -> {
                    if (PrivatePixMap.open(player, order, colors, expires)) {
                        send(info, "run", br.com.pedrodalben.easyvip.config.EasyVipConfig.webstore.shopCommand("fecharpix"));
                    } else {
                        send(message("pix_display_failed"), "run", br.com.pedrodalben.easyvip.config.EasyVipConfig.webstore.shopCommand("compras"));
                    }
                });
            }
            public void send(String text, String action, String value) {
                onPlayer(() -> {
                    Component message = Component.text(message("prefix") + text);
                    if (action != null) {
                        ClickEvent click = switch (action) {
                            case "open" -> ClickEvent.openUrl(value);
                            case "copy" -> ClickEvent.copyToClipboard(value);
                            case "suggest" -> ClickEvent.suggestCommand(value);
                            default -> ClickEvent.runCommand(value);
                        };
                        message = message.clickEvent(click);
                    }
                    player.sendMessage(message);
                });
            }
            public void openMenu(String configured, Runnable fallback) {
                onPlayer(() -> {
                    String command = ActionExecutor.sanitizeCommand(configured.replace("%player%", name));
                    if (command == null || !name.matches("[.a-zA-Z0-9_-]{1,32}")
                            || !ActionExecutor.isCommandAllowed(command)) {
                        fallback.run();
                        return;
                    }
                    try {
                        if (!Bukkit.dispatchCommand(Bukkit.getConsoleSender(), command)) fallback.run();
                    } catch (RuntimeException error) {
                        fallback.run();
                    }
                });
            }
            public void activate(String code) {
                onPlayer(() -> {
                    if (authentication(player) == null) return;
                    KeyService.redeemKeyAsync(EasyVipPaperPlugin.getInstance(), player, code, false)
                        .whenComplete((result, error) -> send(error != null ? message("activation_review") : result == KeyService.RedeemResult.CONFIRMATION_REQUIRED ? message("activation_confirm") : result == KeyService.RedeemResult.SUCCESS ? message("activation_success") : message("activation_failed", "result", result), null, null));
                });
            }
        };
    }
}
