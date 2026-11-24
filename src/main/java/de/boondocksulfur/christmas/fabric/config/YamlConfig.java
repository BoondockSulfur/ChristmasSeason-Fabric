package de.boondocksulfur.christmas.fabric.config;

import de.boondocksulfur.christmas.fabric.ChristmasSeasonMod;
import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.nodes.MappingNode;
import org.yaml.snakeyaml.nodes.Node;
import org.yaml.snakeyaml.nodes.NodeTuple;
import org.yaml.snakeyaml.nodes.ScalarNode;
import org.yaml.snakeyaml.representer.Representer;

import java.io.IOException;
import java.io.InputStream;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * A YAML file in the config folder backed by a bundled default of the same name.
 *
 * <p>On load, keys missing in the server file are inserted from the bundled default
 * (with their comments) next to their neighbours; existing keys, values and formatting
 * are never changed or removed. The
 * file is only rewritten when something was added, and the previous version is kept
 * as {@code <name>.old}.
 */
public final class YamlConfig extends ConfigSection {

    private final Path file;
    private final List<String> addedKeys;
    private final String error;

    private YamlConfig(Path file, Map<String, Object> values, Map<String, Object> defaults,
                       List<String> addedKeys, String error) {
        super(values, defaults);
        this.file = file;
        this.addedKeys = addedKeys;
        this.error = error;
    }

    /** Parse error of the server file, or {@code null} if it was read successfully. */
    public String error() {
        return error;
    }

    public Path file() {
        return file;
    }

    /** Keys that were appended from the bundled default during this load. */
    public List<String> addedKeys() {
        return addedKeys;
    }

    /**
     * Loads {@code file}. If it does not exist, the bundled resource is copied first.
     * A broken server file is left untouched; the result then holds only the bundled
     * defaults and reports the problem via {@link #error()}.
     *
     * @param resource classpath resource with the defaults, or {@code null} for none
     */
    public static YamlConfig load(Path file, String resource) throws IOException {
        String defaultText = resource != null ? readResource(resource) : null;
        Map<String, Object> defaults = defaultText != null ? parseMap(defaultText) : Map.of();

        if (!Files.exists(file)) {
            Files.createDirectories(file.getParent());
            Files.writeString(file, defaultText != null ? defaultText : "", StandardCharsets.UTF_8);
        }

        String text = Files.readString(file, StandardCharsets.UTF_8);
        List<String> added = new ArrayList<>();

        if (defaultText != null && !text.isBlank()) {
            try {
                String merged = mergeMissing(file.getFileName().toString(), text, defaultText, added);
                if (!added.isEmpty()) {
                    Files.copy(file, file.resolveSibling(file.getFileName() + ".old"), StandardCopyOption.REPLACE_EXISTING);
                    Files.writeString(file, merged, StandardCharsets.UTF_8);
                    text = merged;
                }
            } catch (RuntimeException e) {
                return broken(file, defaults, e);
            }
        }

        try {
            return new YamlConfig(file, parseMap(text), defaults, List.copyOf(added), null);
        } catch (RuntimeException e) {
            return broken(file, defaults, e);
        }
    }

    private static YamlConfig broken(Path file, Map<String, Object> defaults, RuntimeException e) {
        ChristmasSeasonMod.LOGGER.error("Could not read {}: {}", file.getFileName(), e.getMessage());
        return new YamlConfig(file, Map.of(), defaults, List.of(), String.valueOf(e.getMessage()));
    }

    /**
     * Replaces the value of one existing scalar key in {@code file}; everything else in the file
     * (comments, formatting, other values) stays byte for byte the same.
     *
     * @param value the new value as YAML text, e.g. {@code true} or {@code "text"}
     * @return {@code false} if the key does not exist as a plain value
     */
    public static boolean setValue(Path file, String path, String value) throws IOException {
        String text = Files.readString(file, StandardCharsets.UTF_8);
        Node node = yaml().compose(new StringReader(text));
        for (String part : path.split("\\.")) {
            if (!(node instanceof MappingNode mapping)) return false;
            NodeTuple tuple = find(mapping, part);
            if (tuple == null) return false;
            node = tuple.getValueNode();
        }
        if (!(node instanceof ScalarNode)) return false;
        // Marks count code points; convert to char offsets for strings with non-BMP characters
        int start = text.offsetByCodePoints(0, node.getStartMark().getIndex());
        int end = text.offsetByCodePoints(0, node.getEndMark().getIndex());
        String updated = text.substring(0, start) + value + text.substring(end);
        Path temp = file.resolveSibling(file.getFileName() + ".tmp");
        Files.writeString(temp, updated, StandardCharsets.UTF_8);
        Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        return true;
    }

    /** Read-only section built from a bundled resource only (empty if it does not exist). */
    public static ConfigSection bundled(String resource) throws IOException {
        String text = readResource(resource);
        return new ConfigSection(text != null ? parseMap(text) : Map.of(), Map.of());
    }

