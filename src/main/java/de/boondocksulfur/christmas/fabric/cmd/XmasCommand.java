package de.boondocksulfur.christmas.fabric.cmd;

import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.suggestion.SuggestionProvider;
import de.boondocksulfur.christmas.fabric.biome.BiomeCompare;
import de.boondocksulfur.christmas.fabric.biome.BiomeRules;
import de.boondocksulfur.christmas.fabric.biome.BiomeSnowManager;
import de.boondocksulfur.christmas.fabric.ChristmasSeasonMod;
import de.boondocksulfur.christmas.fabric.EventController;
import de.boondocksulfur.christmas.fabric.util.LanguageManager;
import de.boondocksulfur.christmas.fabric.util.LegacyText;
import de.boondocksulfur.christmas.fabric.util.Worlds;
import net.minecraft.commands.arguments.DimensionArgument;
import net.minecraft.commands.arguments.IdentifierArgument;
import net.minecraft.commands.arguments.IntegerArgument;
import net.minecraft.commands.arguments.StringArgument;
import net.minecraft.commands.Commands;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.suggestions.SuggestionContext;
import net.minecraft.commands.suggestions.SuggestionProviders;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.Registries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.biome.Biome;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** {@code /xmas} admin command. */
public final class XmasCommand {

    private static final SuggestionProvider<CommandSourceStack> BIOMES = SuggestionProviders.serverOnly((server, ctx, builder) ->
            SuggestionContext.suggestResource(server.registryAccess().lookupOrThrow(Registries.BIOME).keySet(), builder));

    private XmasCommand() {
    }

    public static void register(CommandDispatcher<CommandSourceStack> dispatcher, ChristmasSeasonMod mod) {
        SuggestionProvider<CommandSourceStack> backupIds = SuggestionProviders.serverOnly((server, ctx, builder) ->
                SuggestionContext.suggest(mod.backups().listAll().keySet(), builder));
        SuggestionProvider<CommandSourceStack> features = SuggestionProviders.serverOnly((server, ctx, builder) ->
                SuggestionContext.suggest(EventController.FEATURES.keySet(), builder));

        dispatcher.register(Commands.literal("xmas")
                .requires(Perms.require(Perms.ADMIN))
                .executes(ctx -> send(ctx, mod, "command.usage"))
                .then(Commands.literal("on").executes(ctx -> mod.events().activate(ctx.getSource()) ? 1 : 0))
                .then(Commands.literal("off").executes(ctx -> mod.events().deactivate(ctx.getSource()) ? 1 : 0))
                .then(Commands.literal("status").executes(ctx -> status(ctx, mod)))
                .then(Commands.literal("reload").executes(ctx -> reload(ctx, mod)))
                .then(Commands.literal("debug")
                        .executes(ctx -> debug(ctx, mod, false))
                        .then(Commands.literal("verbose").executes(ctx -> debug(ctx, mod, true))))
                .then(storm(mod))
                .then(Commands.literal("update")
                        .executes(ctx -> send(ctx, mod, "command.update.usage"))
                        .then(Commands.literal("check").executes(ctx -> {
                            mod.updates().checkCommand(ctx.getSource());
                            return 1;
                        })))
                .then(Commands.literal("stats")
                        .executes(ctx -> stats(ctx, mod, null))
                        .then(Commands.argument("player", StringArgument.word())
                                .executes(ctx -> stats(ctx, mod, StringArgument.getString(ctx, "player")))))
                .then(biome(mod, backupIds))
                .then(backup(mod, backupIds))
                .then(Commands.literal("feature")
                        .executes(ctx -> featureList(ctx, mod))
                        .then(Commands.argument("name", StringArgument.word()).suggests(features)
                                .executes(ctx -> featureStatus(ctx, mod))
                                .then(Commands.literal("on").executes(ctx -> featureSet(ctx, mod, true)))
                                .then(Commands.literal("off").executes(ctx -> featureSet(ctx, mod, false))))));

        OptOutCommand.register(dispatcher, mod);
        AdventCommand.register(dispatcher, mod);

        dispatcher.register(Commands.literal("xmasgift")
                .requires(Perms.require(Perms.ADMIN))
                .executes(ctx -> {
                    ServerPlayer player = ctx.getSource().getPlayer();
                    if (player == null) return send(ctx, mod, "command.players-only");
                    return send(ctx, mod, mod.gifts().spawnGift(player.level(), player.blockPosition()) ? "gift.spawned" : "gift.spawn-failed");
                }));
    }

