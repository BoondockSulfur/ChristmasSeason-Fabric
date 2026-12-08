package de.boondocksulfur.christmas.fabric.gift;

import de.boondocksulfur.christmas.fabric.ChristmasSeasonMod;
import de.boondocksulfur.christmas.fabric.util.LegacyText;
import net.minecraft.core.Holder;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.Container;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.ItemLore;
import net.minecraft.world.item.enchantment.Enchantment;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Parses loot lists from the config and builds item stacks.
 *
 * <p>Two entry formats are accepted in every loot list:
 * <pre>
 *   - DIAMOND:2                 # simple: ITEM[:amount]
 *   - material: DIAMOND         # extended
 *     amount: 1-3               # fixed number or range
 *     weight: 5                 # relative pick chance (default 1)
 *     name: "&amp;bFrozen Diamond"
 *     lore: ["&amp;7Found under the tree"]
 *     enchantments: {sharpness: 2, unbreaking: 1}
 *     glow: true
 *     model: "christmasseason:icicle"   # item_model from the resource pack
 *     commands: ["give %player% minecraft:emerald 4"]   # advent rewards only
 * </pre>
 * Item and enchantment names are vanilla names ({@code DIAMOND}, {@code diamond}) or
 * namespaced ids ({@code minecraft:diamond}).
 */
public final class LootManager {

    /** One parsed loot entry; {@code item == null} for command-only entries. */
    public record LootEntry(Item item, int minAmount, int maxAmount, double weight, String name, List<String> lore,
                            Map<String, Integer> enchantments, boolean glow, List<String> commands, Identifier model) {
        public boolean isCommandOnly() {
            return item == null;
        }
    }

    private final ChristmasSeasonMod mod;
    private final Map<String, List<LootEntry>> cache = new ConcurrentHashMap<>();

    public LootManager(ChristmasSeasonMod mod) {
        this.mod = mod;
    }

    /** Drops the parsed cache (config reload). */
    public void reload() {
        cache.clear();
    }

    /** Parsed entries of the loot list at the config path (cached). */
    public List<LootEntry> getList(String path) {
        return cache.computeIfAbsent(path, p -> parse(mod.config().getList(p), p));
    }

    /** Parses a raw config list; invalid entries are skipped with a warning. */
    public List<LootEntry> parse(List<?> raw, String path) {
        List<LootEntry> result = new ArrayList<>();
        if (raw == null) return result;
        for (Object o : raw) {
            LootEntry entry = parseEntry(o, path);
            if (entry != null) result.add(entry);
        }
        return result;
    }

    private LootEntry parseEntry(Object o, String path) {
        if (o instanceof String s) {
            String[] split = splitItemAmount(s);
            Item item = resolveItem(split[0]);
            if (item == null) {
                mod.lang().logWarning("log.config.unknown-material", split[0], path);
                return null;
            }
            int amount = split[1] == null ? 1 : Math.max(1, Integer.parseInt(split[1]));
            return new LootEntry(item, amount, amount, 1.0, null, List.of(), Map.of(), false, List.of(), null);
        }
        if (o instanceof Map<?, ?> map) {
            List<String> commands = toStringList(map.get("commands"));
            Item item = null;
            Object material = map.get("material");
            if (material != null) {
                item = resolveItem(String.valueOf(material));
                if (item == null) {
                    mod.lang().logWarning("log.config.unknown-material", String.valueOf(material), path);
                    return null;
                }
            } else if (commands.isEmpty()) {
                mod.lang().logWarning("log.config.loot-entry-invalid", path);
                return null;
            }
            int[] amount = parseRange(map.get("amount"));
            double weight = map.get("weight") instanceof Number n ? Math.max(0.0, n.doubleValue()) : 1.0;
            String name = map.get("name") != null ? String.valueOf(map.get("name")) : null;
            boolean glow = map.get("glow") != null && Boolean.parseBoolean(String.valueOf(map.get("glow")));
            Map<String, Integer> enchantments = new LinkedHashMap<>();
            if (map.get("enchantments") instanceof Map<?, ?> em) {
                for (Map.Entry<?, ?> e : em.entrySet()) {
                    int level = e.getValue() instanceof Number n ? Math.max(1, n.intValue()) : 1;
                    enchantments.put(String.valueOf(e.getKey()), level);
                }
            }
            Identifier model = null;
            if (map.get("model") != null) {
                model = de.boondocksulfur.christmas.fabric.mob.Appearance.parseModelKey(String.valueOf(map.get("model")));
                if (model == null) mod.lang().logWarning("log.config.invalid-loot-model", String.valueOf(map.get("model")), path);
            }
            return new LootEntry(item, amount[0], amount[1], weight, name, toStringList(map.get("lore")), enchantments, glow, commands, model);
        }
        mod.lang().logWarning("log.config.loot-entry-invalid", path);
        return null;
    }

    /** Resolves {@code DIAMOND}, {@code diamond} or {@code minecraft:diamond}; {@code null} if unknown. */
    public static Item resolveItem(String name) {
        Identifier id = toId(name);
        if (id == null || !BuiltInRegistries.ITEM.containsKey(id)) return null;
        return BuiltInRegistries.ITEM.getValue(id);
    }

    private static Identifier toId(String name) {
        if (name == null) return null;
        String n = name.trim().toLowerCase(Locale.ROOT);
        return Identifier.tryParse(n.contains(":") ? n : "minecraft:" + n);
    }

