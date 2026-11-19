package br.com.pedrodalben.easyvip.reward;

import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.bukkit.Bukkit;
import org.bukkit.entity.Player;

import br.com.pedrodalben.easyvip.config.EasyVipConfig;
import br.com.pedrodalben.easyvip.kit.KitBridge;
import br.com.pedrodalben.easyvip.kit.KitContent;
import br.com.pedrodalben.easyvip.persistence.PersistenceManager;

/**
 * Concessão automática do bônus de mcMMO na ATIVAÇÃO do VIP.
 *
 * Causa do bug anterior: o bônus só era executado dentro de
 * `/easyvip admin kitrecord`, chamado como ação do resgate do kit do
 * PlayerKits 2. Quem ativava o VIP e não resgatava o kit nunca recebia o
 * bônus; além disso o registro ficava no histórico do kit, não no histórico
 * permanente do VIP.
 *
 * Agora o evento nativo {@link br.com.pedrodalben.easyvip.event.VipActivateEvent}
 * dispara a concessão, sempre por UUID e pela API oficial do mcMMO
 * (addRawXP), com histórico idempotente por habilidade (McmmoGrantStore).
 * XP por habilidade: Estelar 20.000 · Cósmico 40.000 · BigBang 80.000.
 */
public final class VipRewardService {

    public enum Outcome { GRANTED, NO_CHANGE, PARTIAL, AMBIGUOUS, MCMMO_MISSING, ERROR }

    public static final class Result {
        public final Outcome outcome;
        public final String tierId;
        public final String tierDisplay;
        public final int targetXp;
        public final Map<String, Integer> appliedNow;
        public final Map<String, Integer> totals;
        public final List<String> failedSkills;
        public final List<String> ambiguousSkills;

        Result(Outcome outcome, String tierId, int targetXp,
               Map<String, Integer> appliedNow, Map<String, Integer> totals,
               List<String> failedSkills, List<String> ambiguousSkills) {
            this.outcome = outcome;
            this.tierId = tierId;
            this.tierDisplay = displayName(tierId);
            this.targetXp = targetXp;
            this.appliedNow = Map.copyOf(appliedNow);
            this.totals = Map.copyOf(totals);
            this.failedSkills = List.copyOf(failedSkills);
            this.ambiguousSkills = List.copyOf(ambiguousSkills);
        }

        public int uniformDelta() {
            if (appliedNow.isEmpty()) {
                return 0;
            }
            int first = -1;
            for (int value : appliedNow.values()) {
                if (first < 0) {
                    first = value;
                } else if (first != value) {
                    return -1;
                }
            }
            return first;
        }
    }

    private static final ZoneId ZONE = ZoneId.of("America/Sao_Paulo");
    private static final DateTimeFormatter FMT =
            DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm").withZone(ZONE);

    private VipRewardService() {
    }

    public static void init(Path dataDir) {
        McmmoGrantStore.init(dataDir);
        DailyKitLedger.init(dataDir);
        seedLegacyHistoryToAllSkills();
    }

    /**
     * Migração da regra antiga (5 skills) para o ALL: quem já tinha benefício
     * registrado recebe as demais habilidades no MESMO acumulado, sem XP novo.
     */
    private static void seedLegacyHistoryToAllSkills() {
        try {
            java.util.List<String> skills = McmmoApi.eligibleSkills();
            int seeded = 0;
            for (UUID uuid : McmmoGrantStore.knownPlayers()) {
                Map<String, Integer> applied = McmmoGrantStore.appliedXp(uuid);
                int max = applied.values().stream().mapToInt(Integer::intValue).max().orElse(0);
                if (max <= 0) {
                    continue;
                }
                String tier = max >= 80_000 ? "vip_bigbang" : (max >= 40_000 ? "vip_cosmico" : "vip_estelar");
                seeded += McmmoGrantStore.seedApplied(uuid, skills, max, tier,
                        "migracao etapa9: beneficio antigo equiparado ao ALL (sem XP adicional)");
            }
            if (seeded > 0) {
                Bukkit.getLogger().info("[EasyVip-Rewards] Migração ALL: " + seeded
                        + " linhas de skills sem histórico marcadas como APPLIED (sem XP novo).");
            }
        } catch (Throwable error) {
            Bukkit.getLogger().warning("[EasyVip-Rewards] Migração ALL falhou: "
                    + error.getClass().getSimpleName());
        }
    }