    private static int send(CommandContext<CommandSourceStack> ctx, ChristmasSeasonMod mod, String key, Object... args) {
        mod.lang().send(ctx.getSource(), key, args);
        return 1;
    }

    /** The restore owns the database: commands that close or replace it have to wait. */
    private static boolean rejectWhileRestoring(CommandContext<CommandSourceStack> ctx, ChristmasSeasonMod mod) {
        if (!mod.biomes().isRestoring()) return false;
        send(ctx, mod, "command.on.restore-running");
        return true;
    }

    // ------------------------------------------------------------- status / reload / debug

    private static int status(CommandContext<CommandSourceStack> ctx, ChristmasSeasonMod mod) {
        LanguageManager lang = mod.lang();
        CommandSourceStack source = ctx.getSource();
        String on = lang.raw("command.status.active");
        String off = lang.raw("command.status.inactive");
        boolean storm = mod.storms().isStorming();
        lang.send(source, "command.status.message", mod.isActive() ? on : off, storm ? on : off);
        lang.send(source, "command.status.worlds", String.join(", ", Worlds.snowWorldEntries(mod.config())));
        lang.send(source, "command.status.region", mod.regions().status());
        lang.send(source, "command.status.objects", mod.gifts().getTrackedCount(), mod.decorations().getTrackedCount(),
                mod.wichtel().getTrackedCount(), mod.snowmen().getTrackedCount());
        int chunks = mod.biomes().getSnapshotChunkCount();
        if (chunks >= 0) lang.send(source, "command.status.snapshot", chunks);
        if (mod.biomes().isRestoring()) lang.send(source, "command.status.restoring", mod.biomes().getRestoreProgress());
        if (mod.biomes().isConvertRunning()) lang.send(source, "command.status.converting", mod.biomes().getConvertProgress());
        if (mod.config().getBoolean("schedule.enabled", false)) {
            lang.send(source, "command.status.schedule", mod.events().daysUntilStart(), mod.events().daysLeft());
        }
        lang.send(source, "command.status.gifts-opened", mod.stats().getTotalGiftsOpened());
        return 1;
    }

    private static int stats(CommandContext<CommandSourceStack> ctx, ChristmasSeasonMod mod, String playerName) {
        var stats = mod.stats();
        send(ctx, mod, "command.stats.header", stats.getTotalGiftsOpened());
        int rank = 1;
        for (Map.Entry<String, Integer> entry : stats.getTop(10)) {
            send(ctx, mod, "command.stats.entry", rank++, entry.getKey(), entry.getValue());
        }
        java.util.UUID target;
        String name;
        if (playerName != null) {
            ServerPlayer online = ctx.getSource().getServer().getPlayerList().getPlayerByName(playerName);
            target = online != null ? online.getUUID() : stats.findByName(playerName);
            if (target == null) return send(ctx, mod, "command.stats.unknown-player", playerName);
            name = online != null ? online.getPlainTextName() : stats.nameOf(target);
        } else {
            ServerPlayer self = ctx.getSource().getPlayer();
            if (self == null) return 1;
            target = self.getUUID();
            name = self.getPlainTextName();
        }
        return send(ctx, mod, "command.stats.player", name, stats.getGiftsOpened(target), mod.advent().getClaimedDays(target).size());
    }

