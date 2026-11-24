package de.boondocksulfur.christmas.fabric.cmd;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.context.CommandContext;
import de.boondocksulfur.christmas.fabric.ChristmasSeasonMod;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.server.level.ServerPlayer;

import java.util.function.BiConsumer;

/** {@code /advent [status|<day>]} - advent calendar for players (aliases /adventskalender, /xmasadvent). */
public final class AdventCommand {

    private AdventCommand() {
    }

    public static void register(CommandDispatcher<CommandSourceStack> dispatcher, ChristmasSeasonMod mod) {
        var node = dispatcher.register(Commands.literal("advent")
                .requires(Perms.require(Perms.ADVENT))
                .executes(ctx -> run(ctx, mod, (m, p) -> m.advent().claim(p, 0)))
                .then(Commands.literal("status").executes(ctx -> run(ctx, mod, (m, p) -> m.advent().sendStatus(p))))
                .then(Commands.argument("day", IntegerArgumentType.integer(1, 31))
                        .executes(ctx -> run(ctx, mod, (m, p) -> m.advent().claim(p, IntegerArgumentType.getInteger(ctx, "day"))))));
        for (String alias : new String[]{"adventskalender", "xmasadvent"}) {
            dispatcher.register(Commands.literal(alias).requires(Perms.require(Perms.ADVENT))
                    .executes(ctx -> run(ctx, mod, (m, p) -> m.advent().claim(p, 0)))
                    .redirect(node));
        }
    }

    private static int run(CommandContext<CommandSourceStack> ctx, ChristmasSeasonMod mod,
                           BiConsumer<ChristmasSeasonMod, ServerPlayer> action) {
        ServerPlayer player = ctx.getSource().getPlayer();
        if (player == null) {
            mod.lang().send(ctx.getSource(), "command.players-only");
            return 0;
        }
        action.accept(mod, player);
        return 1;
    }
}
