package br.com.pedrodalben.easyvip.webstore;

import br.com.pedrodalben.easyvip.config.EasyVipConfig;

import static br.com.pedrodalben.easyvip.webstore.ShopMessages.message;
import br.com.pedrodalben.easyvip.persistence.PersistenceManager;
import br.com.pedrodalben.easyvip.persistence.SqlDatabaseManager;
import com.google.gson.*;
import java.math.BigDecimal;
import java.net.URI;
import java.text.NumberFormat;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.*;
import java.util.concurrent.*;

public final class ShopService {
    public interface Audience {
        UUID uuid();
        String name();
        String authMethod();
        void send(String text, String action, String value);
        void activate(String code);
        default void map(String order, byte[] colors, long expires, String info) {}
        default void closeMap(String order) {}
        default void openMenu(String command, Runnable fallback) { fallback.run(); }
    }

    private static final Map<UUID, UUID> MAP_REQUESTS = new ConcurrentHashMap<>();
    private static final Map<UUID, Session> SESSIONS = new ConcurrentHashMap<>();
    private static final Map<UUID, Audience> PLAYERS = new ConcurrentHashMap<>();
    private static final Map<String, String> NOTIFICATIONS = new ConcurrentHashMap<>();
    private static ScheduledExecutorService worker;
    private static volatile long retryAt;
    private static int failures;
    private static Runnable discovery = () -> {};
    private static boolean privateCommandLogging;
    private static volatile java.util.concurrent.atomic.AtomicInteger QUEUED = new java.util.concurrent.atomic.AtomicInteger();
    private static final Map<UUID, Long> COMMAND_TIMES = new ConcurrentHashMap<>();

    static final class ShopException extends Exception {
        final String code;
        ShopException(String code, String message) { super(message); this.code = code; }
    }

    private ShopService() {}

    private static final class Session {
        volatile JsonObject catalog;
        final boolean useMenus;
        volatile UUID reviewId;
        final long expires = System.currentTimeMillis() + 600_000;
        volatile String sku;
        volatile String email;
        String requestId;
        String replaceAttempt;
        volatile boolean submitted;
        Session(boolean useMenus) { this.useMenus = useMenus; }

        boolean waitingForChatEmail() { return useMenus && sku != null && email == null && !submitted; }
    }

    public static synchronized void start(Runnable findPlayers) {
        stop();
        discovery = findPlayers;
        privateCommandLogging = SensitiveCommandLogFilter.install();
        if (!PersistenceManager.isSqlMode() || !WebStoreFulfillmentService.isConfigured()) return;
        QUEUED = new java.util.concurrent.atomic.AtomicInteger();
        worker = Executors.newScheduledThreadPool(2, task -> {
            Thread thread = new Thread(task, "EasyVip-Shop"); thread.setDaemon(true); return thread;
        });
        worker.scheduleWithFixedDelay(ShopService::poll, 1, 15, TimeUnit.SECONDS);
    }

    public static synchronized void reload() { start(discovery); }

    public static synchronized void stop() {
        if (worker != null) {
            worker.shutdownNow();
            try { worker.awaitTermination(2, TimeUnit.SECONDS); }
            catch (InterruptedException error) { Thread.currentThread().interrupt(); }
        }
        SensitiveCommandLogFilter.remove();
        worker = null; MAP_REQUESTS.clear(); SESSIONS.clear(); PLAYERS.clear(); NOTIFICATIONS.clear(); retryAt = 0; failures = 0;
    }

    public static void observe(Audience player) {
        if (player.authMethod() == null) return;
        if (PLAYERS.putIfAbsent(player.uuid(), player) != null) return;
        execute(player, () -> {
            var local = ShopLedger.requests(player.uuid(), 20);
            if (local.isEmpty()) return;
            // Refresh before the first notification. Reconnecting is never an
            // instruction to reopen the map or to reveal a code in chat.
            try {
                var purchases = request("purchases/query", identity(player)).getAsJsonArray("purchases");
                for (var value : purchases) {
                    var current = value.getAsJsonObject();
                    if (!player.uuid().toString().equals(text(current, "minecraft_uuid"))
                            || !EasyVipConfig.fulfillment.serverId.equals(text(current, "server_id"))) continue;
                    ShopLedger.update(current);
                    if ("pending_payment".equals(text(current, "status"))) notifyChange(player, current);
                }
                local = ShopLedger.requests(player.uuid(), 20);
            } catch (Exception offline) { /* previously issued keys remain available */ }
            boolean available = local.stream().anyMatch(entry -> entry.has("purchase") && ready(entry.getAsJsonObject("purchase")) && "ready".equals(ShopLedger.state(player.uuid(), text(entry.getAsJsonObject("purchase"), "order_number"))));
            if (available) player.send(message("available"), "run", cmd("compras"));
        });
    }

