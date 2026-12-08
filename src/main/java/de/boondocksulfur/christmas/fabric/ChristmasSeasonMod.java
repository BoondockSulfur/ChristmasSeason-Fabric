package de.boondocksulfur.christmas.fabric;

import de.boondocksulfur.christmas.fabric.biome.BiomeCompare;
import de.boondocksulfur.christmas.fabric.biome.BiomeSnowManager;
import de.boondocksulfur.christmas.fabric.biome.SnapshotBackup;
import de.boondocksulfur.christmas.fabric.cmd.XmasCommand;
import de.boondocksulfur.christmas.fabric.config.YamlConfig;
import de.boondocksulfur.christmas.fabric.data.Markers;
import de.boondocksulfur.christmas.fabric.data.StateFile;
import de.boondocksulfur.christmas.fabric.gift.AdventManager;
import de.boondocksulfur.christmas.fabric.gift.DecorationManager;
import de.boondocksulfur.christmas.fabric.gift.GiftManager;
import de.boondocksulfur.christmas.fabric.gift.LootManager;
import de.boondocksulfur.christmas.fabric.gift.StatsManager;
import de.boondocksulfur.christmas.fabric.integration.PlaceholderIntegration;
import de.boondocksulfur.christmas.fabric.integration.RegionIntegration;
import de.boondocksulfur.christmas.fabric.integration.UpdateChecker;
import de.boondocksulfur.christmas.fabric.mob.Appearance;
import de.boondocksulfur.christmas.fabric.mob.EventMobs;
import de.boondocksulfur.christmas.fabric.mob.SnowmanManager;
import de.boondocksulfur.christmas.fabric.mob.WichtelManager;
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerEntityEvents;
import net.fabricmc.fabric.api.event.player.UseEntityCallback;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionResult;
import de.boondocksulfur.christmas.fabric.util.Worlds;
import de.boondocksulfur.christmas.fabric.util.LanguageManager;
import de.boondocksulfur.christmas.fabric.util.TaskScheduler;
import net.fabricmc.api.DedicatedServerModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerChunkEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.event.player.PlayerBlockBreakEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.FullChunkStatus;
import net.minecraft.server.level.ServerLevel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/** Server entry point of the mod. */
public final class ChristmasSeasonMod implements DedicatedServerModInitializer {

    public static final String MOD_ID = "christmas-season";
    public static final Logger LOGGER = LoggerFactory.getLogger("ChristmasSeason");

    private static ChristmasSeasonMod instance;

    private final Path dataFolder = FabricLoader.getInstance().getConfigDir().resolve(MOD_ID);
    private final TaskScheduler scheduler = new TaskScheduler();
    private final LanguageManager lang = new LanguageManager();
    private final StateFile state = new StateFile(dataFolder.resolve("data").resolve("state.yml"));
    private final BiomeSnowManager biomes = new BiomeSnowManager(this);
    private final EventController events = new EventController(this);
    private final SnapshotBackup backups = new SnapshotBackup(this);
    private final BiomeCompare compare = new BiomeCompare(this);
    private final SnowstormManager storms = new SnowstormManager(this);
    private final LootManager loot = new LootManager(this);
    private final Appearance appearance = new Appearance(this);
    private final StatsManager stats = new StatsManager(this);
    private final GiftManager gifts = new GiftManager(this);
    private final LoadedObjectSync objectSync = new LoadedObjectSync(this);
    private final WichtelManager wichtel = new WichtelManager(this);
    private final SnowmanManager snowmen = new SnowmanManager(this);
    private final DecorationManager decorations = new DecorationManager(this);
    private final AdventManager advent = new AdventManager(this);
    private final RegionIntegration regions = new RegionIntegration(this);
    private final UpdateChecker updates = new UpdateChecker(this);
    private volatile YamlConfig mobConfig;
    private volatile YamlConfig config;
    private volatile MinecraftServer server;
    /** Worlds are loaded and features may run. */
    private volatile boolean started;
    private volatile boolean debugMode;
    private volatile boolean verboseDebugMode;

