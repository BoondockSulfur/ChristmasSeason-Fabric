package de.boondocksulfur.christmas.fabric.mob;

import de.boondocksulfur.christmas.fabric.ChristmasSeasonMod;
import de.boondocksulfur.christmas.fabric.config.ConfigSection;
import de.boondocksulfur.christmas.fabric.data.Markers;
import de.boondocksulfur.christmas.fabric.gift.DecorationManager;
import de.boondocksulfur.christmas.fabric.gift.LootManager;
import de.boondocksulfur.christmas.fabric.mixin.ItemEntityAccessor;
import de.boondocksulfur.christmas.fabric.mixin.ItemFrameAccessor;
import de.boondocksulfur.christmas.fabric.util.LanguageManager;
import de.boondocksulfur.christmas.fabric.util.SpawnUtil;
import de.boondocksulfur.christmas.fabric.util.TaskScheduler;
import de.boondocksulfur.christmas.fabric.util.Worlds;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.Difficulty;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityReference;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.animal.allay.Allay;
import net.minecraft.world.entity.decoration.ItemFrame;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.monster.zombie.Zombie;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Spawns Wichtel (baby zombies) and elves (allays). Wichtel carry off loose items and play
 * pranks ({@link WichtelPranks}), elves help players and bring stolen items back
 * ({@link ElfHelpers}). The mobs carry scoreboard tags and their expiry time, so they are
 * adopted with their remaining lifetime after a restart.
 */
public final class WichtelManager {

    private static final String MARK_EXPIRES = "mob-expires";
    private static final long AI_PERIOD = 40L;
    private static final long DEATH_PROTECTION_MS = 5 * 60 * 1000L;
    private static final double DEATH_PROTECTION_RADIUS_SQ = 8 * 8;
    /** Pickup delay of items that must never be picked up (display items of other mods). */
    private static final int INFINITE_PICKUP_DELAY = 32767;

    private record DeathMark(String world, Vec3 pos, long time) {
    }

    private final ChristmasSeasonMod mod;
    private final LanguageManager lang;
    private final TaskScheduler scheduler;
    private final WichtelPranks pranks;
    private final ElfHelpers helpers;

    /** Tracked mobs (UUID to world id) for the per-world caps and the AI loop. */
    private final Map<UUID, String> wichtel = new HashMap<>();
    private final Map<UUID, String> elves = new HashMap<>();
    private final Map<UUID, Long> nextWichtelSpawn = new HashMap<>();
    private final Map<UUID, Long> nextElfSpawn = new HashMap<>();
    private final List<DeathMark> recentDeaths = new ArrayList<>();
    private TaskScheduler.Task spawnTask, aiTask;

    public WichtelManager(ChristmasSeasonMod mod) {
        this.mod = mod;
        this.lang = mod.lang();
        this.scheduler = mod.scheduler();
        this.pranks = new WichtelPranks(mod);
        this.helpers = new ElfHelpers(mod, this);
    }

    ConfigSection config() {
        return mod.mobConfig();
    }

    // -------------------------------------------------------------- lifecycle

    public void start() {
        stop();
        spawnTask = scheduler.runTimer(20L, 20L, this::spawnTick);
        aiTask = scheduler.runTimer(AI_PERIOD, AI_PERIOD, this::aiTick);
    }

    /** Stops spawning and the AI; tracking is kept so a reload keeps the caps intact. */
    public void stop() {
        if (spawnTask != null) spawnTask.cancel();
        if (aiTask != null) aiTask.cancel();
        spawnTask = aiTask = null;
        nextWichtelSpawn.clear();
        nextElfSpawn.clear();
        helpers.landAll();
    }

    public void onPlayerQuit(UUID player) {
        nextWichtelSpawn.remove(player);
        nextElfSpawn.remove(player);
    }

    public int getTrackedCount() {
        return wichtel.size() + elves.size();
    }

