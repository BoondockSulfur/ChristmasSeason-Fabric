package de.boondocksulfur.christmas.fabric.integration;

import de.boondocksulfur.christmas.fabric.ChristmasSeasonMod;
import eu.pb4.placeholders.api.PlaceholderResult;
import eu.pb4.placeholders.api.Placeholders;
import eu.pb4.placeholders.api.ServerPlaceholderContext;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerPlayer;

import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Placeholders for the Text Placeholder API, written as {@code %xmas:<name>%} in mods that
 * support it. Same names as the PlaceholderAPI expansion of the Paper plugin.
 */
public final class PlaceholderIntegration {

    private PlaceholderIntegration() {
    }

    public static void register(ChristmasSeasonMod mod) {
        server("active", () -> String.valueOf(mod.isActive()));
        server("snowstorm", () -> String.valueOf(mod.storms().isStorming()));
        server("days_until_start", () -> String.valueOf(mod.events().daysUntilStart()));
        server("days_left", () -> String.valueOf(mod.events().daysLeft()));
        server("gifts_opened_total", () -> String.valueOf(mod.stats().getTotalGiftsOpened()));
        server("tracked_mobs", () -> String.valueOf(mod.wichtel().getTrackedCount() + mod.snowmen().getTrackedCount()));
        server("tracked_gifts", () -> String.valueOf(mod.gifts().getTrackedCount()));
        player("gifts_opened", p -> String.valueOf(mod.stats().getGiftsOpened(p.getUUID())));
        player("advent_claimed", p -> String.valueOf(mod.advent().getClaimedDays(p.getUUID()).size()));
        player("advent_today", p -> {
            int day = mod.advent().currentDay();
            if (day < 0) return "closed";
            return mod.advent().getClaimedDays(p.getUUID()).contains(day) ? "claimed" : "open";
        });
    }

    private static Identifier id(String name) {
        return Identifier.fromNamespaceAndPath("xmas", name);
    }

    private static void server(String name, Supplier<String> value) {
        Placeholders.registerServer(id(name), (ServerPlaceholderContext ctx, String arg) -> PlaceholderResult.value(value.get()));
    }

    private static void player(String name, Function<ServerPlayer, String> value) {
        Placeholders.registerServer(id(name), (ServerPlaceholderContext ctx, String arg) -> ctx.hasServerPlayer()
                ? PlaceholderResult.value(value.apply(ctx.serverPlayer()))
                : PlaceholderResult.invalid("No player"));
    }
}
