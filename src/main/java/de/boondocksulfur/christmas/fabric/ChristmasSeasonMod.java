package de.boondocksulfur.christmas.fabric;

import de.boondocksulfur.christmas.fabric.cmd.XmasCommand;
import de.boondocksulfur.christmas.fabric.config.YamlConfig;
import de.boondocksulfur.christmas.fabric.data.Markers;
import de.boondocksulfur.christmas.fabric.util.LanguageManager;
import de.boondocksulfur.christmas.fabric.util.TaskScheduler;
import net.fabricmc.api.DedicatedServerModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.server.MinecraftServer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Path;

/** Server entry point of the mod. */
public final class ChristmasSeasonMod implements DedicatedServerModInitializer {

    public static final String MOD_ID = "christmas-season";
    public static final Logger LOGGER = LoggerFactory.getLogger("ChristmasSeason");

    private static ChristmasSeasonMod instance;

    private final Path dataFolder = FabricLoader.getInstance().getConfigDir().resolve(MOD_ID);
    private final TaskScheduler scheduler = new TaskScheduler();
    private final LanguageManager lang = new LanguageManager();
    private volatile YamlConfig config;
    private volatile MinecraftServer server;
    private volatile boolean debugMode;
    private volatile boolean verboseDebugMode;

    @Override
    public void onInitializeServer() {
        instance = this;
        Markers.register();

        CommandRegistrationCallback.EVENT.register((dispatcher, context, selection) ->
                XmasCommand.register(dispatcher, this));

        ServerLifecycleEvents.SERVER_STARTING.register(this::onServerStarting);
        ServerLifecycleEvents.SERVER_STOPPING.register(this::onServerStopping);
        ServerTickEvents.END_SERVER_TICK.register(scheduler::tick);
    }

    private void onServerStarting(MinecraftServer server) {
        this.server = server;
        scheduler.start();
        try {
            reloadAll();
        } catch (IOException e) {
            LOGGER.error("Could not load the configuration", e);
        }
        LOGGER.info("ChristmasSeason {} ready", version());
    }

    private void onServerStopping(MinecraftServer server) {
        scheduler.shutdown(10);
        this.server = null;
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
        config = loaded;
        lang.load(dataFolder, loaded.getString("language", "en"));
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
    }
}
