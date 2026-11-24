package de.boondocksulfur.christmas.fabric;

import de.boondocksulfur.christmas.fabric.util.TaskScheduler;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.chunk.LevelChunk;

import java.util.ArrayDeque;
import java.util.Deque;

/**
 * Keeps event objects in loaded chunks in line with the event state: adopted while the event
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

    /** Adopts or removes the event objects of one loaded chunk. */
    public void syncChunk(ServerLevel level, LevelChunk chunk) {
        mod.gifts().syncChunk(level, chunk, mod.isActive());
    }
}