    public static void forget(UUID uuid) {
        MAP_REQUESTS.remove(uuid); PLAYERS.remove(uuid); SESSIONS.remove(uuid); COMMAND_TIMES.remove(uuid);
        PaidVipActivation.forget(uuid);
    }

    public static boolean command(Audience player, String[] args) {
        if (player.authMethod() == null) { player.send(message("authentication"), null, null); return true; }
        String action = args.length == 0 ? "" : EasyVipConfig.webstore.resolveShopCommand(args[0]);
        if ("fecharpix".equals(action)) {
            MAP_REQUESTS.remove(player.uuid());
            player.closeMap(null);
            player.send(message("pix_closed"), "run", cmd("compras"));
            return true;
        }
        long now = System.currentTimeMillis();
        Long previous = COMMAND_TIMES.put(player.uuid(), now);
        if (previous != null && now - previous < 750) { player.send(message("throttle"), null, null); return true; }
        PLAYERS.put(player.uuid(), player);
        String sub = args.length == 0 ? "comprar" : EasyVipConfig.webstore.resolveShopCommand(args[0]);
        if (Set.of("comprar", "menu", "voltar").contains(sub)) MAP_REQUESTS.remove(player.uuid());
        boolean newSale = Set.of("comprar", "pagina", "email", "confirmar", "pagarpix", "trocarpagamento", "voltar", "menu", "documentos", "revisao").contains(sub);
        if (newSale && !EasyVipConfig.webstore.shopEnabled) {
            player.send(message("disabled"), null, null); return true;
        }
        if (newSale && !privateCommandLogging) {
            player.send(message("privacy_unavailable"), null, null); return true;
        }
        switch (sub) {
            case "comprar", "voltar", "menu" -> {
                Session session = new Session(sub.equals("menu"));
                SESSIONS.put(player.uuid(), session);
                execute(player, () -> {
                    JsonObject catalog = request("catalog", identity(player));
                    if (SESSIONS.get(player.uuid()) != session) return;
                    session.catalog = catalog;
                    if (!sub.equals("voltar") && args.length > 1) choose(player, session, catalog, args[1]);
                    if (session.sku == null) {
                        openMenu(player, session, "catalog", () -> menu(player, session, 0));
                    }
                });
            }
            case "pagina" -> {
                Session session = session(player);
                if (session != null) {
                    int page;
                    try { page = args.length > 1 ? Integer.parseInt(args[1]) : 0; } catch (NumberFormatException error) { page = 0; }
                    menu(player, session, page);
                }
            }
            case "email" -> {
                Session session = session(player);
                if (session == null || session.sku == null) { player.send(message("choose_first"), "run", cmd("comprar")); return true; }
                if (session.submitted) { player.send(message("already_submitted"), "run", cmd("compras")); return true; }
                if (args.length != 2 || !validEmail(args[1])) { player.send(message("email_usage", "command", cmd("email")), "suggest", cmd("email") + " "); return true; }
                acceptEmail(player, session, args[1]);
            }
            case "documentos", "revisao" -> {
                Session session = session(player);
                if (session == null) return true;
                if (session.reviewId == null || session.email == null || session.submitted) {
                    player.send(message("review_required"), null, null);
                    return true;
                }
                if (sub.equals("revisao")) {
                    openMenu(player, session, "review", () -> review(player, session));
                } else {
                    legalDocuments(player, session);
                    player.send(message("return_to_review"), "run", cmd("revisao"));
                }
            }
            case "pix" -> {
                if (args.length != 2 || !isId(args[1])) { player.send(message("pix_display_failed"), "run", cmd("compras")); return true; }
                UUID intent = beginMap(player);
                execute(player, () -> openMap(player, args[1], intent));
            }
            case "trocarpagamento" -> {
                if (args.length != 2 || !isId(args[1])) { player.send(message("payment_unavailable"), null, null); return true; }
                UUID intent = beginMap(player);
                player.closeMap(null);
                execute(player, () -> {
                    JsonObject body = identity(player);
                    body.addProperty("attempt_id", args[1]);
                    JsonObject response = request("switch", body);
                    if (!player.uuid().toString().equals(text(response, "minecraft_uuid"))) return;
                    if (flag(response, "renewal_required")) {
                        if (!MAP_REQUESTS.remove(player.uuid(), intent)) return;
                        Session draft = new Session(true);
                        draft.catalog = request("catalog", identity(player));
                        draft.replaceAttempt = args[1];
                        SESSIONS.put(player.uuid(), draft);
                        player.send(message("renew_pix"), null, null);
                        choose(player, draft, draft.catalog, text(response, "sku"));
                    } else {
                        show(player, response);
                        if ("link".equals(text(response, "channel"))) awaitPix(player, text(response, "request_id"), intent);
                        else MAP_REQUESTS.remove(player.uuid(), intent);
                    }
                });
            }
            case "confirmar", "pagarpix" -> {
                Session session = session(player);
                if (session == null || session.email == null || session.sku == null) { player.send(message("review_required"), null, null); return true; }
                boolean pix = "pagarpix".equals(sub);
                if ((pix && args.length != 2) || !enabled(session, pix ? "pix" : "link")) {
                    player.send(message("payment_unavailable"), "run", cmd("revisao")); return true;
                }
                if (args.length > 1 && !args[1].equals(String.valueOf(session.reviewId))) {
                    player.send(message("stale_confirmation"), null, null);
                    return true;
                }
                synchronized (session) {
                    if (session.submitted) { player.send(message("processing"), "run", cmd("compras")); return true; }
                    session.submitted = true; session.requestId = UUID.randomUUID().toString();
                }
                JsonObject body = identity(player);
                if (pix) body.addProperty("channel", "pix");
                if (session.replaceAttempt != null) body.addProperty("replace_attempt", session.replaceAttempt);
                body.addProperty("request_id", session.requestId); body.addProperty("sku", session.sku);
                body.addProperty("email", session.email); body.addProperty("catalog_revision", text(session.catalog, "catalog_revision"));
                JsonArray accepted = new JsonArray();
                for (var doc : session.catalog.getAsJsonArray("legal_documents")) accepted.add(doc.getAsJsonObject().get("id"));
                body.add("accepted_legal_document_ids", accepted);
                UUID intent = pix ? beginMap(player) : null;
                String auth = player.authMethod(); String sku = session.sku;
                execute(player, () -> {
                    try {
                        ShopLedger.remember(session.requestId, player.uuid(), player.name(), auth, sku);
                        JsonObject purchase = request("checkouts", body);
                        handleCheckout(player, session.requestId, purchase, intent);
                    } finally { session.email = null; }
                });
            }
            case "compras" -> execute(player, () -> {
                try {
                    var purchases = request("purchases/query", identity(player)).getAsJsonArray("purchases");
                    if (purchases.isEmpty()) player.send(message("no_orders"), null, null);
                    for (var purchase : purchases) show(player, purchase.getAsJsonObject());
                    return;
                } catch (Exception error) {
                    player.send(message("offline_history"), null, null);
                }
                var requests = ShopLedger.requests(player.uuid(), 20);
                if (requests.isEmpty()) player.send(message("no_local_orders"), null, null);
                Set<String> shown = new HashSet<>();
                for (var entry : requests) {
                    if (entry.has("purchase")) {
                        var purchase = entry.getAsJsonObject("purchase");
                        if (shown.add(text(purchase, "order_id"))) show(player, purchase);
                    }
                    else player.send(message("request_pending", "request", text(entry, "request_id")), null, null);
                }
            });
            case "codigo", "ativar" -> execute(player, () -> {
                if (args.length != 2) { player.send(message("order_usage", "command", cmd(sub)), null, null); return; }
                String code = ShopLedger.code(player.uuid(), args[1]);
                if (code == null) { player.send(message("code_unavailable"), "run", cmd("compras")); return; }
                if (sub.equals("codigo")) player.send(message("personal_code", "code", code), "copy", code);
                else player.activate(code);
            });
            default -> { return false; }
        }
        return true;
    }

