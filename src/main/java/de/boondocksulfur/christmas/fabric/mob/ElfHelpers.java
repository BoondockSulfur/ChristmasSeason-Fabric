package de.boondocksulfur.christmas.fabric.mob;

import de.boondocksulfur.christmas.fabric.ChristmasSeasonMod;
import de.boondocksulfur.christmas.fabric.config.ConfigSection;
import de.boondocksulfur.christmas.fabric.gift.LootManager;
import de.boondocksulfur.christmas.fabric.mixin.ItemFrameAccessor;
import de.boondocksulfur.christmas.fabric.util.TaskScheduler;
import net.minecraft.core.BlockPos;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.decoration.ItemFrame;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.CropBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Supplier;

/**
 * Friendly elf help ({@code elves.helpers} in mobs.yml). Elves take loot off Wichtel, glide to
 * its item frame, owner or spot and hand it over; if none of these is reachable the item goes
 * back by magic. Treats are handed over the same way.
 */
final class ElfHelpers {

    private static final double REACH = 1.8;
    private static final double FLIGHT_STEP = 0.5;
    private static final long FLIGHT_PERIOD = 2L;
    private static final int FLIGHT_TIMEOUT_TICKS = 600;
    private static final double MAX_RETURN_DISTANCE = 48;
    private static final double GIFT_SEARCH_DISTANCE = 64;
    private static final int CROP_RADIUS = 4;
    private static final int MAX_CROPS = 6;

    private record Flight(Mob elf, TaskScheduler.Task task) {
    }

    private final ChristmasSeasonMod mod;
    private final WichtelManager manager;
    private final Map<UUID, Long> lastHelp = new HashMap<>();
    private final Map<UUID, Flight> flights = new HashMap<>();

    ElfHelpers(ChristmasSeasonMod mod, WichtelManager manager) {
        this.mod = mod;
        this.manager = manager;
    }

    boolean isBusy(Mob elf) {
        return flights.containsKey(elf.getUUID());
    }

    /** Ends all flights (stop or reload); the elves get their AI back. */
    void landAll() {
        for (Flight flight : new ArrayList<>(flights.values())) land(flight.elf());
    }

    void forget(UUID elf) {
        Flight flight = flights.remove(elf);
        if (flight != null) flight.task().cancel();
    }

    void tick(ServerLevel level, Mob elf) {
        if (isBusy(elf)) return;
        ConfigSection cfg = mod.mobConfig();
        boolean enabled = cfg.getBoolean("elves.helpers.enabled", true);
        if (Loot.carries(elf)) {
            if ((enabled && cfg.getBoolean("elves.helpers.returnLoot", true)) || Loot.isTreat(elf)) startDelivery(level, elf);
            else Loot.returnFrom(elf);
            return;
        }
        if (!enabled) return;
        ThreadLocalRandom random = ThreadLocalRandom.current();
        double radius = cfg.getDouble("elves.helpers.radius", 10);
        if (random.nextDouble() >= cfg.getDouble("elves.helpers.chance", 0.15)) return;

        List<Runnable> options = new ArrayList<>();
        if (cfg.getBoolean("elves.helpers.chaseWichtel", true)) {
            Mob thief = manager.nearestThief(level, elf, radius);
            if (thief != null) options.add(() -> chase(level, elf, thief));
        }
        long cooldownMs = Math.max(0, cfg.getLong("elves.helpers.playerCooldownSeconds", 120)) * 1000L;
        ServerPlayer player = nearestPlayer(level, elf, radius, cooldownMs);
        if (player != null) {
            if (cfg.getBoolean("elves.helpers.heal", true) && player.getHealth() <= cfg.getDouble("elves.helpers.healBelowHealth", 8)) {
                // A hurt player always comes first
                markHelped(player);
                heal(level, elf, player);
                return;
            }
            double treatDistance = cfg.getDouble("elves.helpers.treatDistance", 3);
            if (cfg.getBoolean("elves.helpers.treats", true) && player.distanceToSqr(elf) <= treatDistance * treatDistance) {
                ItemStack treat = randomTreat(cfg.getStringList("elves.helpers.treatItems"));
                if (treat != null) options.add(() -> {
                    markHelped(player);
                    giveTreat(level, elf, player, treat);
                });
            }
            if (cfg.getBoolean("elves.helpers.giftTrail", true)) {
                BlockPos gift = mod.gifts().nearestGift(level, player.blockPosition(), GIFT_SEARCH_DISTANCE);
                if (gift != null) options.add(() -> {
                    markHelped(player);
                    giftTrail(level, player, gift);
                });
            }
        }
        if (cfg.getBoolean("elves.helpers.growCrops", true)) {
            List<BlockPos> crops = findCrops(level, elf, mod);
            if (!crops.isEmpty()) options.add(() -> growCrops(level, crops));
        }
        if (!options.isEmpty()) options.get(random.nextInt(options.size())).run();
    }

