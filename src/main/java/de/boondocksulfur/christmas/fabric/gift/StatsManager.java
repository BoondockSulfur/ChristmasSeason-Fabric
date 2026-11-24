package de.boondocksulfur.christmas.fabric.gift;

import de.boondocksulfur.christmas.fabric.ChristmasSeasonMod;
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
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Per-player statistics (gifts opened), persisted to {@code data/stats.yml}. The file is
 * written at most once a minute and on server stop.
 */
public final class StatsManager {

    private final ChristmasSeasonMod mod;
    private final Map<UUID, Integer> giftsOpened = new ConcurrentHashMap<>();
    private final Map<UUID, String> names = new ConcurrentHashMap<>();
    private volatile boolean dirty;

    public StatsManager(ChristmasSeasonMod mod) {
        this.mod = mod;
    }

    private Path file() {
        return mod.dataFolder().resolve("data").resolve("stats.yml");
    }

    public void load() {
        giftsOpened.clear();
        names.clear();
        Path file = file();
        if (!Files.exists(file)) return;
        try {
            Object loaded = yaml().load(Files.readString(file, StandardCharsets.UTF_8));
            if (!(loaded instanceof Map<?, ?> map)) return;
            for (Map.Entry<?, ?> e : map.entrySet()) {
                try {
                    UUID id = UUID.fromString(String.valueOf(e.getKey()));
                    if (e.getValue() instanceof Map<?, ?> data) {
                        if (data.get("giftsOpened") instanceof Number n) giftsOpened.put(id, n.intValue());
                        if (data.get("name") != null) names.put(id, String.valueOf(data.get("name")));
                    }
                } catch (IllegalArgumentException ignored) {
                    // not a player entry
                }
            }
        } catch (IOException | RuntimeException e) {
            ChristmasSeasonMod.LOGGER.error("Could not read stats.yml: {}", e.getMessage());
        }
    }

    /** Writes the file if something changed (worker thread or server stop). */
    public synchronized void saveIfDirty() {
        if (!dirty) return;
        dirty = false;
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<UUID, Integer> e : giftsOpened.entrySet()) {
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("giftsOpened", e.getValue());
            String name = names.get(e.getKey());
            if (name != null) data.put("name", name);
            out.put(e.getKey().toString(), data);
        }
        try {
            Path file = file();
            Files.createDirectories(file.getParent());
            Path temp = file.resolveSibling("stats.yml.tmp");
            Files.writeString(temp, yaml().dump(out), StandardCharsets.UTF_8);
            Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            dirty = true;
            ChristmasSeasonMod.LOGGER.warn("Could not save stats.yml: {}", e.getMessage());
        }
    }

    public void incrementGiftsOpened(UUID player, String name) {
        giftsOpened.merge(player, 1, Integer::sum);
        names.put(player, name);
        dirty = true;
    }

    public int getGiftsOpened(UUID player) {
        return giftsOpened.getOrDefault(player, 0);
    }

    public int getTotalGiftsOpened() {
        return giftsOpened.values().stream().mapToInt(Integer::intValue).sum();
    }

    /** Player with this name (case-insensitive) as recorded in the stats, or {@code null}. */
    public UUID findByName(String name) {
        for (Map.Entry<UUID, String> e : names.entrySet()) {
            if (e.getValue().equalsIgnoreCase(name)) return e.getKey();
        }
        return null;
    }

    public String nameOf(UUID player) {
        return names.getOrDefault(player, player.toString());
    }

    /** Top {@code limit} players as (name, count), highest first. */
    public List<Map.Entry<String, Integer>> getTop(int limit) {
        List<Map.Entry<String, Integer>> list = new ArrayList<>();
        for (Map.Entry<UUID, Integer> e : giftsOpened.entrySet()) {
            list.add(new AbstractMap.SimpleEntry<>(nameOf(e.getKey()), e.getValue()));
        }
        list.sort((a, b) -> Integer.compare(b.getValue(), a.getValue()));
        return list.size() > limit ? list.subList(0, limit) : list;
    }

    private static Yaml yaml() {
        DumperOptions dumper = new DumperOptions();
        dumper.setDefaultFlowStyle(DumperOptions.FlowStyle.BLOCK);
        return new Yaml(new SafeConstructor(new LoaderOptions()), new Representer(dumper), dumper);
    }
}