    /** Returns a private reply to run on the player thread, or null for ordinary chat. */
    public static Runnable chatEmail(UUID uuid, String input) {
        Session draft = SESSIONS.get(uuid);
        if (draft == null || !draft.waitingForChatEmail()) return null;
        // Protect an address pasted after expiry while letting ordinary chat resume.
        if (draft.expires <= System.currentTimeMillis() && input.indexOf('@') < 0) return null;

        String email = input.strip();
        return () -> {
            Audience player = PLAYERS.get(uuid);
            if (player == null || SESSIONS.get(uuid) != draft || !draft.waitingForChatEmail()) return;
            if (draft.expires <= System.currentTimeMillis()) {
                player.send(message("review_expired"), "run", cmd("menu"));
            } else if (!EasyVipConfig.webstore.shopEnabled || !privateCommandLogging) {
                player.send(message(EasyVipConfig.webstore.shopEnabled ? "privacy_unavailable" : "disabled"), null, null);
            } else if (!validEmail(email)) {
                player.send(message("chat_email_invalid"), null, null);
            } else {
                acceptEmail(player, draft, email);
            }
        };
    }

    private static void acceptEmail(Audience player, Session draft, String email) {
        draft.email = email.toLowerCase(Locale.ROOT);
        draft.reviewId = UUID.randomUUID();
        openMenu(player, draft, "review", () -> review(player, draft));
    }

