package de.boondocksulfur.christmas.fabric.biome;

import de.boondocksulfur.christmas.fabric.ChristmasSeasonMod;
import de.boondocksulfur.christmas.fabric.config.ConfigSection;
import de.boondocksulfur.christmas.fabric.util.LanguageManager;
import de.boondocksulfur.christmas.fabric.util.TaskScheduler;
import de.boondocksulfur.christmas.fabric.util.Worlds;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.SectionPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.levelgen.Heightmap;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static net.minecraft.world.level.block.Blocks.AIR;
import static net.minecraft.world.level.block.Blocks.BLUE_ICE;
import static net.minecraft.world.level.block.Blocks.ICE;
import static net.minecraft.world.level.block.Blocks.PACKED_ICE;
import static net.minecraft.world.level.block.Blocks.SNOW;
import static net.minecraft.world.level.block.Blocks.WATER;

/**
 * Turns the surface biomes around players into the configured winter biome while the event
 * is active and restores the originals from the SQLite snapshot on {@code /xmas off}.
 *
 * <p>Everything runs on the server thread. One timer collects the chunks around each player
 * into per-player pending sets every interval and works off {@code perTickBudget} chunks per
 * interval, spread over its ticks, nearest first, players in turn.
 *
 * <p>Minecraft stores a biome per block; only the sections with changed blocks are rewritten
 * ({@link LevelChunkSection#fillBiome}) and clients receive only a biome packet.
 */
public final class BiomeSnowManager {

    /** Smallest height of the changed Y range. */
    private static final int MIN_RANGE_HEIGHT = 4;
    /** Clean-up looks this many blocks beyond the changed Y range (biome blur at the range border). */
    private static final int CLEANUP_MARGIN = 8;
    private static final int DEFAULT_MIN_CHANGE_Y = 50;
    private static final int DEFAULT_MAX_CHANGE_Y = 200;
    private static final int MAX_PROCESSED_CACHE = 5000;
    private static final int MAX_BORDER_CACHE = 20000;
    private static final long SNAPSHOT_WARNING_INTERVAL_MS = 30_000L;
    /** Pending chunks further than this beyond the view distance move to the missed queue. */
    private static final int PENDING_RANGE_MARGIN = 2;
    private static final int MAX_MISSED = 20000;
    private static final long RECHECK_DELAY_TICKS = 40L;
    /** Cave biome blocks this close below the surface are converted like surface blocks. */
    private static final int CAVE_SURFACE_MARGIN = 4;
    private static final int ADAPTIVE_INTERVAL_TICKS = 40;
    /** Strip of neighbour chunks that biome blur can reach. */
    private static final int STRIP = 4;
    private static final int[][] QUICK_SAMPLES = {{0, 0}, {15, 0}, {0, 15}, {15, 15}, {8, 8}, {0, 8}, {15, 8}, {8, 0}, {8, 15}};

    private final ChristmasSeasonMod mod;
    private final LanguageManager lang;
    private final TaskScheduler scheduler;
    private SnapshotDatabase db;
    /** Snow and ice formed by the weather during the event, written to {@link #db} in batches. */
    private final FormedBlocks formedBlocks = new FormedBlocks();
    private TaskScheduler.Task formedFlushTask;
    private static final long FORMED_FLUSH_TICKS = 600L;

    private TaskScheduler.Task bubbleTask;
    private final Map<UUID, Set<ChunkKey>> playerPending = new HashMap<>();
    private int playerTurn;

    /** Chunks already converted; bounded, the oldest entries are re-checked later. */
    private final Set<ChunkKey> processed = new LinkedHashSet<>();
    /** Chunks set manually via {@code /xmas biome set}; never overwritten by the bubble. */
    private final Set<ChunkKey> manual = new HashSet<>();
    /** Y layout of chunks known to have a snapshot (saves a query per visit). */
    private final Map<ChunkKey, Snapshot.Layout> knownLayouts = new HashMap<>();
    /** Neighbour chunks whose pre-event surface masks are already stored. */
    private final Set<ChunkKey> borderRecorded = new HashSet<>();
    /** Chunks a player left behind unconverted; they move to {@link #missedReady} once loaded. */
    private final Set<ChunkKey> missed = new LinkedHashSet<>();
    /** Loaded missed chunks, converted with the budget the players leave unused. */
    private final Set<ChunkKey> missedReady = new LinkedHashSet<>();
    /** Chunks with a pending re-check after blocks above a cave biome were removed. */
    private final Set<ChunkKey> recheckScheduled = new HashSet<>();

    private volatile boolean restoreRunning;
    private ResourceKey<Biome> targetKey = Biomes.SNOWY_PLAINS;
    private Holder<Biome> target;
    /** Biomes listed in {@code biome.exclude.biomes}, resolved once per start; never converted. */
    private Set<ResourceKey<Biome>> excludedBiomes = Set.of();
    /** The snapshot database should be available but could not be opened: nothing may be converted. */
    private boolean snapshotUnavailable;
    private long lastSnapshotWarning;
    private int budgetMultiplier = 1;

    private volatile int restoreTotal, restoreFinished, restoreErrors;

    public BiomeSnowManager(ChristmasSeasonMod mod) {
        this.mod = mod;
        this.lang = mod.lang();
        this.scheduler = mod.scheduler();
    }

    private record ChunkKey(String world, int x, int z) {
    }

    // -------------------------------------------------------------- lifecycle

    /** Opens the database and starts the bubble timer if the event is active. */
    public void start() {
        stop(true);
        snapshotUnavailable = false;
        MinecraftServer server = mod.server();
        if (server == null || !mod.isActive() || !config().getBoolean("biome.enabled", true)) return;
        mod.debug("BiomeSnowManager.start()");

        String name = config().getString("biome.target", "SNOWY_PLAINS");
        Holder.Reference<Biome> resolved = BiomeRules.byName(server.overworld(), name).orElse(null);
        if (resolved == null) {
            lang.logWarning("log.config.unknown-target-biome", name);
            resolved = server.overworld().registryAccess().lookupOrThrow(net.minecraft.core.registries.Registries.BIOME)
                    .getOrThrow(Biomes.SNOWY_PLAINS);
        }
        target = resolved;
        targetKey = resolved.key();

        Set<ResourceKey<Biome>> excluded = new HashSet<>();
        for (String biomeName : config().getStringList("biome.exclude.biomes")) {
            BiomeRules.byName(server.overworld(), biomeName).ifPresentOrElse(h -> excluded.add(h.key()),
                    () -> lang.logWarning("log.config.unknown-excluded-biome", biomeName));
        }
        excludedBiomes = Set.copyOf(excluded);

        if (config().getBoolean("biome.enableSnapshot", true)) {
            SnapshotDatabase database = new SnapshotDatabase(databaseFile(), lang);
            try {
                database.open();
                db = database;
                lang.logInfo("log.biome.database-ready");
                formedFlushTask = scheduler.runTimer(FORMED_FLUSH_TICKS, FORMED_FLUSH_TICKS,
                        () -> scheduler.runAsync(() -> flushFormed(database)));
            } catch (SQLException e) {
                lang.logError("log.biome.error-opening-database", e.getMessage());
                lang.logError("log.biome.snapshot-system-disabled");
                snapshotUnavailable = true;
                return;
            }
        } else {
            lang.logInfo("log.biome.system-disabled-config");
        }
        startBubbleTask();
    }

    /**
     * Stops the timer and clears the caches.
     *
     * @param closeDatabase {@code false} keeps the database open ({@code /xmas off} still needs it)
     */
    public void stop(boolean closeDatabase) {
        cancelConvertAll();
        if (bubbleTask != null) {
            bubbleTask.cancel();
            bubbleTask = null;
        }
        if (formedFlushTask != null) {
            formedFlushTask.cancel();
            formedFlushTask = null;
        }
        playerPending.clear();
        clearCaches();
        budgetMultiplier = 1;
        if (closeDatabase && db != null && !restoreRunning) {
            flushFormed(db);
            db.close();
            db = null;
        }
    }

    /**
     * Server stop: closes the database even during a restore. Chunks not restored yet stay in
     * the database and are picked up by the next {@code /xmas off}.
     */
    public void shutdown() {
        stop(false);
        if (db != null) {
            flushFormed(db);
            db.close();
            db = null;
        }
        restoreRunning = false;
    }

    /** True if chunks may be converted right now. */
    public boolean isConversionAllowed() {
        return mod.isActive() && !restoreRunning && !snapshotUnavailable
                && config().getBoolean("biome.enabled", true) && target != null;
    }

    public boolean isRestoring() {
        return restoreRunning;
    }

    public Path databaseFile() {
        return mod.dataFolder().resolve("biome-snapshot.db");
    }

    private ConfigSection config() {
        return mod.config();
    }

    private void clearCaches() {
        processed.clear();
        manual.clear();
        knownLayouts.clear();
        borderRecorded.clear();
        missed.clear();
        missedReady.clear();
        recheckScheduled.clear();
    }

    // ---------------------------------------------------------- bubble

