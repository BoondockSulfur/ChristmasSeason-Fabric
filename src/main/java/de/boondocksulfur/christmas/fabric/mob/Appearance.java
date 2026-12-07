package de.boondocksulfur.christmas.fabric.mob;

import com.google.common.collect.ImmutableMultimap;
import com.mojang.authlib.GameProfile;
import com.mojang.authlib.properties.Property;
import com.mojang.authlib.properties.PropertyMap;
import de.boondocksulfur.christmas.fabric.ChristmasSeasonMod;
import de.boondocksulfur.christmas.fabric.config.ConfigSection;
import de.boondocksulfur.christmas.fabric.gift.LootManager;
import net.minecraft.core.component.DataComponents;
import net.minecraft.resources.Identifier;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.ResolvableProfile;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Locale;
import java.util.UUID;

/**
 * Custom look of the Wichtel ({@code wichtel.appearance} in mobs.yml), without changing what
 * it is underneath.
 *
 * <ul>
 *   <li>{@code head}: a player head with a texture (Base64 value, texture URL or hash). Works for
 *       every client, no resource pack needed.</li>
 *   <li>{@code model}: an item with an {@code item_model} from the server's resource pack; the
 *       zombie itself turns invisible.</li>
 * </ul>
 *
 * Decoration items can use resource pack models as well ({@code decoration.models}).
 */
public final class Appearance {

    public enum Mode { VANILLA, HEAD, MODEL }

    /** A configured look; {@code item} is a template, always copied before use. */
    public record Look(Mode mode, ItemStack item) {
        public boolean custom() { return mode != Mode.VANILLA; }
    }

    private static final Look VANILLA = new Look(Mode.VANILLA, ItemStack.EMPTY);

    private final ChristmasSeasonMod mod;
    private volatile Look wichtel = VANILLA;

    public Appearance(ChristmasSeasonMod mod) {
        this.mod = mod;
    }

    /** Reads the looks from the current config; invalid entries fall back to the normal look. */
    public void reload() {
        wichtel = read(mod.mobConfig(), "mobs.yml", "wichtel.appearance");
        validateDecorationModels();
    }

    private Look read(ConfigSection config, String file, String path) {
        ConfigSection sec = config == null ? null : config.getSection(path);
        if (sec == null) return VANILLA;
        String modeName = sec.getString("mode", "vanilla").trim().toUpperCase(Locale.ROOT);
        Mode mode;
        try {
            mode = Mode.valueOf(modeName);
        } catch (IllegalArgumentException e) {
            mod.lang().logWarning("log.config.unknown-appearance-mode", file, sec.getString("mode", ""), path);
            return VANILLA;
        }
        if (mode == Mode.VANILLA) return VANILLA;
        ItemStack item = mode == Mode.HEAD
                ? headItem(sec.getString("headTexture", ""))
                : modelItem(sec.getString("model", ""));
        if (item == null) {
            mod.lang().logWarning(mode == Mode.HEAD ? "log.config.invalid-head-texture" : "log.config.invalid-model", file, path);
            return VANILLA;
        }
        return new Look(mode, item);
    }

    /** Warns about entries of {@code decoration.models} that would be ignored. */
    private void validateDecorationModels() {
        ConfigSection sec = mod.config().getSection("decoration.models");
        if (sec == null) return;
        for (String material : sec.getKeys()) {
            String value = sec.getString(material, "");
            if (LootManager.resolveItem(material) == null) {
                mod.lang().logWarning("log.config.unknown-material", material, "decoration.models");
            } else if (!value.isBlank() && parseModelKey(value) == null) {
                mod.lang().logWarning("log.config.invalid-decoration-model", value, material);
            }
        }
    }

    /** @return the {@code decoration.models} entry for this item, or {@code null} */
    public Identifier decorationModel(Item item) {
        ConfigSection sec = mod.config().getSection("decoration.models");
        if (sec == null) return null;
        for (String material : sec.getKeys()) {
            if (LootManager.resolveItem(material) == item) return parseModelKey(sec.getString(material, ""));
        }
        return null;
    }

    /**
     * Puts the Wichtel look on the head (or takes it off for the normal look). In {@code model}
     * mode the zombie itself is invisible. Must run on the server thread.
     */
    public void applyWichtel(Mob zombie) {
        Look look = wichtel;
        zombie.setItemSlot(EquipmentSlot.HEAD, look.custom() ? look.item().copy() : ItemStack.EMPTY);
        zombie.setDropChance(EquipmentSlot.HEAD, 0f);
        zombie.setInvisible(look.mode() == Mode.MODEL);
    }

    /**
     * @param texture Base64 texture value, a {@code textures.minecraft.net} URL or the bare
     *                texture hash
     * @return a player head with that texture, or {@code null} if the value is not usable
     */
    static ItemStack headItem(String texture) {
        String value = textureValue(texture);
        if (value == null) return null;
        PropertyMap properties = new PropertyMap(ImmutableMultimap.of("textures", new Property("textures", value)));
        GameProfile profile = new GameProfile(UUID.nameUUIDFromBytes(value.getBytes(StandardCharsets.UTF_8)), "", properties);
        ItemStack head = new ItemStack(Items.PLAYER_HEAD);
        head.set(DataComponents.PROFILE, ResolvableProfile.createResolved(profile));
        return head;
    }

    /** @return the Base64 {@code textures} property for the given input, or {@code null} */
    static String textureValue(String texture) {
        if (texture == null) return null;
        String t = texture.trim();
        if (t.isEmpty()) return null;
        String url = null;
        if (t.startsWith("http://") || t.startsWith("https://")) {
            url = t;
        } else if (t.matches("[0-9a-fA-F]{32,64}")) {
            // Same form as the URLs Mojang itself puts into head textures
            url = "http://textures.minecraft.net/texture/" + t.toLowerCase(Locale.ROOT);
        }
        if (url != null) {
            if (!url.matches("https?://textures\\.minecraft\\.net/texture/[0-9a-fA-F]+")) return null;
            String json = "{\"textures\":{\"SKIN\":{\"url\":\"" + url + "\"}}}";
            return Base64.getEncoder().encodeToString(json.getBytes(StandardCharsets.UTF_8));
        }
        try {
            String json = new String(Base64.getDecoder().decode(t), StandardCharsets.UTF_8);
            return json.contains("\"textures\"") && json.contains("textures.minecraft.net") ? t : null;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /** @return an item showing the resource pack model {@code key}, or {@code null} for an invalid key */
    static ItemStack modelItem(String key) {
        Identifier id = parseModelKey(key);
        if (id == null) return null;
        ItemStack item = new ItemStack(Items.PAPER);
        item.set(DataComponents.ITEM_MODEL, id);
        return item;
    }

    /** @return the id for an {@code item_model} value such as {@code christmasseason:gift}, or {@code null} */
    public static Identifier parseModelKey(String key) {
        if (key == null || key.isBlank()) return null;
        String k = key.trim().toLowerCase(Locale.ROOT);
        return Identifier.tryParse(k.contains(":") ? k : "minecraft:" + k);
    }
}