    /** Snow worlds plus the optional extra {@code wichtel.world} / {@code elves.world}. */
    public List<ServerLevel> mobWorlds() {
        MinecraftServer server = mod.server();
        if (server == null) return List.of();
        Set<ServerLevel> worlds = new LinkedHashSet<>(Worlds.snowWorlds(server, mod.config()));
        for (String key : new String[]{"wichtel.world", "elves.world"}) {
            ServerLevel extra = Worlds.find(server, config().getString(key, ""));
            if (extra != null) worlds.add(extra);
        }
        return new ArrayList<>(worlds);
    }

    private boolean isMobWorld(ServerLevel level, String key) {
        MinecraftServer server = mod.server();
        String extra = config().getString(key, "");
        return Worlds.isSnowWorld(server, mod.config(), level) || (!extra.isBlank() && Worlds.matches(server, level, extra));
    }

    // --------------------------------------------------------------- spawning

    private void spawnTick() {
        long now = scheduler.currentTick();
        boolean wichtelOn = config().getBoolean("wichtel.enabled", true);
        boolean elvesOn = config().getBoolean("elves.enabled", true);
        long wichtelInterval = Math.max(5, config().getInt("wichtel.spawnIntervalSeconds", 45)) * 20L;
        long elfInterval = Math.max(5, config().getInt("elves.spawnIntervalSeconds", 60)) * 20L;
        for (ServerLevel level : mobWorlds()) {
            for (ServerPlayer player : level.players()) {
                UUID id = player.getUUID();
                if (wichtelOn && due(nextWichtelSpawn, id, now, 40L, wichtelInterval)
                        && !OptOut.isOptedOut(player, OptOut.Category.WICHTEL)) {
                    spawnNear(player, level, true);
                }
                if (elvesOn && due(nextElfSpawn, id, now, 60L, elfInterval)
                        && !OptOut.isOptedOut(player, OptOut.Category.ELVES)) {
                    spawnNear(player, level, false);
                }
            }
        }
    }

    private static boolean due(Map<UUID, Long> next, UUID player, long now, long firstDelay, long interval) {
        long at = next.computeIfAbsent(player, k -> now + firstDelay);
        if (now < at) return false;
        next.put(player, now + interval);
        return true;
    }

    private void spawnNear(ServerPlayer player, ServerLevel level, boolean isWichtel) {
        String key = isWichtel ? "wichtel" : "elves";
        if (!isMobWorld(level, key + ".world")) return;
        Map<UUID, String> tracker = isWichtel ? wichtel : elves;
        if (countIn(tracker, level) >= config().getInt(key + ".maxPerWorld", isWichtel ? 6 : 4)) return;
        String tag = isWichtel ? EventMobs.TAG_WICHTEL : EventMobs.TAG_ELF;
        if (nearCapReached(player, key + ".maxNearPlayer", e -> e.entityTags().contains(tag))) return;

        BlockPos pos = SpawnUtil.findSafeSpawn(level, player.blockPosition(), 10, 5, false);
        if (pos == null || !mod.regions().canSpawnAt(level, pos)) return;
        Mob mob = isWichtel ? EntityTypes.ZOMBIE.create(level, EntitySpawnReason.EVENT)
                : EntityTypes.ALLAY.create(level, EntitySpawnReason.EVENT);
        if (mob == null) return;
        if (mob instanceof Zombie zombie) zombie.setBaby(true);
        mob.snapTo(pos.getX() + 0.5, pos.getY(), pos.getZ() + 0.5, ThreadLocalRandom.current().nextFloat() * 360f, 0f);
        mob.setCustomName(lang.get(isWichtel ? "entity.wichtel" : "entity.elf"));
        mob.setCustomNameVisible(true);
        mob.setPersistenceRequired();
        // Items a mob picks up on its own would vanish with it when its lifetime ends
        mob.setCanPickUpLoot(false);
        for (EquipmentSlot slot : EquipmentSlot.values()) mob.setItemSlot(slot, ItemStack.EMPTY);
        if (isWichtel) mod.appearance().applyWichtel(mob);
        mob.addTag(tag);
        int lifetime = lifetimeSeconds(isWichtel);
        Markers.set(mob, MARK_EXPIRES, Long.toString(System.currentTimeMillis() + lifetime * 1000L));
        level.addFreshEntity(mob);
        tracker.put(mob.getUUID(), Worlds.id(level));
        if (!isWichtel) mod.appearance().attachPassenger(mob, Appearance.Kind.ELF);
    }

