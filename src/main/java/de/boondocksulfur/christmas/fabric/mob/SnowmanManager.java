package de.boondocksulfur.christmas.fabric.mob;

import de.boondocksulfur.christmas.fabric.ChristmasSeasonMod;
import de.boondocksulfur.christmas.fabric.cmd.Perms;
import de.boondocksulfur.christmas.fabric.config.ConfigSection;
import de.boondocksulfur.christmas.fabric.data.Markers;
import de.boondocksulfur.christmas.fabric.util.SpawnUtil;
import de.boondocksulfur.christmas.fabric.util.TaskScheduler;
import de.boondocksulfur.christmas.fabric.util.Worlds;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.animal.golem.SnowGolem;
import net.minecraft.world.entity.monster.Creeper;
import net.minecraft.world.entity.monster.Enemy;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Snow golems that throw harmless snowballs at players and hostile mobs in sight. The vanilla
 * targeting is switched off (see {@code MobMixin}), so the mod alone sets the pace. They carry a
 * tag and their expiry time and are adopted after a restart.
 */
public final class SnowmanManager {

    private static final String MARK_EXPIRES = "mob-expires";

    private final ChristmasSeasonMod mod;
    private final TaskScheduler scheduler;
    private final Map<UUID, String> tracked = new HashMap<>();
    private final Map<UUID, Long> nextSpawn = new HashMap<>();
    private TaskScheduler.Task spawnTask, attackTask;

    public SnowmanManager(ChristmasSeasonMod mod) {
        this.mod = mod;
        this.scheduler = mod.scheduler();
    }

    private ConfigSection config() {
        return mod.mobConfig();
    }

    public void start() {
        stop();
        spawnTask = scheduler.runTimer(20L, 20L, this::spawnTick);
        long interval = Math.max(1, config().getInt("snowmen.attackIntervalSeconds", 3)) * 20L;
        attackTask = scheduler.runTimer(60L, interval, this::attackTick);
    }

    /** Stops spawning and attacks; tracking is kept so a reload keeps the cap intact. */
    public void stop() {
        if (spawnTask != null) spawnTask.cancel();
        if (attackTask != null) attackTask.cancel();
        spawnTask = attackTask = null;
        nextSpawn.clear();
    }

    public void onPlayerQuit(UUID player) {
        nextSpawn.remove(player);
    }

    public int getTrackedCount() {
        return tracked.size();
    }

    // --------------------------------------------------------------- spawning

    private void spawnTick() {
        MinecraftServer server = mod.server();
        if (server == null || !config().getBoolean("snowmen.enabled", true)) return;
        long now = scheduler.currentTick();
        long interval = Math.max(5, config().getInt("snowmen.spawnIntervalSeconds", 45)) * 20L;
        for (ServerLevel level : Worlds.snowWorlds(server, mod.config())) {
            for (ServerPlayer player : level.players()) {
                long at = nextSpawn.computeIfAbsent(player.getUUID(), k -> now + 40L);
                if (now < at) continue;
                nextSpawn.put(player.getUUID(), now + interval);
                if (!OptOut.isOptedOut(player, OptOut.Category.SNOWMEN)) spawnNear(player, level);
            }
        }
    }

    private void spawnNear(ServerPlayer player, ServerLevel level) {
        String world = Worlds.id(level);
        long inWorld = tracked.values().stream().filter(world::equals).count();
        if (inWorld >= config().getInt("snowmen.maxPerWorld", 6)) return;
        if (mod.wichtel().nearCapReached(player, "snowmen.maxNearPlayer", EventMobs::isSnowman)) return;
        // Strict water check: snow golems melt in water
        BlockPos pos = SpawnUtil.findSafeSpawn(level, player.blockPosition(), 10, 5, true);
        if (pos == null || !mod.regions().canSpawnAt(level, pos)) return;
        SnowGolem golem = EntityTypes.SNOW_GOLEM.create(level, EntitySpawnReason.EVENT);
        if (golem == null) return;
        golem.snapTo(pos.getX() + 0.5, pos.getY(), pos.getZ() + 0.5, ThreadLocalRandom.current().nextFloat() * 360f, 0f);
        golem.setCustomName(mod.lang().get("entity.snowman"));
        golem.setCustomNameVisible(true);
        golem.setPumpkin(true);
        golem.addTag(EventMobs.TAG_SNOWMAN);
        int lifetime = config().getInt("snowmen.lifetimeSeconds", 600);
        if (lifetime > 0) Markers.set(golem, MARK_EXPIRES, Long.toString(System.currentTimeMillis() + lifetime * 1000L));
        level.addFreshEntity(golem);
        tracked.put(golem.getUUID(), world);
        mod.appearance().attachPassenger(golem, Appearance.Kind.SNOWMAN);
    }