    private static int reload(CommandContext<CommandSourceStack> ctx, ChristmasSeasonMod mod) {
        LanguageManager lang = mod.lang();
        if (rejectWhileRestoring(ctx, mod)) return 0;
        try {
            mod.reloadAll();
            lang.send(ctx.getSource(), "command.reload.success");
            return 1;
        } catch (IOException e) {
            lang.logError("log.reload-error", e.getMessage());
            lang.send(ctx.getSource(), "command.reload.error");
            return 0;
        } catch (RuntimeException e) {
            ChristmasSeasonMod.LOGGER.error("Reload failed", e);
            lang.send(ctx.getSource(), "command.reload.error");
            return 0;
        }
    }

    private static int debug(CommandContext<CommandSourceStack> ctx, ChristmasSeasonMod mod, boolean verbose) {
        if (verbose) {
            boolean state = !mod.isVerboseDebugMode();
            mod.setVerboseDebugMode(state);
            return send(ctx, mod, state ? "command.debug.verbose-on" : "command.debug.verbose-off");
        }
        boolean state = !mod.isDebugMode();
        mod.setDebugMode(state);
        mod.setVerboseDebugMode(false);
        return send(ctx, mod, state ? "command.debug.on" : "command.debug.off");
    }

    // ------------------------------------------------------------- storm

    private static LiteralArgumentBuilder<CommandSourceStack> storm(ChristmasSeasonMod mod) {
        return Commands.literal("storm")
                .executes(ctx -> send(ctx, mod, "command.storm.usage"))
                .then(Commands.literal("on").executes(ctx -> {
                    mod.storms().setStorm(true);
                    return send(ctx, mod, "command.storm.on");
                }))
                .then(Commands.literal("off").executes(ctx -> {
                    mod.storms().setStorm(false);
                    return send(ctx, mod, "command.storm.off");
                }))
                .then(Commands.literal("toggle").executes(ctx -> {
                    boolean state = !mod.storms().isStorming();
                    mod.storms().setStorm(state);
                    return send(ctx, mod, "command.storm.toggle", stateText(mod, state));
                }))
                .then(Commands.literal("status").executes(ctx ->
                        send(ctx, mod, "command.storm.status", stateText(mod, mod.storms().isStorming()))))
                .then(Commands.literal("pulse")
                        .executes(ctx -> pulse(ctx, mod, 5))
                        .then(Commands.argument("seconds", IntegerArgument.integer(1))
                                .executes(ctx -> pulse(ctx, mod, IntegerArgument.getInteger(ctx, "seconds")))));
    }

    private static String stateText(ChristmasSeasonMod mod, boolean on) {
        return mod.lang().raw(on ? "command.status.active" : "command.status.inactive");
    }

    private static int pulse(CommandContext<CommandSourceStack> ctx, ChristmasSeasonMod mod, int seconds) {
        if (Worlds.snowWorlds(ctx.getSource().getServer(), mod.config()).isEmpty()) {
            return send(ctx, mod, "command.storm.pulse.world-not-found");
        }
        mod.storms().pulse(seconds);
        return send(ctx, mod, "command.storm.pulse.success", seconds);
    }

    // ------------------------------------------------------------- biome

