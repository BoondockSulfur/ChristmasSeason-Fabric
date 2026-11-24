package de.boondocksulfur.christmas.fabric.data;

import com.mojang.serialization.Codec;
import de.boondocksulfur.christmas.fabric.ChristmasSeasonMod;
import net.fabricmc.fabric.api.attachment.v1.AttachmentRegistry;
import net.fabricmc.fabric.api.attachment.v1.AttachmentTarget;
import net.fabricmc.fabric.api.attachment.v1.AttachmentType;
import net.minecraft.resources.Identifier;

import java.util.HashMap;
import java.util.Map;

/**
 * Persistent key/value markers on entities, block entities, chunks and worlds
 * (the Fabric counterpart of Bukkit's PersistentDataContainer).
 *
 * <p>Markers are saved with the target and survive restarts. They are stored under
 * {@code fabric:attachments} in the target's NBT, so vanilla ignores them and they
 * disappear harmlessly if the mod is removed.
 */
public final class Markers {

    /** Player markers survive death and dimension changes. */
    private static final AttachmentType<Map<String, String>> PLAYER = AttachmentRegistry.create(
            id("player"),
            builder -> builder.persistent(codec()).copyOnDeath());

    /** Markers on all other targets. */
    private static final AttachmentType<Map<String, String>> OBJECT = AttachmentRegistry.create(
            id("markers"),
            builder -> builder.persistent(codec()));

    private Markers() {
    }

    /** Forces class loading so the attachment types are registered during mod init. */
    public static void register() {
    }

    public static boolean has(AttachmentTarget target, String key) {
        Map<String, String> map = target.getAttached(type(target));
        return map != null && map.containsKey(key);
    }

    public static String get(AttachmentTarget target, String key) {
        Map<String, String> map = target.getAttached(type(target));
        return map != null ? map.get(key) : null;
    }

    public static void set(AttachmentTarget target, String key, String value) {
        // Attachments must be replaced, not mutated, so the target is marked dirty
        target.modifyAttached(type(target), current -> {
            Map<String, String> copy = current != null ? new HashMap<>(current) : new HashMap<>();
            copy.put(key, value);
            return Map.copyOf(copy);
        });
    }

    public static void remove(AttachmentTarget target, String key) {
        target.modifyAttached(type(target), current -> {
            if (current == null || !current.containsKey(key)) return current;
            Map<String, String> copy = new HashMap<>(current);
            copy.remove(key);
            return copy.isEmpty() ? null : Map.copyOf(copy);
        });
    }

    /** All markers of the target (read-only, empty if none). */
    public static Map<String, String> all(AttachmentTarget target) {
        Map<String, String> map = target.getAttached(type(target));
        return map != null ? map : Map.of();
    }

    private static AttachmentType<Map<String, String>> type(AttachmentTarget target) {
        return target instanceof net.minecraft.world.entity.player.Player ? PLAYER : OBJECT;
    }

    private static Codec<Map<String, String>> codec() {
        return Codec.unboundedMap(Codec.STRING, Codec.STRING);
    }

    private static Identifier id(String path) {
        return Identifier.fromNamespaceAndPath(ChristmasSeasonMod.MOD_ID, path);
    }
}
