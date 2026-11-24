package de.boondocksulfur.christmas.fabric.cmd;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.context.CommandContext;
import de.boondocksulfur.christmas.fabric.ChristmasSeasonMod;
import de.boondocksulfur.christmas.fabric.util.LanguageManager;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;

/** {@code /xmas} admin command. Further subcommands are added with the features they control. */
public final class XmasCommand {

    private XmasCommand() {
    }

    public static void register(CommandDispatcher<CommandSourceStack> dispatcher, ChristmasSeasonMod mod) {
        dispatcher.register(Commands.literal("xmas")
                .requires(Perms.require(Perms.ADMIN))
                .executes(ctx -> usage(ctx, mod))
                .then(Commands.literal("reload").executes(ctx -> reload(ctx, mod)))
                .then(Commands.literal("debug")
                        .executes(ctx -> debug(ctx, mod, false))
                        .then(Commands.literal("verbose").executes(ctx -> debug(ctx, mod, true)))));
    }

    private static int usage(CommandContext<CommandSourceStack> ctx, ChristmasSeasonMod mod) {
        mod.lang().send(ctx.getSource(), "command.usage");
        return 1;
    }

    private static int reload(CommandContext<CommandSourceStack> ctx, ChristmasSeasonMod mod) {
        LanguageManager lang = mod.lang();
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