    public static boolean validEmail(String value) {
        return value != null && value.length() <= 254 && value.matches("[A-Za-z0-9.!#$%&'*+/=?^_`{|}~-]+@[A-Za-z0-9](?:[A-Za-z0-9.-]*[A-Za-z0-9])?\\.[A-Za-z]{2,63}");
    }

    public static String maskEmail(String value) {
        int at = value.indexOf('@'); return at < 1 ? "***" : value.charAt(0) + "***" + value.substring(at);
    }

    public static boolean validCheckoutUrl(String value) {
        try {
            URI uri = URI.create(value);
            return "https".equals(uri.getScheme()) && Set.of("www.mercadopago.com.br", "sandbox.mercadopago.com.br").contains(uri.getHost()) && uri.getUserInfo() == null && uri.getPort() == -1 && uri.getFragment() == null && "/checkout/v1/redirect".equals(uri.getPath());
        } catch (RuntimeException error) { return false; }
    }

    private static void menu(Audience player, Session session, int requested) {
        var products = session.catalog.getAsJsonArray("products");
        int pages = Math.max(1, (products.size() + 5) / 6); int page = Math.max(0, Math.min(requested, pages - 1));
        player.send(message("catalog", "page", page + 1, "pages", pages), null, null);
        if (products.isEmpty()) player.send(message("catalog_empty"), null, null);
        for (int index = page * 6; index < Math.min(products.size(), (page + 1) * 6); index++) {
            var item = products.get(index).getAsJsonObject();
            player.send(message("catalog_product", "product", text(item, "name"), "variant", text(item, "variant_name"), "price", money(item.get("price_cents").getAsLong())), "run", cmd("comprar") + " " + text(item, "sku"));
        }
        if (page > 0) player.send(message("previous"), "run", cmd("pagina") + " " + (page - 1));
        if (page + 1 < pages) player.send(message("next"), "run", cmd("pagina") + " " + (page + 1));
        player.send(message("history"), "run", cmd("compras"));
    }

    private static void choose(Audience player, Session session, JsonObject catalog, String sku) {
        JsonObject product = product(catalog, sku);
        if (product == null) { player.send(message("product_unavailable"), null, null); return; }
        var mapping = EasyVipConfig.fulfillment.products.get(sku);
        if (mapping == null || !validProduct(mapping)) { player.send(message("mapping_unavailable"), null, null); return; }
        if ("vip".equals(mapping.normalizedType()) && (product.get("permanent").getAsBoolean() || br.com.pedrodalben.easyvip.util.DurationParser.parseDurationMillis(mapping.duration) != TimeUnit.DAYS.toMillis(product.get("duration_days").getAsLong()))) {
            player.send(message("duration_mismatch"), null, null); return;
        }
        session.sku = sku;
        if (session.useMenus) {
            player.send(message("chat_email_prompt", "product", text(product, "name")), null, null);
        } else {
            player.send(message("selected", "product", text(product, "name")), "suggest", cmd("email") + " ");
        }
        player.send(message("change_product"), "run", cmd(session.useMenus ? "menu" : "voltar"));
    }

    private static void openMenu(Audience player, Session session, String phase, Runnable fallback) {
        String command = EasyVipConfig.webstore.shopMenu(phase);
        if (session.useMenus && !command.isBlank()) player.openMenu(command, fallback);
        else fallback.run();
    }