    // ------------------------------------------------------------- loot

    private ServerPlayer reachableOwner(UUID owner, ServerLevel level, Mob elf) {
        if (owner == null) return null;
        ServerPlayer p = level.getServer().getPlayerList().getPlayer(owner);
        if (p == null || p.level() != level || p.distanceToSqr(elf) > MAX_RETURN_DISTANCE * MAX_RETURN_DISTANCE) return null;
        return OptOut.isOptedOut(p, OptOut.Category.ELVES) ? null : p;
    }

    private static Vec3 inReach(Loot.Place place, ServerLevel level, Mob elf) {
        if (place == null || place.level() != level) return null;
        return place.pos().distanceToSqr(elf.position()) <= MAX_RETURN_DISTANCE * MAX_RETURN_DISTANCE ? place.pos() : null;
    }

    /** Flies the carried item to its frame, its owner or its spot; out of reach it goes back by magic. */
    private void startDelivery(ServerLevel level, Mob elf) {
        String frameRef = Loot.frame(elf);
        if (frameRef != null) {
            Vec3 frameAt = inReach(Loot.resolve(frameRef), level, elf);
            if (frameAt == null) {
                Loot.returnFrom(elf);
                return;
            }
            fly(level, elf, () -> frameAt, () -> handOverToFrame(level, elf, frameRef, frameAt));
            return;
        }
        boolean treat = Loot.isTreat(elf);
        ServerPlayer owner = reachableOwner(Loot.owner(elf), level, elf);
        if (owner != null) {
            fly(level, elf, () -> !owner.isRemoved() && owner.level() == level ? owner.position().add(0, 1.0, 0) : null,
                    () -> handOverToPlayer(level, elf, owner, treat));
            return;
        }
        Vec3 origin = inReach(Loot.resolve(Loot.origin(elf)), level, elf);
        if (origin == null || treat) {
            Loot.returnFrom(elf);
            return;
        }
        fly(level, elf, () -> origin, () -> {
            Loot loot = Loot.take(elf);
            if (loot != null) Loot.sendBack(loot, level, origin);
        });
    }

    private void handOverToPlayer(ServerLevel level, Mob elf, ServerPlayer player, boolean treat) {
        Loot loot = Loot.take(elf);
        if (loot == null) return;
        Vec3 fallback = elf.position();
        WichtelPranks.sound(level, fallback, SoundEvents.ALLAY_ITEM_GIVEN, 1f, 1.2f);
        mod.scheduler().runLater(1L, () -> {
            ItemStack stack = loot.item();
            String handed = stack.toString();
            if (player.isRemoved()) {
                level.addFreshEntity(new ItemEntity(level, fallback.x, fallback.y, fallback.z, stack));
                return;
            }
            player.getInventory().add(stack);
            if (!stack.isEmpty()) {
                player.level().addFreshEntity(new ItemEntity(player.level(), player.getX(), player.getY(), player.getZ(), stack));
            }
            player.sendSystemMessage(mod.lang().get(treat ? "mobs.elves.treat" : "mobs.elves.return-loot"));
            mod.debug("Elf handed " + handed + " to " + player.getPlainTextName());
        });
    }