    private static LiteralArgumentBuilder<CommandSourceStack> biome(ChristmasSeasonMod mod,
                                                                      SuggestionProvider<CommandSourceStack> backupIds) {
        return Commands.literal("biome")
                .executes(ctx -> send(ctx, mod, "command.biome.usage"))
                .then(Commands.literal("set")
                        .executes(ctx -> send(ctx, mod, "command.biome.set.usage"))
                        .then(Commands.argument("biome", IdentifierArgument.id()).suggests(BIOMES)
                                .executes(ctx -> biomeSet(ctx, mod, 0))
                                .then(Commands.argument("radius", IntegerArgument.integer(0))
                                        .executes(ctx -> biomeSet(ctx, mod, IntegerArgument.getInteger(ctx, "radius"))))))
                .then(Commands.literal("info").executes(ctx -> biomeInfo(ctx, mod)))
                .then(Commands.literal("status").executes(ctx -> biomeStatus(ctx, mod)))
                .then(Commands.literal("restore").executes(ctx -> send(ctx, mod, "command.biome.restore.disabled")))
                .then(Commands.literal("clearsnap").executes(ctx -> clearSnapshot(ctx, mod)))
                .then(Commands.literal("compare")
                        .executes(ctx -> send(ctx, mod, "command.biome.compare.usage"))
                        .then(Commands.argument("backup", StringArgument.word()).suggests(backupIds)
                                .executes(ctx -> compare(ctx, mod, false, false))))
                .then(Commands.literal("fix-diff")
                        .executes(ctx -> send(ctx, mod, "command.biome.fix-diff.usage"))
                        .then(Commands.argument("backup", StringArgument.word()).suggests(backupIds)
                                .executes(ctx -> compare(ctx, mod, true, false))
                                .then(Commands.literal("confirm").executes(ctx -> compare(ctx, mod, true, true)))))
                .then(Commands.literal("convert-all")
                        .executes(ctx -> convertAll(ctx, mod, -1, null, false))
                        .then(Commands.literal("cancel").executes(ctx -> {
                            mod.biomes().cancelConvertAll();
                            return send(ctx, mod, "command.biome.convert-all.cancelled");
                        }))
                        .then(Commands.argument("radius", IntegerArgument.integer(1))
                                .executes(ctx -> convertAll(ctx, mod, IntegerArgument.getInteger(ctx, "radius"), null, false))
                                .then(Commands.argument("world", DimensionArgument.dimension())
                                        .executes(ctx -> convertAll(ctx, mod, IntegerArgument.getInteger(ctx, "radius"),
                                                DimensionArgument.getDimension(ctx, "world"), false))
                                        .then(Commands.literal("confirm")
                                                .executes(ctx -> convertAll(ctx, mod, IntegerArgument.getInteger(ctx, "radius"),
                                                        DimensionArgument.getDimension(ctx, "world"), true))))));
    }

    /** Reports why an active event cannot convert chunks. */
    private static boolean rejectConversion(CommandContext<CommandSourceStack> ctx, ChristmasSeasonMod mod) {
        if (!mod.isActive() || mod.biomes().isConversionAllowed()) return false;
        send(ctx, mod, "command.biome.conversion-unavailable");
        return true;
    }

    private static int biomeSet(CommandContext<CommandSourceStack> ctx, ChristmasSeasonMod mod, int radius) {
        ServerPlayer player = ctx.getSource().getPlayer();
        if (player == null) return send(ctx, mod, "command.players-only");
        Holder<Biome> biome = BiomeRules.byName(player.level(), IdentifierArgument.getId(ctx, "biome").toString()).orElse(null);
        if (biome == null) return send(ctx, mod, "command.biome.set.unknown-biome");
        if (radius > BiomeSnowManager.MAX_SET_RADIUS) {
            return send(ctx, mod, "command.biome.set.radius-too-large", radius, BiomeSnowManager.MAX_SET_RADIUS);
        }
        if (rejectConversion(ctx, mod)) return 0;
        int handled = mod.biomes().setBiomeAround(player, biome, radius);
        if (handled < 0) return send(ctx, mod, "command.biome.set.only-active");
        return send(ctx, mod, "command.biome.set.success", handled);
    }