    /**
     * One timer, running every tick. Every {@code tickIntervalTicks} it collects the chunks
     * around each player; in between it converts {@code perTickBudget} chunks per interval,
     * spread over the ticks, so no single tick converts a whole batch.
     */
    private void startBubbleTask() {
        if (!config().getBoolean("biome.playerBubble.enabled", true)) return;
        final int period = Math.max(5, config().getInt("biome.playerBubble.tickIntervalTicks", 10));
        final int baseBudget = Math.max(1, config().getInt("biome.playerBubble.perTickBudget", 8));
        final int[] tick = {0};
        final double[] credit = {0.0};

        bubbleTask = scheduler.runTimer(40L, 1L, () -> {
            if (tick[0] % ADAPTIVE_INTERVAL_TICKS == 0) updateBudgetMultiplier();
            int budget = baseBudget * budgetMultiplier;
            if (tick[0]++ % period == 0) {
                for (ServerLevel level : snowWorlds()) {
                    for (ServerPlayer player : level.players()) {
                        if (!player.isRemoved()) collectAroundPlayer(player, level);
                    }
                }
            }
            credit[0] = Math.min(budget, credit[0] + (double) budget / period);
            int allowed = (int) credit[0];
            if (allowed == 0) return;
            int done = processPendingChunks(allowed);
            // Nothing left to do: do not save up credit for a burst later
            credit[0] = done < allowed ? 0.0 : credit[0] - done;
        });
    }

    private List<ServerLevel> snowWorlds() {
        MinecraftServer server = mod.server();
        return server == null ? List.of() : Worlds.snowWorlds(server, config());
    }

    private boolean isSnowWorld(ServerLevel level) {
        MinecraftServer server = mod.server();
        return server != null && level != null && Worlds.isSnowWorld(server, config(), level);
    }

    private ServerLevel level(String id) {
        MinecraftServer server = mod.server();
        return server == null ? null : Worlds.find(server, id);
    }

    /** Adds the unprocessed chunks in the radius around a player to their pending set. */
    private void collectAroundPlayer(ServerPlayer player, ServerLevel level) {
        int r = Math.max(0, config().getInt("biome.playerBubble.radiusChunks", 2));
        ChunkPos center = player.chunkPosition();
        String world = Worlds.id(level);
        Set<ChunkKey> pending = playerPending.computeIfAbsent(player.getUUID(), k -> new HashSet<>());

        // Moving players add chunks faster than the budget converts them; what they left behind
        // goes to the missed queue and is converted once it is loaded and budget is free
        int keepRange = mod.server().getPlayerList().getViewDistance() + PENDING_RANGE_MARGIN;
        Iterator<ChunkKey> it = pending.iterator();
        while (it.hasNext()) {
            ChunkKey k = it.next();
            if (!k.world.equals(world) || Math.max(Math.abs(k.x - center.x()), Math.abs(k.z - center.z())) > keepRange) {
                it.remove();
                markMissed(level(k.world), k);
            }
        }
        for (int dx = -r; dx <= r; dx++) {
            for (int dz = -r; dz <= r; dz++) {
                ChunkKey key = new ChunkKey(world, center.x() + dx, center.z() + dz);
                if (!processed.contains(key) && !manual.contains(key)) pending.add(key);
            }
        }
    }

    /**
     * Converts up to {@code allowed} pending chunks. Players take turns, each turn takes the
     * chunk nearest to that player. Unused budget works off missed chunks that are loaded again.
     *
     * @return number of chunks converted
     */
    private int processPendingChunks(int allowed) {
        List<ServerPlayer> players = new ArrayList<>();
        for (ServerLevel level : snowWorlds()) players.addAll(level.players());

        int done = 0;
        int emptyTurns = 0;
        while (done < allowed && emptyTurns < players.size()) {
            ServerPlayer player = players.get(Math.floorMod(playerTurn++, players.size()));
            ChunkKey key = pollNearest(player);
            if (key == null) {
                emptyTurns++;
                continue;
            }
            emptyTurns = 0;
            if (processed.contains(key) || manual.contains(key)) continue;
            ServerLevel level = player.level();
            if (!key.world.equals(Worlds.id(level)) || level.getChunkSource().getChunkNow(key.x, key.z) == null) {
                markMissed(level(key.world), key);
                continue;
            }
            processChunkAt(level, key.x, key.z);
            done++;
        }

        while (done < allowed) {
            ChunkKey key = pollMissedReady();
            if (key == null) break;
            ServerLevel level = level(key.world);
            if (level == null || !isSnowWorld(level) || processed.contains(key) || manual.contains(key)) continue;
            if (level.getChunkSource().getChunkNow(key.x, key.z) == null) {
                markMissed(level, key);
                continue;
            }
            processChunkAt(level, key.x, key.z);
            done++;
        }
        return done;
    }

    private ChunkKey pollNearest(ServerPlayer player) {
        Set<ChunkKey> pending = playerPending.get(player.getUUID());
        if (pending == null || pending.isEmpty()) return null;
        ChunkPos center = player.chunkPosition();
        ChunkKey nearest = null;
        long best = Long.MAX_VALUE;
        for (ChunkKey k : pending) {
            long dx = k.x - center.x(), dz = k.z - center.z();
            long d = dx * dx + dz * dz;
            if (d < best) {
                best = d;
                nearest = k;
            }
        }
        if (nearest != null) pending.remove(nearest);
        return nearest;
    }

    /**
     * A chunk became accessible (loaded, or promoted again while it was still cached): missed
     * chunks become ready, chunks near a player are queued, border masks are recorded.
     */
    public void onChunkLoad(ServerLevel level, LevelChunk chunk) {
        if (!isConversionAllowed() || !config().getBoolean("biome.playerBubble.enabled", true)) return;
        if (!isSnowWorld(level)) return;
        ChunkPos pos = chunk.getPos();
        ChunkKey key = new ChunkKey(Worlds.id(level), pos.x(), pos.z());
        recordBorderOnLoad(level, chunk, key);
        if (processed.contains(key) || manual.contains(key)) return;
        if (missed.remove(key)) {
            addBounded(missedReady, key);
            return;
        }
        int r = Math.max(0, config().getInt("biome.playerBubble.radiusChunks", 2));
        for (ServerPlayer player : level.players()) {
            ChunkPos p = player.chunkPosition();
            if (Math.abs(p.x() - pos.x()) <= r && Math.abs(p.z() - pos.z()) <= r) {
                playerPending.computeIfAbsent(player.getUUID(), k -> new HashSet<>()).add(key);
                return;
            }
        }
    }

    /** A player left: their pending chunks wait in the missed queue. */
    public void onPlayerQuit(UUID player) {
        Set<ChunkKey> pending = playerPending.remove(player);
        if (pending == null || !mod.isActive()) return;
        for (ChunkKey k : pending) markMissed(level(k.world), k);
    }

    private void markMissed(ServerLevel level, ChunkKey key) {
        if (level == null || !isSnowWorld(level)) return;
        if (processed.contains(key) || manual.contains(key)) return;
        if (level.getChunkSource().getChunkNow(key.x, key.z) != null) {
            missed.remove(key);
            addBounded(missedReady, key);
        } else {
            addBounded(missed, key);
        }
    }

    private static void addBounded(Set<ChunkKey> queue, ChunkKey key) {
        if (!queue.contains(key) && queue.size() >= MAX_MISSED) {
            Iterator<ChunkKey> it = queue.iterator();
            it.next();
            it.remove();
        }
        queue.add(key);
    }

    private ChunkKey pollMissedReady() {
        Iterator<ChunkKey> it = missedReady.iterator();
        if (!it.hasNext()) return null;
        ChunkKey key = it.next();
        it.remove();
        return key;
    }

    /**
     * {@code biome.playerBubble.adaptiveBudget}: raises the budget multiplier step by step while
     * the average tick time stays well below the target and falls back as soon as it is exceeded.
     */
    private void updateBudgetMultiplier() {
        if (!config().getBoolean("biome.playerBubble.adaptiveBudget.enabled", true)) {
            budgetMultiplier = 1;
            return;
        }
        int max = Math.max(1, Math.min(10, config().getInt("biome.playerBubble.adaptiveBudget.maxMultiplier", 3)));
        double targetMspt = Math.max(5.0, config().getDouble("biome.playerBubble.adaptiveBudget.targetMspt", 30.0));
        double mspt = mod.server().getAverageTickTimeNanos() / 1_000_000.0;
        int current = Math.min(budgetMultiplier, max);
        if (mspt > targetMspt) current = 1;
        else if (mspt < targetMspt * 0.75 && current < max) current++;
        if (current != budgetMultiplier) {
            mod.verbose("Adaptive budget: x" + current + " (mspt " + String.format(Locale.ROOT, "%.1f", mspt) + ")");
        }
        budgetMultiplier = current;
    }

    // ---------------------------------------------------------- conversion