    /**
     * Splits the simple format into item and amount: {@code "minecraft:diamond:2"} gives
     * {@code {"minecraft:diamond", "2"}}, {@code "DIAMOND"} gives {@code {"DIAMOND", null}}.
     */
    public static String[] splitItemAmount(String entry) {
        String t = entry.trim();
        int i = t.lastIndexOf(':');
        if (i > 0) {
            String amount = t.substring(i + 1).trim();
            if (!amount.isEmpty() && amount.length() <= 9 && amount.chars().allMatch(Character::isDigit)) {
                return new String[]{t.substring(0, i).trim(), amount};
            }
        }
        return new String[]{t, null};
    }

    private static List<String> toStringList(Object o) {
        if (o instanceof List<?> list) {
            List<String> out = new ArrayList<>();
            for (Object x : list) out.add(String.valueOf(x));
            return out;
        }
        if (o instanceof String s) return List.of(s);
        return List.of();
    }

    /** "3" gives [3,3], "1-4" gives [1,4]; anything else [1,1]. */
    static int[] parseRange(Object o) {
        if (o instanceof Number n) return new int[]{Math.max(1, n.intValue()), Math.max(1, n.intValue())};
        if (o instanceof String s) {
            String[] p = s.trim().split("-");
            try {
                int a = Integer.parseInt(p[0].trim());
                int b = p.length > 1 ? Integer.parseInt(p[1].trim()) : a;
                return new int[]{Math.max(1, Math.min(a, b)), Math.max(1, Math.max(a, b))};
            } catch (NumberFormatException ignored) {
                // falls through to the default
            }
        }
        return new int[]{1, 1};
    }

    /** Random number from a "min-max" config value. */
    public static int randomInRange(String value, int defMin, int defMax) {
        int[] r = value == null ? new int[]{defMin, defMax} : parseRange(value);
        return r[0] + ThreadLocalRandom.current().nextInt(r[1] - r[0] + 1);
    }

    /** Weighted random pick; {@code null} for an empty list. */
    public LootEntry pick(List<LootEntry> entries) {
        if (entries == null || entries.isEmpty()) return null;
        double total = 0;
        for (LootEntry e : entries) total += e.weight();
        if (total <= 0) return entries.get(ThreadLocalRandom.current().nextInt(entries.size()));
        double r = ThreadLocalRandom.current().nextDouble() * total;
        for (LootEntry e : entries) {
            r -= e.weight();
            if (r <= 0) return e;
        }
        return entries.getLast();
    }

    /** Builds the item stack for an entry (random amount within its range); {@code null} for command-only entries. */
    public ItemStack build(LootEntry entry) {
        if (entry.isCommandOnly()) return null;
        int amount = entry.minAmount() + ThreadLocalRandom.current().nextInt(entry.maxAmount() - entry.minAmount() + 1);
        ItemStack stack = new ItemStack(entry.item(), Math.max(1, amount));
        if (entry.name() != null) stack.set(DataComponents.CUSTOM_NAME, plain(entry.name()));
        if (!entry.lore().isEmpty()) {
            List<Component> lines = new ArrayList<>();
            for (String line : entry.lore()) lines.add(plain(line));
            stack.set(DataComponents.LORE, new ItemLore(lines));
        }
        MinecraftServer server = mod.server();
        if (server != null) {
            for (Map.Entry<String, Integer> e : entry.enchantments().entrySet()) {
                Holder<Enchantment> enchantment = resolveEnchantment(server, e.getKey());
                if (enchantment == null) {
                    mod.lang().logWarning("log.config.unknown-enchantment", e.getKey(), "loot");
                    continue;
                }
                stack.enchant(enchantment, e.getValue());
            }
        }
        if (entry.glow()) stack.set(DataComponents.ENCHANTMENT_GLINT_OVERRIDE, true);
        if (entry.model() != null) stack.set(DataComponents.ITEM_MODEL, entry.model());
        return stack;
    }

    private static Holder<Enchantment> resolveEnchantment(MinecraftServer server, String name) {
        Identifier id = toId(name);
        if (id == null) return null;
        return server.registryAccess().lookupOrThrow(Registries.ENCHANTMENT)
                .get(ResourceKey.create(Registries.ENCHANTMENT, id)).orElse(null);
    }

    /** Item texts are shown without the default italic style. */
    private static Component plain(String legacy) {
        return LegacyText.parse(legacy).withStyle(style -> style.withItalic(false));
    }

    /** Adds a stack to a container, merging with matching stacks first. Returns the rest that did not fit. */
    public static ItemStack addToContainer(Container container, ItemStack stack) {
        for (int slot = 0; slot < container.getContainerSize() && !stack.isEmpty(); slot++) {
            ItemStack existing = container.getItem(slot);
            if (!existing.isEmpty() && ItemStack.isSameItemSameComponents(existing, stack)) {
                int move = Math.min(stack.getCount(), existing.getMaxStackSize() - existing.getCount());
                if (move > 0) {
                    existing.grow(move);
                    stack.shrink(move);
                }
            }
        }
        for (int slot = 0; slot < container.getContainerSize() && !stack.isEmpty(); slot++) {
            if (container.getItem(slot).isEmpty()) {
                container.setItem(slot, stack.copy());
                stack.setCount(0);
            }
        }
        container.setChanged();
        return stack;
    }
}
