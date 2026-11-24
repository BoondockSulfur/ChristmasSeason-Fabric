package de.boondocksulfur.christmas.fabric.data;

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
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Small YAML file for runtime state the mod writes itself ({@code data/state.yml}), so the
 * hand-edited config.yml is never rewritten by the mod.
 */
public final class StateFile {

    private final Path file;
    private final Map<String, Object> values = new LinkedHashMap<>();

    public StateFile(Path file) {
        this.file = file;
    }

    /** Loads the file; a missing or broken file starts empty. */
    public synchronized void load() {
        values.clear();
        if (!Files.exists(file)) return;
        try {
            Object loaded = yaml().load(Files.readString(file, StandardCharsets.UTF_8));
            if (loaded instanceof Map<?, ?> map) {
                map.forEach((k, v) -> values.put(String.valueOf(k), v));
            }
        } catch (IOException | RuntimeException e) {
            ChristmasSeasonMod.LOGGER.error("Could not read {}: {}", file.getFileName(), e.getMessage());
        }
    }

    /** Boolean value, or {@code null} if the key is not set. */
    public synchronized Boolean getBooleanOrNull(String key) {
        return values.get(key) instanceof Boolean b ? b : null;
    }

    public synchronized boolean getBoolean(String key, boolean def) {
        return values.get(key) instanceof Boolean b ? b : def;
    }

    /** Sets a value and writes the file atomically. */
    public synchronized void set(String key, Object value) {
        if (value == null) values.remove(key);
        else values.put(key, value);
        try {
            Files.createDirectories(file.getParent());
            Path temp = file.resolveSibling(file.getFileName() + ".tmp");
            Files.writeString(temp, yaml().dump(values), StandardCharsets.UTF_8);
            Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            ChristmasSeasonMod.LOGGER.error("Could not save {}: {}", file.getFileName(), e.getMessage());
        }
    }

    private static Yaml yaml() {
        DumperOptions dumper = new DumperOptions();
        dumper.setDefaultFlowStyle(DumperOptions.FlowStyle.BLOCK);
        return new Yaml(new SafeConstructor(new LoaderOptions()), new Representer(dumper), dumper);
    }
}
