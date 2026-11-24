package de.boondocksulfur.christmas.fabric;

import de.boondocksulfur.christmas.fabric.util.TaskScheduler;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.chunk.LevelChunk;

import de.boondocksulfur.christmas.fabric.gift.DecorationManager;
import de.boondocksulfur.christmas.fabric.mob.EventMobs;
import net.minecraft.world.entity.Entity;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

/**
 * Keeps event objects (gift chests, event mobs) in loaded chunks in line with the event state: adopted while the event
 * is active, removed otherwise. One budgeted scan of all loaded chunks; the state is read when
 * a chunk's turn comes, so a scan that overlaps an on/off switch never acts on the old state.
 * Chunks that load later are handled by the chunk load hook.
 */
public final class LoadedObjectSync {

    private static final int CHUNKS_PER_TICK = 64;

    private final ChristmasSeasonMod mod;
    private TaskScheduler.Task scan;

    private record Entry(ServerLevel level, LevelChunk chunk) {
    }

    public LoadedObjectSync(ChristmasSeasonMod mod) {
        this.mod = mod;
    }

    /** Starts a scan of all loaded chunks; a running scan is replaced. */
    public void start() {
        cancel();
        MinecraftServer server = mod.server();
        if (server == null) return;
        Deque<Entry> queue = new ArrayDeque<>();
        for (ServerLevel level : server.getAllLevels()) {
            level.getChunkSource().chunkMap.forEachReadyToSendChunk(chunk -> queue.add(new Entry(level, chunk)));
            List<Entity> mobs = new ArrayList<>();
            for (Entity entity : level.getAllEntities()) {
                if (EventMobs.isEventMob(entity) || DecorationManager.isDecoration(entity)) mobs.add(entity);
            }
            for (Entity entity : mobs) syncEntity(level, entity);
        }
        scan = mod.scheduler().runTimer(1L, 1L, () -> {
            for (int i = 0; i < CHUNKS_PER_TICK && !queue.isEmpty(); i++) {
                Entry entry = queue.poll();
                LevelChunk current = entry.level().getChunkSource().getChunkNow(entry.chunk().getPos().x(), entry.chunk().getPos().z());
                if (current != null) syncChunk(entry.level(), current);
            }
            if (queue.isEmpty()) cancel();
        });
    }

    public void cancel() {
        if (scan != null) {
            scan.cancel();
            scan = null;
        }
    }

    /** Adopts (event active) or removes one event mob or decoration item. */
    public void syncEntity(ServerLevel level, Entity entity) {
        boolean active = mod.isActive();
        mod.wichtel().sync(level, entity, active);
        mod.snowmen().sync(level, entity, active);
        mod.decorations().sync(level, entity, active);
    }

    /** Adopts or removes the event objects of one loaded chunk. */
    public void syncChunk(ServerLevel level, LevelChunk chunk) {
        mod.gifts().syncChunk(level, chunk, mod.isActive());
    }
}