    private static void review(Audience player, Session session) {
        String email = session.email;
        if (email == null || SESSIONS.get(player.uuid()) != session || session.submitted) return;
        JsonObject item = product(session.catalog, session.sku);
        player.send(message("review", "product", text(item, "name"), "price", money(item.get("price_cents").getAsLong()),
                "server", EasyVipConfig.fulfillment.serverId, "player", player.name(), "duration",
                text(item, "duration_days").isEmpty() ? "" : message("menu_duration", "days", text(item, "duration_days"))), null, null);
        player.send(message("email_review", "email", maskEmail(email)), null, null);
        legalDocuments(player, session);
        if (enabled(session, "pix")) player.send(message(session.replaceAttempt != null ? "renew_accept" : "accept_pix"),
                "run", cmd("pagarpix") + " " + session.reviewId);
        if (enabled(session, "link")) player.send(message(enabled(session, "pix") ? "accept_link" : "accept"),
                "run", cmd("confirmar") + " " + session.reviewId);
        player.send(message("change_product"), "run", cmd(session.useMenus ? "menu" : "voltar"));
    }

    private static void legalDocuments(Audience player, Session session) {
        for (var document : session.catalog.getAsJsonArray("legal_documents")) {
            var doc = document.getAsJsonObject();
            player.send(message("legal", "title", text(doc, "title"), "version", text(doc, "version")), "open", legalUrl(text(doc, "path")));
        }
    }

    /** Read-only menu fields. Raw contact details and checkout URLs are never exposed. */
    public static String menuValue(UUID uuid, String field) {
        if (field.startsWith("command_")) {
            String action = field.substring("command_".length());
            return !action.isEmpty() && EasyVipConfig.webstore.resolveShopCommand(action).equals(action) ? cmd(action).substring(1) : "";
        }
        Session draft = SESSIONS.get(uuid);
        JsonObject catalog = draft == null || draft.expires <= System.currentTimeMillis() ? null : draft.catalog;
        if (field.startsWith("available_") || field.startsWith("price_") ||
                field.startsWith("duration_") || field.startsWith("xp_")) {
            var sku = field.substring(field.indexOf('_') + 1);
            var item = catalog == null ? null : product(catalog, sku);
            if (field.startsWith("available_")) return Boolean.toString(item != null);
            if (item == null) return "";
            if (field.startsWith("price_")) return money(item.get("price_cents").getAsLong());
            if (field.startsWith("duration_")) return menuDuration(item);
            var mapping = EasyVipConfig.fulfillment.products.get(sku);
            var tier = mapping == null || mapping.tierId == null ? null : EasyVipConfig.tiers.list.get(mapping.tierId);
            return tier == null ? "" : NumberFormat.getIntegerInstance(Locale.forLanguageTag("pt-BR")).format(tier.mcmmoXp);
        }
        String email = draft == null ? null : draft.email;
        boolean ready = catalog != null && draft.reviewId != null && email != null && !draft.submitted;
        if (field.equals("review_ready")) return Boolean.toString(ready);
        if (field.equals("review_pix")) return Boolean.toString(ready && enabled(draft, "pix"));
        if (field.equals("review_link")) return Boolean.toString(ready && enabled(draft, "link"));
        if (field.equals("review_renew")) return Boolean.toString(ready && draft.replaceAttempt != null);
        if (!ready) return "";
        var item = product(catalog, draft.sku);
        return switch (field) {
            case "review_id" -> draft.reviewId.toString();
            case "review_product" -> text(item, "name");
            case "review_price" -> money(item.get("price_cents").getAsLong());
            case "review_duration" -> menuDuration(item);
            case "review_server" -> EasyVipConfig.fulfillment.serverId;
            case "review_player" -> Optional.ofNullable(PLAYERS.get(uuid)).map(Audience::name).orElse("");
            case "review_email" -> maskEmail(email);
            default -> "";
        };
    }

    private static String menuDuration(JsonObject item) {
        String days = text(item, "duration_days");
        return days.isEmpty() ? "" : message("menu_duration", "days", days);
    }

    private static JsonObject product(JsonObject catalog, String sku) {
        for (var value : catalog.getAsJsonArray("products")) if (text(value.getAsJsonObject(), "sku").equals(sku)) return value.getAsJsonObject();
        return null;
    }

    private static Session session(Audience player) {
        Session session = SESSIONS.get(player.uuid());
        if (session == null || session.expires < System.currentTimeMillis()) {
            player.send(message("review_expired"), "run", cmd("comprar")); return null;
        }
        if (session.catalog == null) {
            player.send(message("catalog_loading"), null, null);
            return null;
        }
        return session;
    }

    private static boolean flag(JsonObject json, String key) {
        return json.has(key) && !json.get(key).isJsonNull() && json.get(key).getAsBoolean();
    }