    /** Concede o delta de XP do tier. Idempotente: nunca reduz nem duplica. */
    public static Result grantForTier(UUID uuid, String playerName, String tierId, String source) {
        int target = McmmoBonusRules.xpFor(tierId);
        if (target <= 0) {
            return new Result(Outcome.NO_CHANGE, tierId, 0, Map.of(), Map.of(), List.of(), List.of());
        }
        if (!McmmoApi.available()) {
            Bukkit.getLogger().severe("[EasyVip-Rewards] mcMMO ausente: bônus do VIP " + tierId
                    + " NÃO foi concedido para " + playerName + " (" + uuid + ").");
            return new Result(Outcome.MCMMO_MISSING, tierId, target, Map.of(), Map.of(), List.of(), List.of());
        }
        if (McmmoGrantStore.hasUnresolved(uuid)) {
            Bukkit.getLogger().warning("[EasyVip-Rewards] Bônus mcMMO de " + playerName
                    + " bloqueado: existe concessão PENDING/AMBIGUOUS no histórico. Nada foi duplicado; "
                    + "use /easyvip admin mcmmo info " + playerName + " e mcmmo resolve.");
            return new Result(Outcome.AMBIGUOUS, tierId, target, Map.of(),
                    totalsFor(uuid), List.of(), List.of("*"));
        }

        Player online = Bukkit.getPlayer(uuid);
        Map<String, Integer> granted = McmmoGrantStore.appliedXp(uuid);
        Map<String, Integer> appliedNow = new LinkedHashMap<>();
        Map<String, Integer> totals = new LinkedHashMap<>();
        List<String> failed = new ArrayList<>();
        List<String> ambiguous = new ArrayList<>();
        boolean error = false;

        for (String rawSkill : McmmoApi.eligibleSkills()) {
            String skill = McmmoBonusRules.canonicalSkill(rawSkill);
            int already = granted.getOrDefault(skill, 0);
            int delta = McmmoBonusRules.delta(already, target);
            if (delta <= 0) {
                continue;
            }
            McmmoGrantStore.Reservation reservation =
                    McmmoGrantStore.reserve(uuid, skill, target, tierId, source);
            if (reservation == McmmoGrantStore.Reservation.ALREADY_GRANTED) {
                continue;
            }
            if (reservation == McmmoGrantStore.Reservation.BLOCKED_UNRESOLVED) {
                ambiguous.add(skill);
                continue;
            }
            if (reservation == McmmoGrantStore.Reservation.ERROR) {
                error = true;
                failed.add(skill);
                continue;
            }

            int beforeLevel = McmmoApi.probe(online, uuid, skill);
            float beforeXp = McmmoApi.xp(online, uuid, skill);
            if (beforeLevel < 0 || beforeXp < 0) {
                McmmoGrantStore.fail(uuid, skill, target, already,
                        "perfil mcMMO indisponível antes da concessão");
                failed.add(skill);
                continue;
            }
            boolean invoked = McmmoApi.addXp(online, uuid, skill, delta);
            if (!invoked) {
                McmmoGrantStore.markAmbiguous(uuid, skill, target, already,
                        "addRawXP falhou; verificar XP no mcMMO antes de reexecutar");
                ambiguous.add(skill);
                continue;
            }
            int afterLevel = McmmoApi.probe(online, uuid, skill);
            float afterXp = McmmoApi.xp(online, uuid, skill);
            if (afterLevel < 0 || afterXp < 0) {
                McmmoGrantStore.markAmbiguous(uuid, skill, target, already,
                        "XP concedido, mas a verificação pós-concessão falhou");
                ambiguous.add(skill);
                continue;
            }
            boolean progressed = afterLevel > beforeLevel || afterXp > beforeXp + 0.001f;
            if (!progressed) {
                McmmoGrantStore.markAmbiguous(uuid, skill, target, already,
                        "XP não progrediu na verificação pós-concessão");
                ambiguous.add(skill);
                continue;
            }
            int total = Math.min(target, already + delta);
            McmmoGrantStore.complete(uuid, skill, target, total, false, null);
            appliedNow.put(skill, delta);
            totals.put(skill, total);
        }

        if (!appliedNow.isEmpty() && failed.isEmpty() && ambiguous.isEmpty() && !error) {
            return new Result(Outcome.GRANTED, tierId, target, appliedNow, totals, failed, ambiguous);
        }
        if (!appliedNow.isEmpty()) {
            return new Result(Outcome.PARTIAL, tierId, target, appliedNow, totals, failed, ambiguous);
        }
        if (!ambiguous.isEmpty()) {
            return new Result(Outcome.AMBIGUOUS, tierId, target, appliedNow, totals, failed, ambiguous);
        }
        if (!failed.isEmpty()) {
            return new Result(error ? Outcome.ERROR : Outcome.PARTIAL, tierId, target,
                    appliedNow, totals, failed, ambiguous);
        }
        return new Result(Outcome.NO_CHANGE, tierId, target, appliedNow, totals, failed, ambiguous);
    }

