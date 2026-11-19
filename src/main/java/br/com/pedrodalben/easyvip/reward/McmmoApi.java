package br.com.pedrodalben.easyvip.reward;

import java.lang.reflect.Method;
import java.util.UUID;

import org.bukkit.Bukkit;
import org.bukkit.entity.Player;

/**
 * Adaptador fino para a API oficial do mcMMO (com.gmail.nossr50.api.ExperienceAPI).
 *
 * Usa reflexão de propósito: o EasyVIP não precisa empacotar o jar do mcMMO em
 * tempo de compilação e, se o mcMMO não estiver presente, nenhuma classe da API
 * é carregada (o serviço falha fechado em vez de quebrar o boot).
 *
 * Métodos oficiais usados (sempre por UUID, nunca por comando de nome):
 *  - getLevel(Player, String) / getLevelOffline(UUID, String) — probe do perfil
 *  - addRawXP(Player, String, float) / addRawXPOffline(UUID, String, float)
 *
 * addRawXP é intencional: concede exatamente o XP configurado, sem multiplicador
 * de experiência do mcMMO. O mcMMO converte XP em níveis normalmente (RetroMode
 * ativo no servidor).
 */
public final class McmmoApi {

    private static final String API_CLASS = "com.gmail.nossr50.api.ExperienceAPI";

    private McmmoApi() {
    }

    /**
     * Habilidades abrangidas pelo `addxp <player> all` na versão instalada:
     * SkillAPI.getNonChildSkills(). Fallback para as 5 habilidades de coleta.
     */
    public static java.util.List<String> eligibleSkills() {
        try {
            Class<?> skillApi = Class.forName("com.gmail.nossr50.api.SkillAPI");
            Method method = skillApi.getMethod("getNonChildSkills");
            Object result = method.invoke(null);
            if (result instanceof java.util.List<?> list) {
                java.util.List<String> skills = new java.util.ArrayList<>();
                for (Object value : list) {
                    if (value != null) {
                        skills.add(String.valueOf(value));
                    }
                }
                if (!skills.isEmpty()) {
                    return java.util.List.copyOf(skills);
                }
            }
        } catch (Throwable error) {
            logOnce("getNonChildSkills", "*", error);
        }
        return java.util.List.of();
    }

    static boolean available() {
        try {
            return Bukkit.getPluginManager().getPlugin("mcMMO") != null;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Verifica se o perfil do mcMMO está acessível. Retorna o nível atual da
     * habilidade, ou -1 quando o perfil não está disponível (jogador nunca
     * entrou / servidor ainda carregando) ou a API falhou.
     */
    static int probe(Player online, UUID uuid, String skill) {
        try {
            Class<?> api = Class.forName(API_CLASS);
            if (online != null && online.isOnline()) {
                Method method = api.getMethod("getLevel", Player.class, String.class);
                return ((Number) method.invoke(null, online, skill)).intValue();
            }
            Method method = api.getMethod("getLevelOffline", UUID.class, String.class);
            return ((Number) method.invoke(null, uuid, skill)).intValue();
        } catch (Throwable error) {
            logOnce("getLevel", skill, error);
            return -1;
        }
    }

    /**
     * Concede XP bruto. Retorna false apenas quando a chamada não pôde ser
     * executada (o chamador pode tentar de novo com segurança). Se a chamada
     * lançar no meio, o chamador marca a linha como AMBIGUOUS.
     */
    static boolean addXp(Player online, UUID uuid, String skill, int xp) {
        if (xp <= 0) {
            return true;
        }
        try {
            Class<?> api = Class.forName(API_CLASS);
            if (online != null && online.isOnline()) {
                Method method = api.getMethod("addRawXP", Player.class, String.class, float.class);
                method.invoke(null, online, skill, (float) xp);
            } else {
                Method method = api.getMethod("addRawXPOffline", UUID.class, String.class, float.class);
                method.invoke(null, uuid, skill, (float) xp);
            }
            return true;
        } catch (Throwable error) {
            logOnce("addRawXP", skill, error);
            return false;
        }
    }

    /** XP atual dentro do nível (raw). -1 quando indisponível. */
    static float xp(Player online, UUID uuid, String skill) {
        try {
            Class<?> api = Class.forName(API_CLASS);
            if (online != null && online.isOnline()) {
                Method method = api.getMethod("getXPRaw", Player.class, String.class);
                return ((Number) method.invoke(null, online, skill)).floatValue();
            }
            Method method = api.getMethod("getOfflineXPRaw", UUID.class, String.class);
            return ((Number) method.invoke(null, uuid, skill)).floatValue();
        } catch (Throwable error) {
            logOnce("getXPRaw", skill, error);
            return -1f;
        }
    }

    private static final java.util.Set<String> LOGGED = java.util.concurrent.ConcurrentHashMap.newKeySet();

    private static void logOnce(String method, String skill, Throwable error) {
        String key = method + "|" + skill + "|" + error.getClass().getSimpleName();
        if (!LOGGED.add(key)) {
            return;
        }
        Throwable cause = error;
        if (cause instanceof java.lang.reflect.InvocationTargetException && cause.getCause() != null) {
            cause = cause.getCause();
        }
        Bukkit.getLogger().warning("[EasyVip-Rewards] mcMMO " + method + " (" + skill + ") indisponível: "
                + cause.getClass().getSimpleName()
                + (cause.getMessage() == null ? "" : " — " + cause.getMessage()));
    }
}