    private int lifetimeSeconds(boolean isWichtel) {
        int wichtelLifetime = config().getInt("wichtel.lifetimeSeconds", 240);
        return Math.max(10, isWichtel ? wichtelLifetime : config().getInt("elves.lifetimeSeconds", wichtelLifetime));
    }

    private static int countIn(Map<UUID, String> tracker, ServerLevel level) {
        String world = Worlds.id(level);
        int n = 0;
        for (String w : tracker.values()) if (w.equals(world)) n++;
        return n;
    }

    /** Per-player cap ({@code *.maxNearPlayer}, 0 = off) within {@code spawning.nearRadius}. */
    boolean nearCapReached(ServerPlayer player, String key, java.util.function.Predicate<Entity> matcher) {
        int max = config().getInt(key, 0);
        if (max <= 0) return false;
        double r = Math.max(8, config().getInt("spawning.nearRadius", 48));
        return player.level().getEntitiesOfClass(Mob.class, player.getBoundingBox().inflate(r), matcher::test).size() >= max;
    }

    // --------------------------------------------------------------- tracking

    /** Adopts a tagged mob found in a loaded chunk or after a restart; an expired one is removed. */
    public void adopt(ServerLevel level, Entity entity) {
        if (!(entity instanceof Mob mob) || !mob.isAlive()) return;
        boolean isWichtel = EventMobs.isWichtel(mob);
        if (!isWichtel && !EventMobs.isElf(mob)) return;
        long expires = parseLong(Markers.get(mob, MARK_EXPIRES));
        if (expires == 0) {
            expires = System.currentTimeMillis() + lifetimeSeconds(isWichtel) * 1000L;
            Markers.set(mob, MARK_EXPIRES, Long.toString(expires));
        }
        if (expires <= System.currentTimeMillis()) {
            remove(mob);
            return;
        }
        mob.setCanPickUpLoot(false);
        // A restart during a hide prank or an elf flight must not keep these states
        mob.setCustomNameVisible(true);
        mob.setNoAi(false);
        // Current look from the config (it may have changed since the mob spawned)
        if (isWichtel) mod.appearance().applyWichtel(mob);
        else mod.appearance().attachPassenger(mob, Appearance.Kind.ELF);
        if ((isWichtel ? wichtel : elves).put(mob.getUUID(), Worlds.id(level)) == null) {
            mod.debug("Adopted event mob " + mob.getType().getDescriptionId() + " " + mob.getUUID());
        }
    }

    /** The entity left the world (unloaded, killed or removed). */
    public void onUnload(Entity entity) {
        wichtel.remove(entity.getUUID());
        elves.remove(entity.getUUID());
        helpers.forget(entity.getUUID());
    }

    /** Sends carried loot back and removes the mob. */
    public void remove(Mob mob) {
        Loot.returnFrom(mob);
        wichtel.remove(mob.getUUID());
        elves.remove(mob.getUUID());
        mob.discard();
    }

    /** Removes all tracked Wichtel and elves ({@code /xmas off}); unloaded ones go when they load. */
    public void cleanup() {
        int wichtelCount = wichtel.size(), elfCount = elves.size();
        int removed = 0;
        for (Mob mob : liveMobs(new HashSet<>(wichtel.keySet()), new HashSet<>(elves.keySet()))) {
            remove(mob);
            removed++;
        }
        wichtel.clear();
        elves.clear();
        lang.logInfo("log.cleanup.wichtel", removed, wichtelCount, elfCount);
    }

    private List<Mob> liveMobs(Set<UUID> a, Set<UUID> b) {
        List<Mob> result = new ArrayList<>();
        MinecraftServer server = mod.server();
        if (server == null) return result;
        Set<UUID> all = new HashSet<>(a);
        all.addAll(b);
        for (ServerLevel level : server.getAllLevels()) {
            for (UUID id : all) {
                if (level.getEntity(id) instanceof Mob mob && mob.isAlive()) result.add(mob);
            }
        }
        return result;
    }