    @Override
    public void onInitializeServer() {
        instance = this;
        Markers.register();
        de.boondocksulfur.christmas.fabric.biome.ChunkRunner.register();

        CommandRegistrationCallback.EVENT.register((dispatcher, context, selection) ->
                XmasCommand.register(dispatcher, this));
        PlaceholderIntegration.register(this);
        ServerPlayConnectionEvents.JOIN.register((handler, sender, srv) -> updates.onJoin(handler.getPlayer()));

        ServerLifecycleEvents.SERVER_STARTING.register(this::onServerStarting);
        ServerLifecycleEvents.SERVER_STARTED.register(this::onServerStarted);
        ServerLifecycleEvents.SERVER_STOPPING.register(this::onServerStopping);
        ServerTickEvents.END_SERVER_TICK.register(scheduler::tick);

        ServerChunkEvents.CHUNK_LOAD.register((level, chunk, generated) -> {
            biomes.onChunkLoad(level, chunk);
            // A freshly generated chunk cannot contain event objects. The chunk is not accessible
            // through the level while this event runs, so it is synced on the next tick.
            if (!generated && started) {
                int x = chunk.getPos().x(), z = chunk.getPos().z();
                scheduler.runSync(() -> {
                    var loaded = level.getChunkSource().getChunkNow(x, z);
                    if (loaded != null) objectSync.syncChunk(level, loaded);
                });
            }
        });
        // A cached chunk that becomes accessible again fires no load event
        ServerChunkEvents.FULL_CHUNK_STATUS_CHANGE.register((level, chunk, oldStatus, newStatus) -> {
            if (oldStatus == FullChunkStatus.INACCESSIBLE && newStatus != FullChunkStatus.INACCESSIBLE) {
                biomes.onChunkLoad(level, chunk);
            }
        });
        ServerPlayConnectionEvents.DISCONNECT.register((handler, srv) -> {
            biomes.onPlayerQuit(handler.getPlayer().getUUID());
            gifts.onPlayerQuit(handler.getPlayer().getUUID());
            wichtel.onPlayerQuit(handler.getPlayer().getUUID());
            snowmen.onPlayerQuit(handler.getPlayer().getUUID());
            decorations.onPlayerQuit(handler.getPlayer().getUUID());
        });
        // Event mobs that load with their chunk are adopted or removed on the next tick
        ServerEntityEvents.ENTITY_LOAD.register((entity, level) -> {
            appearance.onEntityLoad(entity);
            if (!started || !(EventMobs.isEventMob(entity) || DecorationManager.isDecoration(entity))) return;
            scheduler.runSync(() -> {
                if (entity.isAlive() && level.getEntity(entity.getUUID()) == entity) objectSync.syncEntity(level, entity);
            });
        });
        ServerEntityEvents.ENTITY_UNLOAD.register((entity, level) -> {
            appearance.onEntityUnload(entity);
            wichtel.onUnload(entity);
            snowmen.onUnload(entity);
            decorations.onUnload(entity);
        });
        ServerLivingEntityEvents.ALLOW_DEATH.register((entity, source, amount) -> {
            wichtel.onDeath(entity);
            // Drops of a dying player are safe from Wichtel for a while
            if (entity instanceof ServerPlayer player && !player.getInventory().isEmpty()) {
                wichtel.recordDeath(player.level(), player.position());
            }
            return true;
        });
        // Players can neither hand items to elves nor take carried loot
        UseEntityCallback.EVENT.register((player, level, hand, entity, hit) ->
                EventMobs.isElf(entity) ? InteractionResult.FAIL : InteractionResult.PASS);
        PlayerBlockBreakEvents.AFTER.register((level, player, pos, blockState, blockEntity) -> {
            if (!(level instanceof ServerLevel serverLevel)) return;
            biomes.requestSurfaceRecheck(serverLevel, pos);
            gifts.onBroken(serverLevel, pos, blockState, blockEntity);
        });
    }

    private void onServerStarting(MinecraftServer server) {
        this.server = server;
        scheduler.start();
        state.load();
        stats.load();
        try {
            reloadAll();
        } catch (IOException e) {
            LOGGER.error("Could not load the configuration", e);
        }
    }

