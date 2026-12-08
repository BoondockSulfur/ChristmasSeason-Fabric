package de.boondocksulfur.christmas.fabric.mob;

import com.google.common.collect.ImmutableMultimap;
import com.mojang.authlib.GameProfile;
import com.mojang.authlib.properties.Property;
import com.mojang.authlib.properties.PropertyMap;
import com.mojang.math.Transformation;
import de.boondocksulfur.christmas.fabric.ChristmasSeasonMod;
import de.boondocksulfur.christmas.fabric.config.ConfigSection;
import de.boondocksulfur.christmas.fabric.gift.LootManager;
import de.boondocksulfur.christmas.fabric.mixin.DisplayAccessor;
import de.boondocksulfur.christmas.fabric.mixin.ItemDisplayAccessor;
import de.boondocksulfur.christmas.fabric.mixin.TextDisplayAccessor;
import de.boondocksulfur.christmas.fabric.util.TaskScheduler;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Display;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemDisplayContext;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.world.item.component.DyedItemColor;
import net.minecraft.world.item.component.ItemAttributeModifiers;
import net.minecraft.world.item.component.ResolvableProfile;
import net.minecraft.world.item.equipment.EquipmentAssets;
import net.minecraft.world.item.equipment.Equippable;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.AABB;
import org.joml.Quaternionf;
import org.joml.Vector3f;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Custom looks for gifts and event mobs, without changing what they are underneath.
 *
 * <ul>
 *   <li>{@code head}: a player head with a texture (Base64 value, texture URL or hash). Works for
 *       every client, no resource pack needed.</li>
 *   <li>{@code model}: an item with an {@code item_model} from the server's resource pack.</li>
 *   <li>{@code trapped_chest} (gifts only): gifts are trapped chests, so a resource pack can give
 *       them their own chest texture without touching normal chests.</li>
 * </ul>
 *
 * Wichtel wear the look on their head, plus an optional outfit (dyed leather and/or an equipment
 * texture from the resource pack). Elves and snowmen carry the look as item display passengers
 * while they are invisible themselves; the look can hover and flap wings. Gifts with a head or
 * model become barrels under an item display: a barrel has no lid that could poke through.
 *
 * <p>Look displays are recreated whenever their gift or mob is adopted. One that is loaded from
 * the world files (saved with a chunk) is stale and removed. Decoration items can use resource
 * pack models as well ({@code decoration.models}).
 */
public final class Appearance {

    /** Display carried by an event mob. */
    public static final String TAG_LOOK_MOB = "XMAS_LOOK_MOB";
    /** Display above a gift barrel. */
    public static final String TAG_LOOK_GIFT = "XMAS_LOOK_GIFT";
    /** Event mob whose look replaces its body: kept invisible. */
    public static final String TAG_HIDDEN = "XMAS_LOOK_HIDDEN";
    /** Custom data key of the gift item a broken gift barrel drops. */
    public static final String GIFT_ITEM_KEY = "christmas-season:gift-item";

    public enum Kind {
        GIFT("gifts.appearance", false),
        WICHTEL("wichtel.appearance", true),
        ELF("elves.appearance", true),
        SNOWMAN("snowmen.appearance", true);

        final String path;
        final boolean mobConfig;

        Kind(String path, boolean mobConfig) {
            this.path = path;
            this.mobConfig = mobConfig;
        }
    }

    public enum Mode { VANILLA, HEAD, MODEL, TRAPPED_CHEST }

    /**
     * Movement of a passenger look, played by interpolated display transformations (the client
     * smooths between the poses the server sends).
     *
     * @param wings     wing model shown twice, hinged at the back; empty = no wings
     * @param wingY     hinge height relative to the look's centre, in blocks at scale 1
     * @param wingBack  hinge distance behind the look's centre, in blocks at scale 1
     * @param flapTicks ticks for one wing stroke (open or close)
     * @param bob       height of the hover movement in blocks, 0 = none
     */
    public record Animation(ItemStack wings, float wingY, float wingBack, int flapTicks, float bob) {
        boolean moves() { return !wings.isEmpty() || bob > 0f; }
    }

    /** A configured look; {@code item} is a template, always copied before use. */
    public record Look(Mode mode, ItemStack item, float scale, float offsetY, Animation animation) {
        /** @return {@code true} if the look shows an item (head or model) */
        public boolean custom() { return !item.isEmpty(); }
    }

