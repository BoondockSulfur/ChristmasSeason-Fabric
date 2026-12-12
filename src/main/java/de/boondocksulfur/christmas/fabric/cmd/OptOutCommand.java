package de.boondocksulfur.christmas.fabric.cmd;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.context.CommandContext;
import de.boondocksulfur.christmas.fabric.ChristmasSeasonMod;
import de.boondocksulfur.christmas.fabric.mob.OptOut;
import de.boondocksulfur.christmas.fabric.util.LanguageManager;
import net.minecraft.commands.arguments.StringArgument;
import net.minecraft.commands.Commands;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.suggestions.SuggestionContext;
import net.minecraft.commands.suggestions.SuggestionProviders;
import net.minecraft.server.level.ServerPlayer;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * {@code /xmasoptout [wichtel|elves|snowmen|all]}: players switch the festive mobs off for
 * themselves. Without an argument the current state is shown; a category toggles.
 */
public final class OptOutCommand {

    private OptOutCommand() {
    }

    public static void register(CommandDispatcher<CommandSourceStack> dispatcher, ChristmasSeasonMod mod) {
        List<String> choices = new ArrayList<>();
        for (OptOut.Category c : OptOut.Category.values()) choices.add(c.id());
        choices.add("all");
        var node = dispatcher.register(Commands.literal("xmasoptout")
                .requires(Perms.require(Perms.OPT_OUT))
                .executes(ctx -> status(ctx, mod))
                .then(Commands.argument("category", StringArgument.word())
                        .suggests(SuggestionProviders.serverOnly((server, ctx, builder) -> SuggestionContext.suggest(choices, builder)))
                        .executes(ctx -> toggle(ctx, mod, StringArgument.getString(ctx, "category")))));
        dispatcher.register(Commands.literal("wichteloptout").requires(Perms.require(Perms.OPT_OUT)).redirect(node));
    }

    private static int status(CommandContext<CommandSourceStack> ctx, ChristmasSeasonMod mod) {
        ServerPlayer player = ctx.getSource().getPlayer();
        LanguageManager lang = mod.lang();
        if (player == null) {
            lang.send(ctx.getSource(), "command.players-only");
            return 0;
        }
        lang.send(ctx.getSource(), "optout.status-header");
        for (OptOut.Category c : OptOut.Category.values()) {
            lang.send(ctx.getSource(), "optout.status-line", lang.raw("optout.category." + c.id()),
                    lang.raw(OptOut.isOptedOut(player, c) ? "optout.state-off" : "optout.state-on"));
        }
        lang.send(ctx.getSource(), "optout.usage");
        return 1;
    }

    private static int toggle(CommandContext<CommandSourceStack> ctx, ChristmasSeasonMod mod, String arg) {
        ServerPlayer player = ctx.getSource().getPlayer();
        LanguageManager lang = mod.lang();
        if (player == null) {
            lang.send(ctx.getSource(), "command.players-only");
            return 0;
        }
        String id = arg.toLowerCase(Locale.ROOT);
        if (id.equals("all")) {
            boolean anyActive = false;
            for (OptOut.Category c : OptOut.Category.values()) anyActive |= !OptOut.isOptedOut(player, c);
            for (OptOut.Category c : OptOut.Category.values()) OptOut.set(player, c, anyActive);
            lang.send(ctx.getSource(), anyActive ? "optout.opted-out" : "optout.opted-in", lang.raw("optout.category.all"));
            return 1;
        }
        OptOut.Category category = OptOut.Category.byId(id);
        if (category == null) {
            lang.send(ctx.getSource(), "optout.usage");
            return 0;
        }
        boolean out = !OptOut.isOptedOut(player, category);
        OptOut.set(player, category, out);
        lang.send(ctx.getSource(), out ? "optout.opted-out" : "optout.opted-in", lang.raw("optout.category." + category.id()));
        return 1;
    }
}