    // --------------------------------------------------------------- tracking

    public void adopt(ServerLevel level, Entity entity) {
        if (!EventMobs.isSnowman(entity) || !entity.isAlive()) return;
        if (expired(entity)) {
            remove(entity);
            return;
        }
        if (entity instanceof SnowGolem golem) mod.appearance().attachPassenger(golem, Appearance.Kind.SNOWMAN);
        if (tracked.put(entity.getUUID(), Worlds.id(level)) == null) mod.debug("Adopted snowman " + entity.getUUID());
    }

    public void sync(ServerLevel level, Entity entity, boolean active) {
        if (!EventMobs.isSnowman(entity)) return;
        if (active) adopt(level, entity);
        else remove(entity);
    }

    public void onUnload(Entity entity) {
        tracked.remove(entity.getUUID());
    }

    private void remove(Entity entity) {
        tracked.remove(entity.getUUID());
        entity.discard();
    }

    private static boolean expired(Entity entity) {
        String value = Markers.get(entity, MARK_EXPIRES);
        if (value == null) return false; // lifetime 0 = until /xmas off
        try {
            return Long.parseLong(value) <= System.currentTimeMillis();
        } catch (NumberFormatException e) {
            return false;
        }
    }

    /** Removes all tracked snow golems ({@code /xmas off}); unloaded ones go when they load. */
    public void cleanup() {
        MinecraftServer server = mod.server();
        int removed = 0;
        if (server != null) {
            for (Map.Entry<UUID, String> entry : new ArrayList<>(tracked.entrySet())) {
                ServerLevel level = Worlds.find(server, entry.getValue());
                Entity entity = level != null ? level.getEntity(entry.getKey()) : null;
                if (entity != null && entity.isAlive()) {
                    entity.discard();
                    removed++;
                }
            }
        }
        tracked.clear();
        mod.lang().logInfo("log.cleanup.snowmen", removed);
    }

    // --------------------------------------------------------------- attacks

    /** Each golem throws at the nearest player or hostile mob in range and sight. */
    private void attackTick() {
        MinecraftServer server = mod.server();
        if (server == null) return;
        double range = config().getDouble("snowmen.range", 12.0);
        double chance = config().getDouble("snowmen.attackChance", 0.5);
        boolean attackPlayers = config().getBoolean("snowmen.attackPlayers", true);
        boolean attackMobs = config().getBoolean("snowmen.attackMobs", true);
        ThreadLocalRandom random = ThreadLocalRandom.current();

        for (Map.Entry<UUID, String> entry : new ArrayList<>(tracked.entrySet())) {
            ServerLevel level = Worlds.find(server, entry.getValue());
            if (!(level != null && level.getEntity(entry.getKey()) instanceof SnowGolem golem) || !golem.isAlive()) {
                tracked.remove(entry.getKey());
                continue;
            }
            if (expired(golem)) {
                remove(golem);
                continue;
            }
            if (random.nextDouble() > chance) continue;
            LivingEntity target = null;
            double best = range * range;
            List<LivingEntity> candidates = level.getEntitiesOfClass(LivingEntity.class, golem.getBoundingBox().inflate(range));
            for (LivingEntity e : candidates) {
                if (!e.isAlive() || e == golem) continue;
                if (e instanceof ServerPlayer p) {
                    // Spectators, players with the bypass permission and opted-out players are never targeted
                    if (!attackPlayers || p.isSpectator() || Perms.hasBypass(p, Perms.BYPASS_SNOWMEN)
                            || OptOut.isOptedOut(p, OptOut.Category.SNOWMEN)) continue;
                } else if (!attackMobs || !(e instanceof Enemy) || e instanceof Creeper) {
                    // A creeper hit by a snowball would come over and blow a hole into the ground
                    continue;
                }
                double d = e.distanceToSqr(golem);
                if (d < best && golem.hasLineOfSight(e)) {
                    best = d;
                    target = e;
                }
            }
            if (target == null) continue;
            WichtelPranks.throwAt(level, golem, target.getEyePosition());
            mod.verbose("Snowman " + golem.getUUID() + " threw a snowball at " + target.getType().getDescriptionId());
            WichtelPranks.sound(level, golem.position(), SoundEvents.SNOW_GOLEM_SHOOT, 0.8f, 1f);
        }
    }
}
