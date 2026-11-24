package de.boondocksulfur.christmas.fabric;

import de.boondocksulfur.christmas.fabric.util.TaskScheduler;
import de.boondocksulfur.christmas.fabric.util.Worlds;
import net.minecraft.server.MinecraftServer;

/**
 * Keeps the weather stormy while the event runs (snow falls in snowy biomes during rain).
 * Modes: {@code manual} (always storm), {@code auto} (alternating phases) and {@code none}
 * (weather untouched; {@code /xmas storm} still works on demand). Weather is server-wide.
 */
public final class SnowstormManager {

    private static final int STORM_TICKS = 20 * 60 * 10;
    private static final int CLEAR_TICKS = 20 * 60 * 5;
    /** Clear weather after the event, then the natural cycle takes over. */
    private static final int AFTER_EVENT_TICKS = 12000;

    private final ChristmasSeasonMod mod;
    private final TaskScheduler scheduler;
    private TaskScheduler.Task enforceTask, autoTask, pulseTask;
    private boolean desiredStorm = true;
    private boolean autoRunning;
    /** State to return to when the running pulse ends. */
    private boolean pulseResumesAuto, pulseRestoresStorm;

    public SnowstormManager(ChristmasSeasonMod mod) {
        this.mod = mod;
        this.scheduler = mod.scheduler();
    }

    public void start() {
        stop();
        if (!mod.config().getBoolean("snowstorm.enabled", true)) {
            mod.debug("Snowstorm disabled in config (snowstorm.enabled: false)");
            return;
        }
        if (!managesWeather()) {
            desiredStorm = false;
            mod.debug("Snowstorm mode 'none': weather is left alone");
            return;
        }
        desiredStorm = true;
        int interval = Math.max(20, mod.config().getInt("snowstorm.forceWeatherTicks", 200));
        enforceTask = scheduler.runTimer(20L, interval, this::enforce);
        if (isAutoMode()) startAuto(true);
    }

    public void stop() {
        autoRunning = false;
        if (enforceTask != null) {
            enforceTask.cancel();
            enforceTask = null;
        }
        cancelAuto();
        cancelPulse();
    }

    /** False for {@code snowstorm.mode: none}. */
    public boolean managesWeather() {
        return !"none".equalsIgnoreCase(mode());
    }

    private String mode() {
        return mod.config().getString("snowstorm.mode", "manual");
    }

    private boolean isAutoMode() {
        return "auto".equalsIgnoreCase(mode());
    }

    private void cancelAuto() {
        if (autoTask != null) {
            autoTask.cancel();
            autoTask = null;
        }
    }

    private void cancelPulse() {
        if (pulseTask != null) {
            pulseTask.cancel();
            pulseTask = null;
        }
    }

    private void startAuto(boolean startWithStorm) {
        int onSeconds = Math.max(5, mod.config().getInt("snowstorm.auto.onSeconds", 150));
        int offSeconds = Math.max(5, mod.config().getInt("snowstorm.auto.offSeconds", 45));
        autoRunning = true;
        autoPhase(startWithStorm, onSeconds, offSeconds);
    }

    /** Applies the current phase and schedules the next one. */
    private void autoPhase(boolean storm, int onSeconds, int offSeconds) {
        if (!autoRunning) return;
        desiredStorm = storm;
        enforce();
        autoTask = scheduler.runLater((storm ? onSeconds : offSeconds) * 20L, () -> autoPhase(!storm, onSeconds, offSeconds));
    }

    /** Pushes the weather towards the desired state. */
    private void enforce() {
        MinecraftServer server = mod.server();
        if (server == null || Worlds.snowWorlds(server, mod.config()).isEmpty()) return;
        if (desiredStorm) {
            // Renewing the duration keeps the natural cycle from ending the storm
            server.setWeatherParameters(0, STORM_TICKS, true, false);
        } else {
            server.setWeatherParameters(CLEAR_TICKS, 0, false, false);
        }
    }

    /** True if it is raining or snowing right now. */
    public boolean isStorming() {
        MinecraftServer server = mod.server();
        return server != null && server.getWeatherData().isRaining();
    }

    /**
     * Manual override, ends a running pulse. {@code false} also pauses the auto phases until
     * {@code /xmas storm on} or the next start/reload; {@code true} resumes them.
     */
    public void setStorm(boolean on) {
        cancelPulse();
        if (!on && autoRunning) {
            autoRunning = false;
            cancelAuto();
            mod.debug("Snowstorm auto mode paused by manual off");
        } else if (on && !autoRunning && enforceTask != null && isAutoMode()) {
            startAuto(true);
            mod.debug("Snowstorm auto mode resumed");
            return;
        }
        desiredStorm = on;
        enforce();
    }

    /**
     * Storm for {@code seconds}, then back to the previous state: the auto phases continue with
     * a clear phase, otherwise the weather returns to what was kept before. A pulse during a
     * pulse only extends it.
     */
    public void pulse(int seconds) {
        if (pulseTask == null) {
            pulseResumesAuto = autoRunning;
            pulseRestoresStorm = enforceTask != null && !autoRunning && desiredStorm;
        }
        cancelPulse();
        autoRunning = false;
        cancelAuto();
        desiredStorm = true;
        enforce();
        pulseTask = scheduler.runLater(seconds * 20L, () -> {
            pulseTask = null;
            if (pulseResumesAuto && enforceTask != null) {
                startAuto(false);
            } else {
                desiredStorm = pulseRestoresStorm;
                enforce();
            }
        });
    }

    /** After {@code /xmas off}: clear weather for a while, then the natural cycle. */
    public void clearAfterEvent() {
        MinecraftServer server = mod.server();
        if (server != null) server.setWeatherParameters(0, AFTER_EVENT_TICKS, false, false);
    }
}