    // --------------------------------------------------------------- deaths

    /** A player died with drops: those drops are safe from Wichtel for five minutes. */
    public void recordDeath(ServerLevel level, Vec3 pos) {
        long now = System.currentTimeMillis();
        recentDeaths.removeIf(d -> now - d.time() > DEATH_PROTECTION_MS);
        recentDeaths.add(new DeathMark(Worlds.id(level), pos, now));
    }

    private boolean nearRecentDeath(ServerLevel level, Vec3 pos) {
        long now = System.currentTimeMillis();
        String world = Worlds.id(level);
        for (DeathMark d : recentDeaths) {
            if (now - d.time() <= DEATH_PROTECTION_MS && d.world().equals(world)
                    && d.pos().distanceToSqr(pos) <= DEATH_PROTECTION_RADIUS_SQ) {
                return true;
            }
        }
        return false;
    }

    /** An event mob is about to die: its loot goes back instead of dropping. */
    public void onDeath(LivingEntity entity) {
        if (EventMobs.isHelperMob(entity)) Loot.returnFrom(entity);
    }

    // --------------------------------------------------------------- AI

    /** Every 2 s: lifetime, stealing, pranks or help, hopping. */
    private void aiTick() {
        MinecraftServer server = mod.server();
        if (server == null) return;
        long now = System.currentTimeMillis();
        for (Map.Entry<UUID, String> entry : snapshot()) {
            ServerLevel level = Worlds.find(server, entry.getValue());
            Entity entity = level != null ? level.getEntity(entry.getKey()) : null;
            if (!(entity instanceof Mob mob) || !mob.isAlive()) {
                wichtel.remove(entry.getKey());
                elves.remove(entry.getKey());
                continue;
            }
            if (parseLong(Markers.get(mob, MARK_EXPIRES)) <= now) {
                remove(mob);
                continue;
            }
            tickMob(level, mob);
        }
    }

    private List<Map.Entry<UUID, String>> snapshot() {
        List<Map.Entry<UUID, String>> list = new ArrayList<>(wichtel.entrySet());
        list.addAll(elves.entrySet());
        return list;
    }

    private void tickMob(ServerLevel level, Mob mob) {
        boolean isWichtel = EventMobs.isWichtel(mob);
        double radius = config().getDouble("wichtel.stealRadius", 3.2);
        boolean stealItems = isWichtel && config().getBoolean("wichtel.steal.items", true);
        boolean stealFrames = isWichtel && config().getBoolean("wichtel.steal.itemFrames", true);
        double chance = config().getDouble("wichtel.steal.chance", 0.25);
        ThreadLocalRandom random = ThreadLocalRandom.current();
        AABB box = mob.getBoundingBox().inflate(radius);

        for (ItemEntity item : level.getEntitiesOfClass(ItemEntity.class, box)) {
            if (DecorationManager.isDecoration(item)) {
                item.discard();
            } else if (stealItems && !Loot.carries(mob) && random.nextDouble() < chance && item.isAlive()
                    && ((ItemEntityAccessor) item).christmasSeason$getPickupDelay() < INFINITE_PICKUP_DELAY
                    && isStealable(level, item.getItem(), item.position())) {
                EntityReference<Entity> thrower = ((ItemEntityAccessor) item).christmasSeason$getThrower();
                UUID owner = thrower != null ? thrower.getUUID() : null;
                if (owner != null && OptOut.isOptedOut(owner, OptOut.Category.WICHTEL)) continue;
                Loot.give(mob, new Loot(item.getItem().copy(), owner, null, Loot.originRef(level, item.position()), false));
                item.discard();
                pickupSound(level, mob);
                mod.debug("Wichtel " + mob.getUUID() + " took " + mob.getMainHandItem() + " from the ground");
            }
        }
        if (stealFrames && !Loot.carries(mob)) {
            for (ItemFrame frame : level.getEntitiesOfClass(ItemFrame.class, box)) {
                if (Loot.carries(mob) || ((ItemFrameAccessor) frame).christmasSeason$isFixed()
                        || random.nextDouble() >= chance || !isStealable(level, frame.getItem(), frame.position())) {
                    continue;
                }
                Loot.give(mob, new Loot(frame.getItem().copy(), null, Loot.frameRef(frame), null, false));
                frame.setItem(ItemStack.EMPTY, true);
                pickupSound(level, mob);
                mod.debug("Wichtel " + mob.getUUID() + " took " + mob.getMainHandItem() + " from an item frame");
            }
        }

        if (isWichtel) pranks.tick(level, mob);
        else helpers.tick(level, mob);
        if (!mob.isAlive()) return;

        // Elves carrying something or on their way somewhere do not hop
        if (!isWichtel && (Loot.carries(mob) || helpers.isBusy(mob))) return;
        if (random.nextDouble() < 0.3) hop(level, mob, random);
    }

