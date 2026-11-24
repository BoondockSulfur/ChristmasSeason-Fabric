package de.boondocksulfur.christmas.fabric;

import de.boondocksulfur.christmas.fabric.api.ChristmasSeasonEvents;
import de.boondocksulfur.christmas.fabric.biome.BiomeSnowManager;
import de.boondocksulfur.christmas.fabric.config.YamlConfig;
import de.boondocksulfur.christmas.fabric.util.LanguageManager;
import de.boondocksulfur.christmas.fabric.util.TaskScheduler;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.server.MinecraftServer;

import java.io.IOException;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.MonthDay;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.TreeMap;

/**
 * Activation and deactivation of the event (shared by {@code /xmas on|off} and the schedule),
 * the date-based schedule and runtime feature toggles.
 */
public final class EventController {

    /** Config keys that {@code /xmas feature} may toggle (mob keys live in mobs.yml). */
    public static final Map<String, String> FEATURES = new TreeMap<>(Map.of(
            "biome", "biome.enabled",
            "snowstorm", "snowstorm.enabled",
            "decoration", "decoration.enabled",
            "gifts", "gifts.enabled",
            "advent", "advent.enabled",
            "wichtel", "wichtel.enabled",
            "elves", "elves.enabled",
            "snowmen", "snowmen.enabled"));

    private static final String SCHEDULE_STATE = "scheduleLastApplied";

    private final ChristmasSeasonMod mod;
    private volatile boolean activating;
    private TaskScheduler.Task scheduleTask;

    public EventController(ChristmasSeasonMod mod) {
        this.mod = mod;
    }

    public boolean isActivating() {
        return activating;
    }

    // ---------------------------------------------------------- on / off

    /**
     * Activates the event: SAFE backup on a worker thread, then the state flag and the features.
     *
     * @return {@code true} if the activation was started
     */
    public boolean activate(CommandSourceStack feedback) {
        return activate(feedback, ChristmasSeasonEvents.Cause.COMMAND);
    }

    public boolean activate(CommandSourceStack feedback, ChristmasSeasonEvents.Cause cause) {
        LanguageManager lang = mod.lang();
        if (mod.biomes().isRestoring()) {
            lang.send(feedback, "command.on.restore-running");
            return false;
        }
        if (mod.compare().isFixRunning()) {
            lang.send(feedback, "command.on.fix-running");
            return false;
        }
        if (activating) {
            lang.send(feedback, "command.on.activation-running");
            return false;
        }
        if (mod.isActive()) {
            lang.send(feedback, "command.on.already-active");
            return false;
        }
        boolean snapshots = mod.config().getBoolean("biome.enableSnapshot", true);
        if (!snapshots) lang.send(feedback, "command.on.snapshot-disabled");

        activating = true;
        // The SAFE copy must be complete before the first chunk changes
        mod.scheduler().supplyAsync(() -> snapshots && mod.backups().hasDatabaseFile() && !mod.backups().createSafeBackup())
                .whenComplete((failed, error) -> mod.scheduler().runSync(() -> {
                    try {
                        if (error != null || Boolean.TRUE.equals(failed)) lang.send(feedback, "command.on.backup-failed");
                        mod.setActive(true);
                        mod.startFeatures();
                        lang.send(feedback, "command.on.success");
                        if (mod.config().getBoolean("announcements.onActivate", true)) broadcast("broadcast.event-activated");
                        ChristmasSeasonEvents.STATE_CHANGED.invoker().onStateChanged(true, cause);
                    } finally {
                        activating = false;
                    }
                }));
        return true;
    }

    /**
     * Switches the event off: timestamp backup, budgeted biome restore. While the event is
     * already off it only retries snapshots an earlier restore could not reset.
     */
    public boolean deactivate(CommandSourceStack feedback) {
        return deactivate(feedback, ChristmasSeasonEvents.Cause.COMMAND);
    }

    public boolean deactivate(CommandSourceStack feedback, ChristmasSeasonEvents.Cause cause) {
        LanguageManager lang = mod.lang();
        BiomeSnowManager biomes = mod.biomes();
        if (biomes.isRestoring()) {
            lang.send(feedback, "command.on.restore-running");
            return false;
        }
        if (activating) {
            lang.send(feedback, "command.on.activation-running");
            return false;
        }
        int perTick = Math.max(1, mod.config().getInt("biome.restore.perTick", 4));
        if (!mod.isActive()) {
            lang.send(feedback, "command.off.already-inactive");
            mod.objectSync().start();
            biomes.restoreAll(perTick, null, true);
            return true;
        }
        mod.setActive(false);
        boolean managesWeather = mod.storms().managesWeather();
        // Cleanup before stopFeatures() so the trackers are still populated
        lang.send(feedback, "command.off.cleanup");
        mod.decorations().cleanup();
        mod.gifts().cleanup();
        mod.wichtel().cleanup();
        mod.snowmen().cleanup();
        mod.objectSync().start();
        // Keep the database open - the restore needs it and closes it itself
        mod.stopFeatures(false);
        if (managesWeather) mod.storms().clearAfterEvent();
        Runnable backup = !mod.config().getBoolean("biome.enableSnapshot", true) ? null : () -> {
            if (!mod.backups().createTimestampBackup() && mod.backups().hasDatabaseFile()) {
                lang.send(feedback, "command.off.backup-failed");
            }
        };
        biomes.restoreAll(perTick, backup, false);
        lang.send(feedback, "command.off.success");
        if (mod.config().getBoolean("announcements.onDeactivate", true)) broadcast("broadcast.event-deactivated");
        ChristmasSeasonEvents.STATE_CHANGED.invoker().onStateChanged(false, cause);
        return true;
    }

