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
import java.util.concurrent.ConcurrentHashMap;

import org.bukkit.Bukkit;
import org.bukkit.entity.Player;

import br.com.pedrodalben.easyvip.config.EasyVipConfig;
import br.com.pedrodalben.easyvip.persistence.PersistenceManager;
import br.com.pedrodalben.easyvip.reward.DailyKitLedger;
import br.com.pedrodalben.easyvip.reward.McmmoBonusRules;
import me.clip.placeholderapi.PlaceholderAPI;
import me.clip.placeholderapi.expansion.PlaceholderExpansion;

/**
 * KitBridge (fase 4/etapa 8) — ponte mínima EasyVIP ↔ PlayerKits 2.
 *
 * PlayerKits 2: define, apresenta (menu /kit) e ENTREGA os kits (itens,
 * encantos, auto_armor, checagem de espaço — sem derrubar itens).
 *
 * EasyVIP (autoridade do VIP e das regras):
 *   %easyvip_kit_ready%    -> cooldown global de 30 dias do kit de ATIVAÇÃO
 *   %easyvip_kit_next%     -> data do próximo kit de ativação (America/Sao_Paulo)
 *   %easyvip_daily_ready%  -> cooldown COMPARTILHADO de 24h dos kits diários
 *   %easyvip_daily_next%   -> próximo resgate diário (America/Sao_Paulo)
 *   %easyvip_active_tier%  -> vip_estelar | vip_cosmico | vip_bigbang | none
 *   %easyvip_in_combat%    -> true/false (CombatLogX)
 *
 * O bônus de mcMMO NÃO fica mais aqui: ele é concedido automaticamente na
 * ativação do VIP (VipRewardService/McmmoGrantStore) e é independente do kit.
 *
 * `kitrecord` e `dailyrecord` são chamados como ação `console_command` com
 * `execute_before_items: true` no kit do PlayerKits 2: o registro acontece
 * ANTES dos itens, então uma falha no meio nunca duplica a entrega.
 *
 * Armazenamento:
 *  - kit_history.json: cooldown de 30 dias e histórico de resgates do kit principal
 *    (preservado da fase 4; o campo legado "mcmmo" só é lido para reconciliação).
 *  - easyvip_daily_kit_claims (SQL) / daily_kit_history.json: cooldown diário.
 */
public final class KitBridge extends PlaceholderExpansion {

    public static final String PREFIX = "§7[§eEasyVip§7] ";
    private static final ZoneId ZONE = ZoneId.of("America/Sao_Paulo");
    private static final DateTimeFormatter FMT = DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm").withZone(ZONE);
    private static final long CACHE_TTL_MILLIS = 5_000L;

    /** Nome do kit de ativação no PlayerKits 2 por tier (constante, nunca input). */
    private static final Map<String, String> ACTIVATION_KIT_BY_TIER = Map.of(
            "vip_estelar", "vip_estelar",
            "vip_cosmico", "vip_cosmico",
            "vip_bigbang", "vip_bigbang");

    private static final Object HISTORY_LOCK = new Object();
    private static Path dataFile;
    private static final Map<String, PlayerKitHistory> history = new ConcurrentHashMap<>();
    private static long cacheLoadedAt = 0L;
    private static final Map<String, String> cache = new ConcurrentHashMap<>();

    /** Registro por jogador: último kit concluído + concessões legadas de mcMMO. */
    public static class PlayerKitHistory {
        public String tierId;
        public long lastClaimAt;
        public Map<String, Long> mcmmoGranted = new LinkedHashMap<>();
    }

    /** Visão somente-leitura do histórico legado (para reconciliação). */
    public record LegacyGrantView(String tierId, long lastClaimAt, Map<String, Long> mcmmoGranted) {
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

    // ─── Storage do kit principal (JSON atômico com backup) ───

    private static void load() {
        synchronized (HISTORY_LOCK) {
            cacheLoadedAt = 0L;
            cache.clear();
            history.clear();
            if (dataFile == null || !Files.exists(dataFile)) {
                return;
            }
            try {
                String json = Files.readString(dataFile);
                history.putAll(parseJson(json));
            } catch (IOException error) {
                Bukkit.getLogger().warning("[KitBridge] Falha ao ler kit_history.json: "
                        + error.getClass().getSimpleName());
            }
        }
    }