    /** Snapshots and converts one loaded chunk. */
    private void processChunkAt(ServerLevel level, int chunkX, int chunkZ) {
        if (!isConversionAllowed()) return;
        ChunkKey key = new ChunkKey(Worlds.id(level), chunkX, chunkZ);
        if (processed.contains(key) || manual.contains(key)) return;
        LevelChunk chunk = level.getChunkSource().getChunkNow(chunkX, chunkZ);
        if (chunk == null) return;

        if (isExcluded(level, chunkX, chunkZ)) {
            markProcessed(key);
            mod.verbose("Chunk " + chunkX + "," + chunkZ + " excluded from biome changes");
            return;
        }

        // Without a snapshot the original biome would be lost; the chunk stays unprocessed
        Snapshot.Layout layout = snapshotIfAbsent(level, chunk, key);
        if (layout == null) return;
        int[] range = applicableRange(level, layout);
        if (range != null && applyBiomes(chunk, layout, range, true)) {
            placeInstantSnow(level, chunk, range);
            refreshBiomes(level, chunk);
        }
        markProcessed(key);
    }

    private void markProcessed(ChunkKey key) {
        processed.add(key);
        missed.remove(key);
        missedReady.remove(key);
        if (processed.size() > MAX_PROCESSED_CACHE) {
            // Drop the oldest 20%; evicted chunks are simply re-checked (cheap: nine samples)
            Iterator<ChunkKey> it = processed.iterator();
            for (int i = 0; i < MAX_PROCESSED_CACHE / 5 && it.hasNext(); i++) {
                it.next();
                it.remove();
            }
        }
    }

    /**
     * Sets the target biome on every allowed cell of the chunk on the snapshot's layers inside
     * {@code range}. Cave biomes only change where they reach the surface.
     *
     * @param quickCheck skip the chunk when nine surface samples already show the target biome
     * @return {@code true} if anything changed
     */
    private boolean applyBiomes(ChunkAccess chunk, Snapshot.Layout layout, int[] range, boolean quickCheck) {
        return applyBiomes(chunk, layout, range, quickCheck, target);
    }

    private boolean applyBiomes(ChunkAccess chunk, Snapshot.Layout layout, int[] range, boolean quickCheck, Holder<Biome> biome) {
        ResourceKey<Biome> biomeKey = biome.unwrapKey().orElse(targetKey);
        int bx = chunk.getPos().getMinBlockX(), bz = chunk.getPos().getMinBlockZ();
        if (quickCheck) {
            int matching = 0;
            for (int[] s : QUICK_SAMPLES) {
                int surface = chunk.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, s[0], s[1]);
                int y = Math.max(range[0], Math.min(surface, range[1] - 1));
                if (chunk.getBiome(bx + s[0], y, bz + s[1]).is(biomeKey)) matching++;
            }
            if (matching == QUICK_SAMPLES.length) return false;
        }