    private static int biomeInfo(CommandContext<CommandSourceStack> ctx, ChristmasSeasonMod mod) {
        ServerPlayer player = ctx.getSource().getPlayer();
        if (player == null) return send(ctx, mod, "command.players-only");
        LanguageManager lang = mod.lang();
        BlockPos pos = player.blockPosition();
        BiomeSnowManager.ColumnInfo info = mod.biomes().inspect(player.level(), pos);
        String yes = lang.raw("command.biome.info.yes"), no = lang.raw("command.biome.info.no");
        send(ctx, mod, "command.biome.info.header", pos.getX(), pos.getY(), pos.getZ());
        send(ctx, mod, "command.biome.info.current", info.current(),
                BiomeRules.isNaturallySnowy(info.current()) ? yes : no, BiomeRules.isNaturallyIcy(info.current()) ? yes : no);
        if (info.hasSnapshot() && info.original() != null) {
            send(ctx, mod, "command.biome.info.original", info.original(),
                    BiomeRules.isNaturallySnowy(info.original()) ? yes : no, BiomeRules.isNaturallyIcy(info.original()) ? yes : no);
        } else {
            send(ctx, mod, "command.biome.info.no-snapshot");
        }
        send(ctx, mod, "command.biome.info.flags", info.excluded() ? yes : no, info.processed() ? yes : no, info.manual() ? yes : no);
        return send(ctx, mod, "command.biome.info.range", info.minY(), info.maxY());
    }

    private static int biomeStatus(CommandContext<CommandSourceStack> ctx, ChristmasSeasonMod mod) {
        send(ctx, mod, "command.biome.status.header");
        try {
            long[] stats = mod.biomes().databaseStats();
            if (stats == null) return send(ctx, mod, "command.biome.status.db-inactive");
            send(ctx, mod, "command.biome.status.db-active");
            send(ctx, mod, "command.biome.status.db-chunks", stats[0]);
            return send(ctx, mod, "command.biome.status.db-size", String.format(Locale.ROOT, "%.2f", stats[1] / (1024.0 * 1024.0)));
        } catch (SQLException e) {
            return send(ctx, mod, "command.biome.status.db-error", e.getMessage());
        }
    }

    private static int clearSnapshot(CommandContext<CommandSourceStack> ctx, ChristmasSeasonMod mod) {
        if (rejectWhileRestoring(ctx, mod)) return 0;
        if (mod.isActive()) return send(ctx, mod, "command.biome.clearsnap.blocked-active");
        if (!mod.backups().hasSafeBackup() && !mod.backups().hasTimestampBackups()) {
            return send(ctx, mod, "command.biome.clearsnap.no-backup");
        }
        return send(ctx, mod, mod.biomes().clearSnapshot() ? "command.biome.clearsnap.success" : "command.biome.clearsnap.failed");
    }

    private static int compare(CommandContext<CommandSourceStack> ctx, ChristmasSeasonMod mod, boolean fix, boolean confirmed) {
        String id = StringArgument.getString(ctx, "backup");
        Path backup = mod.backups().resolve(id);
        if (backup == null) return send(ctx, mod, "log.backup.invalid-id");
        if (fix && !confirmed) {
            send(ctx, mod, "command.biome.fix-diff.warning");
            return send(ctx, mod, "command.biome.fix-diff.confirm", id);
        }
        if (rejectWhileRestoring(ctx, mod)) return 0;
        // While the event runs, the bubble would convert the fixed chunks again
        if (fix && mod.isActive()) return send(ctx, mod, "command.biome.fix-diff.blocked-active");
        CommandSourceStack source = ctx.getSource();
        LanguageManager lang = mod.lang();
        boolean started = mod.compare().start(backup, fix, result -> {
            if (fix) {
                lang.send(source, result.ok() ? "command.biome.fix-diff.done" : "command.biome.fix-diff.failed", result.fixed());
                return;
            }
            if (!result.ok()) {
                lang.send(source, "command.biome.compare.failed");
                return;
            }
            lang.send(source, "command.biome.compare.header");
            lang.send(source, "command.biome.compare.backup", backup.getFileName());
            lang.send(source, "command.biome.compare.compared", result.total());
            lang.send(source, "command.biome.compare.identical", result.identical(),
                    String.format(Locale.ROOT, "%.1f", result.matchPercentage()));
            lang.send(source, "command.biome.compare.differences", result.differences().size());
            if (!result.differences().isEmpty()) {
                lang.send(source, "command.biome.compare.top-header");
                for (int i = 0; i < Math.min(5, result.differences().size()); i++) {
                    BiomeCompare.ChunkDifference d = result.differences().get(i);
                    lang.send(source, "command.biome.compare.top-entry-blocks", i + 1, d.x(), d.z(), d.blocks());
                }
                lang.send(source, "command.biome.compare.fix-hint", id);
            }
            lang.send(source, "command.biome.compare.footer");
        });
        if (!started) return send(ctx, mod, "command.biome.compare.already-running");
        return send(ctx, mod, fix ? "command.biome.fix-diff.running" : "command.biome.compare.running");
    }

