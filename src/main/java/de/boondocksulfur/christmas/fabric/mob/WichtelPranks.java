package de.boondocksulfur.christmas.fabric.mob;

import de.boondocksulfur.christmas.fabric.ChristmasSeasonMod;
import de.boondocksulfur.christmas.fabric.config.ConfigSection;
import net.minecraft.core.BlockPos;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.projectile.throwableitemprojectile.Snowball;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.AbstractCandleBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Harmless Wichtel pranks ({@code wichtel.pranks} in mobs.yml). Players in creative or spectator
 * mode and opted-out players are never pranked.
 */
final class WichtelPranks {

    private static final int BLOCK_SEARCH_RADIUS = 4;
    private static final int HIDE_TICKS = 100;

    private final ChristmasSeasonMod mod;
    private final Map<UUID, Long> lastPrank = new HashMap<>();

    WichtelPranks(ChristmasSeasonMod mod) {
        this.mod = mod;
    }

    void tick(ServerLevel level, Mob wichtel) {
        ConfigSection cfg = mod.mobConfig();
        if (!cfg.getBoolean("wichtel.pranks.enabled", true)) return;
        double radius = cfg.getDouble("wichtel.pranks.radius", 8);
        ThreadLocalRandom random = ThreadLocalRandom.current();

        if (Loot.carries(wichtel) && cfg.getBoolean("wichtel.pranks.runAway", true)) {
            ServerPlayer chaser = nearestTarget(level, wichtel, radius, 0);
            if (chaser != null) {
                runAway(level, wichtel, chaser);
                return;
            }
        }
        if (random.nextDouble() >= cfg.getDouble("wichtel.pranks.chance", 0.1)) return;
        long cooldownMs = Math.max(0, cfg.getLong("wichtel.pranks.playerCooldownSeconds", 90)) * 1000L;
        ServerPlayer target = nearestTarget(level, wichtel, radius, cooldownMs);
        if (target == null) return;

        List<Runnable> pranks = new ArrayList<>();
        if (cfg.getBoolean("wichtel.pranks.snowball", true)) pranks.add(() -> throwSnowball(level, wichtel, target));
        if (cfg.getBoolean("wichtel.pranks.tieShoes", true)) pranks.add(() -> tieShoes(level, wichtel, target));
        if (cfg.getBoolean("wichtel.pranks.doorsAndCandles", true)) {
            BlockPos block = findDoorOrCandle(level, wichtel, mod);
            if (block != null) pranks.add(() -> toggleBlock(level, block));
        }
        if (cfg.getBoolean("wichtel.pranks.hide", true) && !wichtel.hasEffect(MobEffects.INVISIBILITY)) {
            pranks.add(() -> hide(level, wichtel));
        }
        if (pranks.isEmpty()) return;
        lastPrank.put(target.getUUID(), System.currentTimeMillis());
        pranks.get(random.nextInt(pranks.size())).run();
    }

    private ServerPlayer nearestTarget(ServerLevel level, Mob wichtel, double radius, long cooldownMs) {
        long now = System.currentTimeMillis();
        ServerPlayer best = null;
        double bestSq = Double.MAX_VALUE;
        for (ServerPlayer p : level.getEntitiesOfClass(ServerPlayer.class, wichtel.getBoundingBox().inflate(radius))) {
            if (p.isCreative() || p.isSpectator() || OptOut.isOptedOut(p, OptOut.Category.WICHTEL)) continue;
            if (mod.regions().isMischiefProtected(level, p.blockPosition())) continue;
            if (cooldownMs > 0 && now - lastPrank.getOrDefault(p.getUUID(), 0L) < cooldownMs) continue;
            double d = p.distanceToSqr(wichtel);
            if (d < bestSq) {
                bestSq = d;
                best = p;
            }
        }
        return best;
    }

    private void runAway(ServerLevel level, Mob wichtel, ServerPlayer chaser) {
        Vec3 away = wichtel.position().subtract(chaser.position()).multiply(1, 0, 1);
        ThreadLocalRandom random = ThreadLocalRandom.current();
        if (away.lengthSqr() < 0.01) away = new Vec3(random.nextDouble() - 0.5, 0, random.nextDouble() - 0.5);
        Vec3 dest = wichtel.position().add(away.normalize().scale(8));
        wichtel.getNavigation().moveTo(dest.x, dest.y, dest.z, 1.4);
        if (random.nextDouble() < 0.3) giggle(level, wichtel);
    }

    private static void throwSnowball(ServerLevel level, Mob wichtel, ServerPlayer target) {
        throwAt(level, wichtel, target.getEyePosition());
        sound(level, wichtel.position(), SoundEvents.SNOWBALL_THROW, 0.6f, 1.4f);
    }

