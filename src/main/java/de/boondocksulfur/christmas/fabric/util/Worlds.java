package de.boondocksulfur.christmas.fabric.util;

import de.boondocksulfur.christmas.fabric.config.ConfigSection;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * World naming between config and server. A world is stored by its dimension id
 * ({@code minecraft:overworld}); in the config it may also be written as the bare path
 * ({@code overworld}) or with the folder-style names of Paper servers ({@code world},
 * {@code world_nether}, {@code world_the_end}, based on {@code level-name}).
 */
public final class Worlds {

    private Worlds() {
    }

    /** Stable id of a world, used in the database and in messages. */
    public static String id(Level level) {
        return level.dimension().identifier().toString();
    }

    /** True if a config entry names this world. */
    public static boolean matches(MinecraftServer server, ServerLevel level, String entry) {
        if (entry == null || entry.isBlank()) return false;
        String name = entry.trim();
        Identifier id = level.dimension().identifier();
        if (name.equals(id.toString())) return true;
        if (id.getNamespace().equals("minecraft") && name.equals(id.getPath())) return true;

        String levelName = server.getWorldData().getLevelName();
        if (level.dimension() == Level.OVERWORLD) return name.equals(levelName);
        if (level.dimension() == Level.NETHER) return name.equals(levelName + "_nether");
        if (level.dimension() == Level.END) return name.equals(levelName + "_the_end");
        return false;
    }

    /** Resolves a config entry or stored id to a loaded world, or {@code null}. */
    public static ServerLevel find(MinecraftServer server, String entry) {
        for (ServerLevel level : server.getAllLevels()) {
            if (matches(server, level, entry)) return level;
        }
        return null;
    }

    /**
     * Configured snow world entries: {@code snowWorld} plus the {@code snowWorlds} list,
     * duplicates removed, order preserved.
     */
    public static List<String> snowWorldEntries(ConfigSection config) {
        Set<String> names = new LinkedHashSet<>();
        String single = config.getString("snowWorld", null);
        if (single != null && !single.isBlank()) names.add(single.trim());
        for (String entry : config.getStringList("snowWorlds")) {
            if (!entry.isBlank()) names.add(entry.trim());
        }
        if (names.isEmpty()) names.add("minecraft:overworld");
        return new ArrayList<>(names);
    }

    /** Loaded snow worlds. */
    public static List<ServerLevel> snowWorlds(MinecraftServer server, ConfigSection config) {
        List<ServerLevel> result = new ArrayList<>();
        for (String entry : snowWorldEntries(config)) {
            ServerLevel level = find(server, entry);
            if (level != null && !result.contains(level)) result.add(level);
        }
        return result;
    }

    public static boolean isSnowWorld(MinecraftServer server, ConfigSection config, Level level) {
        if (!(level instanceof ServerLevel serverLevel)) return false;
        for (String entry : snowWorldEntries(config)) {
            if (matches(server, serverLevel, entry)) return true;
        }
        return false;
    }
}