    private static int convertAll(CommandContext<CommandSourceStack> ctx, ChristmasSeasonMod mod, int radius,
                                  ServerLevel world, boolean confirmed) {
        BiomeSnowManager biomes = mod.biomes();
        if (!mod.isActive()) return send(ctx, mod, "command.biome.convert-all.only-active");
        if (rejectConversion(ctx, mod)) return 0;
        if (biomes.isConvertRunning()) return send(ctx, mod, "command.biome.convert-all.running", biomes.getConvertProgress());
        if (radius < 0) radius = mod.config().getInt("biome.convertAll.radiusChunks", 64);
        if (radius > BiomeSnowManager.MAX_CONVERT_RADIUS) {
            return send(ctx, mod, "command.biome.convert-all.radius-too-large", radius, BiomeSnowManager.MAX_CONVERT_RADIUS);
        }
        CommandSourceStack source = ctx.getSource();
        if (world == null) {
            ServerPlayer player = source.getPlayer();
            world = player != null && Worlds.isSnowWorld(source.getServer(), mod.config(), player.level())
                    ? player.level()
                    : Worlds.snowWorlds(source.getServer(), mod.config()).stream().findFirst().orElse(null);
        }
        if (world == null || !Worlds.isSnowWorld(source.getServer(), mod.config(), world)) {
            return send(ctx, mod, "command.biome.convert-all.not-snow-world");
        }
        int total = (2 * radius + 1) * (2 * radius + 1);
        String worldId = Worlds.id(world);
        if (!confirmed) {
            send(ctx, mod, "command.biome.convert-all.warning", total, worldId);
            return send(ctx, mod, "command.biome.convert-all.confirm", radius, worldId);
        }
        boolean started = biomes.startConvertAll(world, radius, message -> {
            source.sendSystemMessage(LegacyText.parse(message));
            if (source.getPlayer() != null) ChristmasSeasonMod.LOGGER.info(message);
        });
        return send(ctx, mod, started ? "command.biome.convert-all.started" : "command.biome.convert-all.only-active", total, worldId);
    }

    // ------------------------------------------------------------- backup

    private static LiteralArgumentBuilder<CommandSourceStack> backup(ChristmasSeasonMod mod,
                                                                       SuggestionProvider<CommandSourceStack> backupIds) {
        return Commands.literal("backup")
                .executes(ctx -> send(ctx, mod, "command.backup.usage"))
                .then(Commands.literal("list").executes(ctx -> backupList(ctx, mod)))
                .then(Commands.literal("create").executes(ctx -> {
                    CommandSourceStack source = ctx.getSource();
                    send(ctx, mod, "command.backup.creating");
                    mod.scheduler().supplyAsync(() -> mod.backups().createTimestampBackup())
                            .whenComplete((ok, error) -> mod.scheduler().runSync(() -> mod.lang().send(source,
                                    Boolean.TRUE.equals(ok) ? "command.backup.created" : "command.backup.create-failed")));
                    return 1;
                }))
                .then(Commands.literal("restore")
                        .executes(ctx -> send(ctx, mod, "log.backup.restore-usage"))
                        .then(Commands.argument("id", StringArgument.word()).suggests(backupIds)
                                .executes(ctx -> backupRestore(ctx, mod, false))
                                .then(Commands.literal("confirm").executes(ctx -> backupRestore(ctx, mod, true)))))
                .then(Commands.literal("clear")
                        .executes(ctx -> send(ctx, mod, "command.backup.clear-confirm", mod.backups().countRotatingBackups()))
                        .then(Commands.literal("confirm").executes(ctx -> send(ctx, mod, "log.backup.cleared", mod.backups().clearAll()))));
    }

