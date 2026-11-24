package de.boondocksulfur.christmas.fabric.mob;

import de.boondocksulfur.christmas.fabric.ChristmasSeasonMod;
import de.boondocksulfur.christmas.fabric.data.Markers;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;

import java.util.EnumSet;
import java.util.Locale;
import java.util.Set;
import java.util.StringJoiner;
import java.util.UUID;

/**
 * Per-player opt-out of the festive mobs ({@code /xmasoptout}). An opted-out player gets no
 * spawns of that mob type and is never the target of its effects. The choice is stored on the
 * player and survives restarts and deaths.
 */
public final class OptOut {

    private static final String MARK = "optout";

    public enum Category {
        WICHTEL, ELVES, SNOWMEN;

        public String id() {
            return name().toLowerCase(Locale.ROOT);
        }

        public static Category byId(String id) {
            for (Category c : values()) if (c.id().equalsIgnoreCase(id)) return c;
            return null;
        }
    }

    private OptOut() {
    }

    public static boolean isOptedOut(ServerPlayer player, Category category) {
        return read(player).contains(category);
    }

    /** Opt-out of an online player; offline players count as not opted out. */
    public static boolean isOptedOut(UUID player, Category category) {
        MinecraftServer server = ChristmasSeasonMod.get().server();
        ServerPlayer online = server != null ? server.getPlayerList().getPlayer(player) : null;
        return online != null && isOptedOut(online, category);
    }

    public static void set(ServerPlayer player, Category category, boolean out) {
        Set<Category> set = read(player);
        if (out) set.add(category);
        else set.remove(category);
        if (set.isEmpty()) {
            Markers.remove(player, MARK);
            return;
        }
        StringJoiner joined = new StringJoiner(",");
        for (Category c : set) joined.add(c.id());
        Markers.set(player, MARK, joined.toString());
    }

    private static Set<Category> read(ServerPlayer player) {
        Set<Category> set = EnumSet.noneOf(Category.class);
        String stored = Markers.get(player, MARK);
        if (stored == null) return set;
        for (String id : stored.split(",")) {
            Category c = Category.byId(id.trim());
            if (c != null) set.add(c);
        }
        return set;
    }
}