    private static boolean enabled(Session draft, String channel) {
        if ("link".equals(channel) && (!EasyVipConfig.webstore.shopLinkEnabled || draft.replaceAttempt != null)) return false;
        if ("pix".equals(channel) && !EasyVipConfig.webstore.shopPixEnabled) return false;
        if (!draft.catalog.has("payment_channels")) return "link".equals(channel);
        return draft.catalog.getAsJsonArray("payment_channels").contains(new JsonPrimitive(channel));
    }

    private static boolean isId(String id) {
        try { return UUID.fromString(id).toString().equals(id); }
        catch (IllegalArgumentException invalid) { return false; }
    }

    private static UUID beginMap(Audience player) {
        UUID intent = UUID.randomUUID();
        MAP_REQUESTS.put(player.uuid(), intent);
        return intent;
    }

    private static void handleCheckout(Audience player, String localId, JsonObject purchase, UUID intent) throws Exception {
        if (!player.uuid().toString().equals(text(purchase, "minecraft_uuid"))) throw new IllegalStateException("purchase_identity_mismatch");
        if (!flag(purchase, "renewing")) ShopLedger.update(localId, purchase);
        notifyChange(player, purchase);
        if (intent == null || !intent.equals(MAP_REQUESTS.get(player.uuid()))) return;
        if (flag(purchase, "renewing")) awaitPix(player, localId, intent);
        else if (flag(purchase, "pix_ready")) openMap(player, text(purchase, "attempt_id"), intent);
        else if ("pix".equals(text(purchase, "channel")) && "pending_payment".equals(text(purchase, "status")))
            awaitPix(player, text(purchase, "request_id"), intent);
    }

    private static void awaitPix(Audience player, String requestId, UUID intent) {
        if (!intent.equals(MAP_REQUESTS.get(player.uuid()))) return;
        player.send(message("pix_preparing"), "run", cmd("compras"));
        checkPix(player, requestId, intent, 0);
    }

    private static void checkPix(Audience player, String requestId, UUID intent, int index) {
        var executor = worker;
        if (index >= 5 || executor == null || executor.isShutdown()) {
            MAP_REQUESTS.remove(player.uuid(), intent);
            return;
        }
        executor.schedule(() -> {
            if (!intent.equals(MAP_REQUESTS.get(player.uuid()))) return;
            try {
                JsonObject body = identity(player);
                body.addProperty("request_id", requestId);
                var purchases = request("purchases/query", body).getAsJsonArray("purchases");
                if (!purchases.isEmpty()) {
                    var purchase = purchases.get(0).getAsJsonObject();
                    if (!player.uuid().toString().equals(text(purchase, "minecraft_uuid"))) return;
                    if (flag(purchase, "pix_ready")) {
                        openMap(player, text(purchase, "attempt_id"), intent);
                        return;
                    }
                    if (!"pending_payment".equals(text(purchase, "status"))) {
                        MAP_REQUESTS.remove(player.uuid(), intent);
                        show(player, purchase);
                        return;
                    }
                }
            } catch (Exception unavailable) { /* regular synchronization remains active */ }
            checkPix(player, requestId, intent, index + 1);
        }, Math.min(1 << index, 5), TimeUnit.SECONDS);
    }

    private static void openMap(Audience player, String attempt, UUID intent) throws Exception {
        JsonObject body = identity(player);
        body.addProperty("attempt_id", attempt);
        JsonObject data = request("pix", body);
        if (!player.uuid().toString().equals(text(data, "minecraft_uuid"))
                || !EasyVipConfig.fulfillment.serverId.equals(text(data, "server_id"))
                || !attempt.equals(text(data, "attempt_id")) || !withinPaymentDeadline(data, Instant.now())) return;
        Instant deadline = Instant.parse(text(data, "expires_at"));
        String formatted = java.time.format.DateTimeFormatter.ofPattern("dd/MM HH:mm")
                .withZone(java.time.ZoneId.of("America/Sao_Paulo")).format(deadline);
        byte[] colors = PixBitmap.colors(text(data, "map_bits"));
        if (!MAP_REQUESTS.remove(player.uuid(), intent)) return;
        player.map(text(data, "order_id"), colors, deadline.toEpochMilli(),
                message("pix_display", "price", money(data.get("amount_cents").getAsLong()), "deadline", formatted,
                        "order", text(data, "order_number")));
    }