    private void broadcast(String key) {
        MinecraftServer server = mod.server();
        if (server != null) server.getPlayerList().broadcastSystemMessage(mod.lang().get(key), false);
    }

    // ---------------------------------------------------------- schedule

    /** Starts the schedule checker (no-op when {@code schedule.enabled} is false). */
    public void startSchedule() {
        stopSchedule();
        if (!mod.config().getBoolean("schedule.enabled", false)) return;
        long interval = 20L * 60 * Math.max(1, mod.config().getInt("schedule.checkIntervalMinutes", 5));
        scheduleTask = mod.scheduler().runTimer(20L * 10, interval, this::checkSchedule);
        mod.lang().logInfo("log.schedule.enabled", format(startDay()), format(endDay()), zoneId().getId());
    }

    public void stopSchedule() {
        if (scheduleTask != null) {
            scheduleTask.cancel();
            scheduleTask = null;
        }
    }

    /** Time zone of the schedule and the advent calendar ({@code schedule.timezone}, default: server). */
    public ZoneId zoneId() {
        String tz = mod.config().getString("schedule.timezone", "");
        if (tz == null || tz.isBlank()) return ZoneId.systemDefault();
        try {
            return ZoneId.of(tz.trim());
        } catch (DateTimeException e) {
            mod.lang().logWarning("log.config.invalid-timezone", tz);
            return ZoneId.systemDefault();
        }
    }

    public MonthDay startDay() {
        return parse(mod.config().getString("schedule.start", "12-01"), MonthDay.of(12, 1));
    }

    public MonthDay endDay() {
        return parse(mod.config().getString("schedule.end", "01-06"), MonthDay.of(1, 6));
    }

    private MonthDay parse(String value, MonthDay def) {
        if (value == null) return def;
        String v = value.trim();
        try {
            if (v.length() > 5) return MonthDay.from(LocalDate.parse(v, DateTimeFormatter.ISO_LOCAL_DATE));
            return MonthDay.parse("--" + v);
        } catch (DateTimeParseException e) {
            mod.lang().logWarning("log.schedule.invalid-date", v);
            return def;
        }
    }

    private static String format(MonthDay day) {
        return String.format("%02d-%02d", day.getMonthValue(), day.getDayOfMonth());
    }

    /** True if the date lies inside the (possibly year-spanning) window. */
    public boolean isInsideWindow(LocalDate date) {
        MonthDay start = startDay(), end = endDay(), today = MonthDay.from(date);
        if (!start.isAfter(end)) return !today.isBefore(start) && !today.isAfter(end);
        return !today.isBefore(start) || !today.isAfter(end);
    }

    /** Days until the season starts (0 inside the window). */
    public long daysUntilStart() {
        LocalDate today = LocalDate.now(zoneId());
        if (isInsideWindow(today)) return 0;
        LocalDate next = startDay().atYear(today.getYear());
        if (next.isBefore(today)) next = startDay().atYear(today.getYear() + 1);
        return ChronoUnit.DAYS.between(today, next);
    }

    /** Days left until the season ends (0 outside the window). */
    public long daysLeft() {
        LocalDate today = LocalDate.now(zoneId());
        if (!isInsideWindow(today)) return 0;
        LocalDate next = endDay().atYear(today.getYear());
        if (next.isBefore(today)) next = endDay().atYear(today.getYear() + 1);
        return ChronoUnit.DAYS.between(today, next);
    }

    /**
     * Acts on transitions only, so a manual override survives until the next transition, also
     * across restarts (the last applied state is persisted). A refused switch is retried.
     */
    private void checkSchedule() {
        if (!mod.config().getBoolean("schedule.enabled", false) || mod.server() == null) return;
        boolean shouldBeActive = isInsideWindow(LocalDate.now(zoneId()));
        Boolean last = mod.state().getBooleanOrNull(SCHEDULE_STATE);
        if (last != null && last == shouldBeActive) return;

        // No transition recorded yet and outside the window: only remember the state, so enabling
        // the schedule never switches off an event that was started by hand
        if (last == null && !shouldBeActive) {
            mod.state().set(SCHEDULE_STATE, false);
            return;
        }
        CommandSourceStack console = mod.server().createCommandSourceStack();
        boolean applied = true;
        if (shouldBeActive && !mod.isActive()) {
            mod.lang().logInfo("log.schedule.activating");
            applied = activate(console, ChristmasSeasonEvents.Cause.SCHEDULE);
        } else if (!shouldBeActive && mod.isActive() && mod.config().getBoolean("schedule.autoDeactivate", true)) {
            mod.lang().logInfo("log.schedule.deactivating");
            applied = deactivate(console, ChristmasSeasonEvents.Cause.SCHEDULE);
        }
        if (applied) mod.state().set(SCHEDULE_STATE, shouldBeActive);
    }

    // ---------------------------------------------------------- features

    public boolean isFeatureEnabled(String feature) {
        String key = FEATURES.get(feature);
        return key != null && (isMobKey(key) ? mod.mobConfig() : mod.config()).getBoolean(key, true);
    }

    /**
     * Switches a feature in config.yml (only that value is rewritten) and reloads.
     *
     * @return {@code false} for an unknown feature or a missing key in the file
     */
    public boolean setFeatureEnabled(String feature, boolean enabled) throws IOException {
        String key = FEATURES.get(feature);
        if (key == null) return false;
        YamlConfig file = isMobKey(key) ? mod.mobConfig() : mod.config();
        if (!YamlConfig.setValue(file.file(), key, String.valueOf(enabled))) return false;
        mod.reloadAll();
        return true;
    }

    private static boolean isMobKey(String key) {
        return key.startsWith("wichtel.") || key.startsWith("elves.") || key.startsWith("snowmen.");
    }
}