    /** Mensagem ao jogador; reflete exatamente o que foi aplicado. */
    public static String activationMessage(Result result, String playerName) {
        if (result == null) {
            return null;
        }
        String tier = result.tierDisplay;
        return switch (result.outcome) {
            case GRANTED -> {
                int delta = result.uniformDelta();
                String bonus = delta > 0
                        ? "+" + McmmoBonusRules.formatXp(delta) + " XP por habilidade"
                        : "+" + summarizeXp(result.appliedNow) + " XP";
                yield "§aSeu VIP §e" + tier + " §afoi ativado! Você recebeu o bônus de mcMMO: §e"
                        + bonus + "§a em " + McmmoBonusRules.skillListPt() + ".";
            }
            case PARTIAL -> {
                StringBuilder sb = new StringBuilder("§eSeu VIP §6" + tier
                        + " §efoi ativado. O bônus de mcMMO foi aplicado parcialmente: §f"
                        + summarizeXp(result.appliedNow) + "§e.");
                if (!result.failedSkills.isEmpty()) {
                    sb.append(" Ficou pendente para a próxima conexão: §f")
                            .append(String.join(", ", result.failedSkills)).append("§e.");
                }
                if (!result.ambiguousSkills.isEmpty()) {
                    sb.append(" Em conferência: §f")
                            .append(String.join(", ", result.ambiguousSkills)).append("§e (nada será duplicado).");
                }
                yield sb.toString();
            }
            case AMBIGUOUS -> "§eSeu VIP §6" + tier + " §efoi ativado, mas o bônus de mcMMO "
                    + "está pendente de conferência administrativa. Nada foi duplicado.";
            case MCMMO_MISSING -> null;
            case ERROR -> "§cSeu VIP §6" + tier + " §cfoi ativado, mas o bônus de mcMMO não pôde ser "
                    + "registrado agora. A equipe foi avisada; nada foi duplicado.";
            case NO_CHANGE -> null;
        };
    }

    public static String kitAvailableMessage() {
        return "§aSeu kit de ativação está disponível para resgate. Use §f/kit§a.";
    }

    /** Mensagem (uma) de concessões aplicadas enquanto o jogador estava offline. */
    public static List<String> consumeJoinNotices(UUID uuid) {
        List<McmmoGrantStore.Row> pending = McmmoGrantStore.unnotified(uuid);
        if (pending.isEmpty()) {
            return List.of();
        }
        int total = 0;
        java.util.Set<String> skills = new java.util.LinkedHashSet<>();
        for (McmmoGrantStore.Row row : pending) {
            total = Math.max(total, row.applied);
            skills.add(row.skill);
        }
        McmmoGrantStore.markNotified(uuid);
        return List.of("§aBônus de mcMMO creditado: §e+"
                + McmmoBonusRules.formatXp(total) + " XP §aem "
                + String.join(", ", skills) + " §7(total acumulado por habilidade).");
    }