    /** Clothes for the Wichtel; an empty piece is not worn. Templates, copied before use. */
    private record Outfit(ItemStack helmet, ItemStack chestplate, ItemStack leggings, ItemStack boots) { }

    private static final Animation STILL = new Animation(ItemStack.EMPTY, 0f, 0f, 4, 0f);
    private static final Look VANILLA = new Look(Mode.VANILLA, ItemStack.EMPTY, 1f, 0f, STILL);
    private static final Outfit NO_OUTFIT = new Outfit(ItemStack.EMPTY, ItemStack.EMPTY, ItemStack.EMPTY, ItemStack.EMPTY);
    private static final String OUTFIT_PATH = "wichtel.appearance.outfit";

    /** The animation task runs every other tick. */
    private static final int PERIOD = 2;
    /** Height of the name above the mob's top, like a vanilla name tag. */
    private static final float NAME_HEIGHT = 0.3f;
    private static final float WING_OPEN = 70f;
    private static final float WING_CLOSED = 15f;
    /** Ticks for one hover cycle up and down. */
    private static final int BOB_PERIOD = 40;

    private final ChristmasSeasonMod mod;
    private volatile Map<Kind, Look> looks = Map.of();
    private volatile Outfit wichtelOutfit = NO_OUTFIT;
    /** In {@code model} mode: the model is the whole Wichtel, the zombie is hidden. */
    private volatile boolean wichtelHideZombie = true;

    /** Look displays created in this session; any other one comes from disk and is stale. */
    private final Set<UUID> liveDisplays = new HashSet<>();
    /** Rotation and animation task per vehicle. */
    private final Map<UUID, TaskScheduler.Task> animations = new HashMap<>();
    /** Look displays per vehicle, also those that failed to mount. */
    private final Map<UUID, List<Display>> carried = new HashMap<>();

    public Appearance(ChristmasSeasonMod mod) {
        this.mod = mod;
    }

    // ------------------------------------------------------------ config

    /** Reads the looks from the current config; invalid entries fall back to the normal look. */
    public void reload() {
        Map<Kind, Look> next = new EnumMap<>(Kind.class);
        for (Kind kind : Kind.values()) next.put(kind, read(kind));
        looks = next;
        ConfigSection mobs = mod.mobConfig();
        wichtelOutfit = readOutfit(mobs == null ? null : mobs.getSection(OUTFIT_PATH));
        wichtelHideZombie = mobs == null || mobs.getBoolean("wichtel.appearance.hideZombie", true);
        validateDecorationModels();
    }

    private Look read(Kind kind) {
        ConfigSection config = kind.mobConfig ? mod.mobConfig() : mod.config();
        String file = kind.mobConfig ? "mobs.yml" : "config.yml";
        ConfigSection sec = config == null ? null : config.getSection(kind.path);
        if (sec == null) return VANILLA;
        String modeName = sec.getString("mode", "vanilla").trim().toUpperCase(Locale.ROOT);
        Mode mode;
        try {
            mode = Mode.valueOf(modeName);
        } catch (IllegalArgumentException e) {
            mod.lang().logWarning("log.config.unknown-appearance-mode", file, sec.getString("mode", ""), kind.path);
            return VANILLA;
        }
        if (mode == Mode.VANILLA) return VANILLA;
        if (mode == Mode.TRAPPED_CHEST) {
            if (kind == Kind.GIFT) return new Look(Mode.TRAPPED_CHEST, ItemStack.EMPTY, 1f, 0f, STILL);
            mod.lang().logWarning("log.config.unknown-appearance-mode", file, sec.getString("mode", ""), kind.path);
            return VANILLA;
        }
        ItemStack item = mode == Mode.HEAD
                ? headItem(sec.getString("headTexture", ""))
                : modelItem(sec.getString("model", ""));
        if (item == null) {
            mod.lang().logWarning(mode == Mode.HEAD ? "log.config.invalid-head-texture" : "log.config.invalid-model", file, kind.path);
            return VANILLA;
        }
        float scale = (float) Math.max(0.05, Math.min(16.0, sec.getDouble("scale", 1.0)));
        float offsetY = (float) Math.max(-4.0, Math.min(4.0, sec.getDouble("offsetY", 0.0)));
        return new Look(mode, item, scale, offsetY, readAnimation(sec, file, kind.path));
    }