    private static int backupList(CommandContext<CommandSourceStack> ctx, ChristmasSeasonMod mod) {
        Map<String, Path> backups = mod.backups().listAll();
        send(ctx, mod, "log.backup.list-header");
        if (backups.isEmpty()) {
            send(ctx, mod, "log.backup.list-empty");
        } else {
            int i = 1;
            for (Map.Entry<String, Path> entry : backups.entrySet()) {
                long kb;
                try {
                    kb = Files.size(entry.getValue()) / 1024;
                } catch (IOException e) {
                    kb = 0;
                }
                send(ctx, mod, "log.backup.list-entry", i++, entry.getKey(), kb);
            }
        }
        return send(ctx, mod, "log.backup.list-footer");
    }

    private static int backupRestore(CommandContext<CommandSourceStack> ctx, ChristmasSeasonMod mod, boolean confirmed) {
        String id = StringArgument.getString(ctx, "id");
        if (mod.isActive()) return send(ctx, mod, "command.backup.blocked-active");
        Path backup = mod.backups().resolve(id);
        if (backup == null) return send(ctx, mod, "log.backup.invalid-id");
        if (!confirmed) {
            send(ctx, mod, "log.backup.restore-confirm");
            send(ctx, mod, "log.backup.restore-warning");
            return send(ctx, mod, "log.backup.restore-command", id);
        }
        if (rejectWhileRestoring(ctx, mod)) return 0;
        send(ctx, mod, "command.backup.restoring");
        return send(ctx, mod, mod.backups().restoreBackup(backup) ? "command.backup.restored" : "command.backup.restore-failed");
    }

    // ------------------------------------------------------------- feature

    private static int featureList(CommandContext<CommandSourceStack> ctx, ChristmasSeasonMod mod) {
        send(ctx, mod, "command.feature.usage");
        List<String> parts = new ArrayList<>();
        for (String feature : EventController.FEATURES.keySet()) {
            parts.add((mod.events().isFeatureEnabled(feature) ? "&a" : "&c") + feature);
        }
        ctx.getSource().sendSystemMessage(LegacyText.parse(String.join("&7, ", parts)));
        return 1;
    }

    private static int featureStatus(CommandContext<CommandSourceStack> ctx, ChristmasSeasonMod mod) {
        String feature = StringArgument.getString(ctx, "name").toLowerCase(Locale.ROOT);
        if (!EventController.FEATURES.containsKey(feature)) return send(ctx, mod, "command.feature.unknown", feature);
        return send(ctx, mod, mod.events().isFeatureEnabled(feature) ? "command.feature.status-on" : "command.feature.status-off", feature);
    }

    private static int featureSet(CommandContext<CommandSourceStack> ctx, ChristmasSeasonMod mod, boolean enabled) {
        String feature = StringArgument.getString(ctx, "name").toLowerCase(Locale.ROOT);
        if (!EventController.FEATURES.containsKey(feature)) return send(ctx, mod, "command.feature.unknown", feature);
        if (rejectWhileRestoring(ctx, mod)) return 0;
        try {
            if (!mod.events().setFeatureEnabled(feature, enabled)) return send(ctx, mod, "command.reload.error");
        } catch (IOException e) {
            mod.lang().logError("log.reload-error", e.getMessage());
            return send(ctx, mod, "command.reload.error");
        }
        return send(ctx, mod, enabled ? "command.feature.enabled" : "command.feature.disabled", feature);
    }
}
