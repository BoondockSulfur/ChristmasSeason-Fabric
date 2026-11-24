package de.boondocksulfur.christmas.fabric.gift;

import de.boondocksulfur.christmas.fabric.ChristmasSeasonMod;
import de.boondocksulfur.christmas.fabric.api.ChristmasSeasonEvents;
import de.boondocksulfur.christmas.fabric.config.ConfigSection;
import de.boondocksulfur.christmas.fabric.util.LanguageManager;
import de.boondocksulfur.christmas.fabric.util.LegacyText;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.representer.Representer;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

/**
 * Advent calendar: one reward per player and calendar day ({@code /advent}). Rewards are the
 * default items plus one weighted pick, or a per-day override. Claims are stored in
 * {@code data/advent.yml} and reset when the year changes.
 */
public final class AdventManager {

    private final ChristmasSeasonMod mod;
    private final Map<UUID, Set<Integer>> claims = new HashMap<>();
    private int storedYear;

    public AdventManager(ChristmasSeasonMod mod) {
        this.mod = mod;
    }

    private ConfigSection config() {
        return mod.config();
    }

    private Path file() {
        return mod.dataFolder().resolve("data").resolve("advent.yml");
    }

    private int month() {
        return Math.min(12, Math.max(1, config().getInt("advent.month", 12)));
    }

    public int firstDay() {
        return Math.max(1, config().getInt("advent.firstDay", 1));
    }

    public int lastDay() {
        return Math.max(firstDay(), config().getInt("advent.lastDay", 24));
    }

    private LocalDate today() {
        return LocalDate.now(mod.events().zoneId());
    }

    /** Today's calendar day, or -1 outside the calendar window. */
    public int currentDay() {
        LocalDate now = today();
        if (now.getMonthValue() != month()) return -1;
        int day = now.getDayOfMonth();
        return day >= firstDay() && day <= lastDay() ? day : -1;
    }

    // ---------------------------------------------------------------- storage

    public synchronized void load() {
        claims.clear();
        storedYear = today().getYear();
        Path file = file();
        if (!Files.exists(file)) return;
        try {
            Object loaded = yaml().load(Files.readString(file, StandardCharsets.UTF_8));
            if (!(loaded instanceof Map<?, ?> map)) return;
            int year = map.get("year") instanceof Number n ? n.intValue() : storedYear;
            if (year != storedYear) {
                mod.debug("Advent claims from " + year + " discarded (new year)");
                return;
            }
            if (map.get("players") instanceof Map<?, ?> players) {
                for (Map.Entry<?, ?> e : players.entrySet()) {
                    try {
                        Set<Integer> days = new TreeSet<>();
                        if (e.getValue() instanceof List<?> list) {
                            for (Object d : list) if (d instanceof Number n) days.add(n.intValue());
                        }
                        claims.put(UUID.fromString(String.valueOf(e.getKey())), days);
                    } catch (IllegalArgumentException ignored) {
                        // not a player entry
                    }
                }
            }
        } catch (IOException | RuntimeException e) {
            ChristmasSeasonMod.LOGGER.error("Could not read advent.yml: {}", e.getMessage());
        }
    }

    private synchronized void save() {
        Map<String, Object> players = new LinkedHashMap<>();
        for (Map.Entry<UUID, Set<Integer>> e : claims.entrySet()) players.put(e.getKey().toString(), new ArrayList<>(e.getValue()));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("year", storedYear);
        out.put("players", players);
        try {
            Path file = file();
            Files.createDirectories(file.getParent());
            Path temp = file.resolveSibling("advent.yml.tmp");
            Files.writeString(temp, yaml().dump(out), StandardCharsets.UTF_8);
            Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            ChristmasSeasonMod.LOGGER.warn("Could not save advent.yml: {}", e.getMessage());
        }
    }

    private synchronized void rolloverIfNeeded() {
        int year = today().getYear();
        if (year == storedYear) return;
        claims.clear();
        storedYear = year;
        save();
    }

    public synchronized Set<Integer> getClaimedDays(UUID player) {
        rolloverIfNeeded();
        return Collections.unmodifiableSet(new TreeSet<>(claims.getOrDefault(player, Set.of())));
    }

    // ---------------------------------------------------------------- claiming