    /** Returns the bundled resource as text, or {@code null} if it does not exist. */
    public static String readResource(String resource) throws IOException {
        try (InputStream in = YamlConfig.class.getClassLoader().getResourceAsStream(resource)) {
            return in == null ? null : new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> parseMap(String text) {
        Object loaded = yaml().load(text);
        if (loaded == null) return Map.of();
        if (!(loaded instanceof Map<?, ?>)) throw new IllegalArgumentException("top level is not a mapping");
        return (Map<String, Object>) loaded;
    }

    /**
     * Inserts the text blocks of keys missing in {@code text} (including the comments above
     * them) after their preceding sibling. Everything else stays byte for byte the same.
     * The result is verified by parsing; if existing values would change, nothing is merged.
     */
    private static String mergeMissing(String fileName, String text, String defaultText, List<String> added) {
        Yaml yaml = yaml();
        Node userRoot = yaml.compose(new StringReader(text));
        Node defaultRoot = yaml.compose(new StringReader(defaultText));
        if (!(userRoot instanceof MappingNode user)) throw new IllegalArgumentException("top level is not a mapping");
        if (!(defaultRoot instanceof MappingNode defaults)) return text;

        String[] userLines = text.split("\n", -1);
        String[] defaultLines = defaultText.split("\n", -1);
        // insertion line (insert before this index) -> blocks in order
        TreeMap<Integer, List<String>> inserts = new TreeMap<>();
        List<String> found = new ArrayList<>();
        collect(user, defaults, -1, -1, "", userLines, defaultLines, inserts, found);
        if (found.isEmpty()) return text;

        List<String> out = new ArrayList<>(List.of(userLines));
        for (Map.Entry<Integer, List<String>> entry : inserts.descendingMap().entrySet()) {
            List<String> block = new ArrayList<>();
            entry.getValue().forEach(b -> block.addAll(List.of(b.split("\n", -1))));
            out.addAll(entry.getKey(), block);
        }
        String merged = String.join("\n", out);

        Map<String, Object> before = parseMap(text);
        Map<String, Object> after = parseMap(merged);
        if (!containsAll(after, before)) {
            ChristmasSeasonMod.LOGGER.warn("Could not add new keys to {} automatically (unusual layout); built-in defaults are used for: {}",
                    fileName, String.join(", ", found));
            return text;
        }
        added.addAll(found);
        return merged;
    }

    private static void collect(MappingNode user, MappingNode defaults, int userParentLine, int defaultParentLine,
                                String prefix, String[] userLines, String[] defaultLines,
                                TreeMap<Integer, List<String>> inserts, List<String> found) {
        int previousDefaultEnd = defaultParentLine;
        int insertAt = userParentLine + 1;
        for (NodeTuple defaultTuple : defaults.getValue()) {
            String key = keyOf(defaultTuple);
            int defaultEnd = lastLine(defaultTuple.getValueNode(), defaultLines);
            if (key == null) {
                previousDefaultEnd = defaultEnd;
                continue;
            }
            NodeTuple userTuple = find(user, key);
            if (userTuple == null) {
                StringBuilder block = new StringBuilder();
                for (int i = previousDefaultEnd + 1; i <= defaultEnd; i++) {
                    if (!block.isEmpty()) block.append('\n');
                    block.append(defaultLines[i]);
                }
                inserts.computeIfAbsent(insertAt, k -> new ArrayList<>()).add(block.toString());
                found.add(prefix + key);
            } else {
                insertAt = lastLine(userTuple.getValueNode(), userLines) + 1;
                if (userTuple.getValueNode() instanceof MappingNode userChild
                        && defaultTuple.getValueNode() instanceof MappingNode defaultChild
                        && userChild.getFlowStyle() == DumperOptions.FlowStyle.BLOCK
                        && defaultChild.getFlowStyle() == DumperOptions.FlowStyle.BLOCK) {
                    collect(userChild, defaultChild,
                            userTuple.getKeyNode().getStartMark().getLine(),
                            defaultTuple.getKeyNode().getStartMark().getLine(),
                            prefix + key + ".", userLines, defaultLines, inserts, found);
                }
            }
            previousDefaultEnd = defaultEnd;
        }
    }

    /** Last line that belongs to the node, ignoring trailing blank and comment lines. */
    private static int lastLine(Node node, String[] lines) {
        int line = node.getEndMark().getLine();
        int column = node.getEndMark().getColumn();
        if (line >= lines.length) {
            line = lines.length - 1;
        } else if (lines[line].substring(0, Math.min(column, lines[line].length())).isBlank()) {
            // Block collections end at the first token of the next entry
            line--;
        }
        int start = node.getStartMark().getLine();
        while (line > start && isBlankOrComment(lines[line])) line--;
        return line;
    }

    private static boolean isBlankOrComment(String line) {
        String trimmed = line.strip();
        return trimmed.isEmpty() || trimmed.startsWith("#");
    }

    /** True if every value of {@code subset} is present and equal in {@code map}. */
    private static boolean containsAll(Map<?, ?> map, Map<?, ?> subset) {
        for (Map.Entry<?, ?> entry : subset.entrySet()) {
            Object other = map.get(entry.getKey());
            Object value = entry.getValue();
            if (value instanceof Map<?, ?> sub) {
                if (!(other instanceof Map<?, ?> otherMap) || !containsAll(otherMap, sub)) return false;
            } else if (!java.util.Objects.equals(value, other)) {
                return false;
            }
        }
        return true;
    }

    private static NodeTuple find(MappingNode mapping, String key) {
        for (NodeTuple tuple : mapping.getValue()) {
            if (key.equals(keyOf(tuple))) return tuple;
        }
        return null;
    }

    private static String keyOf(NodeTuple tuple) {
        return tuple.getKeyNode() instanceof ScalarNode scalar ? scalar.getValue() : null;
    }

    private static Yaml yaml() {
        LoaderOptions loader = new LoaderOptions();
        DumperOptions dumper = new DumperOptions();
        return new Yaml(new SafeConstructor(loader), new Representer(dumper), dumper, loader);
    }
}