    /**
     * Reaplica o bônus cheio do tier por decisão administrativa (ex.: o jogador
     * rodou /mcmmo:skillreset). Não é usado por ativação/renovação; é auditado.
     */
    public static Result regrant(UUID uuid, String playerName, String tierId, String operator) {
        int target = McmmoBonusRules.xpFor(tierId);
        if (target <= 0) {
            return new Result(Outcome.NO_CHANGE, tierId, 0, Map.of(), Map.of(), List.of(), List.of());
        }
        if (!McmmoApi.available()) {
            return new Result(Outcome.MCMMO_MISSING, tierId, target, Map.of(), Map.of(), List.of(), List.of());
        }
        if (McmmoGrantStore.hasUnresolved(uuid)) {
            return new Result(Outcome.AMBIGUOUS, tierId, target, Map.of(),
                    totalsFor(uuid), List.of(), List.of("*"));
        }
        Player online = Bukkit.getPlayer(uuid);
        Map<String, Integer> appliedNow = new LinkedHashMap<>();
        Map<String, Integer> totals = new LinkedHashMap<>();
        List<String> failed = new ArrayList<>();
        List<String> ambiguous = new ArrayList<>();
        for (String rawSkill : McmmoApi.eligibleSkills()) {
            String skill = McmmoBonusRules.canonicalSkill(rawSkill);
            int probe = McmmoApi.probe(online, uuid, skill);
            if (probe < 0) {
                failed.add(skill);
                continue;
            }
            boolean invoked = McmmoApi.addXp(online, uuid, skill, target);
            if (!invoked) {
                ambiguous.add(skill);
                continue;
            }
            int before = McmmoGrantStore.appliedXp(uuid, skill);
            McmmoGrantStore.recordForced(uuid, skill, target, tierId, "admin_regrant",
                    "regrant por " + operator + " em " + System.currentTimeMillis());
            appliedNow.put(skill, target);
            totals.put(skill, Math.max(before, target));
        }
        PersistenceManager.log(operator, "mcmmo_regrant",
                "player=" + playerName + " uuid=" + uuid + " tier=" + tierId
                        + " applied=" + appliedNow + " failed=" + failed + " ambiguous=" + ambiguous);
        if (!appliedNow.isEmpty() && failed.isEmpty() && ambiguous.isEmpty()) {
            return new Result(Outcome.GRANTED, tierId, target, appliedNow, totals, failed, ambiguous);
        }
        if (!appliedNow.isEmpty()) {
            return new Result(Outcome.PARTIAL, tierId, target, appliedNow, totals, failed, ambiguous);
        }
        if (!ambiguous.isEmpty()) {
            return new Result(Outcome.AMBIGUOUS, tierId, target, appliedNow, totals, failed, ambiguous);
        }
        return new Result(Outcome.PARTIAL, tierId, target, appliedNow, totals, failed, ambiguous);
    }

    /**
     * Converte XP bancado por concessões offline em níveis.
     *
     * addRawXPOffline grava o XP no perfil sem rodar o level-up do mcMMO; o
     * processamento nativo só acontece no próximo ganho de XP. Ao entrar,
     * damos 1 XP por habilidade com histórico APPLIED para disparar o
     * processamento e o jogador ver os níveis imediatamente.
     */
    public static void flushBankedXp(Player player, UUID uuid) {
        if (player == null || !player.isOnline() || !McmmoApi.available()) {
            return;
        }
        Map<String, Integer> applied = McmmoGrantStore.appliedXp(uuid);
        if (applied.isEmpty()) {
            return;
        }
        for (String rawSkill : McmmoApi.eligibleSkills()) {
            String skill = McmmoBonusRules.canonicalSkill(rawSkill);
            if (applied.getOrDefault(skill, 0) > 0) {
                if (McmmoApi.probe(player, uuid, skill) >= 0) {
                    McmmoApi.addXp(player, uuid, skill, 1);
                }
            }
        }
    }

    /** Retry seguro de linhas FAILED (a API nunca foi chamada). */
    public static Result retryFailed(UUID uuid, String playerName) {
        List<McmmoGrantStore.Row> rows = McmmoGrantStore.rows(uuid);
        String bestTier = null;
        for (McmmoGrantStore.Row row : rows) {
            if (!McmmoGrantStore.FAILED.equals(row.status)) {
                continue;
            }
            if (bestTier == null
                    || McmmoBonusRules.priorityOf(row.tier) > McmmoBonusRules.priorityOf(bestTier)) {
                bestTier = row.tier;
            }
        }
        if (bestTier == null) {
            return null;
        }
        return grantForTier(uuid, playerName, bestTier, "login_retry");
    }

    // ─── Diagnóstico / reconciliação ─────────────────────────

