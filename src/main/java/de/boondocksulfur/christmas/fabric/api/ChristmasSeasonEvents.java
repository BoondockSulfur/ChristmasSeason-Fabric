package de.boondocksulfur.christmas.fabric.api;

import net.fabricmc.fabric.api.event.Event;
import net.fabricmc.fabric.api.event.EventFactory;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;

/**
 * Events for other mods. All of them fire on the server thread.
 *
 * <pre>
 * ChristmasSeasonEvents.STATE_CHANGED.register((active, cause) -&gt; ...);
 * ChristmasSeasonEvents.ALLOW_GIFT_SPAWN.register((level, pos) -&gt; true);
 * </pre>
 */
public final class ChristmasSeasonEvents {

    private ChristmasSeasonEvents() {
    }

    /** What switched the event on or off. */
    public enum Cause { COMMAND, SCHEDULE }

    /** The event was activated or deactivated. */
    public static final Event<StateChanged> STATE_CHANGED = EventFactory.createArrayBacked(StateChanged.class,
            listeners -> (active, cause) -> {
                for (StateChanged l : listeners) l.onStateChanged(active, cause);
            });

    /** A gift chest is about to be placed; any listener returning {@code false} cancels it. */
    public static final Event<AllowGiftSpawn> ALLOW_GIFT_SPAWN = EventFactory.createArrayBacked(AllowGiftSpawn.class,
            listeners -> (level, pos) -> {
                for (AllowGiftSpawn l : listeners) if (!l.allowGiftSpawn(level, pos)) return false;
                return true;
            });

    /** A player opened a gift chest for the first time. */
    public static final Event<GiftOpened> GIFT_OPENED = EventFactory.createArrayBacked(GiftOpened.class,
            listeners -> (player, pos) -> {
                for (GiftOpened l : listeners) l.onGiftOpened(player, pos);
            });

    /** A player is about to open an advent door; any listener returning {@code false} cancels it. */
    public static final Event<AllowAdventClaim> ALLOW_ADVENT_CLAIM = EventFactory.createArrayBacked(AllowAdventClaim.class,
            listeners -> (player, day) -> {
                for (AllowAdventClaim l : listeners) if (!l.allowAdventClaim(player, day)) return false;
                return true;
            });

    @FunctionalInterface
    public interface StateChanged {
        void onStateChanged(boolean active, Cause cause);
    }

    @FunctionalInterface
    public interface AllowGiftSpawn {
        boolean allowGiftSpawn(ServerLevel level, BlockPos pos);
    }

    @FunctionalInterface
    public interface GiftOpened {
        void onGiftOpened(ServerPlayer player, BlockPos pos);
    }

    @FunctionalInterface
    public interface AllowAdventClaim {
        boolean allowAdventClaim(ServerPlayer player, int day);
    }
}