    private static void save() {
        synchronized (HISTORY_LOCK) {
            try {
                Files.createDirectories(dataFile.getParent());
                Path backup = dataFile.resolveSibling("kit_history.json.bak");
                if (Files.exists(dataFile)) {
                    Files.copy(dataFile, backup, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                }
                Files.writeString(dataFile, toJson(new HashMap<>(history)));
            } catch (IOException error) {
                Bukkit.getLogger().warning("[KitBridge] Falha ao salvar kit_history.json: "
                        + error.getClass().getSimpleName());
            }
            cacheLoadedAt = 0L;
            cache.clear();
        }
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

    public static long nextKitAt(UUID uuid) {
        PlayerKitHistory h = history.get(uuid.toString());
        if (h == null || h.lastClaimAt <= 0L || isKitReady(uuid)) {
            return 0L;
        }
        return h.lastClaimAt + KitContent.COOLDOWN_MILLIS;
    }

    /** Visão do histórico legado de mcMMO (XP) — só para diagnóstico/reconciliação. */
    public static LegacyGrantView legacyMcmmo(UUID uuid) {
        if (uuid == null) {
            return null;
        }
        PlayerKitHistory h = history.get(uuid.toString());
        if (h == null) {
            return null;
        }
        return new LegacyGrantView(h.tierId, h.lastClaimAt, Map.copyOf(h.mcmmoGranted));
    }

    /** True quando o jogador já recebeu o kit de ativação alguma vez. */
    public static boolean hasEverClaimed(UUID uuid) {
        PlayerKitHistory h = history.get(uuid.toString());
        return h != null && h.lastClaimAt > 0L;
    }

    /**
     * Entrega automática do kit de ativação na primeira ativação elegível.
     *
     * Usa o comando nativo `/kit give` do PlayerKits 2 (mesma entrega, mesmos
     * itens, checagem de espaço e auto_armor). Só entrega quando o jogador
     * NUNCA recebeu o kit (lastClaimAt == 0), o tier ativo confere e ele está
     * online e fora de combate. O `kitrecord` da ação do PK2 grava o cooldown
     * de 30 dias; upgrades/renovações seguintes não entregam de novo.
     */
    public static boolean deliverActivationKit(Player player, String tierId) {
        if (player == null || !player.isOnline() || tierId == null) {
            return false;
        }
        String kitName = ACTIVATION_KIT_BY_TIER.get(tierId);
        if (kitName == null) {
            return false;
        }
        UUID uuid = player.getUniqueId();
        if (hasEverClaimed(uuid)) {
            return false;
        }
        if (!tierId.equals(activeVipTier(uuid))) {
            return false;
        }
        if (inCombat(player)) {
            player.sendMessage(PREFIX + "§eSeu kit de ativação está disponível. "
                    + "Resgate com §f/kit§e quando sair do combate.");
            return false;
        }
        try {
            return Bukkit.dispatchCommand(Bukkit.getConsoleSender(),
                    "kit give " + kitName + " " + player.getName());
        } catch (Throwable error) {
            Bukkit.getLogger().warning("[KitBridge] Falha ao entregar kit " + kitName
                    + " para " + player.getName() + ": " + error.getClass().getSimpleName());
            return false;
        }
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

    public static boolean inCombat(Player player) {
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

    // ─── Ações de registro (chamadas pelo PlayerKits 2) ───────

    /** /easyvip admin kitrecord <player> <tier> — registra o kit de ATIVAÇÃO (sem mcMMO). */
    public static String recordClaim(String playerName, String tierId) {
        if (!KitContent.KIT_TIERS.contains(tierId)) {
            return PREFIX + "§cTier inválido: " + tierId;
        }
        Player player = Bukkit.getPlayerExact(playerName);
        if (player == null) {
            return PREFIX + "§cO jogador " + playerName + " precisa estar online para registrar o kit.";
        }
        UUID uuid = player.getUniqueId();
        String activeTier = activeVipTier(uuid);
        if (!tierId.equals(activeTier)) {
            // O gate real é o `extra_requirements` do PlayerKits 2. Aqui apenas
            // registramos o resgate mesmo se a leitura do tier falhar, para
            // nunca deixar o cooldown sem carimbo (fail-closed contra duplicação).
            Bukkit.getLogger().warning("[KitBridge] kitrecord " + tierId + " com tier ativo "
                    + activeTier + " para " + playerName + " — registrando mesmo assim.");
        }
        synchronized (HISTORY_LOCK) {
            PlayerKitHistory h = history.computeIfAbsent(uuid.toString(), k -> new PlayerKitHistory());
            h.tierId = tierId;
            h.lastClaimAt = System.currentTimeMillis();
            save();
        }
        String result = PREFIX + "§aKit " + tierId + " registrado para " + playerName
                + ". Próximo kit liberado em " + FMT.format(Instant.ofEpochMilli(
                        System.currentTimeMillis() + KitContent.COOLDOWN_MILLIS))
                + " (horário de Brasília).";
        player.sendMessage(result);
        return result;
    }

    /**
     * /easyvip admin dailyrecord <player> <kit_diario> — reserva o resgate diário
     * compartilhado (24h). Executado antes dos itens pelo PlayerKits 2.
     */
    public static String recordDailyClaim(String playerName, String dailyKit) {
        String vipTier = McmmoBonusRules.vipTierForDailyKit(dailyKit);
        if (vipTier == null) {
            return PREFIX + "§cKit diário inválido: " + dailyKit;
        }
        Player player = Bukkit.getPlayerExact(playerName);
        if (player == null) {
            return PREFIX + "§cO jogador " + playerName + " precisa estar online para resgatar o kit diário.";
        }
        UUID uuid = player.getUniqueId();
        String activeTier = activeVipTier(uuid);
        if (!vipTier.equals(activeTier)) {
            return PREFIX + "§cVocê precisa de um VIP ativo para resgatar este kit.";
        }
        if (inCombat(player)) {
            return PREFIX + "§cVocê está em combate e não pode resgatar o kit diário.";
        }
        if (!DailyKitLedger.isAvailable()) {
            return PREFIX + "§cO cooldown diário está indisponível agora. Nenhum kit foi liberado; "
                    + "avise a administração.";
        }
        String claimId = UUID.randomUUID().toString();
        DailyKitLedger.Reservation reservation = DailyKitLedger.reserve(uuid, vipTier, claimId);
        if (reservation == DailyKitLedger.Reservation.COOLDOWN) {
            long next = DailyKitLedger.nextClaimAt(uuid);
            long remaining = Math.max(0L, next - System.currentTimeMillis());
            String message = PREFIX + "§cVocê já resgatou seu kit diário. Aguarde §e"
                    + McmmoBonusRules.formatRemaining(remaining) + "§c.";
            player.sendMessage(message);
            return message;
        }
        if (reservation != DailyKitLedger.Reservation.RESERVED) {
            String message = PREFIX + "§cNão foi possível registrar o kit diário agora. Tente novamente.";
            player.sendMessage(message);
            return message;
        }
        String message = PREFIX + "§aKit diário " + dailyKit + " resgatado! Próximo em 24 horas.";
        player.sendMessage(message);
        return message;
    }

    public static String dailyInfo(UUID uuid) {
        DailyKitLedger.Claim claim = DailyKitLedger.claim(uuid);
        if (claim == null || claim.lastClaimAt <= 0L) {
            return "§7Sem resgates diários registrados (disponível).";
        }
        long next = claim.lastClaimAt + McmmoBonusRules.DAILY_COOLDOWN_MILLIS;
        return "§7Último kit diário: §f" + claim.tierId + " §7em §f"
                + FMT.format(Instant.ofEpochMilli(claim.lastClaimAt)) + " §7(Brasília). Próximo: §f"
                + FMT.format(Instant.ofEpochMilli(next));
    }

    /** Diagnóstico administrativo do kit de ativação. */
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
            sb.append("\n§6Histórico legado de mcMMO no kit (XP, não usado para concessão): ");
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
        return "1.1.0";
    }

    @Override
    public boolean persist() {
        return true;
    }

    @Override
    public String onPlaceholderRequest(Player player, String params) {
        if (player == null) {
            return params.startsWith("kit_ready") || params.startsWith("daily_ready") ? "false" : "none";
        }
        UUID uuid = player.getUniqueId();
        // Estado de cooldown é lido direto da memória: nunca fica 5s "pronto"
        // depois de um resgate (evita segundo kit por cache expirado).
        switch (params) {
            case "kit_ready":
                return isKitReady(uuid) ? "true" : "false";
            case "kit_next": {
                long next = nextKitAt(uuid);
                return next == 0L ? "agora" : FMT.format(Instant.ofEpochMilli(next));
            }
            case "daily_ready":
                return DailyKitLedger.isReady(uuid) ? "true" : "false";
            case "daily_next": {
                long next = DailyKitLedger.nextClaimAt(uuid);
                return next == 0L ? "agora" : FMT.format(Instant.ofEpochMilli(next));
            }
            default:
                break;
        }
        String key = uuid + "|" + params;
        long now = System.currentTimeMillis();
        if (now - cacheLoadedAt > CACHE_TTL_MILLIS) {
            cache.clear();
            cacheLoadedAt = now;
        }
        String cached = cache.get(key);
        if (cached != null) return cached;

        String value;
        switch (params) {
            case "active_tier" -> value = activeVipTier(uuid);
            case "in_combat" -> value = inCombat(player) ? "true" : "false";
            default -> value = null;
        }
        if (value != null) cache.put(key, value);
        return value;
    }
}