        // One decision per distinct biome: 0 = keep, 1 = change, 2 = cave (change near the surface)
        Map<Holder<Biome>, Integer> decisions = new HashMap<>();
        int[] caveFloor = null;
        BiomeChanges changes = new BiomeChanges(chunk);
        for (int y = range[0]; y < range[1]; y++) {
            if (!layout.covers(y)) continue;
            for (int x = 0; x < 16; x++) {
                for (int z = 0; z < 16; z++) {
                    Holder<Biome> current = chunk.getBiome(bx + x, y, bz + z);
                    int decision = decisions.computeIfAbsent(current, h -> {
                        if (h.is(biomeKey) || isExcludedBiome(h)) return 0;
                        if (BiomeRules.isCave(h)) return 2;
                        return BiomeRules.isAllowedToChange(h) ? 1 : 0;
                    });
                    if (decision == 0) continue;
                    if (decision == 2) {
                        if (caveFloor == null) caveFloor = caveFloors(chunk);
                        if (y < caveFloor[(x << 4) | z]) continue;
                    }
                    changes.set(x, y, z, biome);
                }
            }
        }
        return writeBiomes(chunk, changes);
    }

    /** @return {@code true} for biomes listed in {@code biome.exclude.biomes} */
    private boolean isExcludedBiome(Holder<Biome> biome) {
        return !excludedBiomes.isEmpty() && biome.unwrapKey().map(excludedBiomes::contains).orElse(false);
    }

    /**
     * Changed biomes of one chunk, per section, indexed like the section's own container
     * ({@code y << 8 | z << 4 | x}).
     */
    private static final class BiomeChanges {
        private final ChunkAccess chunk;
        private final Holder<Biome>[][] sections;
        private boolean empty = true;

        @SuppressWarnings("unchecked")
        BiomeChanges(ChunkAccess chunk) {
            this.chunk = chunk;
            this.sections = new Holder[chunk.getSectionsCount()][];
        }

        /** @param x chunk-local x, {@code y} absolute, {@code z} chunk-local z */
        void set(int x, int y, int z, Holder<Biome> biome) {
            int index = chunk.getSectionIndex(y);
            if (index < 0 || index >= sections.length) return;
            Holder<Biome>[] section = sections[index];
            if (section == null) {
                @SuppressWarnings("unchecked")
                Holder<Biome>[] created = new Holder[4096];
                section = sections[index] = created;
            }
            section[((y & 15) << 8) | ((z & 15) << 4) | (x & 15)] = biome;
            empty = false;
        }
    }

    /** Rewrites the sections with changes; all other blocks keep their biome. */
    private static boolean writeBiomes(ChunkAccess chunk, BiomeChanges changes) {
        if (changes.empty) return false;
        int bx = chunk.getPos().getMinBlockX(), bz = chunk.getPos().getMinBlockZ();
        for (int i = 0; i < changes.sections.length; i++) {
            Holder<Biome>[] changed = changes.sections[i];
            if (changed == null) continue;
            LevelChunkSection section = chunk.getSection(i);
            int by = SectionPos.sectionToBlockCoord(chunk.getMinSectionY() + i);
            // The section being rebuilt still answers reads with its old biomes
            section.fillBiome((x, y, z) -> {
                Holder<Biome> biome = changed[((y & 15) << 8) | ((z & 15) << 4) | (x & 15)];
                return biome != null ? biome : section.getBiome(x & 15, y & 15, z & 15);
            }, bx, by, bz);
        }
        chunk.markUnsaved();
        return true;
    }

    /**
     * Lowest Y per column ({@code x << 4 | z}) a cave biome block must reach to count as surface:
     * lowest terrain of the column and its neighbours inside the chunk, minus the margin.
     */
    private static int[] caveFloors(ChunkAccess chunk) {
        int[] height = new int[256];
        for (int x = 0; x < 16; x++) {
            for (int z = 0; z < 16; z++) {
                height[(x << 4) | z] = chunk.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x, z);
            }
        }
        int[] floor = new int[256];
        for (int x = 0; x < 16; x++) {
            for (int z = 0; z < 16; z++) {
                int lowest = Integer.MAX_VALUE;
                for (int nx = Math.max(0, x - 1); nx <= Math.min(15, x + 1); nx++) {
                    for (int nz = Math.max(0, z - 1); nz <= Math.min(15, z + 1); nz++) {
                        lowest = Math.min(lowest, height[(nx << 4) | nz]);
                    }
                }
                floor[(x << 4) | z] = lowest - CAVE_SURFACE_MARGIN;
            }
        }
        return floor;
    }

    /** Sends the new biomes to players that have the chunk loaded. */
    private void refreshBiomes(ServerLevel level, ChunkAccess chunk) {
        if (!config().getBoolean("biome.playerBubble.refreshClient", true)) return;
        var chunkMap = level.getChunkSource().chunkMap;
        if (chunkMap.getPlayers(chunk.getPos(), false).isEmpty()) return;
        chunkMap.resendBiomesForChunks(List.of(chunk));
    }

    /**
     * Covers the chunk surface with snow layers and freezes still water right away
     * ({@code biome.instantSnow.*}). The restore removes these blocks again where the
     * original biome is not snowy.
     */
    private void placeInstantSnow(ServerLevel level, LevelChunk chunk, int[] range) {
        if (!config().getBoolean("biome.instantSnow.enabled", false)) return;
        double coverage = Math.max(0.0, Math.min(1.0, config().getDouble("biome.instantSnow.coverage", 0.8)));
        boolean freezeWater = config().getBoolean("biome.instantSnow.freezeWater", true);
        ThreadLocalRandom random = ThreadLocalRandom.current();
        int bx = chunk.getPos().getMinBlockX(), bz = chunk.getPos().getMinBlockZ();
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        int placed = 0;
        for (int x = 0; x < 16; x++) {
            for (int z = 0; z < 16; z++) {
                int y = chunk.getHeight(Heightmap.Types.MOTION_BLOCKING, x, z);
                // Only inside the range the snapshot covers, so the restore finds these blocks again
                if (y < range[0] || y >= range[1]) continue;
                // Columns of an excluded biome stay as they are
                if (isExcludedBiome(chunk.getBiome(bx + x, y, bz + z))) continue;
                pos.set(bx + x, y, bz + z);
                BlockState top = chunk.getBlockState(pos);
                if (top.is(WATER)) {
                    if (freezeWater && top.getFluidState().isSource()) {
                        level.setBlock(pos, ICE.defaultBlockState(), Block.UPDATE_CLIENTS);
                        placed++;
                    }
                    continue;
                }
                if (!top.isSolidRender() || top.is(ICE) || top.is(PACKED_ICE) || top.is(BLUE_ICE)) continue;
                pos.setY(y + 1);
                if (!chunk.getBlockState(pos).isAir() || random.nextDouble() > coverage) continue;
                level.setBlock(pos, SNOW.defaultBlockState(), Block.UPDATE_CLIENTS);
                placed++;
            }
        }
        if (placed > 0) mod.verbose("Instant snow: " + placed + " blocks in chunk " + chunk.getPos().x() + "," + chunk.getPos().z());
    }

    // ---------------------------------------------------------- snapshot

    /** Lowest Y whose biome is changed (config, clamped to the world). */
    public int minChangeY(ServerLevel level) {
        int value = config().getInt("biome.changeMinY", DEFAULT_MIN_CHANGE_Y);
        return Math.max(level.getMinY(), Math.min(value, level.getMaxY() + 1 - MIN_RANGE_HEIGHT));
    }

    /** Exclusive upper Y bound of biome changes (config, clamped to the world). */
    public int maxChangeY(ServerLevel level) {
        int value = config().getInt("biome.changeMaxY", DEFAULT_MAX_CHANGE_Y);
        return Math.max(minChangeY(level) + MIN_RANGE_HEIGHT, Math.min(value, level.getMaxY() + 1));
    }

    /** Y layout the current config would snapshot for this world: every block height of the range. */
    private Snapshot.Layout configLayout(ServerLevel level) {
        return Snapshot.Layout.blocks(minChangeY(level), Math.min(maxChangeY(level), level.getMaxY()));
    }

    /**
     * Y range that may be converted: the configured range limited to the layers the chunk's
     * snapshot covers, so a config change never converts blocks the restore could not reset.
     *
     * @return {fromY, toYExclusive}, or {@code null} if the ranges do not overlap
     */
    private int[] applicableRange(ServerLevel level, Snapshot.Layout layout) {
        int lo = Math.max(layout.yStart(), minChangeY(level));
        int hi = Math.min(layout.topLayerY() + 1, maxChangeY(level));
        return lo < hi ? new int[]{lo, hi} : null;
    }

    /**
     * Stores the original biomes of a chunk unless a snapshot already exists.
     *
     * @return the layout of the chunk's snapshot, the config layout when snapshots are disabled,
     *         or {@code null} if no snapshot could be stored (the chunk must not be converted then)
     */
    private Snapshot.Layout snapshotIfAbsent(ServerLevel level, LevelChunk chunk, ChunkKey key) {
        SnapshotDatabase database = db;
        if (database == null) {
            return config().getBoolean("biome.enableSnapshot", true) ? null : configLayout(level);
        }
        if (!database.isOpen()) return null;
        Snapshot.Layout known = knownLayouts.get(key);
        if (known != null) return known;

        try {
            Snapshot.Layout stored = database.loadLayout(key.world, key.x, key.z);
            if (stored != null) {
                knownLayouts.put(key, stored);
                return stored;
            }
            mod.verboseLang("log.debug.snapshot.creating", key.x, key.z);

            Snapshot.Layout layout = configLayout(level);
            int bx = chunk.getPos().getMinBlockX(), bz = chunk.getPos().getMinBlockZ();
            Map<Holder<Biome>, Short> indices = new HashMap<>();
            List<String> palette = new ArrayList<>();
            short[] biomes = new short[layout.layers() * Snapshot.COLUMNS];
            for (int layer = 0; layer < layout.layers(); layer++) {
                int y = layout.yStart() + layer;
                for (int x = 0; x < 16; x++) {
                    for (int z = 0; z < 16; z++) {
                        Holder<Biome> biome = chunk.getBiome(bx + x, y, bz + z);
                        biomes[layer * Snapshot.COLUMNS + ((x << 4) | z)] = indices.computeIfAbsent(biome, h -> {
                            palette.add(BiomeRules.key(h));
                            return (short) (palette.size() - 1);
                        });
                    }
                }
            }

            // Columns that already carry a snow layer or ice existed before the event and are kept.
            // Next to converted neighbours the border mask, taken before their snow could spill
            // over, is the better record; without one those strips count as event snow.
            byte[][] masks = surfaceMasks(level, chunk);
            replaceSpillStrips(database, key, null, masks, borderMasks(database, key.world, key.x, key.z));

            database.saveChunk(key.world, key.x, key.z, new Snapshot(palette.toArray(new String[0]), biomes, layout, masks[0], masks[1]));
            knownLayouts.put(key, layout);
            // Only on the first conversion: later visits could already see snow that spilled over
            recordNeighbourMasks(database, level, key);
            mod.verboseLang("log.debug.snapshot.saved", key.x, key.z, layout.layers());
            return layout;
        } catch (SQLException | RuntimeException e) {
            long now = System.currentTimeMillis();
            if (now - lastSnapshotWarning >= SNAPSHOT_WARNING_INTERVAL_MS) {
                lastSnapshotWarning = now;
                lang.logWarning("log.biome.error-saving-snapshot", e.getMessage());
            }
            return null;
        }
    }

    /** Columns of a loaded chunk that carry a snow layer / ice on the surface right now. */
    private static byte[][] surfaceMasks(ServerLevel level, LevelChunk chunk) {
        byte[] snow = new byte[Snapshot.MASK_BYTES];
        byte[] ice = new byte[Snapshot.MASK_BYTES];
        int bx = chunk.getPos().getMinBlockX(), bz = chunk.getPos().getMinBlockZ();
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        for (int x = 0; x < 16; x++) {
            for (int z = 0; z < 16; z++) {
                pos.set(bx + x, snowSurfaceY(chunk, x, z), bz + z);
                BlockState top = chunk.getBlockState(pos);
                if (top.is(SNOW)) {
                    Snapshot.setBit(snow, x, z);
                    top = chunk.getBlockState(pos.move(0, -1, 0));
                }
                if (top.is(ICE)) Snapshot.setBit(ice, x, z);
            }
        }
        return new byte[][]{snow, ice};
    }

    /**
     * Snow or ice in the strip next to a neighbour that is already converted may come from the
     * event (biome blur). Those strip bits are taken from {@code earlier} (masks recorded before
     * the neighbour converted) or cleared if there is no earlier record. {@code ignore} is a
     * neighbour that must not count as converted yet.
     */
    private void replaceSpillStrips(SnapshotDatabase database, ChunkKey chunk, ChunkKey ignore, byte[][] masks, byte[][] earlier) {
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                if (dx == 0 && dz == 0) continue;
                ChunkKey nk = new ChunkKey(chunk.world, chunk.x + dx, chunk.z + dz);
                if (nk.equals(ignore) || !isConverted(database, nk)) continue;
                int fromX = dx > 0 ? 16 - STRIP : 0, toX = dx < 0 ? STRIP : 16;
                int fromZ = dz > 0 ? 16 - STRIP : 0, toZ = dz < 0 ? STRIP : 16;
                for (int x = fromX; x < toX; x++) {
                    for (int z = fromZ; z < toZ; z++) {
                        for (int m = 0; m < 2; m++) {
                            if (earlier != null && Snapshot.isBitSet(earlier[m], x, z)) Snapshot.setBit(masks[m], x, z);
                            else Snapshot.clearBit(masks[m], x, z);
                        }
                    }
                }
            }
        }
    }

    private boolean isConverted(SnapshotDatabase database, ChunkKey key) {
        if (knownLayouts.containsKey(key)) return true;
        try {
            return database.hasChunk(key.world, key.x, key.z);
        } catch (SQLException e) {
            return true; // unknown: rather clean up a natural snow layer than keep event snow
        }
    }

    /**
     * Stores the surface masks of the loaded, not yet converted neighbours of a chunk that is
     * converted for the first time, before its winter biome can spill snow over the border.
     */
    private void recordNeighbourMasks(SnapshotDatabase database, ServerLevel level, ChunkKey chunk) {
        if (borderRecorded.size() > MAX_BORDER_CACHE) borderRecorded.clear(); // the database ignores duplicates
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                if (dx == 0 && dz == 0) continue;
                ChunkKey nk = new ChunkKey(chunk.world, chunk.x + dx, chunk.z + dz);
                if (borderRecorded.contains(nk) || knownLayouts.containsKey(nk)) continue;
                LevelChunk neighbour = level.getChunkSource().getChunkNow(nk.x, nk.z);
                if (neighbour == null) continue;
                try {
                    if (!database.hasChunk(nk.world, nk.x, nk.z)) {
                        byte[][] masks = surfaceMasks(level, neighbour);
                        // The chunk converted right now has not spilled anything yet
                        replaceSpillStrips(database, nk, chunk, masks, null);
                        database.saveBorderMasks(nk.world, nk.x, nk.z, masks[0], masks[1]);
                    }
                    borderRecorded.add(nk);
                } catch (SQLException e) {
                    mod.debug("Could not store border masks of " + nk.x + "," + nk.z + ": " + e.getMessage());
                }
            }
        }
    }

    /**
     * A chunk next to a converted neighbour loads without a border record (it was unloaded when
     * the neighbour converted). Snow only falls in loaded chunks, so nothing can have spilled
     * into it yet: its whole surface is recorded as the pre-event state.
     */
    private void recordBorderOnLoad(ServerLevel level, LevelChunk chunk, ChunkKey key) {
        SnapshotDatabase database = db;
        if (database == null || !database.isOpen()) return;
        if (borderRecorded.contains(key) || knownLayouts.containsKey(key)) return;
        try {
            boolean nextToConverted = false;
            for (int dx = -1; dx <= 1 && !nextToConverted; dx++) {
                for (int dz = -1; dz <= 1 && !nextToConverted; dz++) {
                    if (dx == 0 && dz == 0) continue;
                    ChunkKey nk = new ChunkKey(key.world, key.x + dx, key.z + dz);
                    nextToConverted = knownLayouts.containsKey(nk) || database.hasChunk(nk.world, nk.x, nk.z);
                }
            }
            if (!nextToConverted || database.hasChunk(key.world, key.x, key.z)) return;
            if (borderRecorded.size() > MAX_BORDER_CACHE) borderRecorded.clear();
            byte[][] masks = surfaceMasks(level, chunk);
            database.saveBorderMasks(key.world, key.x, key.z, masks[0], masks[1]);
            borderRecorded.add(key);
            mod.verbose("Border masks of chunk " + key.x + "," + key.z + " recorded on load");
        } catch (SQLException e) {
            mod.debug("Could not store border masks of " + key.x + "," + key.z + ": " + e.getMessage());
        }
    }

    /** Remembers a snow layer or ice block a player placed, so the restore leaves that column alone. */
    public void markPlayerPlaced(ServerLevel level, BlockPos pos) {
        SnapshotDatabase database = db;
        if (database == null || !database.isOpen() || !mod.isActive() || !isSnowWorld(level)) return;
        try {
            database.markPlaced(Worlds.id(level), pos.getX(), pos.getZ());
            mod.debug("Player placed snow/ice recorded at " + pos.getX() + "," + pos.getZ());
        } catch (SQLException e) {
            mod.debug("Could not record player placement: " + e.getMessage());
        }
    }

    // ---------------------------------------------------------- exclusions

    /** Chunk touches one of the {@code biome.exclude.areas} rectangles, or a claim with {@code biome.exclude.claims}. */
    public boolean isExcluded(ServerLevel level, int chunkX, int chunkZ) {
        if (config().getBoolean("biome.exclude.claims", false) && mod.regions().isChunkClaimed(level, chunkX, chunkZ)) return true;
        int minX = chunkX << 4, minZ = chunkZ << 4, maxX = minX + 15, maxZ = minZ + 15;
        for (Object entry : config().getList("biome.exclude.areas")) {
            if (!(entry instanceof Map<?, ?> area)) continue;
            Object world = area.get("world");
            if (world != null && !Worlds.matches(mod.server(), level, String.valueOf(world))) continue;
            int x1 = toInt(area.get("x1")), z1 = toInt(area.get("z1")), x2 = toInt(area.get("x2")), z2 = toInt(area.get("z2"));
            if (maxX >= Math.min(x1, x2) && minX <= Math.max(x1, x2) && maxZ >= Math.min(z1, z2) && minZ <= Math.max(z1, z2)) {
                return true;
            }
        }
        return false;
    }

    private static int toInt(Object value) {
        if (value instanceof Number n) return n.intValue();
        try {
            return Integer.parseInt(String.valueOf(value).trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    // ---------------------------------------------------------- dig re-check

    /**
     * Blocks were removed: if a cave biome sits right there, the chunk is checked again a moment
     * later, so a cave biome that is now open to the sky turns into the winter biome too.
     */
    public void requestSurfaceRecheck(ServerLevel level, BlockPos pos) {
        if (!isConversionAllowed() || !isSnowWorld(level)) return;
        int y = pos.getY();
        if (y < minChangeY(level) - CAVE_SURFACE_MARGIN || y >= maxChangeY(level)) return;
        if (!BiomeRules.isCave(level.getBiome(pos.getX(), y, pos.getZ()))
                && !BiomeRules.isCave(level.getBiome(pos.getX(), y - CAVE_SURFACE_MARGIN, pos.getZ()))) {
            return;
        }
        ChunkKey key = new ChunkKey(Worlds.id(level), pos.getX() >> 4, pos.getZ() >> 4);
        if (manual.contains(key) || !recheckScheduled.add(key)) return;
        scheduler.runLater(RECHECK_DELAY_TICKS, () -> {
            recheckScheduled.remove(key);
            recheckChunk(level, key);
        });
    }

    /** Re-applies the winter biome to an already converted chunk (no quick check). */
    private void recheckChunk(ServerLevel level, ChunkKey key) {
        if (!isConversionAllowed() || manual.contains(key) || isExcluded(level, key.x, key.z)) return;
        LevelChunk chunk = level.getChunkSource().getChunkNow(key.x, key.z);
        if (chunk == null) return;
        Snapshot.Layout layout = knownLayouts.get(key);
        if (layout == null) {
            SnapshotDatabase database = db;
            if (database == null) {
                if (config().getBoolean("biome.enableSnapshot", true)) return;
                layout = configLayout(level);
            } else {
                if (!database.isOpen()) return;
                try {
                    layout = database.loadLayout(key.world, key.x, key.z);
                } catch (SQLException e) {
                    return;
                }
                // Not converted yet: the bubble takes care of it with a fresh snapshot
                if (layout == null) return;
                knownLayouts.put(key, layout);
            }
        }
        int[] range = applicableRange(level, layout);
        if (range != null && applyBiomes(chunk, layout, range, false)) {
            mod.verbose("Chunk " + key.x + "," + key.z + " re-checked after digging: cave biome converted");
            refreshBiomes(level, chunk);
        }
    }

    // ---------------------------------------------------------- restore

    /**
     * Restores every snapshotted chunk in budgeted batches ({@code /xmas off}) and closes the
     * database once all chunks are done. A closed database is opened first, so snapshots left
     * by an interrupted restore are picked up again.
     *
     * @param beforeRestore  runs on a worker thread before the first chunk changes (may be {@code null})
     * @param quietIfNothing no warnings when there is nothing to restore
     */
    public void restoreAll(int perTick, Runnable beforeRestore, boolean quietIfNothing) {
        if (restoreRunning) {
            lang.logWarning("log.biome.restore-already-running");
            return;
        }
        restoreRunning = true;
        if (db == null) {
            db = openExistingDatabase();
            if (db == null) {
                restoreRunning = false;
                if (quietIfNothing) return;
                lang.logWarning("log.biome.restore-error-header");
                lang.logWarning("log.biome.no-snapshot-available");
                lang.logWarning("log.biome.snapshot-disabled-or-error");
                lang.logWarning("log.biome.solution-enable-snapshot");
                return;
            }
        }
        clearCaches();
        playerPending.clear();

        final SnapshotDatabase database = db;
        scheduler.supplyAsync(() -> {
            if (beforeRestore != null) beforeRestore.run();
            flushFormed(database);
            try {
                // Neighbours the snow spilled into are loaded and cleaned like the converted chunks
                List<SnapshotDatabase.ChunkCoords> all = new ArrayList<>(database.getAllChunks());
                all.addAll(database.getFormedOnlyChunks());
                return all;
            } catch (SQLException e) {
                throw new IllegalStateException(e.getMessage(), e);
            }
        }).whenComplete((chunks, error) -> scheduler.runSync(() -> {
            if (error != null) {
                lang.logError("log.biome.error-retrieving-data", error.getMessage());
                restoreRunning = false;
                return;
            }
            runRestore(database, chunks, perTick, quietIfNothing);
        }));
    }

    private void runRestore(SnapshotDatabase database, List<SnapshotDatabase.ChunkCoords> chunks, int perTick, boolean quietIfNothing) {
        final int total = chunks.size();
        if (total == 0) {
            if (!quietIfNothing) {
                lang.logInfo("log.biome.restore-start-header");
                lang.logWarning("log.biome.snapshot-empty");
                lang.logWarning("log.biome.snapshot-timing-question");
                lang.logInfo("log.biome.separator-line");
            }
            finishDatabase(database, true);
            return;
        }
        lang.logInfo("log.biome.restore-start-header");
        lang.logInfo("log.biome.chunks-in-database", total);
        lang.logInfo("log.biome.starting-restore", total);
        lang.logInfo("log.biome.budget", Math.max(1, perTick));

        final Set<ChunkKey> restoreSet = new HashSet<>();
        for (SnapshotDatabase.ChunkCoords c : chunks) {
            if (!c.formedOnly()) restoreSet.add(new ChunkKey(c.world(), c.x(), c.z()));
        }
        restoreTotal = total;
        restoreFinished = 0;
        restoreErrors = 0;

        Iterator<SnapshotDatabase.ChunkCoords> coords = chunks.iterator();
        Iterator<ChunkRunner.Job> jobs = new Iterator<>() {
            @Override
            public boolean hasNext() {
                return coords.hasNext();
            }

            @Override
            public ChunkRunner.Job next() {
                SnapshotDatabase.ChunkCoords c = coords.next();
                ServerLevel level = level(c.world());
                if (level == null) lang.logWarning("log.biome.world-not-found", c.world());
                return new ChunkRunner.Job(level, c.x(), c.z(), chunk -> restoreOne(database, level, c, chunk, restoreSet));
            }
        };

        ChunkRunner.start(scheduler, jobs, total, perTick, false, new ChunkRunner.Listener() {
            @Override
            public void progress(int finished, int all) {
                restoreFinished = finished;
                if (finished % 50 == 0 && finished < all) {
                    lang.logInfo("log.biome.restore-progress", finished, all, finished - restoreErrors, restoreErrors);
                }
            }

            @Override
            public void complete(ChunkRunner.Result result) {
                restoreErrors = result.failed();
                lang.logInfo("log.biome.restore-complete-header");
                lang.logInfo("log.biome.processed", result.total());
                lang.logInfo("log.biome.restored-count", result.succeeded());
                if (result.failed() > 0) lang.logInfo("log.biome.error-count", result.failed());
                lang.logInfo("log.biome.duration", result.millis() / 1000.0);
                lang.logInfo("log.biome.separator-footer");
                clearCaches();
                // Restored chunks were deleted one by one; failed ones stay for the next '/xmas off'
                if (result.failed() > 0) lang.logWarning("log.biome.chunks-kept-for-retry", result.failed());
                finishDatabase(database, result.failed() == 0);
            }
        });
    }

    /** Restores one loaded chunk and deletes its snapshot on success. */
    private boolean restoreOne(SnapshotDatabase database, ServerLevel level, SnapshotDatabase.ChunkCoords coords,
                               LevelChunk chunk, Set<ChunkKey> restoreSet) {
        boolean success = false;
        try {
            if (coords.formedOnly()) {
                removeFormedBlocks(database, level, chunk, null);
                success = true;
            } else {
                Snapshot snapshot = database.loadChunk(coords.world(), coords.x(), coords.z());
                if (snapshot == null) {
                    lang.logWarning("log.biome.chunk-data-not-in-db", coords.x(), coords.z());
                } else {
                    restoreChunkBiomes(level, chunk, snapshot);
                    removeWinterBlocks(database, level, chunk, snapshot);
                    cleanNeighbourBorders(database, level, coords, restoreSet, snapshot);
                    removeFormedBlocks(database, level, chunk, snapshot);
                    refreshBiomes(level, chunk);
                    success = true;
                }
            }
        } catch (SQLException | RuntimeException e) {
            lang.logWarning("log.biome.error-restoring-chunk", coords.x(), coords.z(), e.getMessage());
            if (mod.isDebugMode()) ChristmasSeasonMod.LOGGER.warn("Restore error", e);
        }
        if (success) {
            // Delete only after a successful restore, otherwise the chunk would never be retried
            try {
                database.deleteChunk(coords.world(), coords.x(), coords.z());
                database.deleteFormed(coords.world(), coords.x(), coords.z());
            } catch (SQLException e) {
                lang.logWarning("log.database.delete-chunk-error", e.getMessage());
            }
        } else {
            lang.logWarning("log.biome.chunk-not-restored", coords.x(), coords.z());
        }
        return success;
    }

    private void finishDatabase(SnapshotDatabase database, boolean compact) {
        try {
            if (compact) database.clearAll(); // already empty - just compacts the file
        } catch (SQLException e) {
            lang.logWarning("log.biome.error-clearing-db", e.getMessage());
        }
        database.close();
        if (db == database) db = null;
        restoreRunning = false;
    }

    private SnapshotDatabase openExistingDatabase() {
        if (!Files.exists(databaseFile())) return null;
        SnapshotDatabase database = new SnapshotDatabase(databaseFile(), lang);
        try {
            database.open();
            return database;
        } catch (SQLException e) {
            lang.logError("log.biome.error-opening-database", e.getMessage());
            return null;
        }
    }

    /** Writes the original biomes back into every block the snapshot covers that differs now. */
    private void restoreChunkBiomes(ServerLevel level, ChunkAccess chunk, Snapshot snapshot) {
        int bx = chunk.getPos().getMinBlockX(), bz = chunk.getPos().getMinBlockZ();
        Snapshot.Layout layout = snapshot.layout();
        Map<String, Holder<Biome>> resolved = new HashMap<>();
        BiomeChanges changes = new BiomeChanges(chunk);
        for (int y = layout.minCoveredY(); y < layout.maxCoveredY(); y++) {
            for (int x = 0; x < 16; x++) {
                for (int z = 0; z < 16; z++) {
                    String key = snapshot.originalAt(x, y, z);
                    if (key == null) continue;
                    Holder<Biome> biome = resolved.computeIfAbsent(key, k -> resolveStored(level, k));
                    if (!chunk.getBiome(bx + x, y, bz + z).equals(biome)) changes.set(x, y, z, biome);
                }
            }
        }
        writeBiomes(chunk, changes);
        mod.verboseLang("log.debug.restore.chunk", chunk.getPos().x(), chunk.getPos().z());
    }

    private Holder<Biome> resolveStored(ServerLevel level, String key) {
        return BiomeRules.byKey(level, key).<Holder<Biome>>map(h -> h).orElseGet(() -> {
            lang.logWarning("log.database.unknown-3d-biome", key);
            return level.registryAccess().lookupOrThrow(net.minecraft.core.registries.Registries.BIOME).getOrThrow(Biomes.PLAINS);
        });
    }

    /**
     * Removes snow layers and thin ice that formed while the chunk was a winter biome, but only
     * where the original biome is not naturally snowy/icy and the column did not already carry
     * snow/ice before the event. Covers snow and ice still on the surface (found by
     * {@link #snowSurfaceY}); buried ones are handled by {@link #removeFormedBlocks}.
     */
    private void removeWinterBlocks(SnapshotDatabase database, ServerLevel level, LevelChunk chunk, Snapshot snapshot) {
        boolean removeSnow = config().getBoolean("biome.restore.removeSnowLayers", true);
        boolean removeIce = config().getBoolean("biome.restore.removeIce", true);
        if (!removeSnow && !removeIce) return;

        ChunkPos cp = chunk.getPos();
        String world = Worlds.id(level);
        int bx = cp.getMinBlockX(), bz = cp.getMinBlockZ();
        int topLayerY = snapshot.yEnd() - snapshot.yStep();
        // Snow above or below the changed range (plus a margin) is natural and stays
        int minY = snapshot.yStart() - CLEANUP_MARGIN;
        int maxY = snapshot.yEnd() + CLEANUP_MARGIN;
        byte[] placed = placedMask(database, world, cp.x(), cp.z());
        // Border masks are taken when the first neighbour converts, i.e. earlier than the chunk's
        // own snapshot: a column only counts as snowy/icy before the event if both agree
        byte[][] earlier = borderMasks(database, world, cp.x(), cp.z());
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        int[] removed = new int[2];

        for (int x = 0; x < 16; x++) {
            for (int z = 0; z < 16; z++) {
                int top = snowSurfaceY(chunk, x, z);
                if (top < minY || top > maxY) continue;
                String original = snapshot.biomeAt(x, z, Math.max(snapshot.yStart(), Math.min(top, topLayerY)));
                if (original == null || Snapshot.isBitSet(placed, x, z)) continue;
                boolean hadSnow = snapshot.hadSnow(x, z) && (earlier == null || Snapshot.isBitSet(earlier[0], x, z));
                boolean hadIce = snapshot.hadIce(x, z) && (earlier == null || Snapshot.isBitSet(earlier[1], x, z));
                pos.set(bx + x, top, bz + z);
                cleanColumnTop(level, pos,
                        removeSnow && !BiomeRules.isNaturallySnowy(original) && !hadSnow,
                        removeIce && !BiomeRules.isNaturallyIcy(original) && !hadIce,
                        removed);
            }
        }
        if (removed[0] > 0 || removed[1] > 0) {
            mod.debug("Chunk " + cp.x() + "," + cp.z() + ": removed " + removed[0] + " snow layers, " + removed[1] + " ice");
        }
    }

    /**
     * Y of the block of a column where the weather puts snow or ice, by the same rule Minecraft
     * uses: snow lies directly above the highest block that blocks motion, ice is that block
     * itself (water counts as blocking). Vines, lily pads, ladders and similar blocks do not
     * block motion, so snow and ice below them are found as well.
     */
    private static int snowSurfaceY(LevelChunk chunk, int x, int z) {
        int top = chunk.getHeight(Heightmap.Types.MOTION_BLOCKING, x, z);
        BlockPos above = new BlockPos(chunk.getPos().getMinBlockX() + x, top + 1, chunk.getPos().getMinBlockZ() + z);
        return chunk.getBlockState(above).is(SNOW) ? top + 1 : top;
    }

    // ------------------------------------------------------------ formed snow/ice

    /**
     * Records a snow layer or ice block the weather formed while the event is active, so the
     * restore can remove it even after something was built on top. Only positions inside the
     * changed Y range (plus margin) count, and none in naturally snowy/icy areas the event did
     * not touch. Called from the precipitation mixin on the server thread.
     */
    public void recordFormed(ServerLevel level, BlockPos pos, boolean ice) {
        if (db == null || !mod.isActive() || !isSnowWorld(level)) return;
        int y = pos.getY();
        if (y < minChangeY(level) - CLEANUP_MARGIN || y > maxChangeY(level) + CLEANUP_MARGIN) return;
        Holder<Biome> biome = level.getBiome(pos);
        String key = BiomeRules.key(biome);
        if (!biome.is(targetKey) && (ice ? BiomeRules.isNaturallyIcy(key) : BiomeRules.isNaturallySnowy(key))) return;
        formedBlocks.record(Worlds.id(level), pos.getX(), y, pos.getZ(), ice);
    }

    /** Writes the recorded positions into the database; logs instead of throwing. */
    private void flushFormed(SnapshotDatabase database) {
        try {
            formedBlocks.flush(database);
        } catch (SQLException e) {
            mod.debug("Could not store formed snow/ice: " + e.getMessage());
        }
    }

    /**
     * Removes the snow layers and ice recorded for this chunk, if they are still there and the
     * column is not one that keeps its snow/ice: originally snowy/icy biome (from the snapshot,
     * or the current biome when the chunk has none), snow/ice before the event, or placed by a
     * player.
     */
    private void removeFormedBlocks(SnapshotDatabase database, ServerLevel level, LevelChunk chunk, Snapshot snapshot)
            throws SQLException {
        boolean removeSnow = config().getBoolean("biome.restore.removeSnowLayers", true);
        boolean removeIce = config().getBoolean("biome.restore.removeIce", true);
        if (!removeSnow && !removeIce) return;
        ChunkPos cp = chunk.getPos();
        String world = Worlds.id(level);
        int[] formed = database.loadFormed(world, cp.x(), cp.z());
        if (formed == null || formed.length == 0) return;

        byte[] placed = placedMask(database, world, cp.x(), cp.z());
        byte[][] earlier = borderMasks(database, world, cp.x(), cp.z());
        int bx = cp.getMinBlockX(), bz = cp.getMinBlockZ();
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        int[] removed = new int[2];
        for (int packed : formed) {
            int x = FormedBlocks.localX(packed), z = FormedBlocks.localZ(packed), y = FormedBlocks.y(packed);
            boolean ice = FormedBlocks.isIce(packed);
            if (ice ? !removeIce : !removeSnow) continue;
            if (Snapshot.isBitSet(placed, x, z)) continue;
            // Columns that carried snow/ice before the event keep it
            int m = ice ? 1 : 0;
            boolean hadBefore = snapshot != null
                    ? (ice ? snapshot.hadIce(x, z) : snapshot.hadSnow(x, z)) && (earlier == null || Snapshot.isBitSet(earlier[m], x, z))
                    : earlier != null && Snapshot.isBitSet(earlier[m], x, z);
            if (hadBefore) continue;
            String original = null;
            if (snapshot != null) {
                original = snapshot.biomeAt(x, z, Math.max(snapshot.yStart(), Math.min(y, snapshot.yEnd() - snapshot.yStep())));
            }
            if (original == null) {
                original = BiomeRules.key(chunk.getBiome(bx + x, y, bz + z));
            }
            pos.set(bx + x, y, bz + z);
            BlockState state = chunk.getBlockState(pos);
            if (ice) {
                if (state.is(ICE) && !BiomeRules.isNaturallyIcy(original)) cleanColumnTop(level, pos, false, true, removed);
            } else {
                if (state.is(SNOW) && !BiomeRules.isNaturallySnowy(original)) cleanColumnTop(level, pos, true, false, removed);
            }
        }
        if (removed[0] > 0 || removed[1] > 0) {
            mod.debug("Chunk " + cp.x() + "," + cp.z() + ": removed " + removed[0] + " formed snow layers, " + removed[1] + " formed ice");
        }
    }

    /** Cleans the top of one column: a snow layer (resetting snowy grass below) and plain ice. */
    private static void cleanColumnTop(ServerLevel level, BlockPos.MutableBlockPos pos, boolean snow, boolean ice, int[] removed) {
        BlockState state = level.getBlockState(pos);
        // Only snow layers, never snow blocks (those are crafted/placed)
        if (snow && state.is(SNOW)) {
            level.setBlock(pos, AIR.defaultBlockState(), Block.UPDATE_CLIENTS);
            removed[0]++;
            pos.move(0, -1, 0);
            state = level.getBlockState(pos);
            // Grass, podzol and mycelium keep a white 'snowy' top until updated - reset it
            if (state.hasProperty(BlockStateProperties.SNOWY) && state.getValue(BlockStateProperties.SNOWY)) {
                state = state.setValue(BlockStateProperties.SNOWY, false);
                level.setBlock(pos, state, Block.UPDATE_CLIENTS);
            }
        }
        // Only plain ice, never packed/blue ice (those are placed)
        if (ice && state.is(ICE)) {
            level.setBlock(pos, WATER.defaultBlockState(), Block.UPDATE_CLIENTS);
            removed[1]++;
        }
    }

    /**
     * Biome blur lets snow fall on the outer blocks of chunks that were never converted. After a
     * chunk is restored, the four-block strips of every loaded neighbour outside the restore are
     * cleaned as well, judged by their current biome and limited to the restored Y range.
     */
    private void cleanNeighbourBorders(SnapshotDatabase database, ServerLevel level, SnapshotDatabase.ChunkCoords chunk,
                                       Set<ChunkKey> restoreSet, Snapshot snapshot) {
        boolean removeSnow = config().getBoolean("biome.restore.removeSnowLayers", true);
        boolean removeIce = config().getBoolean("biome.restore.removeIce", true);
        if (!removeSnow && !removeIce) return;
        int minY = snapshot.yStart() - CLEANUP_MARGIN;
        int maxY = snapshot.yEnd() + CLEANUP_MARGIN;
        String world = chunk.world();
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();

        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                if (dx == 0 && dz == 0) continue;
                int nx = chunk.x() + dx, nz = chunk.z() + dz;
                if (restoreSet.contains(new ChunkKey(world, nx, nz))) continue;
                LevelChunk neighbour = level.getChunkSource().getChunkNow(nx, nz);
                if (neighbour == null || isExcluded(level, nx, nz)) continue;

                int fromX = dx < 0 ? 16 - STRIP : 0, toX = dx > 0 ? STRIP : 16;
                int fromZ = dz < 0 ? 16 - STRIP : 0, toZ = dz > 0 ? STRIP : 16;
                byte[] placed = placedMask(database, world, nx, nz);
                byte[][] before = borderMasks(database, world, nx, nz);
                int bx = nx << 4, bz = nz << 4;
                int[] removed = new int[2];
                for (int x = fromX; x < toX; x++) {
                    for (int z = fromZ; z < toZ; z++) {
                        if (Snapshot.isBitSet(placed, x, z)) continue;
                        int top = snowSurfaceY(neighbour, x, z);
                        if (top < minY || top > maxY) continue;
                        String current = BiomeRules.key(neighbour.getBiome(bx + x, top, bz + z));
                        boolean hadSnow = before != null && Snapshot.isBitSet(before[0], x, z);
                        boolean hadIce = before != null && Snapshot.isBitSet(before[1], x, z);
                        pos.set(bx + x, top, bz + z);
                        cleanColumnTop(level, pos,
                                removeSnow && !hadSnow && !BiomeRules.isNaturallySnowy(current),
                                removeIce && !hadIce && !BiomeRules.isNaturallyIcy(current),
                                removed);
                    }
                }
                if (removed[0] > 0 || removed[1] > 0) {
                    mod.debug("Border of chunk " + nx + "," + nz + " (next to " + chunk.x() + "," + chunk.z()
                            + "): removed " + removed[0] + " snow layers, " + removed[1] + " ice");
                }
            }
        }
    }

    private static byte[][] borderMasks(SnapshotDatabase database, String world, int chunkX, int chunkZ) {
        if (database == null || !database.isOpen()) return null;
        try {
            return database.getBorderMasks(world, chunkX, chunkZ);
        } catch (SQLException e) {
            return null;
        }
    }

    private static byte[] placedMask(SnapshotDatabase database, String world, int chunkX, int chunkZ) {
        if (database == null || !database.isOpen()) return null;
        try {
            return database.getPlacedMask(world, chunkX, chunkZ);
        } catch (SQLException e) {
            return null;
        }
    }

    // ---------------------------------------------------------- manual tools

    /** Largest accepted {@code /xmas biome set} radius (65 x 65 chunks). */
    public static final int MAX_SET_RADIUS = 32;
    /** Largest accepted {@code convert-all} radius (2001 x 2001 chunks). */
    public static final int MAX_CONVERT_RADIUS = 1000;

    private ChunkRunner convertRunner;

    /**
     * Manual override ({@code /xmas biome set}): sets {@code biome} on the loaded chunks around
     * a player. Those chunks are left alone by the bubble until the next restore; excluded areas
     * are skipped.
     *
     * @return chunks handled, or -1 if conversion is not allowed right now
     */
    public int setBiomeAround(ServerPlayer player, Holder<Biome> biome, int radiusChunks) {
        if (!isConversionAllowed()) return -1;
        ServerLevel level = player.level();
        if (!isSnowWorld(level)) return 0;
        ChunkPos center = player.chunkPosition();
        int radius = Math.max(0, Math.min(MAX_SET_RADIUS, radiusChunks));
        String world = Worlds.id(level);
        int handled = 0;
        for (int dx = -radius; dx <= radius; dx++) {
            for (int dz = -radius; dz <= radius; dz++) {
                int cx = center.x() + dx, cz = center.z() + dz;
                if (isExcluded(level, cx, cz)) continue;
                LevelChunk chunk = level.getChunkSource().getChunkNow(cx, cz);
                if (chunk == null) continue;
                ChunkKey key = new ChunkKey(world, cx, cz);
                Snapshot.Layout layout = snapshotIfAbsent(level, chunk, key);
                if (layout == null) continue;
                manual.add(key);
                int[] range = applicableRange(level, layout);
                if (range != null && applyBiomes(chunk, layout, range, false, biome)) refreshBiomes(level, chunk);
                handled++;
            }
        }
        return handled;
    }

    /** What the mod knows about one column, for {@code /xmas biome info}. */
    public record ColumnInfo(String current, String original, boolean hasSnapshot, boolean excluded,
                             boolean processed, boolean manual, int minY, int maxY) {
    }

    public ColumnInfo inspect(ServerLevel level, BlockPos pos) {
        int cx = pos.getX() >> 4, cz = pos.getZ() >> 4;
        ChunkKey key = new ChunkKey(Worlds.id(level), cx, cz);
        String current = BiomeRules.key(level.getBiome(pos));
        String original = null;
        boolean hasSnapshot = false;
        SnapshotDatabase database = db;
        if (database != null && database.isOpen()) {
            try {
                Snapshot snapshot = database.loadChunk(key.world, cx, cz);
                if (snapshot != null) {
                    hasSnapshot = true;
                    int y = Math.max(snapshot.yStart(), Math.min(pos.getY(), snapshot.yEnd() - snapshot.yStep()));
                    original = snapshot.biomeAt(pos.getX() & 15, pos.getZ() & 15, y);
                }
            } catch (SQLException e) {
                mod.debug("Snapshot of chunk " + cx + "," + cz + " could not be read: " + e.getMessage());
            }
        }
        return new ColumnInfo(current, original, hasSnapshot, isExcluded(level, cx, cz),
                processed.contains(key), manual.contains(key), minChangeY(level), maxChangeY(level));
    }

    public boolean isConvertRunning() {
        return convertRunner != null;
    }

    /** "done/total" of the running conversion. */
    public String getConvertProgress() {
        ChunkRunner runner = convertRunner;
        return runner == null ? "0/0" : runner.finished() + "/" + runner.total();
    }

    /**
     * Converts every fully generated chunk within {@code radiusChunks} of the world spawn,
     * {@code biome.convertAll.perTick} chunks per tick. Chunks are loaded through a ticket,
     * snapshotted and converted, then left to the normal unloading.
     *
     * @return {@code false} if conversion is not allowed or a conversion is already running
     */
    public boolean startConvertAll(ServerLevel level, int radiusChunks, java.util.function.Consumer<String> progress) {
        if (!isConversionAllowed() || convertRunner != null) return false;
        int r = Math.max(1, Math.min(MAX_CONVERT_RADIUS, radiusChunks));
        BlockPos spawn = level.getRespawnData().pos();
        int cx0 = spawn.getX() >> 4, cz0 = spawn.getZ() >> 4;
        int side = 2 * r + 1;
        int total = side * side;
        // Coordinates are derived from the index: no list of millions of entries
        Iterator<ChunkRunner.Job> jobs = new Iterator<>() {
            private int index;

            @Override
            public boolean hasNext() {
                return index < total;
            }

            @Override
            public ChunkRunner.Job next() {
                int i = index++;
                int x = cx0 + i / side - r, z = cz0 + i % side - r;
                return new ChunkRunner.Job(level, x, z, chunk -> {
                    processChunkAt(level, x, z);
                    return true;
                });
            }
        };
        int perTick = Math.max(1, config().getInt("biome.convertAll.perTick", 2));
        convertRunner = ChunkRunner.start(scheduler, jobs, total, perTick, true, new ChunkRunner.Listener() {
            @Override
            public void progress(int finished, int all) {
                if (finished % 200 == 0 && finished < all) progress.accept(lang.raw("log.convert.progress", finished, all));
            }

            @Override
            public void complete(ChunkRunner.Result result) {
                convertRunner = null;
                progress.accept(lang.raw("log.convert.complete", result.total(), result.millis() / 1000.0));
            }
        });
        return true;
    }

    /** Stops a running conversion (chunks already loading still finish). */
    public void cancelConvertAll() {
        ChunkRunner runner = convertRunner;
        if (runner != null) runner.cancel();
    }

    /**
     * Writes the biomes of {@code snapshot} into a loaded chunk and removes event snow and ice,
     * like a restore of that chunk ({@code fix-diff}).
     */
    public void applySnapshot(ServerLevel level, LevelChunk chunk, Snapshot snapshot) {
        restoreChunkBiomes(level, chunk, snapshot);
        removeWinterBlocks(db, level, chunk, snapshot);
        refreshBiomes(level, chunk);
    }

    /** Number of blocks whose current biome differs from {@code snapshot}. */
    public int countDifferences(LevelChunk chunk, Snapshot snapshot) {
        int bx = chunk.getPos().getMinBlockX(), bz = chunk.getPos().getMinBlockZ();
        Snapshot.Layout layout = snapshot.layout();
        Map<Holder<Biome>, String> keys = new HashMap<>();
        int differences = 0;
        for (int y = layout.minCoveredY(); y < layout.maxCoveredY(); y++) {
            for (int x = 0; x < 16; x++) {
                for (int z = 0; z < 16; z++) {
                    String original = snapshot.originalAt(x, y, z);
                    if (original == null) continue;
                    String current = keys.computeIfAbsent(chunk.getBiome(bx + x, y, bz + z), BiomeRules::key);
                    if (!current.equals(original)) differences++;
                }
            }
        }
        return differences;
    }

    /**
     * Merges the write-ahead log into the main database file. A closed database with a WAL left
     * behind by a crash is opened and closed once, which merges and removes it.
     */
    public void checkpointDatabase() {
        SnapshotDatabase open = db;
        if (open != null && open.isOpen()) {
            open.checkpoint();
            return;
        }
        Path wal = databaseFile().resolveSibling(databaseFile().getFileName() + "-wal");
        if (!Files.exists(wal)) return;
        SnapshotDatabase temp = new SnapshotDatabase(databaseFile(), lang);
        try {
            temp.open();
            temp.checkpoint();
        } catch (SQLException e) {
            lang.logWarning("log.database.checkpoint-failed", e.getMessage());
        } finally {
            temp.close();
        }
    }

    /** Statistics for {@code /xmas biome status}: {chunks, bytes}, or {@code null} while closed. */
    public long[] databaseStats() throws SQLException {
        SnapshotDatabase open = db;
        if (open == null || !open.isOpen()) return null;
        return new long[]{open.getChunkCount(), open.getDatabaseSize()};
    }

    // ---------------------------------------------------------- status

    /** "finished/total (pct, errors)" of the running or last restore. */
    public String getRestoreProgress() {
        int pct = restoreTotal == 0 ? 100 : (int) (100L * restoreFinished / restoreTotal);
        return restoreFinished + "/" + restoreTotal + " (" + pct + "%, " + restoreErrors + " errors)";
    }

    /** Chunks currently stored in the snapshot database, -1 if it is closed. */
    public int getSnapshotChunkCount() {
        SnapshotDatabase database = db;
        if (database == null || !database.isOpen()) return -1;
        try {
            return database.getChunkCount();
        } catch (SQLException e) {
            return -1;
        }
    }

    /**
     * Deletes all snapshots (database only, world untouched). A closed database is opened for
     * the call and closed again.
     *
     * @return {@code false} if the snapshots could not be deleted
     */
    public boolean clearSnapshot() {
        boolean temporary = db == null;
        SnapshotDatabase database = temporary ? openExistingDatabase() : db;
        if (database == null) return !Files.exists(databaseFile());
        try {
            database.clearAll();
            lang.logInfo("log.biome.snapshot-deleted");
            return true;
        } catch (SQLException e) {
            lang.logError("log.biome.error-deleting-snapshot", e.getMessage());
            return false;
        } finally {
            if (temporary) database.close();
        }
    }
}
