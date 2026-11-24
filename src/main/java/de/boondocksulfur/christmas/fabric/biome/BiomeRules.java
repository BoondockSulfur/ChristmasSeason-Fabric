package de.boondocksulfur.christmas.fabric.biome;

import net.minecraft.core.Holder;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.biome.Biome;

import java.util.Locale;
import java.util.Optional;

/** Biome lookups and the name-based rules shared with the Paper plugin. */
public final class BiomeRules {

    private BiomeRules() {
    }

    /**
     * Resolves a config name ({@code SNOWY_PLAINS}, {@code snowy_plains},
     * {@code terralith:alpine_grove}) to a registered biome.
     */
    public static Optional<Holder.Reference<Biome>> byName(ServerLevel level, String name) {
        if (name == null || name.isBlank()) return Optional.empty();
        String normalized = name.trim().toLowerCase(Locale.ROOT);
        Identifier id = Identifier.tryParse(normalized.contains(":") ? normalized : "minecraft:" + normalized);
        if (id == null) return Optional.empty();
        Registry<Biome> registry = level.registryAccess().lookupOrThrow(Registries.BIOME);
        return registry.get(ResourceKey.create(Registries.BIOME, id));
    }

    /** Resolves a stored namespaced key; empty if the biome no longer exists (removed data pack). */
    public static Optional<Holder.Reference<Biome>> byKey(ServerLevel level, String key) {
        Identifier id = Identifier.tryParse(key);
        if (id == null) return Optional.empty();
        return level.registryAccess().lookupOrThrow(Registries.BIOME).get(ResourceKey.create(Registries.BIOME, id));
    }

    /** Namespaced key of a biome, {@code minecraft:plains} if it has none. */
    public static String key(Holder<Biome> biome) {
        return biome.unwrapKey().map(k -> k.identifier().toString()).orElse("minecraft:plains");
    }

    private static String path(Holder<Biome> biome) {
        return biome == null ? "" : biome.unwrapKey().map(k -> k.identifier().getPath()).orElse("").toLowerCase(Locale.ROOT);
    }

    /** Cave biomes (dripstone, lush caves, deep dark and custom ones). */
    public static boolean isCave(Holder<Biome> biome) {
        String name = path(biome);
        return name.contains("cave") || name.contains("deep_dark");
    }

    /** Nether, End and cave biomes are never converted (custom biomes with these words included). */
    public static boolean isAllowedToChange(Holder<Biome> biome) {
        if (biome == null) return false;
        String name = path(biome);
        return !(name.contains("nether") || name.contains("crimson") || name.contains("warped")
                || name.contains("basalt") || name.contains("soul") || name.contains("end")
                || name.contains("cave") || name.contains("deep_dark"));
    }

    /** Biomes that naturally carry snow layers (restore must not remove them). */
    public static boolean isNaturallySnowy(String key) {
        String name = pathOf(key);
        return name.contains("snowy") || name.contains("frozen") || name.contains("ice")
                || name.equals("grove") || name.equals("jagged_peaks");
    }

    /** Biomes that naturally contain ice (restore must not remove it). */
    public static boolean isNaturallyIcy(String key) {
        String name = pathOf(key);
        return name.contains("frozen") || name.contains("ice") || name.contains("snowy")
                || name.equals("grove") || name.equals("jagged_peaks");
    }

    private static String pathOf(String key) {
        if (key == null) return "";
        int colon = key.indexOf(':');
        return (colon >= 0 ? key.substring(colon + 1) : key).toLowerCase(Locale.ROOT);
    }
}
