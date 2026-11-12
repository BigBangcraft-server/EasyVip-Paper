package br.com.pedrodalben.easyvip.kit;

import java.util.List;
import java.util.Map;

import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.Registry;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.inventory.ItemStack;

/**
 * Conteúdo fechado dos kits VIP do survival BigBangCraft.
 * A mudança de conteúdo exige bump de KIT_VERSION (controle de resgates antigos).
 *
 * Contrato (etapa 3):
 *  - ids de tier: vip_estelar, vip_cosmico, vip_bigbang
 *  - cooldown global por jogador: 30 dias desde a última entrega COMPLETA
 *  - mcMMO diferencial: total por conta = maior tier já recebido (não mensal)
 */
public final class KitContent {

    /** Definição de dados puros (testável sem servidor). */
    public record KitStack(Material material, int amount, Map<String, Integer> enchantments) {
    }

    public static final int KIT_VERSION = 1;
    public static final long COOLDOWN_MILLIS = 30L * 24L * 60L * 60L * 1000L;

    public static final List<String> KIT_TIERS = List.of("vip_estelar", "vip_cosmico", "vip_bigbang");
    public static final List<String> MCMMO_SKILLS = List.of("Mining", "Woodcutting", "Excavation", "Herbalism", "Fishing");

    private KitContent() {
    }

    /** Bônus total de mcMMO por conta para o maior tier já recebido (por habilidade). */
    public static Map<String, Integer> mcmmoTarget(String tierId) {
        return switch (tierId) {
            case "vip_estelar" -> Map.of("Mining", 5, "Woodcutting", 5, "Excavation", 5, "Herbalism", 5, "Fishing", 5);
            case "vip_cosmico" -> Map.of("Mining", 15, "Woodcutting", 15, "Excavation", 15, "Herbalism", 15, "Fishing", 15);
            case "vip_bigbang" -> Map.of("Mining", 30, "Woodcutting", 30, "Excavation", 30, "Herbalism", 30, "Fishing", 30);
            default -> Map.of();
        };
    }

    private static List<KitStack> supplies() {
        return List.of(
                new KitStack(Material.SHIELD, 1, Map.of()),
                new KitStack(Material.COOKED_BEEF, 32, Map.of()),
                new KitStack(Material.TORCH, 64, Map.of()),
                new KitStack(Material.OAK_LOG, 64, Map.of()),
                new KitStack(Material.WHITE_BED, 1, Map.of()));
    }

    private static Map<String, Integer> armor() {
        return Map.of("protection", 4, "unbreaking", 3, "mending", 1);
    }

    private static Map<String, Integer> tools() {
        return Map.of("efficiency", 5, "unbreaking", 3, "mending", 1);
    }

    private static Map<String, Integer> sword() {
        return Map.of("sharpness", 5, "looting", 3, "unbreaking", 3, "mending", 1);
    }

    /** Especificação do kit (dados puros, ordem estável). */
    public static List<KitStack> kitSpec(String tierId) {
        return switch (tierId) {
            case "vip_estelar" -> List.of(
                    new KitStack(Material.DIAMOND_PICKAXE, 1, Map.of()),
                    new KitStack(Material.DIAMOND_AXE, 1, Map.of()),
                    new KitStack(Material.DIAMOND_SHOVEL, 1, Map.of()),
                    new KitStack(Material.DIAMOND_HOE, 1, Map.of()),
                    new KitStack(Material.DIAMOND_SWORD, 1, Map.of()),
                    new KitStack(Material.SHIELD, 1, Map.of()),
                    new KitStack(Material.COOKED_BEEF, 32, Map.of()),
                    new KitStack(Material.TORCH, 64, Map.of()),
                    new KitStack(Material.OAK_LOG, 64, Map.of()),
                    new KitStack(Material.WHITE_BED, 1, Map.of()));
            case "vip_cosmico" -> List.of(
                    new KitStack(Material.DIAMOND_HELMET, 1, armor()),
                    new KitStack(Material.DIAMOND_CHESTPLATE, 1, armor()),
                    new KitStack(Material.DIAMOND_LEGGINGS, 1, armor()),
                    new KitStack(Material.DIAMOND_BOOTS, 1, armor()),
                    new KitStack(Material.DIAMOND_SWORD, 1, sword()),
                    new KitStack(Material.NETHERITE_PICKAXE, 1, Map.of("efficiency", 5, "fortune", 3, "unbreaking", 3, "mending", 1)),
                    new KitStack(Material.NETHERITE_AXE, 1, tools()),
                    new KitStack(Material.NETHERITE_SHOVEL, 1, tools()),
                    new KitStack(Material.SHIELD, 1, Map.of()),
                    new KitStack(Material.COOKED_BEEF, 32, Map.of()),
                    new KitStack(Material.TORCH, 64, Map.of()),
                    new KitStack(Material.OAK_LOG, 64, Map.of()),
                    new KitStack(Material.WHITE_BED, 1, Map.of()));
            case "vip_bigbang" -> List.of(
                    new KitStack(Material.NETHERITE_HELMET, 1, Map.of("protection", 4, "unbreaking", 3, "mending", 1, "respiration", 3, "aqua_affinity", 1)),
                    new KitStack(Material.NETHERITE_CHESTPLATE, 1, armor()),
                    new KitStack(Material.NETHERITE_LEGGINGS, 1, armor()),
                    new KitStack(Material.NETHERITE_BOOTS, 1, Map.of("protection", 4, "unbreaking", 3, "mending", 1, "feather_falling", 4, "depth_strider", 3)),
                    new KitStack(Material.NETHERITE_SWORD, 1, sword()),
                    new KitStack(Material.NETHERITE_PICKAXE, 1, Map.of("efficiency", 5, "fortune", 3, "unbreaking", 3, "mending", 1)),
                    new KitStack(Material.NETHERITE_AXE, 1, tools()),
                    new KitStack(Material.NETHERITE_SHOVEL, 1, tools()),
                    new KitStack(Material.SHIELD, 1, Map.of()),
                    new KitStack(Material.COOKED_BEEF, 32, Map.of()),
                    new KitStack(Material.TORCH, 64, Map.of()),
                    new KitStack(Material.OAK_LOG, 64, Map.of()),
                    new KitStack(Material.WHITE_BED, 1, Map.of()));
            default -> List.of();
        };
    }

    /** Constrói os ItemStacks reais (apenas em runtime, com registry disponível). */
    public static List<ItemStack> kitItems(String tierId) {
        List<ItemStack> out = new java.util.ArrayList<>();
        for (KitStack spec : kitSpec(tierId)) {
            ItemStack stack = new ItemStack(spec.material(), spec.amount());
            if (!spec.enchantments().isEmpty()) {
                for (var e : spec.enchantments().entrySet()) {
                    Enchantment enchantment = Registry.ENCHANTMENT.get(NamespacedKey.minecraft(e.getKey()));
                    if (enchantment == null) {
                        throw new IllegalStateException("Encantamento desconhecido: " + e.getKey());
                    }
                    stack.addUnsafeEnchantment(enchantment, e.getValue());
                }
            }
            out.add(stack);
        }
        return out;
    }
}