    /** Throws a snowball at {@code eye} with a slight arc; snowballs deal no damage. */
    static void throwAt(ServerLevel level, Mob thrower, Vec3 eye) {
        Vec3 dir = eye.subtract(thrower.getEyePosition());
        if (dir.lengthSqr() < 0.01) return;
        double distance = dir.length();
        Vec3 v = dir.normalize().scale(1.1).add(0, 0.02 * distance, 0);
        Snowball snowball = new Snowball(level, thrower, new ItemStack(Items.SNOWBALL));
        snowball.shoot(v.x, v.y, v.z, (float) v.length(), 0f);
        level.addFreshEntity(snowball);
    }

    private void tieShoes(ServerLevel level, Mob wichtel, ServerPlayer target) {
        giggle(level, wichtel);
        target.addEffect(new MobEffectInstance(MobEffects.SLOWNESS, 60, 0, false, true, true), wichtel);
        level.playSound(null, target.getX(), target.getY(), target.getZ(), SoundEvents.ARMOR_EQUIP_LEATHER, SoundSource.PLAYERS, 1f, 1.2f);
        target.sendSystemMessage(mod.lang().get("mobs.wichtel.tie-shoes"));
    }

    /** A random lit candle, wooden door, trapdoor or gate near the Wichtel, or {@code null}. */
    private static BlockPos findDoorOrCandle(ServerLevel level, Mob wichtel, ChristmasSeasonMod mod) {
        BlockPos center = wichtel.blockPosition();
        List<BlockPos> found = new ArrayList<>();
        for (BlockPos pos : BlockPos.betweenClosed(center.offset(-BLOCK_SEARCH_RADIUS, -2, -BLOCK_SEARCH_RADIUS),
                center.offset(BLOCK_SEARCH_RADIUS, 2, BLOCK_SEARCH_RADIUS))) {
            if (isPrankBlock(level.getBlockState(pos)) && !mod.regions().isMischiefProtected(level, pos)) found.add(pos.immutable());
        }
        return found.isEmpty() ? null : found.get(ThreadLocalRandom.current().nextInt(found.size()));
    }

    private static boolean isPrankBlock(BlockState state) {
        if (state.is(BlockTags.CANDLES) || state.is(BlockTags.CANDLE_CAKES)) {
            return state.hasProperty(BlockStateProperties.LIT) && state.getValue(BlockStateProperties.LIT);
        }
        if (state.is(BlockTags.WOODEN_DOORS)) {
            return state.getValue(BlockStateProperties.DOUBLE_BLOCK_HALF) == DoubleBlockHalf.LOWER;
        }
        return state.is(BlockTags.WOODEN_TRAPDOORS) || state.is(BlockTags.FENCE_GATES);
    }

    private static void toggleBlock(ServerLevel level, BlockPos pos) {
        BlockState state = level.getBlockState(pos);
        if (state.getBlock() instanceof AbstractCandleBlock) {
            AbstractCandleBlock.extinguish(null, state, level, pos);
            return;
        }
        if (!state.hasProperty(BlockStateProperties.OPEN)) return;
        boolean open = !state.getValue(BlockStateProperties.OPEN);
        if (state.getBlock() instanceof DoorBlock door) {
            door.setOpen(null, level, state, pos, open);
            return;
        }
        level.setBlock(pos, state.setValue(BlockStateProperties.OPEN, open), Block.UPDATE_ALL);
        SoundEvent sound = state.is(BlockTags.FENCE_GATES)
                ? (open ? SoundEvents.FENCE_GATE_OPEN : SoundEvents.FENCE_GATE_CLOSE)
                : (open ? SoundEvents.WOODEN_TRAPDOOR_OPEN : SoundEvents.WOODEN_TRAPDOOR_CLOSE);
        sound(level, Vec3.atCenterOf(pos), sound, 1f, 1f);
    }

    private void hide(ServerLevel level, Mob wichtel) {
        wichtel.addEffect(new MobEffectInstance(MobEffects.INVISIBILITY, HIDE_TICKS, 0, false, false, false), null);
        wichtel.setCustomNameVisible(false);
        // A custom look on the head would stay visible
        wichtel.setItemSlot(EquipmentSlot.HEAD, ItemStack.EMPTY);
        level.sendParticles(ParticleTypes.SNOWFLAKE, wichtel.getX(), wichtel.getY() + 0.5, wichtel.getZ(), 25, 0.3, 0.4, 0.3, 0.02);
        giggle(level, wichtel);
        mod.scheduler().runLater(HIDE_TICKS, () -> {
            if (!wichtel.isAlive()) return;
            wichtel.setCustomNameVisible(true);
            mod.appearance().applyWichtel(wichtel);
        });
    }

    private static void giggle(ServerLevel level, Mob wichtel) {
        sound(level, wichtel.position(), SoundEvents.WITCH_CELEBRATE, 0.6f, 1.8f);
    }

    static void sound(ServerLevel level, Vec3 at, SoundEvent sound, float volume, float pitch) {
        level.playSound(null, at.x, at.y, at.z, sound, SoundSource.NEUTRAL, volume, pitch);
    }
}