    public static List<String> info(UUID uuid, String playerName) {
        List<String> out = new ArrayList<>();
        int target = 0;
        String tier = KitBridge.activeVipTier(uuid);
        if (!"none".equals(tier)) {
            target = McmmoBonusRules.xpFor(tier);
        }
        Map<String, Integer> applied = McmmoGrantStore.appliedXp(uuid);
        out.add("§7[§eEasyVip§7] §eHistórico mcMMO de §f" + playerName
                + " §7(tier ativo: §f" + tier + "§7, alvo: §f"
                + (target > 0 ? McmmoBonusRules.formatXp(target) + " XP/skill" : "—") + "§7)");
        if (applied.isEmpty()) {
            out.add("§7Nenhuma concessão APPLIED registrada.");
        } else {
            StringBuilder sb = new StringBuilder("§7Concedido (permanente): ");
            applied.forEach((skill, value) ->
                    sb.append(skill).append(" +").append(McmmoBonusRules.formatXp(value)).append(" XP  "));
            out.add(sb.toString().trim());
        }
        if (target > 0) {
            boolean complete = true;
            for (String rawSkill : McmmoApi.eligibleSkills()) {
                String skill = McmmoBonusRules.canonicalSkill(rawSkill);
                if (McmmoBonusRules.delta(applied.getOrDefault(skill, 0), target) > 0) {
                    complete = false;
                    break;
                }
            }
            out.add(complete
                    ? "§aSituação: completo para o tier ativo."
                    : "§eFaltam concessões para o tier ativo (reconciliação disponível).");
        }
        for (McmmoGrantStore.Row row : McmmoGrantStore.rows(uuid)) {
            if (McmmoGrantStore.PENDING.equals(row.status)
                    || McmmoGrantStore.AMBIGUOUS.equals(row.status)
                    || McmmoGrantStore.FAILED.equals(row.status)) {
                out.add("§c" + row.status + "§7: " + row.skill + " (alvo "
                        + McmmoBonusRules.formatXp(row.target) + " XP"
                        + (row.note == null ? "" : ", " + row.note) + ")");
            }
        }
        KitBridge.LegacyGrantView legacy = KitBridge.legacyMcmmo(uuid);
        if (legacy != null && !legacy.mcmmoGranted().isEmpty()) {
            out.add("§6Legado: kit_history.json registrou " + legacy.mcmmoGranted()
                    + " — tratado como ambíguo na reconciliação.");
        }
        return out;
    }

    /**
     * Varre todos os jogadores com VIP e calcula o que falta. Sem --apply apenas
     * relata. Com --apply concede só deltas inequívocos (sem PENDING/AMBIGUOUS
     * e sem histórico legado).
     */
    public static List<String> reconcile(boolean apply) {
        List<String> out = new ArrayList<>();
        Map<UUID, String> expected = new LinkedHashMap<>();
        for (var entry : PersistenceManager.getAllPlayerVips().entrySet()) {
            UUID uuid = entry.getKey();
            String best = null;
            if (entry.getValue() != null && entry.getValue().getVips() != null) {
                for (var record : entry.getValue().getVips().values()) {
                    if (McmmoBonusRules.xpFor(record.getTierId()) <= 0) {
                        continue;
                    }
                    if (best == null || McmmoBonusRules.priorityOf(record.getTierId())
                            > McmmoBonusRules.priorityOf(best)) {
                        best = record.getTierId();
                    }
                }
            }
            if (best != null) {
                expected.put(uuid, best);
            }
        }
        for (UUID uuid : McmmoGrantStore.knownPlayers()) {
            expected.putIfAbsent(uuid, "");
        }
        out.add("§7[§eEasyVip§7] Reconciliação mcMMO — §f" + (apply ? "APLICANDO" : "SIMULAÇÃO")
                + "§7 (" + expected.size() + " jogador(es) com histórico/VIP)");
        int granted = 0;
        int already = 0;
        int ambiguous = 0;
        for (var entry : expected.entrySet()) {
            UUID uuid = entry.getKey();
            String tier = entry.getValue();
            String name = resolveName(uuid);
            Map<String, Integer> applied = McmmoGrantStore.appliedXp(uuid);
            int target = McmmoBonusRules.xpFor(tier);
            KitBridge.LegacyGrantView legacy = KitBridge.legacyMcmmo(uuid);
            boolean legacyXp = legacy != null && !legacy.mcmmoGranted().isEmpty();
            boolean unresolved = McmmoGrantStore.hasUnresolved(uuid);

            StringBuilder line = new StringBuilder("§7- §f").append(name)
                    .append(" §7(").append(tier == null || tier.isEmpty() ? "sem tier" : tier).append(")");
            if (unresolved) {
                line.append(" §cAMBÍGUO: linhas PENDING/AMBIGUOUS no histórico — não reexecutado.");
                out.add(line.toString());
                ambiguous++;
                continue;
            }
            if (legacyXp) {
                line.append(" §6AMBÍGUO: histórico antigo registrou ")
                        .append(legacy.mcmmoGranted()).append(" — revisar manualmente.");
                out.add(line.toString());
                ambiguous++;
                continue;
            }
            if (target <= 0) {
                line.append(" §7concedido: ").append(summarizeXp(applied));
                out.add(line.toString());
                continue;
            }
            int missing = 0;
            for (String rawSkill : McmmoApi.eligibleSkills()) {
                String skill = McmmoBonusRules.canonicalSkill(rawSkill);
                missing += McmmoBonusRules.delta(applied.getOrDefault(skill, 0), target);
            }
            if (missing == 0) {
                line.append(" §aOK §7(+").append(McmmoBonusRules.formatXp(target)).append(" XP/skill)");
                out.add(line.toString());
                already++;
                continue;
            }
            line.append(" §eFALTAM §f").append(McmmoBonusRules.formatXp(missing)).append(" XP §7(alvo +")
                    .append(McmmoBonusRules.formatXp(target)).append(" XP/skill; concedido: ")
                    .append(summarizeXp(applied)).append(")");
            if (!apply) {
                out.add(line.toString());
                continue;
            }
            Result result = grantForTier(uuid, name, tier, "reconcile");
            line.append(" §7→ §f").append(result.outcome)
                    .append(result.appliedNow.isEmpty() ? "" : " " + summarizeXp(result.appliedNow));
            if (!result.appliedNow.isEmpty()) {
                granted++;
            } else if (result.outcome == Outcome.AMBIGUOUS) {
                ambiguous++;
            }
            out.add(line.toString());
            PersistenceManager.log("reconcile", "mcmmo_grant",
                    "tier=" + tier + " outcome=" + result.outcome + " applied=" + result.appliedNow);
        }
        out.add("§7Resumo: §a" + granted + " concedido(s)§7, §f" + already + " já completo(s)§7, §c"
                + ambiguous + " ambíguo(s)§7." + (apply ? "" : " Use §f--apply§7 para conceder."));
        return out;
    }

