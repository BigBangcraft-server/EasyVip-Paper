package br.com.pedrodalben.easyvip.kit;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import org.bukkit.Bukkit;
import org.bukkit.entity.Player;

import br.com.pedrodalben.easyvip.config.EasyVipConfig;
import br.com.pedrodalben.easyvip.persistence.PersistenceManager;
import me.clip.placeholderapi.PlaceholderAPI;
import me.clip.placeholderapi.expansion.PlaceholderExpansion;

/**
 * KitBridge (fase 4) — ponte mínima EasyVIP ↔ PlayerKits 2.
 *
 * PlayerKits 2: define, apresenta (menu /kit) e ENTREGA os kits (itens, encantos,
 * auto_armor, checagem de espaço — sem derrubar itens).
 *
 * EasyVIP (autoridade do VIP): expõe o gate de elegibilidade como placeholders
 * usados nos `extra_requirements` de cada kit do PK2:
 *   %easyvip_kit_ready%    -> true/false (cooldown global de 30 dias entre os 3 tiers)
 *   %easyvip_active_tier%  -> vip_estelar | vip_cosmico | vip_bigbang | none
 *   %easyvip_in_combat%    -> true/false (CombatLogX)
 *   %easyvip_kit_next%     -> data do próximo resgate (America/Sao_Paulo) ou "agora"
 * e registra a entrega via /easyvip admin kitrecord (ação `console_command`
 * com `execute_before_items: true` no kit do PK2 — registro ANTES dos itens:
 * nunca duplica entrega; falha de entrega é reconciliada com `/kit give` nativo)
 * e aplica o diferencial permanente de mcMMO (XP fixo por skill).
 *
 * Armazenamento: data/kit_history.json (arquivo próprio do EasyVIP, funciona
 * nos modos JSON e SQL). Histórico de mcMMO nunca é apagado por expiração.
 */
public final class KitBridge extends PlaceholderExpansion {

    public static final String PREFIX = "§7[§eEasyVip§7] ";
    private static final ZoneId ZONE = ZoneId.of("America/Sao_Paulo");
    private static final DateTimeFormatter FMT = DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm").withZone(ZONE);
    private static final long CACHE_TTL_MILLIS = 5_000L;

    private static Path dataFile;
    private static Map<String, PlayerKitHistory> history = new HashMap<>();
    private static long cacheLoadedAt = 0L;
    private static final Map<String, String> cache = new HashMap<>();

    /** Registro por jogador: último kit concluído + concessões permanentes de mcMMO. */
    public static class PlayerKitHistory {
        public String tierId;
        public long lastClaimAt;
        public Map<String, Long> mcmmoGranted = new LinkedHashMap<>();
    }

    private record Entry(String tierId, long lastClaimAt, Map<String, Long> mcmmo) {
    }

    private KitBridge() {
    }

    public static boolean initialize(org.bukkit.plugin.Plugin owner, Path dataDir) {
        dataFile = dataDir.resolve("kit_history.json");
        load();
        try {
            if (Bukkit.getPluginManager().isPluginEnabled("PlaceholderAPI")) {
                new KitBridge().register();
                owner.getLogger().info("[KitBridge] Expansion %easyvip_*% registrada (gate dos kits do PlayerKits 2).");
            } else {
                owner.getLogger().warning("[KitBridge] PlaceholderAPI ausente: kits do PlayerKits 2 ficarão bloqueados (fail-closed).");
            }
        } catch (Throwable error) {
            owner.getLogger().severe("[KitBridge] Falha ao registrar expansion: " + error.getClass().getSimpleName());
            return false;
        }
        return true;
    }

    // ─── Storage (JSON atômico com backup) ────────────────────

    private static synchronized void load() {
        cacheLoadedAt = 0L;
        cache.clear();
        if (dataFile == null || !Files.exists(dataFile)) {
            history = new HashMap<>();
            return;
        }
        try {
            String json = Files.readString(dataFile);
            history = parseJson(json);
        } catch (IOException error) {
            Bukkit.getLogger().warning("[KitBridge] Falha ao ler kit_history.json: " + error.getClass().getSimpleName());
            history = new HashMap<>();
        }
    }

