package de.boondocksulfur.christmas.fabric.cmd;

import me.lucko.fabric.api.permissions.v0.Permissions;
import net.fabricmc.fabric.api.permission.v1.PermissionContext;
import net.fabricmc.fabric.api.permission.v1.PermissionPredicates;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.server.permissions.PermissionLevel;
import net.minecraft.world.entity.Entity;

import java.util.function.Predicate;

/**
 * Permission nodes of the mod. A permissions mod such as LuckPerms decides if one is
 * installed; otherwise admin nodes require operator level 2 and player nodes are granted
 * to everyone, matching the defaults of the Paper plugin.
 */
public final class Perms {

    public static final Node ADMIN = new Node("xmas.admin", PermissionLevel.GAMEMASTERS);
    public static final Node ADVENT = new Node("xmas.advent", PermissionLevel.ALL);
    public static final Node OPT_OUT = new Node("xmas.optout", PermissionLevel.ALL);
    /** Not granted by default, also not to operators. */
    public static final String BYPASS_SNOWMEN = "xmas.bypass.snowmen";

    private Perms() {
    }

    /**
     * Command requirement. Command nodes only accept checks the command tree can describe,
     * so the check is wrapped in a Fabric permission predicate; without a command source it
     * falls back to the operator level.
     */
    public static Predicate<CommandSourceStack> require(Node node) {
        return PermissionPredicates.custom(context -> {
            CommandSourceStack source = context.get(PermissionContext.COMMAND_SOURCE_STACK);
            return source != null ? check(source, node) : context.permissionLevel().isEqualOrHigherThan(node.fallback());
        }, node.fallback() == PermissionLevel.ALL);
    }

    public static boolean check(CommandSourceStack source, Node node) {
        return Permissions.check(source, node.name(), node.fallback());
    }

    public static boolean check(Entity entity, Node node) {
        return Permissions.check(entity, node.name(), node.fallback());
    }

    public static boolean hasBypass(Entity entity, String name) {
        return Permissions.check(entity, name, false);
    }

    public record Node(String name, PermissionLevel fallback) {
    }
}
