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
public final class KitBridge {

    public static final String PREFIX = "§7[§eEasyVip§7] ";
    private static final ZoneId ZONE = ZoneId.of("America/Sao_Paulo");
    private static final DateTimeFormatter FMT = DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm").withZone(ZONE);
    private static final long CACHE_TTL_MILLIS = 5_000L;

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
        br.com.pedrodalben.easyvip.reward.ActivationKitLedger.init(dataDir, dataFile);
        try {
            if (Bukkit.getPluginManager().isPluginEnabled("PlaceholderAPI")) {
                new Expansion().register();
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

    /** Histórico legado (kit_history.json) — usado apenas na migração. */
    public static boolean hasEverClaimed(UUID uuid) {
        PlayerKitHistory h = history.get(uuid.toString());
        return h != null && h.lastClaimAt > 0L;
    }

    /** True quando o kit do tier ativo nunca foi entregue (Etapa 9: uma vez por tier). */
    public static boolean activationReady(UUID uuid) {
        String active = activeVipTier(uuid);
        if (!br.com.pedrodalben.easyvip.reward.McmmoBonusRules.isKitTier(active)) {
            return false;
        }
        var tier = EasyVipConfig.tiers.list.get(active);
        if (!tier.commands.activate.isEmpty() && tier.activationMinFreeSlots > 0) return false;
        if (br.com.pedrodalben.easyvip.reward.ActivationKitLedger.isClaimed(uuid, active)) {
            return false;
        }
        // Downgrade não libera kit de tier inferior se o jogador já recebeu um superior.
        int activePriority = br.com.pedrodalben.easyvip.reward.McmmoBonusRules.priorityOf(active);
        for (String claimed : br.com.pedrodalben.easyvip.reward.ActivationKitLedger.claimedTiers(uuid)) {
            if (br.com.pedrodalben.easyvip.reward.McmmoBonusRules.priorityOf(claimed) > activePriority) {
                return false;
            }
        }
        return true;
    }

    public static String activationStatus(UUID uuid) {
        String active = activeVipTier(uuid);
        if (!br.com.pedrodalben.easyvip.reward.McmmoBonusRules.isKitTier(active)) {
            return "sem VIP";
        }
        return br.com.pedrodalben.easyvip.reward.ActivationKitLedger.isClaimed(uuid, active)
                ? "recebido" : "disponível";
    }

    private static int freeStorageSlots(Player player) {
        int free = 0;
        for (var stack : player.getInventory().getStorageContents()) {
            if (stack == null || stack.getType().isAir()) {
                free++;
            }
        }
        return free;
    }

    /**
     * Entrega o kit de ativação do tier UMA vez por jogador (histórico por tier).
     * Exige 36 slots livres (o kit ocupa os 36 do inventário principal/hotbar),
     * fora de combate. Usa a API do PlayerKits 2 com fromCommand=false para
     * marcar o one_time nativo e rodar a ação `activationrecord`.
     */
    public static boolean deliverActivationKit(Player player, String tierId) {
        return deliverActivationKit(player, tierId, true);
    }

    /**
     * requireActive=false é usado pelo `vipreward` (tier que acabou de ser
     * ativado, mesmo que outro tier superior também esteja ativo).
     */
    public static boolean deliverActivationKit(Player player, String tierId, boolean requireActive) {
        if (player == null || !player.isOnline() || tierId == null) {
            return false;
        }
        String kitName = br.com.pedrodalben.easyvip.reward.McmmoBonusRules.activationKit(tierId);
        if (kitName == null) {
            return false;
        }
        UUID uuid = player.getUniqueId();
        if (br.com.pedrodalben.easyvip.reward.ActivationKitLedger.isClaimed(uuid, tierId)) {
            return false;
        }
        if (requireActive && !tierId.equals(activeVipTier(uuid))) {
            return false;
        }
        if (inCombat(player)) {
            player.sendMessage(PREFIX + "§cVocê não pode resgatar kits durante o combate.");
            return false;
        }
        int required = activationKitSize(kitName);
        int free = freeStorageSlots(player);
        if (required > 0 && free < required) {
            player.sendMessage(PREFIX + "§eLibere §f" + (required - free)
                    + " espaços§e do inventário (o kit ocupa §f" + required
                    + "§e slots) e use §f/kit§e.");
            return false;
        }
        // Caminho nativo do PlayerKits 2. A ação  só marca o
        // histórico depois da checagem de espaço; se o comando não entregar,
        // o ledger continua disponível para nova tentativa.
        boolean delivered = Bukkit.dispatchCommand(Bukkit.getConsoleSender(),
                "kit give " + kitName + " " + player.getName());
        if (delivered) {
            delivered = br.com.pedrodalben.easyvip.reward.ActivationKitLedger
                    .isClaimed(uuid, tierId);
        }
        if (delivered) {
            br.com.pedrodalben.easyvip.reward.ActivationKitLedger.markClaimed(uuid, tierId,
                    "activation_delivery", null);
        } else {
            player.sendMessage(PREFIX + "§cNão foi possível entregar o kit agora. "
                    + "Libere espaço e use §f/kit§c.");
        }
        return delivered;
    }

    /** Quantidade de itens do kit no PlayerKits 2 (-1 se indisponível). */
    private static int activationKitSize(String kitName) {
        var plugin = Bukkit.getPluginManager().getPlugin("PlayerKits2");
        if (plugin == null) {
            return -1;
        }
        try {
            Object kitsManager = plugin.getClass().getMethod("getKitsManager").invoke(plugin);
            Object kit = kitsManager.getClass().getMethod("getKitByName", String.class)
                    .invoke(kitsManager, kitName);
            if (kit == null) {
                return -1;
            }
            Object items = kit.getClass().getMethod("getItems").invoke(kit);
            return items instanceof java.util.List<?> list ? list.size() : -1;
        } catch (Throwable error) {
            return -1;
        }
    }

    /**
     * @return TRUE entregue, FALSE recusado pelo PK2, null API indisponível.
     */
    private static Boolean giveActivationViaApi(Player player, String kitName) {
        var plugin = Bukkit.getPluginManager().getPlugin("PlayerKits2");
        if (plugin == null) {
            return null;
        }
        try {
            ClassLoader loader = plugin.getClass().getClassLoader();
            Object kitsManager = plugin.getClass().getMethod("getKitsManager").invoke(plugin);
            Class<?> instructionsClass = Class.forName(
                    "pk.ajneb97.model.internal.GiveKitInstructions", true, loader);
            Object instructions = instructionsClass
                    .getConstructor(boolean.class, boolean.class, boolean.class, boolean.class)
                    .newInstance(false, true, true, false);
            var giveKit = kitsManager.getClass().getMethod("giveKit", Player.class, String.class,
                    instructionsClass);
            Object result = giveKit.invoke(kitsManager, player, kitName, instructions);
            if (result == null) {
                return Boolean.FALSE;
            }
            Object isError = result.getClass().getMethod("isError").invoke(result);
            boolean error = isError instanceof Boolean value && value;
            if (error) {
                Object message = result.getClass().getMethod("getMessage").invoke(result);
                Bukkit.getLogger().warning("[KitBridge] PlayerKits recusou " + kitName
                        + " para " + player.getName() + ": " + message);
                return Boolean.FALSE;
            }
            return Boolean.TRUE;
        } catch (ClassNotFoundException | NoSuchMethodException error) {
            Bukkit.getLogger().warning("[KitBridge] API do PlayerKits indisponível para " + kitName
                    + ": " + error.getClass().getSimpleName());
            return null;
        } catch (Throwable error) {
            Bukkit.getLogger().warning("[KitBridge] Falha na API do PlayerKits para " + kitName
                    + ": " + error.getClass().getSimpleName());
            return Boolean.FALSE;
        }
    }

    /** Ação `activationrecord` do PlayerKits 2 (antes dos itens). */
    public static String recordActivationClaim(String playerName, String tierId) {
        if (!br.com.pedrodalben.easyvip.reward.McmmoBonusRules.isKitTier(tierId)) {
            return PREFIX + "§cTier inválido: " + tierId;
        }
        Player player = Bukkit.getPlayerExact(playerName);
        if (player == null) {
            return PREFIX + "§cO jogador " + playerName + " precisa estar online.";
        }
        UUID uuid = player.getUniqueId();
        String active = activeVipTier(uuid);
        if (!tierId.equals(active)) {
            Bukkit.getLogger().warning("[KitBridge] activationrecord " + tierId
                    + " com tier ativo " + active + " para " + playerName + " — registrando.");
        }
        br.com.pedrodalben.easyvip.reward.ActivationKitLedger.markClaimed(uuid, tierId,
                "playerkit_claim", null);
        String message = PREFIX + "§aKit de ativação " + tierId + " registrado.";
        player.sendMessage(message);
        return message;
    }

    public static String activationInfo(UUID uuid) {
        if (uuid == null) {
            return "§7Sem dados.";
        }
        var claimed = br.com.pedrodalben.easyvip.reward.ActivationKitLedger.claimedTiers(uuid);
        return "§7Kits de ativação recebidos: §f"
                + (claimed.isEmpty() ? "nenhum" : String.join(", ", claimed))
                + " §7| tier ativo: §f" + activeVipTier(uuid)
                + " §7| situação: §f" + activationStatus(uuid);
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
                if (!br.com.pedrodalben.easyvip.reward.McmmoBonusRules.isKitTier(entry.getTierId())) continue;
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
        if (!br.com.pedrodalben.easyvip.reward.McmmoBonusRules.isKitTier(tierId)) {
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
        long next = claim.lastClaimAt + McmmoBonusRules.dailyCooldownMillis();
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

    // Only resolve the optional PAPI superclass when the plugin is present.
    public static final class Expansion extends PlaceholderExpansion {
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
                if (params.startsWith("kit_ready") || params.startsWith("daily_ready")
                        || params.startsWith("activation_ready")) {
                    return "false";
                }
                if (params.startsWith("activation_status")) {
                    return "sem VIP";
                }
                return "none";
            }
            UUID uuid = player.getUniqueId();
            if (params.startsWith("shop_")) {
                return br.com.pedrodalben.easyvip.webstore.ShopService.menuValue(uuid, params.substring("shop_".length()));
            }
            // Estado de cooldown é lido direto da memória: nunca fica 5s "pronto"
            // depois de um resgate (evita segundo kit por cache expirado).
            switch (params) {
                case "kit_ready":
                    return isKitReady(uuid) ? "true" : "false";
                case "kit_next": {
                    long next = nextKitAt(uuid);
                    return next == 0L ? "agora" : FMT.format(Instant.ofEpochMilli(next));
                }
                case "activation_ready":
                    return activationReady(uuid) ? "true" : "false";
                case "activation_status":
                    return activationStatus(uuid);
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
}