    private void handOverToFrame(ServerLevel level, Mob elf, String frameRef, Vec3 frameAt) {
        UUID frameId;
        try {
            frameId = UUID.fromString(frameRef.substring(frameRef.lastIndexOf(';') + 1));
        } catch (IllegalArgumentException e) {
            frameId = null;
        }
        if (frameId != null && level.getEntity(frameId) instanceof ItemFrame frame && frame.isAlive()
                && !((ItemFrameAccessor) frame).christmasSeason$isFixed() && frame.getItem().isEmpty()) {
            Loot loot = Loot.take(elf);
            if (loot == null) return;
            frame.setItem(loot.item(), true);
            mod.debug("Elf put " + loot.item() + " back into its item frame");
            WichtelPranks.sound(level, frameAt, SoundEvents.ALLAY_ITEM_GIVEN, 1f, 1.2f);
            level.sendParticles(ParticleTypes.HAPPY_VILLAGER, frameAt.x, frameAt.y, frameAt.z, 8, 0.3, 0.3, 0.3, 0);
            return;
        }
        Loot.returnFrom(elf); // frame gone or refilled meanwhile: the item waits below it
    }

    /** The elf swoops in and takes the loot off the Wichtel. */
    private void chase(ServerLevel level, Mob elf, Mob thief) {
        fly(level, elf, () -> thief.isAlive() ? thief.position().add(0, 1.2, 0) : null, () -> {
            if (!thief.isAlive() || !Loot.carries(thief)) return;
            Loot loot = Loot.take(thief);
            if (loot == null) return;
            Vec3 at = thief.position();
            WichtelPranks.sound(level, at, SoundEvents.WITCH_HURT, 0.7f, 1.8f);
            level.sendParticles(ParticleTypes.POOF, at.x, at.y + 0.5, at.z, 10, 0.3, 0.3, 0.3, 0.02);
            mod.debug("Elf " + elf.getUUID() + " took " + loot.item() + " off Wichtel " + thief.getUUID());
            if (elf.isAlive() && !Loot.carries(elf)) Loot.give(elf, loot);
            else Loot.sendBack(loot, level, at);
        });
    }

    /**
     * Glides the elf to a (possibly moving) target in small steps and runs {@code arrived} in
     * reach. Its AI is paused meanwhile, otherwise it would pull the elf elsewhere. If the target
     * disappears or is not reached in time, carried loot goes back by magic.
     */
    private void fly(ServerLevel level, Mob elf, Supplier<Vec3> target, Runnable arrived) {
        elf.setNoAi(true);
        int[] ticks = {0};
        TaskScheduler.Task[] task = new TaskScheduler.Task[1];
        task[0] = mod.scheduler().runTimer(1L, FLIGHT_PERIOD, () -> {
            ticks[0] += (int) FLIGHT_PERIOD;
            Vec3 to = elf.isAlive() ? target.get() : null;
            if (to == null || ticks[0] > FLIGHT_TIMEOUT_TICKS) {
                land(elf);
                if (elf.isAlive()) Loot.returnFrom(elf);
                return;
            }
            Vec3 from = elf.position();
            double distance = from.distanceTo(to);
            if (distance <= REACH) {
                land(elf);
                arrived.run();
                return;
            }
            Vec3 dir = to.subtract(from).normalize();
            Vec3 next = from.add(dir.scale(Math.min(FLIGHT_STEP, distance)));
            // Rise over walls instead of flying into them
            if (!WichtelManager.passable(level, BlockPos.containing(next))) next = from.add(0, FLIGHT_STEP, 0);
            elf.setYRot((float) (Math.toDegrees(Math.atan2(-dir.x, dir.z))));
            elf.teleportTo(next.x, next.y, next.z);
        });
        flights.put(elf.getUUID(), new Flight(elf, task[0]));
    }

    private void land(Mob elf) {
        Flight flight = flights.remove(elf.getUUID());
        if (flight != null) flight.task().cancel();
        elf.setNoAi(false);
    }

    // ---------------------------------------------------------- players

    private ServerPlayer nearestPlayer(ServerLevel level, Mob elf, double radius, long cooldownMs) {
        long now = System.currentTimeMillis();
        ServerPlayer best = null;
        double bestSq = Double.MAX_VALUE;
        for (ServerPlayer p : level.getEntitiesOfClass(ServerPlayer.class, elf.getBoundingBox().inflate(radius))) {
            if (p.isSpectator() || OptOut.isOptedOut(p, OptOut.Category.ELVES)) continue;
            if (cooldownMs > 0 && now - lastHelp.getOrDefault(p.getUUID(), 0L) < cooldownMs) continue;
            double d = p.distanceToSqr(elf);
            if (d < bestSq) {
                bestSq = d;
                best = p;
            }
        }
        return best;
    }

