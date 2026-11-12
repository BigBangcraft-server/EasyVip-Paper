package br.com.pedrodalben.easyvip.kit;

import java.util.List;
import java.util.Map;

import org.bukkit.Material;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Contrato do kit (fase 3): conteúdo fechado, versão, mcMMO diferencial. */
class KitContentTest {

    private static final Map<String, Integer> VANILLA_MAX = Map.ofEntries(
            Map.entry("protection", 4), Map.entry("unbreaking", 3), Map.entry("mending", 1),
            Map.entry("respiration", 3), Map.entry("aqua_affinity", 1), Map.entry("feather_falling", 4),
            Map.entry("depth_strider", 3), Map.entry("sharpness", 5), Map.entry("looting", 3),
            Map.entry("efficiency", 5), Map.entry("fortune", 3));

    @Test
    void mcmmoTargetsMatchMatrix() {
        assertEquals(25, KitContent.mcmmoTarget("vip_estelar").values().stream().mapToInt(Integer::intValue).sum());
        assertEquals(75, KitContent.mcmmoTarget("vip_cosmico").values().stream().mapToInt(Integer::intValue).sum());
        assertEquals(150, KitContent.mcmmoTarget("vip_bigbang").values().stream().mapToInt(Integer::intValue).sum());
        for (String skill : KitContent.MCMMO_SKILLS) {
            assertTrue(KitContent.mcmmoTarget("vip_estelar").containsKey(skill));
        }
        assertTrue(KitContent.mcmmoTarget("vip_desconhecido").isEmpty());
    }

    @Test
    void kitStacksMatchSpec() {
        assertEquals(10, KitContent.kitSpec("vip_estelar").size());
        assertEquals(13, KitContent.kitSpec("vip_cosmico").size());
        assertEquals(13, KitContent.kitSpec("vip_bigbang").size());
    }

    @Test
    void netheriteCountIsExactlySpecified() {
        long cosmic = KitContent.kitSpec("vip_cosmico").stream()
                .map(KitContent.KitStack::material)
                .filter(m -> m == Material.NETHERITE_PICKAXE || m == Material.NETHERITE_AXE || m == Material.NETHERITE_SHOVEL)
                .count();
        assertEquals(3, cosmic);
        long bang = KitContent.kitSpec("vip_bigbang").stream()
                .map(KitContent.KitStack::material)
                .filter(m -> m.name().startsWith("NETHERITE_"))
                .count();
        assertEquals(8, bang); // 4 armaduras + espada + 3 ferramentas
    }

    @Test
    void estelarHasNoEnchants() {
        for (var stack : KitContent.kitSpec("vip_estelar")) {
            assertTrue(stack.enchantments().isEmpty(), "Estelar não deve ter encantamentos");
        }
    }

    @Test
    void enchantLevelsAreVanillaMax() {
        for (String tier : List.of("vip_cosmico", "vip_bigbang")) {
            for (var stack : KitContent.kitSpec(tier)) {
                for (Map.Entry<String, Integer> e : stack.enchantments().entrySet()) {
                    Integer max = VANILLA_MAX.get(e.getKey());
                    assertTrue(max != null, "encantamento fora do conjunto fechado: " + e.getKey());
                    assertTrue(e.getValue() <= max, e.getKey() + " acima do vanilla");
                }
            }
        }
    }

    @Test
    void amountsNeverExceedStackLimit() {
        for (String tier : KitContent.KIT_TIERS) {
            for (var stack : KitContent.kitSpec(tier)) {
                assertTrue(stack.amount() > 0 && stack.amount() <= 64);
            }
        }
    }

    @Test
    void cooldownIsThirtyDays() {
        assertEquals(30L * 24 * 60 * 60 * 1000, KitContent.COOLDOWN_MILLIS);
    }
}
