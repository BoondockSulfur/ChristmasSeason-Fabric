package de.boondocksulfur.christmas.fabric.biome;

import de.boondocksulfur.christmas.fabric.ChristmasSeasonMod;
import de.boondocksulfur.christmas.fabric.util.LanguageManager;
import de.boondocksulfur.christmas.fabric.util.Worlds;
import net.minecraft.server.level.ServerLevel;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Compares the current biomes with a backup database ({@code /xmas biome compare}) and can
 * write the backup state back into every differing chunk ({@code fix-diff}). Only one run at a
 * time; chunks are worked off with the restore budget.
 */
public final class BiomeCompare {

    private final ChristmasSeasonMod mod;
    private final LanguageManager lang;
    private volatile boolean running;
    private volatile boolean fixRunning;

    public BiomeCompare(ChristmasSeasonMod mod) {
        this.mod = mod;
        this.lang = mod.lang();
    }

    public boolean isRunning() {
        return running;
    }

    /** True while fix-diff writes biomes ({@code /xmas on} waits for it). */
    public boolean isFixRunning() {
        return fixRunning;
    }

    /** Blocks of one chunk whose biome differs. */
    public record ChunkDifference(String world, int x, int z, int blocks) {
    }

    /**
     * @param ok          {@code false} if the backup could not be read
     * @param differences differing chunks, most differences first
     */
    public record Result(boolean ok, int total, int identical, List<ChunkDifference> differences, int fixed) {
        public double matchPercentage() {
            return total == 0 ? 0 : identical * 100.0 / total;
        }
    }

    /**
     * Starts a comparison; with {@code fix} every differing chunk is reset to the backup state.
     *
     * @return {@code false} if a comparison is already running
     */
    public boolean start(Path backup, boolean fix, Consumer<Result> done) {
        if (running) return false;
        running = true;
        fixRunning = fix;
        SnapshotDatabase backupDb = new SnapshotDatabase(backup, lang, true);
        mod.scheduler().supplyAsync(() -> {
            if (!Files.exists(backup)) throw new IllegalStateException("backup not found: " + backup.getFileName());
            try {
                backupDb.open();
                return backupDb.getAllChunks();
            } catch (SQLException e) {
                throw new IllegalStateException(e.getMessage(), e);
            }
        }).whenComplete((chunks, error) -> mod.scheduler().runSync(() -> {
            if (error != null) {
                lang.logError("log.compare.error", error.getMessage());
                finish(backupDb, done, new Result(false, 0, 0, List.of(), 0));
                return;
            }
            run(backupDb, chunks, fix, done);
        }));
        return true;
    }

    private void run(SnapshotDatabase backupDb, List<SnapshotDatabase.ChunkCoords> all, boolean fix, Consumer<Result> done) {
        Set<String> missingWorlds = new HashSet<>();
        List<SnapshotDatabase.ChunkCoords> chunks = new ArrayList<>();
        for (SnapshotDatabase.ChunkCoords c : all) {
            if (Worlds.find(mod.server(), c.world()) != null) chunks.add(c);
            else if (missingWorlds.add(c.world())) lang.logWarning("log.biome.world-not-found", c.world());
        }
        lang.logInfo(fix ? "log.compare.fix-start" : "log.compare.start", chunks.size());

        List<ChunkDifference> differences = new ArrayList<>();
        int[] counts = new int[2]; // identical, fixed
        Iterator<SnapshotDatabase.ChunkCoords> coords = chunks.iterator();
        Iterator<ChunkRunner.Job> jobs = new Iterator<>() {
            @Override
            public boolean hasNext() {
                return coords.hasNext();
            }

            @Override
            public ChunkRunner.Job next() {
                SnapshotDatabase.ChunkCoords c = coords.next();
                ServerLevel level = Worlds.find(mod.server(), c.world());
                return new ChunkRunner.Job(level, c.x(), c.z(), chunk -> {
                    Snapshot snapshot;
                    try {
                        snapshot = backupDb.loadChunk(c.world(), c.x(), c.z());
                    } catch (SQLException e) {
                        lang.logWarning("log.biome.chunk-error", c.x(), c.z(), e.getMessage());
                        return false;
                    }
                    if (snapshot == null) return true;
                    int blocks = mod.biomes().countDifferences(chunk, snapshot);
                    if (blocks == 0) {
                        counts[0]++;
                        return true;
                    }
                    differences.add(new ChunkDifference(c.world(), c.x(), c.z(), blocks));
                    if (fix) {
                        mod.biomes().applySnapshot(level, chunk, snapshot);
                        counts[1]++;
                    }
                    return true;
                });
            }
        };
        int perTick = Math.max(1, mod.config().getInt("biome.restore.perTick", 4));
        ChunkRunner.start(mod.scheduler(), jobs, chunks.size(), perTick, false, new ChunkRunner.Listener() {
            @Override
            public void progress(int finished, int total) {
                if (finished % 100 == 0 && finished < total) {
                    lang.logInfo(fix ? "log.compare.fix-progress" : "log.compare.progress", finished, total, differences.size());
                }
            }

            @Override
            public void complete(ChunkRunner.Result result) {
                differences.sort(Comparator.comparingInt(ChunkDifference::blocks).reversed());
                if (fix) lang.logInfo("log.compare.fix-complete", counts[1]);
                else lang.logInfo("log.compare.complete", result.total(), counts[0], differences.size());
                boolean ok = !chunks.isEmpty() || missingWorlds.isEmpty();
                finish(backupDb, done, new Result(ok, result.total(), counts[0], differences, counts[1]));
            }
        });
    }

    private void finish(SnapshotDatabase backupDb, Consumer<Result> done, Result result) {
        backupDb.close();
        running = false;
        fixRunning = false;
        done.accept(result);
    }
}