    /** Opens a door for the player; {@code day <= 0} means today. */
    public void claim(ServerPlayer player, int day) {
        LanguageManager lang = mod.lang();
        if (!config().getBoolean("advent.enabled", true)) {
            player.sendSystemMessage(lang.get("advent.disabled"));
            return;
        }
        if (config().getBoolean("advent.requireActive", false) && !mod.isActive()) {
            player.sendSystemMessage(lang.get("advent.event-inactive"));
            return;
        }
        rolloverIfNeeded();
        int todayDay = currentDay();
        if (todayDay < 0) {
            player.sendSystemMessage(lang.get("advent.not-in-season", firstDay(), month(), lastDay(), month()));
            return;
        }
        if (day <= 0) day = todayDay;
        if (day < firstDay() || day > lastDay()) {
            player.sendSystemMessage(lang.get("advent.invalid-day", firstDay(), lastDay()));
            return;
        }
        if (day > todayDay) {
            player.sendSystemMessage(lang.get("advent.future-day", day));
            return;
        }
        if (day < todayDay && !config().getBoolean("advent.allowCatchUp", false)) {
            player.sendSystemMessage(lang.get("advent.no-catch-up"));
            return;
        }
        if (!ChristmasSeasonEvents.ALLOW_ADVENT_CLAIM.invoker().allowAdventClaim(player, day)) return;
        synchronized (this) {
            Set<Integer> mine = claims.computeIfAbsent(player.getUUID(), k -> new TreeSet<>());
            if (!mine.add(day)) {
                player.sendSystemMessage(lang.get("advent.already-claimed", day));
                return;
            }
        }
        mod.scheduler().runAsync(this::save);
        giveRewards(player, day);
        player.sendSystemMessage(lang.get("advent.claimed", day));
        if (config().getBoolean("advent.broadcastClaims", false)) {
            player.level().getServer().getPlayerList().broadcastSystemMessage(
                    lang.get("advent.broadcast", player.getPlainTextName(), day), false);
        }
        mod.gifts().playSound(player.level(), player.blockPosition(), config().getString("advent.sound", "entity.player.levelup"), 1.2f);
        if (config().getBoolean("advent.particles", true)) {
            player.level().sendParticles(ParticleTypes.SNOWFLAKE, player.getX(), player.getY() + 1, player.getZ(), 30, 0.5, 0.7, 0.5, 0.02);
        }
    }

    /** Per-day override if {@code advent.days.<day>} exists, otherwise the defaults. */
    private void giveRewards(ServerPlayer player, int day) {
        String base = config().get("advent.days." + day) instanceof Map<?, ?> ? "advent.days." + day : "advent.default";
        LootManager loot = mod.loot();
        for (LootManager.LootEntry entry : loot.getList(base + ".items")) reward(player, loot, entry, day);
        LootManager.LootEntry picked = loot.pick(loot.getList(base + ".randomPool"));
        if (picked != null) reward(player, loot, picked, day);
        runCommands(config().getStringList(base + ".commands"), player, day);
    }

    private void reward(ServerPlayer player, LootManager loot, LootManager.LootEntry entry, int day) {
        give(player, loot.build(entry));
        runCommands(entry.commands(), player, day);
    }

    /** Gives an item; what does not fit drops at the player's feet. */
    private static void give(ServerPlayer player, ItemStack stack) {
        if (stack == null || stack.isEmpty()) return;
        player.getInventory().add(stack);
        if (!stack.isEmpty()) {
            player.level().addFreshEntity(new ItemEntity(player.level(), player.getX(), player.getY(), player.getZ(), stack));
        }
    }

    /** Console commands with {@code %player%} and {@code %day%} replaced. */
    private void runCommands(List<String> commands, ServerPlayer player, int day) {
        MinecraftServer server = mod.server();
        if (server == null) return;
        for (String command : commands) {
            String c = command.replace("%player%", player.getPlainTextName()).replace("%day%", String.valueOf(day));
            server.getCommands().performPrefixedCommand(server.createCommandSourceStack(), c);
        }
    }

    /** Calendar overview: opened doors green, open doors yellow, future doors grey. */
    public void sendStatus(ServerPlayer player) {
        LanguageManager lang = mod.lang();
        int todayDay = currentDay();
        Set<Integer> mine = getClaimedDays(player.getUUID());
        StringBuilder line = new StringBuilder();
        for (int d = firstDay(); d <= lastDay(); d++) {
            line.append(mine.contains(d) ? "&a" : todayDay >= 0 && d <= todayDay ? "&e" : "&8").append(d).append(' ');
        }
        player.sendSystemMessage(lang.get("advent.status-header", mine.size(), lastDay() - firstDay() + 1));
        player.sendSystemMessage(LegacyText.parse(line.toString().trim()));
        if (todayDay < 0) {
            player.sendSystemMessage(lang.get("advent.not-in-season", firstDay(), month(), lastDay(), month()));
        } else if (mine.contains(todayDay)) {
            player.sendSystemMessage(lang.get("advent.today-claimed", todayDay));
        } else {
            player.sendSystemMessage(lang.get("advent.today-open", todayDay));
        }
    }

    private static Yaml yaml() {
        DumperOptions dumper = new DumperOptions();
        dumper.setDefaultFlowStyle(DumperOptions.FlowStyle.BLOCK);
        return new Yaml(new SafeConstructor(new LoaderOptions()), new Representer(dumper), dumper);
    }
}