    private static void show(Audience player, JsonObject purchase) {
        if (!player.uuid().toString().equals(text(purchase, "minecraft_uuid"))) return;
        String order = text(purchase, "order_number");
        String status = text(purchase, "status");
        boolean withinDeadline = withinPaymentDeadline(purchase, Instant.now());
        if (status.equals("pending_payment") && !withinDeadline) status = "deadline_passed";
        String label = switch (status) {
            case "pending_payment" -> switch (text(purchase, "preference_state")) {
                case "ready" -> message("status.awaiting");
                case "switching", "renewal_required", "analyzing" -> message("status." + text(purchase, "preference_state"));
                case "failed", "manual_review" -> message("status.preference_review");
                default -> message("status.preparing");
            };
            case "paid", "delivery_pending", "partially_delivered", "delivered" -> ready(purchase) ? message("status.code_ready") : message("status.payment_confirmed");
            case "payment_processing" -> message("status.payment_processing");
            case "cancelled" -> message("status.cancelled");
            case "expired" -> message("status.expired");
            case "deadline_passed" -> message("status.deadline_passed");
            case "refunded" -> message("status.refunded");
            default -> message("status.review");
        };
        String localState = ShopLedger.state(player.uuid(), order);
        if ("used".equals(localState)) label = message("status.used");
        else if ("revoked".equals(localState)) label = message("status.revoked");
        else if (Set.of("applying", "manual_review").contains(localState)) label = message("status.activation_review");
        if (!flag(purchase, "pix_ready") || !withinDeadline) player.closeMap(text(purchase, "order_id"));
        player.send(message("order_status", "order", order, "status", label), null, null);
        String attempt = text(purchase, "attempt_id");
        if (status.equals("pending_payment") && withinDeadline && isId(attempt)) {
            if (flag(purchase, "pix_ready")) player.send(message("view_pix"), "run", cmd("pix") + " " + attempt);
            String target = text(purchase, "switch_to");
            if (EasyVipConfig.webstore.shopEnabled && ("pix".equals(target) && EasyVipConfig.webstore.shopPixEnabled ||
                    "link".equals(target) && EasyVipConfig.webstore.shopLinkEnabled)) {
                player.send(message("switch_" + target), "run", cmd("trocarpagamento") + " " + attempt);
            }
        }
        if (status.equals("pending_payment") && withinDeadline && purchase.has("checkout_url") && !purchase.get("checkout_url").isJsonNull()) {
            String url = text(purchase, "checkout_url");
            if (validCheckoutUrl(url)) player.send(message("pay"), "open", url);
        }
        if (ready(purchase) && "ready".equals(localState)) {
            player.send(message("view_code"), "run", cmd("codigo") + " " + order);
            player.send(message("activate"), "run", cmd("ativar") + " " + order);
            player.send(purchase.get("email_sent").getAsBoolean() ? message("email_sent") : message("email_pending"), null, null);
        }
    }

    static boolean withinPaymentDeadline(JsonObject purchase, Instant now) {
        try { return Instant.parse(text(purchase, "expires_at")).isAfter(now); }
        catch (DateTimeParseException error) { return false; }
    }

    private static String cmd(String action) { return EasyVipConfig.webstore.shopCommand(action); }

    private static boolean ready(JsonObject purchase) {
        if (!purchase.has("items")) return false;
        for (var item : purchase.getAsJsonArray("items")) {
            var object = item.getAsJsonObject();
            if (object.get("code_ready").getAsBoolean() && "ready".equals(text(object, "status"))) return true;
        }
        return false;
    }

    private static JsonObject identity(Audience player) {
        JsonObject body = new JsonObject(); body.addProperty("minecraft_uuid", player.uuid().toString());
        body.addProperty("minecraft_username", player.name()); body.addProperty("auth_method", player.authMethod()); return body;
    }

    private static JsonObject request(String operation, JsonObject body) throws Exception {
        body.addProperty("server_id", EasyVipConfig.fulfillment.serverId); body.addProperty("protocol_version", 1);
        JsonArray skus = new JsonArray();
        for (var entry : EasyVipConfig.fulfillment.products.entrySet()) if (entry.getKey().matches("[A-Za-z0-9][A-Za-z0-9_.-]{0,127}") && validProduct(entry.getValue())) skus.add(entry.getKey());
        body.add("supported_skus", skus);
        return WebStoreFulfillmentService.shopRequest("/api/v1/minecraft/shop/" + operation, body);
    }

    public static boolean validProduct(FulfillmentProductConfig product) {
        return product.shopEnabled && validDelivery(product);
    }

