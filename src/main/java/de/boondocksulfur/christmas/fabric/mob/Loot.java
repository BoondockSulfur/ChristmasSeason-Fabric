package de.boondocksulfur.christmas.fabric.mob;

import de.boondocksulfur.christmas.fabric.ChristmasSeasonMod;
import de.boondocksulfur.christmas.fabric.biome.ChunkRunner;
import de.boondocksulfur.christmas.fabric.data.Markers;
import de.boondocksulfur.christmas.fabric.mixin.ItemFrameAccessor;
import de.boondocksulfur.christmas.fabric.util.Worlds;
import net.minecraft.core.BlockPos;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.decoration.ItemFrame;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.phys.Vec3;

import java.util.UUID;

/**
 * An item a Wichtel or elf carries in its main hand, with the place it was taken from. The
 * origin is stored as markers on the mob, so it survives restarts.
 *
 * @param owner  player the item belongs to (thrower of a dropped item), or {@code null}
 * @param frame  {@code "world;x;y;z;frameUuid"} of the item frame it came from, or {@code null}
 * @param origin {@code "world;x;y;z"} of the spot on the ground it came from, or {@code null}
 * @param treat  elf treat for a player (discarded instead of returned)
 */
public record Loot(ItemStack item, UUID owner, String frame, String origin, boolean treat) {

    private static final String MARK_OWNER = "loot_owner";
    private static final String MARK_FRAME = "loot_frame";
    private static final String MARK_ORIGIN = "loot_origin";
    private static final String MARK_TREAT = "loot_treat";

    public static boolean carries(LivingEntity entity) {
        return !entity.getMainHandItem().isEmpty();
    }

    public static boolean isTreat(Entity entity) {
        return Markers.has(entity, MARK_TREAT);
    }