    private void onServerStarted(MinecraftServer server) {
        for (String entry : Worlds.snowWorldEntries(config)) {
            if (Worlds.find(server, entry) == null) lang.logWarning("log.config.world-not-found", entry);
        }
        performStartupChecks();
        advent.load();
        started = true;
        gifts.startSweep();
        scheduler.runTimer(20L * 60, 20L * 60, () -> scheduler.runAsync(stats::saveIfDirty));
        if (isActive()) startFeatures();
        else objectSync.start();
        events.startSchedule();
        updates.startAutoCheck();
        LOGGER.info("ChristmasSeason {} ready", version());
    }

    private void onServerStopping(MinecraftServer server) {
        started = false;
        appearance.stop();
        boolean wasActive = isActive();
        events.stopSchedule();
        storms.stop();
        objectSync.cancel();
        wichtel.stop();
        snowmen.stop();
        decorations.shutdown();
        gifts.shutdown();
        stats.saveIfDirty();
        // Close the database first so the emergency copy is complete
        biomes.shutdown();
        if (wasActive && config.getBoolean("biome.enableSnapshot", true)) {
            lang.logWarning("log.startup.stopped-while-active");
            backups.createEmergencyBackup();
        }
        scheduler.shutdown(10);
        this.server = null;
    }

    /** Starts every feature manager (event active). */
    public void startFeatures() {
        storms.start();
        biomes.start();
        gifts.start();
        wichtel.start();
        snowmen.start();
        decorations.start();
        // Objects that survived a restart or reload get their tracking and lifetime back
        objectSync.start();
    }

    /**
     * Stops every feature manager.
     *
     * @param closeDatabase {@code false} keeps the snapshot database open for a following restore
     */
    public void stopFeatures(boolean closeDatabase) {
        storms.stop();
        biomes.stop(closeDatabase);
        gifts.stop();
        wichtel.stop();
        snowmen.stop();
        decorations.stop();
    }

    /** Warns about an active event without database, a corrupt database or an unfinished restore. */
    private void performStartupChecks() {
        Path dbFile = biomes.databaseFile();
        boolean active = isActive();
        if (active && !Files.exists(dbFile) && config.getBoolean("biome.enableSnapshot", true)) {
            lang.logWarning("log.startup.separator");
            lang.logWarning("log.startup.active-without-db-1");
            lang.logWarning("log.startup.active-without-db-2");
            lang.logWarning("log.startup.active-without-db-3");
            lang.logWarning("log.startup.separator");
        }
        if (Files.exists(dbFile)) scheduler.runAsync(() -> checkDatabase(dbFile, active));

        // Every stop during the season writes one; they only matter while the event runs without its database
        int emergencies = backups.countEmergencyBackups();
        if (emergencies > 0 && active && !Files.exists(dbFile)) {
            lang.logWarning("log.startup.separator");
            lang.logWarning("log.startup.emergency-found-1", emergencies);
            lang.logWarning("log.startup.emergency-found-2");
            lang.logWarning("log.startup.separator");
        }
    }