    public static boolean validDelivery(FulfillmentProductConfig product) {
        if (!product.bindToPlayer || product.maxUses != 1 || EasyVipConfig.fulfillment.keyPrefix == null || !EasyVipConfig.fulfillment.keyPrefix.matches("[A-Za-z0-9_-]{0,32}")) return false;
        if ("vip".equals(product.normalizedType())) {
            try { return EasyVipConfig.tiers.list.containsKey(product.tierId) && br.com.pedrodalben.easyvip.util.DurationParser.parseDurationMillis(product.duration) > 0; }
            catch (RuntimeException error) { return false; }
        }
        var reward = EasyVipConfig.rewardKeys.list.get(product.rewardKeyId);
        return "reward".equals(product.normalizedType()) && reward != null && reward.consumeOnUse && !reward.actions.isEmpty();
    }

    private static void notifyChange(Audience player, JsonObject purchase) {
        String state = text(purchase, "attempt_id") + ":" + text(purchase, "channel") + ":" +
                text(purchase, "status") + ":" + text(purchase, "preference_state") + ":" +
                ready(purchase) + ":" + flag(purchase, "email_sent");
        if (!state.equals(NOTIFICATIONS.put(text(purchase, "order_id"), state))) show(player, purchase);
    }

    private static void poll() {
        try {
            discovery.run();
            if (System.currentTimeMillis() < retryAt) return;
            JsonObject sync = ShopLedger.syncPayload();
            JsonObject response = request("sync", sync.deepCopy()); ShopLedger.acknowledge(sync);
            for (var value : response.getAsJsonArray("revocations")) ShopLedger.revoke(text(value.getAsJsonObject(), "line_item_id"));
            for (var entry : ShopLedger.requests(null, 20)) {
                JsonObject query = new JsonObject(); query.addProperty("minecraft_uuid", text(entry, "player_uuid")); query.addProperty("minecraft_username", text(entry, "player_name"));
                query.addProperty("auth_method", text(entry, "auth_method"));
                if (entry.has("purchase")) query.addProperty("order_id", text(entry.getAsJsonObject("purchase"), "order_id"));
                else query.addProperty("request_id", text(entry, "request_id"));
                var purchases = request("purchases/query", query).getAsJsonArray("purchases");
                if (purchases.isEmpty()) ShopLedger.checked(text(entry, "request_id"));
                for (var value : purchases) {
                    var purchase = value.getAsJsonObject();
                    if (!text(entry, "player_uuid").equals(text(purchase, "minecraft_uuid")) || !EasyVipConfig.fulfillment.serverId.equals(text(purchase, "server_id"))) throw new IllegalStateException("purchase_identity_mismatch");
                    ShopLedger.update(text(entry, "request_id"), purchase);
                    Audience player = PLAYERS.get(UUID.fromString(text(entry, "player_uuid")));
                    if (player != null) notifyChange(player, purchase);
                }
            }
            SESSIONS.values().removeIf(draft -> draft.expires < System.currentTimeMillis() && !draft.waitingForChatEmail());
            failures = 0; retryAt = 0;
        } catch (Exception error) {
            failures = Math.min(failures + 1, 6);
            retryAt = System.currentTimeMillis() + Math.min(900_000, 15_000L << failures) + ThreadLocalRandom.current().nextLong(2000);
        }
    }

    private static void execute(Audience player, Work task) {
        var executor = worker;
        if (executor == null || executor.isShutdown()) { player.send(message("unavailable"), null, null); return; }
        var queued = QUEUED;
        if (queued.incrementAndGet() > 64) { queued.decrementAndGet(); player.send(message("busy"), null, null); return; }
        try { executor.execute(() -> {
            try { task.run(); }
            catch (ShopException error) { player.send(message("errors." + error.code), null, null); }
            catch (Exception error) { player.send(message("unexpected"), "run", cmd("compras")); }
            finally { queued.decrementAndGet(); }
        }); } catch (RejectedExecutionException error) { queued.decrementAndGet(); player.send(message("restarting"), null, null); }
    }

    private static String legalUrl(String path) {
        if (!Set.of("/termos-de-uso", "/politica-de-privacidade", "/politica-de-reembolso", "/politica-de-chargeback", "/documentos-legais").contains(path)) throw new IllegalArgumentException("invalid_legal_path");
        URI base = URI.create(EasyVipConfig.webstore.apiUrl); return base.resolve(path).toString();
    }

    private static String text(JsonObject value, String key) { return value.has(key) && !value.get(key).isJsonNull() ? value.get(key).getAsString() : ""; }
    private static String money(long cents) { return NumberFormat.getCurrencyInstance(Locale.forLanguageTag("pt-BR")).format(BigDecimal.valueOf(cents, 2)); }
    @FunctionalInterface private interface Work { void run() throws Exception; }
}
