package de.boondocksulfur.christmas.fabric.cmd;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.context.CommandContext;
import de.boondocksulfur.christmas.fabric.ChristmasSeasonMod;
import de.boondocksulfur.christmas.fabric.util.LanguageManager;
import de.boondocksulfur.christmas.fabric.util.Worlds;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.server.level.ServerLevel;

/** {@code /xmas} admin command. Further subcommands are added with the features they control. */
public final class XmasCommand {

    private XmasCommand() {
    }

    public static void register(CommandDispatcher<CommandSourceStack> dispatcher, ChristmasSeasonMod mod) {
        dispatcher.register(Commands.literal("xmas")
                .requires(Perms.require(Perms.ADMIN))
                .executes(ctx -> usage(ctx, mod))
                .then(Commands.literal("on").executes(ctx -> mod.events().activate(ctx.getSource()) ? 1 : 0))
                .then(Commands.literal("off").executes(ctx -> mod.events().deactivate(ctx.getSource()) ? 1 : 0))
                .then(Commands.literal("status").executes(ctx -> status(ctx, mod)))
                .then(Commands.literal("reload").executes(ctx -> reload(ctx, mod)))
                .then(Commands.literal("debug")
                        .executes(ctx -> debug(ctx, mod, false))
                        .then(Commands.literal("verbose").executes(ctx -> debug(ctx, mod, true)))));
    }

    private static int usage(CommandContext<CommandSourceStack> ctx, ChristmasSeasonMod mod) {
        mod.lang().send(ctx.getSource(), "command.usage");
        return 1;
    }

    private static int status(CommandContext<CommandSourceStack> ctx, ChristmasSeasonMod mod) {
        LanguageManager lang = mod.lang();
        CommandSourceStack source = ctx.getSource();
        String on = lang.raw("command.status.active");
        String off = lang.raw("command.status.inactive");
        ServerLevel primary = Worlds.snowWorlds(source.getServer(), mod.config()).stream().findFirst().orElse(null);
        boolean storm = primary != null && primary.isRaining();
        lang.send(source, "command.status.message", mod.isActive() ? on : off, storm ? on : off);
        lang.send(source, "command.status.worlds", String.join(", ", Worlds.snowWorldEntries(mod.config())));
        int chunks = mod.biomes().getSnapshotChunkCount();
        if (chunks >= 0) lang.send(source, "command.status.snapshot", chunks);
        if (mod.biomes().isRestoring()) lang.send(source, "command.status.restoring", mod.biomes().getRestoreProgress());
        return 1;
    }

    private static int reload(CommandContext<CommandSourceStack> ctx, ChristmasSeasonMod mod) {
        LanguageManager lang = mod.lang();
        if (mod.biomes().isRestoring()) {
            lang.send(ctx.getSource(), "command.on.restore-running");
            return 0;
        }
        try {
            mod.reloadAll();
            lang.send(ctx.getSource(), "command.reload.success");
            return 1;
        } catch (java.io.IOException e) {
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
        LanguageManager lang = mod.lang();
        if (verbose) {
            boolean state = !mod.isVerboseDebugMode();
            mod.setVerboseDebugMode(state);
            lang.send(ctx.getSource(), state ? "command.debug.verbose-on" : "command.debug.verbose-off");
        } else {
            boolean state = !mod.isDebugMode();
            mod.setDebugMode(state);
            mod.setVerboseDebugMode(false);
            lang.send(ctx.getSource(), state ? "command.debug.on" : "command.debug.off");
        }
        return 1;
    }
}