    private Animation readAnimation(ConfigSection sec, String file, String path) {
        float bob = (float) Math.max(0.0, Math.min(1.0, sec.getDouble("bob", 0.0)));
        ItemStack wings = ItemStack.EMPTY;
        float wingY = 0f, wingBack = 0f;
        int flapTicks = 4;
        ConfigSection w = sec.getSection("wings");
        if (w != null) {
            String model = w.getString("model", "");
            if (!model.isBlank()) {
                ItemStack item = modelItem(model);
                if (item == null) mod.lang().logWarning("log.config.invalid-model", file, path + ".wings");
                else wings = item;
            }
            wingY = (float) Math.max(-2.0, Math.min(2.0, w.getDouble("offsetY", 0.05)));
            wingBack = (float) Math.max(-2.0, Math.min(2.0, w.getDouble("offsetBack", 0.1)));
            int ticks = Math.max(2, Math.min(40, w.getInt("strokeTicks", 4)));
            flapTicks = (int) (Math.ceil(ticks / (double) PERIOD) * PERIOD);
        }
        return new Animation(wings, wingY, wingBack, flapTicks, bob);
    }

    /**
     * Reads the Wichtel outfit. Colors dye the leather; {@code equipment} names an equipment
     * texture from the resource pack ({@code assets/<namespace>/equipment/<name>.json}), worn on
     * every piece. Without it only colored pieces are worn.
     */
    private Outfit readOutfit(ConfigSection sec) {
        if (sec == null) return NO_OUTFIT;
        String eqValue = sec.getString("equipment", "");
        Identifier equipment = null;
        if (!eqValue.isBlank()) {
            equipment = parseModelKey(eqValue);
            if (equipment == null) {
                mod.lang().logWarning("log.config.invalid-outfit-equipment", "mobs.yml", OUTFIT_PATH + ".equipment", eqValue);
            }
        }
        return new Outfit(
                outfitPiece(sec, "helmet", Items.LEATHER_HELMET, EquipmentSlot.HEAD, equipment),
                outfitPiece(sec, "chestplate", Items.LEATHER_CHESTPLATE, EquipmentSlot.CHEST, equipment),
                outfitPiece(sec, "leggings", Items.LEATHER_LEGGINGS, EquipmentSlot.LEGS, equipment),
                outfitPiece(sec, "boots", Items.LEATHER_BOOTS, EquipmentSlot.FEET, equipment));
    }

    private ItemStack outfitPiece(ConfigSection sec, String key, Item item, EquipmentSlot slot, Identifier equipment) {
        String value = sec.getString(key, "");
        Integer color = null;
        if (!value.isBlank()) {
            color = parseColor(value);
            if (color == null) mod.lang().logWarning("log.config.invalid-outfit-color", "mobs.yml", OUTFIT_PATH + "." + key, value);
        }
        if (color == null && equipment == null) return ItemStack.EMPTY;
        ItemStack stack = new ItemStack(item);
        if (color != null) stack.set(DataComponents.DYED_COLOR, new DyedItemColor(color));
        if (equipment != null) {
            stack.set(DataComponents.EQUIPPABLE, Equippable.builder(slot)
                    .setAsset(ResourceKey.create(EquipmentAssets.ROOT_ID, equipment)).build());
        }
        // Clothes, not armor
        stack.set(DataComponents.ATTRIBUTE_MODIFIERS, ItemAttributeModifiers.EMPTY);
        return stack;
    }

