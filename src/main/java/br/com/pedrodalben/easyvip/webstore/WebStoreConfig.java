package br.com.pedrodalben.easyvip.webstore;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

public final class WebStoreConfig {
    private static final Set<String> RESERVED = Set.of("help", "use", "activate", "confirm", "kit", "info",
            "time", "select", "variant", "reload", "createvip", "savevipactivation", "active", "config",
            "key", "package", "admin", "network");
    private static final java.util.List<String> SHOP_ACTIONS =
            java.util.List.of("comprar", "pagina", "email", "confirmar", "compras", "codigo", "ativar", "voltar",
                    "menu", "documentos", "revisao", "pagarpix", "pix", "fecharpix", "trocarpagamento");

    private volatile Map<String, String> shopCommands = defaultShopCommands();
    private volatile Map<String, String> shopMenus = Map.of();

    public void loadShopMenus(Object settings) {
        var menus = new LinkedHashMap<String, String>();
        if (settings != null) {
            if (!(settings instanceof Map<?, ?> values)) throw new IllegalArgumentException("webstore.toml: [shop_menus] inválido");
            for (var entry : values.entrySet()) {
                if (!(entry.getKey() instanceof String event) || !Set.of("catalog", "review").contains(event)
                        || !(entry.getValue() instanceof String command)
                        || (!command.isBlank() && br.com.pedrodalben.easyvip.util.CommandAllowlist.normalize(command) == null)) {
                    throw new IllegalArgumentException("webstore.toml: comando inválido em [shop_menus]: " + entry.getKey());
                }
                menus.put(event, command);
            }
        }
        shopMenus = Map.copyOf(menus);
    }

    public String shopMenu(String event) { return shopMenus.getOrDefault(event, ""); }

    public static Map<String, String> defaultShopCommands() {
        Map<String, String> defaults = new LinkedHashMap<>();
        SHOP_ACTIONS.forEach(action -> defaults.put(action, action));
        return defaults;
    }

    public void loadShopCommands(Object settings) {
        var commands = defaultShopCommands();
        if (settings != null) {
            if (!(settings instanceof Map<?, ?> values)) throw new IllegalArgumentException("webstore.toml: [shop_commands] inválido");
            for (var entry : values.entrySet()) {
                if (!(entry.getKey() instanceof String action) || !commands.containsKey(action)
                        || !(entry.getValue() instanceof String name) || !name.matches("[a-z][a-z0-9_-]{0,23}")
                        || RESERVED.contains(name) || (SHOP_ACTIONS.contains(name) && !action.equals(name))
                        || (commands.containsValue(name) && !name.equals(commands.get(action)))) {
                    throw new IllegalArgumentException("webstore.toml: nome inválido ou repetido em [shop_commands]: " + entry.getKey());
                }
                commands.put(action, name);
            }
        }
        shopCommands = Map.copyOf(commands);
    }

    public String shopCommand(String action) { return "/easyvip " + shopCommands.get(action); }

    public java.util.Collection<String> shopCommandNames() { return shopCommands.values(); }

    public String resolveShopCommand(String value) {
        String name = value.toLowerCase(Locale.ROOT);
        if (SHOP_ACTIONS.contains(name)) return name;
        for (var command : shopCommands.entrySet()) {
            if (command.getValue().equals(name)) return command.getKey();
        }
        return "";
    }

    public boolean enabled = false;
    public boolean shopEnabled = false;
    public boolean shopPixEnabled = true;
    public boolean shopLinkEnabled = true;
    public String apiUrl = "http://localhost:3000";
    public String apiToken = "";
    public String serverId = "";
    public boolean syncOnRegister = true;
    public boolean syncOnLogin = true;
    public boolean syncOnJoin = true;
    public boolean syncOnNickChange = true;
    public int retryMaxAttempts = 3;
    public int retryDelaySeconds = 5;

    public String challengesEndpoint() {
        return apiUrl + "/api/v1/minecraft/challenges";
    }

    public String playersSyncEndpoint() {
        return apiUrl + "/api/v1/minecraft/players/sync";
    }

    public String fulfillmentClaimEndpoint() {
        return apiUrl + "/api/v1/minecraft/fulfillments/claim";
    }

    public String fulfillmentCompleteEndpoint(String fulfillmentId) {
        return apiUrl + "/api/v1/minecraft/fulfillments/" + fulfillmentId + "/complete";
    }

    public String fulfillmentFailEndpoint(String fulfillmentId) {
        return apiUrl + "/api/v1/minecraft/fulfillments/" + fulfillmentId + "/fail";
    }
}