    public static boolean resolve(UUID uuid, String skill, boolean applied, String operator) {
        return McmmoGrantStore.resolve(uuid, skill, applied, operator) > 0;
    }

    public static String dailyInfo(UUID uuid, String playerName) {
        DailyKitLedger.Claim claim = DailyKitLedger.claim(uuid);
        if (claim == null || claim.lastClaimAt <= 0L) {
            return "§7Kit diário de §f" + playerName + "§7: nunca resgatado (disponível).";
        }
        long next = claim.lastClaimAt + McmmoBonusRules.dailyCooldownMillis();
        return "§7Kit diário de §f" + playerName + "§7: último §f"
                + FMT.format(Instant.ofEpochMilli(claim.lastClaimAt)) + "§7, tier §f" + claim.tierId
                + "§7, próximo §f" + FMT.format(Instant.ofEpochMilli(next))
                + " §7(" + McmmoBonusRules.formatRemaining(next - System.currentTimeMillis()) + ").";
    }

    // ─── Utilidades ──────────────────────────────────────────

    private static Map<String, Integer> totalsFor(UUID uuid) {
        return Map.copyOf(McmmoGrantStore.appliedXp(uuid));
    }

    private static String summarizeXp(Map<String, Integer> values) {
        if (values == null || values.isEmpty()) {
            return "—";
        }
        StringBuilder sb = new StringBuilder();
        values.forEach((skill, value) -> {
            if (!sb.isEmpty()) {
                sb.append(", ");
            }
            sb.append(skill).append(" +").append(McmmoBonusRules.formatXp(value)).append(" XP");
        });
        return sb.toString();
    }

    private static String displayName(String tierId) {
        if (tierId == null) {
            return "";
        }
        var definition = EasyVipConfig.tiers.list.get(tierId);
        return definition != null && definition.displayName != null ? definition.displayName : tierId;
    }

    private static String resolveName(UUID uuid) {
        Player online = Bukkit.getPlayer(uuid);
        if (online != null) {
            return online.getName();
        }
        var registry = PersistenceManager.getPlayerVips(uuid);
        if (registry != null && registry.getPlayerName() != null && !registry.getPlayerName().isBlank()) {
            return registry.getPlayerName();
        }
        return uuid.toString();
    }

    /** Kits de ativação continuam no PlayerKits 2; exposto para o listener. */
    static boolean hasKitAvailable(UUID uuid) {
        return KitBridge.isKitReady(uuid);
    }

    static boolean isKitTier(String tierId) {
        return McmmoBonusRules.isKitTier(tierId);
    }
}