    private static synchronized void save() {
        try {
            Files.createDirectories(dataFile.getParent());
            Path backup = dataFile.resolveSibling("kit_history.json.bak");
            if (Files.exists(dataFile)) {
                Files.copy(dataFile, backup, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
            Files.writeString(dataFile, toJson(history));
        } catch (IOException error) {
            Bukkit.getLogger().warning("[KitBridge] Falha ao salvar kit_history.json: " + error.getClass().getSimpleName());
        }
        cacheLoadedAt = 0L;
        cache.clear();
    }

    /** JSON manual (sem dependência extra): {"<uuid>": {"tier": "...", "last": ms, "mcmmo": {"Mining": 15}}} */
    static String toJson(Map<String, PlayerKitHistory> data) {
        StringBuilder sb = new StringBuilder("{");
        boolean first = true;
        for (var entry : data.entrySet()) {
            if (!first) sb.append(',');
            first = false;
            sb.append('"').append(entry.getKey()).append("\":{\"tier\":\"")
                    .append(entry.getValue().tierId == null ? "" : entry.getValue().tierId)
                    .append("\",\"last\":").append(entry.getValue().lastClaimAt).append(",\"mcmmo\":{");
            boolean mFirst = true;
            for (var m : entry.getValue().mcmmoGranted.entrySet()) {
                if (!mFirst) sb.append(',');
                mFirst = false;
                sb.append('"').append(m.getKey()).append("\":").append(m.getValue());
            }
            sb.append("}}");
        }
        return sb.append('}').toString();
    }

    static Map<String, PlayerKitHistory> parseJson(String json) {
        Map<String, PlayerKitHistory> out = new HashMap<>();
        if (json == null || json.isBlank()) return out;
        var root = com.google.gson.JsonParser.parseString(json).getAsJsonObject();
        for (var e : root.entrySet()) {
            PlayerKitHistory h = new PlayerKitHistory();
            var o = e.getValue().getAsJsonObject();
            h.tierId = o.has("tier") && !o.get("tier").getAsString().isEmpty() ? o.get("tier").getAsString() : null;
            h.lastClaimAt = o.has("last") ? o.get("last").getAsLong() : 0L;
            if (o.has("mcmmo") && o.get("mcmmo").isJsonObject()) {
                for (var m : o.get("mcmmo").getAsJsonObject().entrySet()) {
                    h.mcmmoGranted.put(m.getKey(), m.getValue().getAsLong());
                }
            }
            out.put(e.getKey(), h);
        }
        return out;
    }

    // ─── Consultas / regras ───────────────────────────────────

    public static boolean isKitReady(UUID uuid) {
        PlayerKitHistory h = history.get(uuid.toString());
        if (h == null || h.lastClaimAt <= 0L) return true;
        return System.currentTimeMillis() - h.lastClaimAt >= KitContent.COOLDOWN_MILLIS;
    }

    public static String activeVipTier(UUID uuid) {
        long now = System.currentTimeMillis();
        try {
            var registry = PersistenceManager.getPlayerVips(uuid);
            if (registry == null || registry.getVips() == null || registry.getVips().isEmpty()) {
                return "none";
            }
            String best = null;
            int bestPriority = Integer.MIN_VALUE;
            for (var entry : registry.getVips().values()) {
                if (!entry.isActive()) continue;
                if (entry.getExpiryTime() != -1 && entry.getExpiryTime() <= now) continue;
                var def = EasyVipConfig.tiers.list.get(entry.getTierId());
                if (def == null) continue;
                if (!KitContent.KIT_TIERS.contains(entry.getTierId())) continue;
                if (def.priority > bestPriority) {
                    bestPriority = def.priority;
                    best = entry.getTierId();
                }
            }
            return best == null ? "none" : best;
        } catch (Exception error) {
            return "none";
        }
    }

    private static boolean isInCombat(Player player) {
        try {
            var plugin = Bukkit.getPluginManager().getPlugin("CombatLogX");
            if (plugin == null) return false;
            var combatLogX = (com.github.sirblobman.combatlogx.api.ICombatLogX) plugin;
            var manager = combatLogX.getCombatManager();
            return manager != null && manager.isInCombat(player);
        } catch (Throwable error) {
            return false;
        }
    }

    // ─── Ações de registro (chamadas pelo PK2) ────────────────

    /** /easyvip admin kitrecord <player> <tier> — registra o kit e aplica o mcMMO diferencial. */
    public static String recordClaim(String playerName, String tierId) {
        if (!KitContent.KIT_TIERS.contains(tierId)) {
            return PREFIX + "§cTier inválido: " + tierId;
        }
        UUID uuid = Bukkit.getOfflinePlayer(playerName).getUniqueId();
        Player player = Bukkit.getPlayerExact(playerName);
        synchronized (this_) {
            PlayerKitHistory h = history.computeIfAbsent(uuid.toString(), k -> new PlayerKitHistory());
            h.tierId = tierId;
            h.lastClaimAt = System.currentTimeMillis();
            // mcMMO diferencial: XP alvo do tier - já concedido (histórico permanente)
            if (player != null && Bukkit.getPluginManager().getPlugin("mcMMO") != null) {
                for (var entry : KitContent.mcmmoXpTarget(tierId).entrySet()) {
                    long granted = h.mcmmoGranted.getOrDefault(entry.getKey(), 0L);
                    long delta = entry.getValue() - granted;
                    if (delta <= 0) continue;
                    boolean ok = dispatchMcmmoAddXp(playerName, entry.getKey(), (int) delta);
                    if (ok) {
                        h.mcmmoGranted.put(entry.getKey(), (long) entry.getValue());
                    } else {
                        Bukkit.getLogger().warning("[KitBridge] mcMMO " + entry.getKey() + " ficou pendente para " + playerName + " (reconciliar com kitrecord repetido manual).");
                    }
                }
            }
            save();
        }
        String result = PREFIX + "§aKit " + tierId + " registrado para " + playerName
                + ". Próximo kit liberado em " + FMT.format(Instant.ofEpochMilli(System.currentTimeMillis() + KitContent.COOLDOWN_MILLIS))
                + " (horário de Brasília).";
        if (player != null) {
            player.sendMessage(result);
        }
        return result;
    }

    private static final Object this_ = new Object();

    private static boolean dispatchMcmmoAddXp(String playerName, String skill, int xp) {
        if (Bukkit.getPluginManager().getPlugin("mcMMO") == null) return false;
        String first = "addxp " + playerName + " " + skill + " " + xp;
        if (dispatchAllowed(first)) return true;
        return dispatchAllowed("mcmmo addxp " + playerName + " " + skill + " " + xp);
    }

    private static boolean dispatchAllowed(String command) {
        String normalized = br.com.pedrodalben.easyvip.util.CommandAllowlist.normalize(command);
        if (normalized == null) return false;
        try {
            return Bukkit.dispatchCommand(Bukkit.getConsoleSender(), normalized);
        } catch (Throwable error) {
            Bukkit.getLogger().warning("[KitBridge] Falha ao despachar: " + normalized);
            return false;
        }
    }

    /** Diagnóstico administrativo. */
    public static String kitInfo(UUID uuid) {
        PlayerKitHistory h = history.get(uuid.toString());
        if (h == null || h.lastClaimAt <= 0L) {
            return "§7Sem resgates registrados (nenhum cooldown ativo).";
        }
        StringBuilder sb = new StringBuilder("§7Último kit: §f").append(h.tierId)
                .append(" §7em §f").append(FMT.format(Instant.ofEpochMilli(h.lastClaimAt)))
                .append(" §7(Brasília). Próximo: §f")
                .append(FMT.format(Instant.ofEpochMilli(h.lastClaimAt + KitContent.COOLDOWN_MILLIS)));
        if (!h.mcmmoGranted.isEmpty()) {
            sb.append("\n§bmcMMO concedido: ");
            for (var m : h.mcmmoGranted.entrySet()) {
                sb.append(m.getKey()).append(" +").append(m.getValue()).append(" XP  ");
            }
        }
        return sb.toString();
    }

    // ─── PlaceholderExpansion (%easyvip_*) ────────────────────

    @Override
    public String getIdentifier() {
        return "easyvip";
    }

    @Override
    public String getAuthor() {
        return "BigBangCraft";
    }

    @Override
    public String getVersion() {
        return "1.0.0";
    }

    @Override
    public boolean persist() {
        return true;
    }

    @Override
    public String onPlaceholderRequest(Player player, String params) {
        if (player == null) {
            return params.startsWith("kit_ready") ? "false" : "none";
        }
        String key = player.getUniqueId() + "|" + params;
        long now = System.currentTimeMillis();
        if (now - cacheLoadedAt > CACHE_TTL_MILLIS) {
            cache.clear();
            cacheLoadedAt = now;
        }
        String cached = cache.get(key);
        if (cached != null) return cached;

        String value;
        switch (params) {
            case "kit_ready" -> value = isKitReady(player.getUniqueId()) ? "true" : "false";
            case "active_tier" -> value = activeVipTier(player.getUniqueId());
            case "in_combat" -> value = isInCombat(player) ? "true" : "false";
            case "kit_next" -> {
                PlayerKitHistory h = history.get(player.getUniqueId().toString());
                if (h == null || h.lastClaimAt <= 0L || isKitReady(player.getUniqueId())) {
                    value = "agora";
                } else {
                    value = FMT.format(Instant.ofEpochMilli(h.lastClaimAt + KitContent.COOLDOWN_MILLIS));
                }
            }
            default -> value = null;
        }
        if (value != null) cache.put(key, value);
        return value;
    }
}