    private static void pickupSound(ServerLevel level, Mob mob) {
        level.playSound(null, mob.getX(), mob.getY(), mob.getZ(), SoundEvents.ITEM_PICKUP, SoundSource.NEUTRAL, 0.5f, 1.2f);
    }

    /** One block in a random direction, only into free space with ground below. */
    private static void hop(ServerLevel level, Mob mob, ThreadLocalRandom random) {
        int dx = random.nextInt(3) - 1, dz = random.nextInt(3) - 1;
        if (dx == 0 && dz == 0) return;
        BlockPos to = mob.blockPosition().offset(dx, 0, dz);
        if (!passable(level, to) || !passable(level, to.above()) || passable(level, to.below())) return;
        mob.teleportTo(mob.getX() + dx, mob.getY(), mob.getZ() + dz);
    }

    static boolean passable(ServerLevel level, BlockPos pos) {
        return level.getBlockState(pos).getCollisionShape(level, pos).isEmpty();
    }

    private boolean isStealable(ServerLevel level, ItemStack stack, Vec3 at) {
        if (stack.isEmpty()) return false;
        String id = BuiltInRegistries.ITEM.getKey(stack.getItem()).getPath();
        // Containers carry their contents - losing one would hurt far more than a prank should
        if (id.endsWith("shulker_box") || id.endsWith("bundle") || blacklist().contains(stack.getItem())) return false;
        // Zombies vanish without drops in peaceful
        if (level.getDifficulty() == Difficulty.PEACEFUL) return false;
        return !nearRecentDeath(level, at) && !mod.regions().isMischiefProtected(level, BlockPos.containing(at));
    }

    private Set<Item> blacklist() {
        Set<Item> items = new HashSet<>();
        for (String name : config().getStringList("wichtel.steal.blacklist")) {
            Item item = LootManager.resolveItem(name);
            if (item != null) items.add(item);
        }
        return items;
    }

    // --------------------------------------------------------------- loaded objects

    /** Adopts (event active) or removes (inactive) one event mob. */
    public void sync(ServerLevel level, Entity entity, boolean active) {
        if (!EventMobs.isHelperMob(entity) || !(entity instanceof Mob mob)) return;
        if (active) adopt(level, mob);
        else remove(mob);
    }

    /** Nearest Wichtel carrying loot within {@code radius}. */
    Mob nearestThief(ServerLevel level, Mob from, double radius) {
        Mob best = null;
        double bestSq = Double.MAX_VALUE;
        for (Mob mob : level.getEntitiesOfClass(Mob.class, from.getBoundingBox().inflate(radius), EventMobs::isWichtel)) {
            if (!Loot.carries(mob)) continue;
            double d = mob.distanceToSqr(from);
            if (d < bestSq) {
                bestSq = d;
                best = mob;
            }
        }
        return best;
    }

    private static long parseLong(String value) {
        try {
            return value == null ? 0L : Long.parseLong(value);
        } catch (NumberFormatException e) {
            return 0L;
        }
    }

    /** All tracked mob ids, for the elf helpers. */
    Iterator<UUID> trackedIds() {
        List<UUID> ids = new ArrayList<>(wichtel.keySet());
        ids.addAll(elves.keySet());
        return ids.iterator();
    }
}