    private void checkDatabase(Path dbFile, boolean active) {
        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbFile.toAbsolutePath());
             Statement stmt = conn.createStatement()) {
            try (ResultSet rs = stmt.executeQuery("PRAGMA integrity_check")) {
                if (rs.next() && !"ok".equalsIgnoreCase(rs.getString(1))) {
                    lang.logError("log.startup.separator");
                    lang.logError("log.startup.db-corrupt-1");
                    lang.logError("log.startup.db-corrupt-2", rs.getString(1));
                    lang.logError("log.startup.db-corrupt-3");
                    lang.logError("log.startup.separator");
                } else {
                    debug("Database integrity check: OK");
                }
            }
            if (!active) {
                try (ResultSet rs = stmt.executeQuery("SELECT COUNT(*) FROM chunks")) {
                    if (rs.next() && rs.getInt(1) > 0) {
                        lang.logWarning("log.startup.separator");
                        lang.logWarning("log.startup.restore-unfinished-1", rs.getInt(1));
                        lang.logWarning("log.startup.restore-unfinished-2");
                        lang.logWarning("log.startup.separator");
                    }
                }
            }
        } catch (Exception e) {
            lang.logError("log.startup.db-check-failed", e.getMessage());
        }
    }

    /**
     * Reloads config.yml and the language file. If a file cannot be parsed during a reload,
     * the previous settings stay active and an exception is thrown; on the first load the
     * built-in defaults are used instead.
     */
    public void reloadAll() throws IOException {
        YamlConfig loaded = YamlConfig.load(dataFolder.resolve("config.yml"), "config.yml");
        if (loaded.error() != null && config != null) {
            throw new IOException("config.yml: " + loaded.error());
        }
        if (!loaded.addedKeys().isEmpty()) {
            LOGGER.info("Added new config keys: {}", String.join(", ", loaded.addedKeys()));
        }
        YamlConfig mobs = YamlConfig.load(dataFolder.resolve("mobs.yml"), "mobs.yml");
        if (mobs.error() != null && mobConfig != null) {
            throw new IOException("mobs.yml: " + mobs.error());
        }
        if (!mobs.addedKeys().isEmpty()) {
            LOGGER.info("Added new mobs.yml keys: {}", String.join(", ", mobs.addedKeys()));
        }
        config = loaded;
        mobConfig = mobs;
        lang.load(dataFolder, loaded.getString("language", "en"));
        loot.reload();
        appearance.reload();
        if (started) {
            stopFeatures(true);
            if (isActive()) startFeatures();
            events.startSchedule();
        }
    }

    /** True while work runs that must not stall when the server is empty (restore, compare, conversion). */
    public boolean hasBackgroundWork() {
        return biomes.isRestoring() || biomes.isConvertRunning() || compare.isRunning() || events.isActivating();
    }

    /** Event active flag, persisted in {@code data/state.yml}. */
    public boolean isActive() {
        return state.getBoolean("active", false);
    }

    public void setActive(boolean active) {
        state.set("active", active);
    }

    public static ChristmasSeasonMod get() {
        return instance;
    }

    public static String version() {
        return FabricLoader.getInstance().getModContainer(MOD_ID)
                .map(c -> c.getMetadata().getVersion().getFriendlyString())
                .orElse("?");
    }

    public Path dataFolder() {
        return dataFolder;
    }

    public YamlConfig config() {
        return config;
    }

    public LanguageManager lang() {
        return lang;
    }

    public TaskScheduler scheduler() {
        return scheduler;
    }

    public BiomeSnowManager biomes() {
        return biomes;
    }

    public EventController events() {
        return events;
    }

    public SnapshotBackup backups() {
        return backups;
    }

    public BiomeCompare compare() {
        return compare;
    }

    public SnowstormManager storms() {
        return storms;
    }

    public LootManager loot() {
        return loot;
    }

    public StatsManager stats() {
        return stats;
    }

    public GiftManager gifts() {
        return gifts;
    }

    public LoadedObjectSync objectSync() {
        return objectSync;
    }

    public YamlConfig mobConfig() {
        return mobConfig;
    }

    public Appearance appearance() {
        return appearance;
    }

    public WichtelManager wichtel() {
        return wichtel;
    }

    public SnowmanManager snowmen() {
        return snowmen;
    }

    public DecorationManager decorations() {
        return decorations;
    }

    public AdventManager advent() {
        return advent;
    }

    public RegionIntegration regions() {
        return regions;
    }

    public UpdateChecker updates() {
        return updates;
    }

    public StateFile state() {
        return state;
    }

    /** The running server, or {@code null} outside of a server session. */
    public MinecraftServer server() {
        return server;
    }

    public boolean isDebugMode() {
        return debugMode;
    }

    public void setDebugMode(boolean debugMode) {
        this.debugMode = debugMode;
    }

    public boolean isVerboseDebugMode() {
        return verboseDebugMode;
    }

    public void setVerboseDebugMode(boolean verboseDebugMode) {
        this.verboseDebugMode = verboseDebugMode;
        if (verboseDebugMode) this.debugMode = true; // verbose implies debug
    }

    /** Debug log, only printed while debug mode is on. */
    public void debug(String message) {
        if (debugMode) LOGGER.info("[DEBUG] {}", message);
    }

    /** Verbose debug log, only printed while verbose mode is on. */
    public void verbose(String message) {
        if (verboseDebugMode) LOGGER.info("[VERBOSE] {}", message);
    }

    /** Verbose debug log from a language key. */
    public void verboseLang(String key, Object... args) {
        if (verboseDebugMode) LOGGER.info("[VERBOSE] {}", lang.raw(key, args));
    }
}