    /** @return the RGB value for {@code #RRGGBB} or {@code RRGGBB}, or {@code null} */
    static Integer parseColor(String value) {
        String v = value.trim();
        if (v.startsWith("#")) v = v.substring(1);
        if (!v.matches("[0-9a-fA-F]{6}")) return null;
        return Integer.parseInt(v, 16);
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

    public Look look(Kind kind) {
        return looks.getOrDefault(kind, VANILLA);
    }

    /**
     * @return the block new gifts are made of: a trapped chest for {@code trapped_chest}, a
     * barrel under a head or model (a chest lid would poke through), otherwise a chest
     */
    public Block giftBlock() {
        Look look = look(Kind.GIFT);
        if (look.mode() == Mode.TRAPPED_CHEST) return Blocks.TRAPPED_CHEST;
        return look.custom() ? Blocks.BARREL : Blocks.CHEST;
    }

    // ------------------------------------------------------------ items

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

    /**
     * @return the item a broken gift barrel drops: a barrel that shows the gift look in the
     * inventory and becomes a decoration gift when placed; {@code null} without a head or model look
     */
    public ItemStack giftItem(Component name) {
        Look look = look(Kind.GIFT);
        if (!look.custom()) return null;
        ItemStack item = new ItemStack(Items.BARREL);
        CustomData.update(DataComponents.CUSTOM_DATA, item, tag -> tag.putBoolean(GIFT_ITEM_KEY, true));
        item.set(DataComponents.ITEM_NAME, name);
        if (look.mode() == Mode.HEAD) {
            // The player head item model draws the profile of whatever stack carries it
            item.set(DataComponents.ITEM_MODEL, Identifier.withDefaultNamespace("player_head"));
            item.set(DataComponents.PROFILE, look.item().get(DataComponents.PROFILE));
        } else {
            item.set(DataComponents.ITEM_MODEL, look.item().get(DataComponents.ITEM_MODEL));
        }
        return item;
    }

    // ------------------------------------------------------------ Wichtel

    private static final EquipmentSlot[] ARMOR = {EquipmentSlot.HEAD, EquipmentSlot.CHEST, EquipmentSlot.LEGS, EquipmentSlot.FEET};

    /**
     * Puts the Wichtel look on the head and the outfit on the body (or takes them off for the
     * normal look). A head or model look replaces the outfit's helmet. In {@code model} mode the
     * zombie is invisible and wears no outfit, unless {@code hideZombie} is off: then the model
     * is just a head (hat, face) on the visible, dressed zombie. Must run on the server thread.
     */
    public void applyWichtel(Mob zombie) {
        Look look = look(Kind.WICHTEL);
        boolean hidden = look.mode() == Mode.MODEL && wichtelHideZombie;
        Outfit outfit = hidden ? NO_OUTFIT : wichtelOutfit;
        zombie.setItemSlot(EquipmentSlot.HEAD, look.custom() ? look.item().copy() : outfit.helmet().copy());
        zombie.setItemSlot(EquipmentSlot.CHEST, outfit.chestplate().copy());
        zombie.setItemSlot(EquipmentSlot.LEGS, outfit.leggings().copy());
        zombie.setItemSlot(EquipmentSlot.FEET, outfit.boots().copy());
        for (EquipmentSlot slot : ARMOR) zombie.setDropChance(slot, 0f);
        setHidden(zombie, hidden);
    }

    /** Hides or shows a mob; vanilla would make it visible again on its next tick. */
    private static void setHidden(Mob mob, boolean hidden) {
        if (hidden) mob.addTag(TAG_HIDDEN);
        else mob.removeTag(TAG_HIDDEN);
        mob.setInvisible(hidden);
    }

    /** Takes off everything {@link #applyWichtel} puts on, e.g. while a Wichtel hides. */
    public static void stripWichtel(Mob zombie) {
        for (EquipmentSlot slot : ARMOR) zombie.setItemSlot(slot, ItemStack.EMPTY);
    }

    // ------------------------------------------------------------ displays

    /** @return {@code true} for a look display (mob passenger or gift look) */
    public static boolean isLookDisplay(Entity entity) {
        return entity instanceof Display
                && (entity.entityTags().contains(TAG_LOOK_MOB) || entity.entityTags().contains(TAG_LOOK_GIFT));
    }

    /** A look display loaded from the world files is stale: its gift or mob creates a new one. */
    public void onEntityLoad(Entity entity) {
        if (!isLookDisplay(entity) || liveDisplays.contains(entity.getUUID())) return;
        mod.scheduler().runSync(() -> {
            if (!entity.isRemoved()) entity.discard();
        });
    }

    public void onEntityUnload(Entity entity) {
        if (isLookDisplay(entity)) {
            liveDisplays.remove(entity.getUUID());
            return;
        }
        TaskScheduler.Task task = animations.remove(entity.getUUID());
        if (task != null) task.cancel();
        List<Display> own = carried.remove(entity.getUUID());
        // Removed for good (cleanup, death): its look goes along. A chunk unload keeps it with
        // the chunk, where it is discarded as stale on the next load.
        if (own != null && entity.getRemovalReason() != null && entity.getRemovalReason().shouldDestroy()) {
            mod.scheduler().runSync(() -> own.forEach(d -> { if (!d.isRemoved()) d.discard(); }));
        }
    }

    /** Cancels all animation tasks (server stop); adoption re-arms them. */
    public void stop() {
        for (TaskScheduler.Task task : animations.values()) task.cancel();
        animations.clear();
        carried.clear();
    }

    private Display.ItemDisplay createDisplay(ServerLevel level, double x, double y, double z, float yaw,
                                              ItemStack item, Transformation transformation, String tag) {
        Display.ItemDisplay display = new Display.ItemDisplay(EntityTypes.ITEM_DISPLAY, level);
        ((ItemDisplayAccessor) display).christmasSeason$setItemStack(item.copy());
        ((ItemDisplayAccessor) display).christmasSeason$setItemTransform(ItemDisplayContext.NONE);
        DisplayAccessor accessor = (DisplayAccessor) display;
        accessor.christmasSeason$setBillboardConstraints(Display.BillboardConstraints.FIXED);
        accessor.christmasSeason$setPosRotInterpolationDuration(PERIOD);
        accessor.christmasSeason$setTransformation(transformation);
        display.addTag(tag);
        display.snapTo(x, y, z, yaw, 0f);
        liveDisplays.add(display.getUUID());
        level.addFreshEntity(display);
        return display;
    }

    private static Transformation transformation(Look look, float translateY) {
        return new Transformation(new Vector3f(0f, translateY, 0f), new Quaternionf(),
                new Vector3f(look.scale(), look.scale(), look.scale()), new Quaternionf());
    }

    // ------------------------------------------------------------ passengers

    /**
     * Replaces the look displays riding on an elf or snowman: the look itself and, if configured,
     * two wings. With the normal look the mob is visible again and carries nothing. Must run on
     * the server thread, with the mob in the world.
     */
    public void attachPassenger(Mob vehicle, Kind kind) {
        removePassengers(vehicle);
        Look look = look(kind);
        setHidden(vehicle, look.custom());
        if (!look.custom() || !(vehicle.level() instanceof ServerLevel level)) return;

        // The passenger seat is on top of the mob: centre the look on its body
        float baseY = -vehicle.getBbHeight() / 2f + look.offsetY();
        Animation anim = look.animation();
        List<Display> displays = new ArrayList<>(4);
        displays.add(passenger(level, vehicle, look.item(), transformation(look, baseY)));
        if (!anim.wings().isEmpty()) {
            displays.add(passenger(level, vehicle, anim.wings(), wingTransformation(look, baseY, false, WING_CLOSED)));
            displays.add(passenger(level, vehicle, anim.wings(), wingTransformation(look, baseY, true, WING_CLOSED)));
        }
        // An invisible mob shows no name tag: the name rides along as text
        if (vehicle.isCustomNameVisible() && vehicle.getCustomName() != null) displays.add(namePassenger(level, vehicle));
        carried.put(vehicle.getUUID(), displays);
        startAnimation(vehicle, look, baseY, displays);
    }

    private Display.TextDisplay namePassenger(ServerLevel level, Mob vehicle) {
        Display.TextDisplay display = new Display.TextDisplay(EntityTypes.TEXT_DISPLAY, level);
        ((TextDisplayAccessor) display).christmasSeason$setText(vehicle.getCustomName());
        DisplayAccessor accessor = (DisplayAccessor) display;
        accessor.christmasSeason$setBillboardConstraints(Display.BillboardConstraints.CENTER);
        accessor.christmasSeason$setPosRotInterpolationDuration(PERIOD);
        accessor.christmasSeason$setTransformation(new Transformation(new Vector3f(0f, NAME_HEIGHT, 0f),
                new Quaternionf(), new Vector3f(1f, 1f, 1f), new Quaternionf()));
        display.addTag(TAG_LOOK_MOB);
        display.snapTo(vehicle.getX(), vehicle.getY(), vehicle.getZ(), 0f, 0f);
        liveDisplays.add(display.getUUID());
        level.addFreshEntity(display);
        display.startRiding(vehicle, true, false);
        return display;
    }

    private Display.ItemDisplay passenger(ServerLevel level, Mob vehicle, ItemStack item, Transformation transformation) {
        Display.ItemDisplay display = createDisplay(level, vehicle.getX(), vehicle.getY(), vehicle.getZ(), vehicle.yBodyRot,
                item, transformation, TAG_LOOK_MOB);
        // Forced: a mob takes only one passenger by default
        display.startRiding(vehicle, true, false);
        return display;
    }

    /**
     * A wing hinged behind the look's centre. The display turns its item by 180 degrees, so the
     * wing model, drawn from its centre towards +X, points to the mob's right; the left wing is
     * the same model turned around.
     *
     * @param open angle between the wing and the mob's back, in degrees
     */
    private static Transformation wingTransformation(Look look, float y, boolean left, float open) {
        Animation a = look.animation();
        float angle = (float) Math.toRadians(left ? 180f + open : -open);
        return new Transformation(
                new Vector3f(0f, y + a.wingY() * look.scale(), -a.wingBack() * look.scale()),
                new Quaternionf().rotationY(angle),
                new Vector3f(look.scale(), look.scale(), look.scale()),
                new Quaternionf());
    }

    /** Removes look displays riding on the entity. Must run on the server thread. */
    public void removePassengers(Entity vehicle) {
        TaskScheduler.Task task = animations.remove(vehicle.getUUID());
        if (task != null) task.cancel();
        List<Display> own = carried.remove(vehicle.getUUID());
        if (own != null) own.forEach(d -> { if (!d.isRemoved()) d.discard(); });
        for (Entity passenger : List.copyOf(vehicle.getPassengers())) {
            if (passenger.entityTags().contains(TAG_LOOK_MOB)) passenger.discard();
        }
    }

    /**
     * Displays do not turn with their vehicle: copies the body rotation every other tick. Wing
     * strokes and hover go out as new transformations once per stroke; the client interpolates
     * between them, so a few small packets per second give a smooth movement. A vehicle that
     * dies or leaves the world takes its displays along.
     */
    private void startAnimation(Mob vehicle, Look look, float baseY, List<Display> displays) {
        UUID id = vehicle.getUUID();
        Animation anim = look.animation();
        int step = anim.flapTicks();
        int[] tick = {0};
        TaskScheduler.Task[] self = new TaskScheduler.Task[1];
        self[0] = mod.scheduler().runTimer(PERIOD, PERIOD, () -> {
            if (!vehicle.isAlive() || vehicle.isRemoved() || displays.stream().anyMatch(Entity::isRemoved)) {
                displays.forEach(d -> { if (!d.isRemoved()) d.discard(); });
                if (self[0] != null) self[0].cancel();
                animations.remove(id, self[0]);
                carried.remove(id, displays);
                return;
            }
            float yaw = vehicle.yBodyRot;
            for (Display d : displays) d.setYRot(yaw);
            if (!anim.moves()) return;

            tick[0] += PERIOD;
            if (tick[0] % step != 0) return;
            int stroke = tick[0] / step;
            float y = baseY + anim.bob() * (float) Math.sin(2 * Math.PI * tick[0] / BOB_PERIOD);
            interpolate(displays.get(0), transformation(look, y), step);
            if (!anim.wings().isEmpty()) {
                float open = stroke % 2 == 0 ? WING_OPEN : WING_CLOSED;
                interpolate(displays.get(1), wingTransformation(look, y, false, open), step);
                interpolate(displays.get(2), wingTransformation(look, y, true, open), step);
            }
        });
        TaskScheduler.Task old = animations.put(id, self[0]);
        if (old != null) old.cancel();
    }

    private static void interpolate(Display display, Transformation target, int ticks) {
        DisplayAccessor accessor = (DisplayAccessor) display;
        accessor.christmasSeason$setInterpolationDelay(0);
        accessor.christmasSeason$setInterpolationDuration(ticks);
        accessor.christmasSeason$setTransformation(target);
    }

    // ------------------------------------------------------------ gifts

    /**
     * Replaces the look display above a gift barrel. The display stands in the block above
     * and is moved down onto the barrel: inside the solid barrel it would be lit as pitch black.
     */
    public void ensureGiftDisplay(ServerLevel level, BlockPos barrel) {
        removeGiftDisplay(level, barrel);
        Look look = look(Kind.GIFT);
        if (!look.custom()) return;
        createDisplay(level, barrel.getX() + 0.5, barrel.getY() + 1.0, barrel.getZ() + 0.5, 0f,
                look.item(), transformation(look, -0.5f + look.offsetY()), TAG_LOOK_GIFT);
    }

    /** Removes the look display of the gift at this block position. */
    public void removeGiftDisplay(ServerLevel level, BlockPos barrel) {
        AABB box = new AABB(barrel.getX() + 0.2, barrel.getY() + 0.7, barrel.getZ() + 0.2,
                barrel.getX() + 0.8, barrel.getY() + 1.3, barrel.getZ() + 0.8);
        for (Display.ItemDisplay display : level.getEntitiesOfClass(Display.ItemDisplay.class, box,
                e -> e.entityTags().contains(TAG_LOOK_GIFT))) {
            display.discard();
        }
    }
}
