package de.boondocksulfur.christmas.fabric.config;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Read-only view of a YAML mapping with dotted paths ({@code biome.playerBubble.radiusChunks}).
 *
 * <p>Values missing in the server file fall back to the bundled defaults, then to
 * the default passed by the caller. Values of the wrong type are treated as missing.
 */
public class ConfigSection {

    private final Map<String, Object> values;
    private final Map<String, Object> defaults;

    ConfigSection(Map<String, Object> values, Map<String, Object> defaults) {
        this.values = values != null ? values : Map.of();
        this.defaults = defaults != null ? defaults : Map.of();
    }

    /** True if the server file itself contains the path (defaults are ignored). */
    public boolean isSet(String path) {
        return resolve(values, path) != null;
    }

    /** True if the path exists in the server file or the bundled defaults. */
    public boolean contains(String path) {
        return get(path) != null;
    }

    public Object get(String path) {
        Object value = resolve(values, path);
        return value != null ? value : resolve(defaults, path);
    }

    public String getString(String path, String def) {
        String value = asString(resolve(values, path));
        if (value == null) value = asString(resolve(defaults, path));
        return value != null ? value : def;
    }

    public boolean getBoolean(String path, boolean def) {
        Boolean value = asBoolean(resolve(values, path));
        if (value == null) value = asBoolean(resolve(defaults, path));
        return value != null ? value : def;
    }

    public int getInt(String path, int def) {
        Number value = asNumber(resolve(values, path));
        if (value == null) value = asNumber(resolve(defaults, path));
        return value != null ? value.intValue() : def;
    }

    public long getLong(String path, long def) {
        Number value = asNumber(resolve(values, path));
        if (value == null) value = asNumber(resolve(defaults, path));
        return value != null ? value.longValue() : def;
    }

    public double getDouble(String path, double def) {
        Number value = asNumber(resolve(values, path));
        if (value == null) value = asNumber(resolve(defaults, path));
        return value != null ? value.doubleValue() : def;
    }

    /** List entries as strings; non-scalar entries are skipped. */
    public List<String> getStringList(String path) {
        List<?> list = getList(path);
        List<String> result = new ArrayList<>(list.size());
        for (Object entry : list) {
            String s = asString(entry);
            if (s != null) result.add(s);
        }
        return result;
    }

    /** Raw list (entries may be strings, numbers or maps). Empty if missing. */
    public List<?> getList(String path) {
        Object value = resolve(values, path);
        if (!(value instanceof List<?>)) value = resolve(defaults, path);
        return value instanceof List<?> list ? Collections.unmodifiableList(list) : List.of();
    }

    /** Sub-section; empty if the path is not a mapping in either source. */
    public ConfigSection getSection(String path) {
        return new ConfigSection(asMap(resolve(values, path)), asMap(resolve(defaults, path)));
    }

    /** Direct child keys of this section (server file first, then defaults). */
    public Set<String> getKeys() {
        Set<String> keys = new LinkedHashSet<>();
        values.keySet().forEach(k -> keys.add(String.valueOf(k)));
        defaults.keySet().forEach(k -> keys.add(String.valueOf(k)));
        return keys;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object value) {
        return value instanceof Map<?, ?> map ? (Map<String, Object>) map : null;
    }

    private static Object resolve(Map<String, Object> root, String path) {
        if (path.isEmpty()) return root;
        Object current = root;
        for (String part : path.split("\\.")) {
            if (!(current instanceof Map<?, ?> map)) return null;
            current = lookup(map, part);
            if (current == null) return null;
        }
        return current;
    }

    private static Object lookup(Map<?, ?> map, String key) {
        Object value = map.get(key);
        if (value != null) return value;
        // YAML 1.1 parses unquoted keys like 24 or true as numbers/booleans
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            if (String.valueOf(entry.getKey()).equals(key)) return entry.getValue();
        }
        return null;
    }

    private static String asString(Object value) {
        if (value instanceof String s) return s;
        if (value instanceof Number || value instanceof Boolean) return String.valueOf(value);
        return null;
    }

    private static Boolean asBoolean(Object value) {
        if (value instanceof Boolean b) return b;
        if (value instanceof String s) {
            if (s.equalsIgnoreCase("true")) return true;
            if (s.equalsIgnoreCase("false")) return false;
        }
        return null;
    }

    private static Number asNumber(Object value) {
        if (value instanceof Number n) return n;
        if (value instanceof String s) {
            try {
                return Double.parseDouble(s.trim());
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }
}