    private void markHelped(ServerPlayer player) {
        lastHelp.put(player.getUUID(), System.currentTimeMillis());
    }

    private void heal(ServerLevel level, Mob elf, ServerPlayer player) {
        WichtelPranks.sound(level, elf.position(), SoundEvents.ALLAY_AMBIENT_WITH_ITEM, 1f, 1.3f);
        player.addEffect(new MobEffectInstance(MobEffects.REGENERATION, 100, 1, false, true, true), elf);
        level.sendParticles(ParticleTypes.HEART, player.getX(), player.getY() + 1.8, player.getZ(), 5, 0.4, 0.3, 0.4, 0);
        player.sendSystemMessage(mod.lang().get("mobs.elves.heal"));
    }

    private static ItemStack randomTreat(List<String> entries) {
        List<ItemStack> treats = new ArrayList<>();
        for (String entry : entries) {
            String[] parts = LootManager.splitItemAmount(entry);
            Item item = LootManager.resolveItem(parts[0]);
            if (item == null) continue;
            ItemStack stack = new ItemStack(item);
            int amount = parts[1] == null ? 1 : Integer.parseInt(parts[1]);
            stack.setCount(Math.max(1, Math.min(stack.getMaxStackSize(), amount)));
            treats.add(stack);
        }
        return treats.isEmpty() ? null : treats.get(ThreadLocalRandom.current().nextInt(treats.size()));
    }

    /** The elf takes the treat into its hand and hands it over. */
    private void giveTreat(ServerLevel level, Mob elf, ServerPlayer player, ItemStack treat) {
        Loot.give(elf, new Loot(treat, player.getUUID(), null, null, true));
        WichtelPranks.sound(level, elf.position(), SoundEvents.ALLAY_AMBIENT_WITH_ITEM, 1f, 1.2f);
        startDelivery(level, elf);
    }

    /** A sparkle line from the player towards the gift, shown twice; only the player sees it. */
    private void giftTrail(ServerLevel level, ServerPlayer player, BlockPos gift) {
        Runnable draw = () -> {
            if (player.isRemoved() || player.level() != level) return;
            Vec3 eye = player.getEyePosition();
            Vec3 dir = Vec3.atCenterOf(gift).subtract(eye);
            double length = Math.min(dir.length(), 24);
            if (length < 1) return;
            dir = dir.normalize();
            for (double d = 1; d <= length; d += 0.5) {
                Vec3 p = eye.add(dir.scale(d));
                level.sendParticles(player, ParticleTypes.END_ROD, true, false, p.x, p.y, p.z, 1, 0, 0, 0, 0);
            }
        };
        draw.run();
        WichtelPranks.sound(level, player.position(), SoundEvents.AMETHYST_BLOCK_CHIME, 1f, 1.5f);
        player.sendSystemMessage(mod.lang().get("mobs.elves.gift-trail"));
        mod.scheduler().runLater(40L, draw);
    }

    private static List<BlockPos> findCrops(ServerLevel level, Mob elf, ChristmasSeasonMod mod) {
        List<BlockPos> crops = new ArrayList<>();
        BlockPos center = elf.blockPosition();
        for (BlockPos pos : BlockPos.betweenClosed(center.offset(-CROP_RADIUS, -3, -CROP_RADIUS), center.offset(CROP_RADIUS, 1, CROP_RADIUS))) {
            BlockState state = level.getBlockState(pos);
            // Pitcher crops grow into two blocks and are no CropBlock, so they are left alone
            if (state.getBlock() instanceof CropBlock crop && !crop.isMaxAge(state) && !mod.regions().isMischiefProtected(level, pos)) {
                crops.add(pos.immutable());
            }
        }
        return crops;
    }

    private static void growCrops(ServerLevel level, List<BlockPos> crops) {
        Collections.shuffle(crops);
        for (BlockPos pos : crops.subList(0, Math.min(MAX_CROPS, crops.size()))) {
            BlockState state = level.getBlockState(pos);
            if (!(state.getBlock() instanceof CropBlock crop) || crop.isMaxAge(state)) continue;
            level.setBlock(pos, crop.getStateForAge(crop.getAge(state) + 1), Block.UPDATE_CLIENTS);
            level.sendParticles(ParticleTypes.HAPPY_VILLAGER, pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5, 4, 0.25, 0.25, 0.25, 0);
        }
    }
}
