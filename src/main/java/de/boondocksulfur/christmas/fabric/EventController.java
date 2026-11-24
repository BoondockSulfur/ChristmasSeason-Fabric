package de.boondocksulfur.christmas.fabric;

import de.boondocksulfur.christmas.fabric.biome.BiomeSnowManager;
import de.boondocksulfur.christmas.fabric.util.LanguageManager;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.server.MinecraftServer;

/** Activation and deactivation of the event, shared by {@code /xmas on|off} and later the schedule. */
public final class EventController {

    private final ChristmasSeasonMod mod;

    public EventController(ChristmasSeasonMod mod) {
        this.mod = mod;
    }

    /** @return {@code true} if the event was switched on */
    public boolean activate(CommandSourceStack feedback) {
        LanguageManager lang = mod.lang();
        if (mod.biomes().isRestoring()) {
            lang.send(feedback, "command.on.restore-running");
            return false;
        }
        if (mod.isActive()) {
            lang.send(feedback, "command.on.already-active");
            return false;
        }
        if (!mod.config().getBoolean("biome.enableSnapshot", true)) {
            lang.send(feedback, "command.on.snapshot-disabled");
        }
        mod.setActive(true);
        mod.startFeatures();
        lang.send(feedback, "command.on.success");
        if (mod.config().getBoolean("announcements.onActivate", true)) broadcast("broadcast.event-activated");
        return true;
    }

    /**
     * Switches the event off and restores the biomes in batches. While the event is already off
     * it only retries snapshots an earlier restore could not reset.
     */
    public boolean deactivate(CommandSourceStack feedback) {
        LanguageManager lang = mod.lang();
        BiomeSnowManager biomes = mod.biomes();
        if (biomes.isRestoring()) {
            lang.send(feedback, "command.on.restore-running");
            return false;
        }
        int perTick = Math.max(1, mod.config().getInt("biome.restore.perTick", 4));
        if (!mod.isActive()) {
            lang.send(feedback, "command.off.already-inactive");
            biomes.restoreAll(perTick, null, true);
            return true;
        }
        mod.setActive(false);
        // Keep the database open - the restore needs it and closes it itself
        mod.stopFeatures(false);
        biomes.restoreAll(perTick, null, false);
        lang.send(feedback, "command.off.success");
        if (mod.config().getBoolean("announcements.onDeactivate", true)) broadcast("broadcast.event-deactivated");
        return true;
    }

    private void broadcast(String key) {
        MinecraftServer server = mod.server();
        if (server != null) server.getPlayerList().broadcastSystemMessage(mod.lang().get(key), false);
    }
}