    public static UUID owner(Entity entity) {
        String s = Markers.get(entity, MARK_OWNER);
        try {
            return s == null ? null : UUID.fromString(s);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    public static String frame(Entity entity) {
        return Markers.get(entity, MARK_FRAME);
    }

    public static String origin(Entity entity) {
        return Markers.get(entity, MARK_ORIGIN);
    }

    /** Puts the item into the mob's hand and records where it came from. */
    public static void give(Mob mob, Loot loot) {
        clearMarks(mob);
        mob.setItemInHand(InteractionHand.MAIN_HAND, loot.item());
        // Above 1 = always dropped if the mob dies without the mod handling it
        mob.setDropChance(EquipmentSlot.MAINHAND, 2.0f);
        if (loot.owner() != null) Markers.set(mob, MARK_OWNER, loot.owner().toString());
        if (loot.frame() != null) Markers.set(mob, MARK_FRAME, loot.frame());
        if (loot.origin() != null) Markers.set(mob, MARK_ORIGIN, loot.origin());
        if (loot.treat()) Markers.set(mob, MARK_TREAT, "1");
    }

    /** Takes the carried item with its origin and clears the hand. {@code null} if the hand is empty. */
    public static Loot take(LivingEntity entity) {
        ItemStack hand = entity.getMainHandItem();
        Loot loot = hand.isEmpty() ? null : new Loot(hand.copy(), owner(entity), frame(entity), origin(entity), isTreat(entity));
        entity.setItemInHand(InteractionHand.MAIN_HAND, ItemStack.EMPTY);
        clearMarks(entity);
        return loot;
    }

    private static void clearMarks(Entity entity) {
        Markers.remove(entity, MARK_OWNER);
        Markers.remove(entity, MARK_FRAME);
        Markers.remove(entity, MARK_ORIGIN);
        Markers.remove(entity, MARK_TREAT);
    }

    public static String frameRef(ItemFrame frame) {
        BlockPos pos = frame.blockPosition();
        return Worlds.id(frame.level()) + ";" + pos.getX() + ";" + pos.getY() + ";" + pos.getZ() + ";" + frame.getUUID();
    }

    public static String originRef(ServerLevel level, Vec3 pos) {
        return Worlds.id(level) + ";" + pos.x + ";" + pos.y + ";" + pos.z;
    }

    /** Level and position of a frame or origin reference, or {@code null} if its world is gone. */
    public record Place(ServerLevel level, Vec3 pos) {
    }

    public static Place resolve(String ref) {
        if (ref == null) return null;
        String[] p = ref.split(";");
        if (p.length < 4) return null;
        MinecraftServer server = ChristmasSeasonMod.get().server();
        ServerLevel level = server != null ? Worlds.find(server, p[0]) : null;
        if (level == null) return null;
        try {
            boolean frame = p.length == 5;
            double x = Double.parseDouble(p[1]) + (frame ? 0.5 : 0);
            double y = Double.parseDouble(p[2]) + (frame ? 0.5 : 0);
            double z = Double.parseDouble(p[3]) + (frame ? 0.5 : 0);
            return new Place(level, new Vec3(x, y, z));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static UUID frameId(String ref) {
        try {
            return UUID.fromString(ref.substring(ref.lastIndexOf(';') + 1));
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /**
     * Sends the carried item back to where it was taken from (frame or spot); treats are
     * discarded. Called before every removal of an event mob.
     */
    public static void returnFrom(LivingEntity entity) {
        Loot loot = take(entity);
        if (loot == null || loot.treat()) return;
        if (entity.level() instanceof ServerLevel level) {
            level.sendParticles(ParticleTypes.POOF, entity.getX(), entity.getY() + 0.6, entity.getZ(), 8, 0.2, 0.2, 0.2, 0.02);
            sendBack(loot, level, entity.position());
        }
    }

    /** Puts the item back into its frame or onto its spot; the target chunk is loaded if needed. */
    public static void sendBack(Loot loot, ServerLevel fallbackLevel, Vec3 fallbackPos) {
        Place target = resolve(loot.frame() != null ? loot.frame() : loot.origin());
        ServerLevel level = target != null ? target.level() : fallbackLevel;
        Vec3 at = target != null ? target.pos() : fallbackPos;
        ChunkRunner.whenLoaded(ChristmasSeasonMod.get().scheduler(), level,
                ((int) Math.floor(at.x)) >> 4, ((int) Math.floor(at.z)) >> 4, () -> placeBack(loot, level, at));
    }

    private static void placeBack(Loot loot, ServerLevel level, Vec3 at) {
        ChristmasSeasonMod.get().debug("Loot " + loot.item() + " returned to " + (loot.frame() != null ? "its item frame" : "its spot")
                + " at " + BlockPos.containing(at).toShortString());
        if (loot.frame() != null && level.getEntity(frameId(loot.frame())) instanceof ItemFrame frame
                && frame.isAlive() && !((ItemFrameAccessor) frame).christmasSeason$isFixed() && frame.getItem().isEmpty()) {
            frame.setItem(loot.item(), true);
            effect(level, at);
            return;
        }
        // Frame gone or refilled meanwhile: the item waits below it
        ItemEntity item = new ItemEntity(level, at.x, at.y, at.z, loot.item(), 0, 0, 0);
        MinecraftServer server = level.getServer();
        if (loot.owner() != null && server.getPlayerList().getPlayer(loot.owner()) != null) {
            item.setThrower(server.getPlayerList().getPlayer(loot.owner()));
        }
        level.addFreshEntity(item);
        effect(level, at);
    }

    private static void effect(ServerLevel level, Vec3 at) {
        level.sendParticles(ParticleTypes.SNOWFLAKE, at.x, at.y + 0.3, at.z, 12, 0.2, 0.2, 0.2, 0.01);
        level.playSound(null, at.x, at.y, at.z, SoundEvents.AMETHYST_BLOCK_CHIME, SoundSource.NEUTRAL, 0.6f, 1.6f);
    }
}
