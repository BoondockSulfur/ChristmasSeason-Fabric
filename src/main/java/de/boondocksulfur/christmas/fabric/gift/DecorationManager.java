package de.boondocksulfur.christmas.fabric.gift;

import de.boondocksulfur.christmas.fabric.ChristmasSeasonMod;
import de.boondocksulfur.christmas.fabric.config.ConfigSection;
import de.boondocksulfur.christmas.fabric.data.Markers;
import de.boondocksulfur.christmas.fabric.util.SpawnUtil;
import de.boondocksulfur.christmas.fabric.util.TaskScheduler;
import de.boondocksulfur.christmas.fabric.util.Worlds;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Drops glowing decoration items near players. The items carry a marker with their expiry
 * time, so they are adopted after a restart and Wichtel recognise them.
 */
public final class DecorationManager {

    public static final String MARK = "decoration";
    private static final String MARK_EXPIRES = "decoration-expires";

    private final ChristmasSeasonMod mod;
    private final TaskScheduler scheduler;
    private final Map<UUID, String> tracked = new HashMap<>();
    private final Map<UUID, Long> nextSpawn = new HashMap<>();
    private TaskScheduler.Task spawnTask, sweepTask;

    public DecorationManager(ChristmasSeasonMod mod) {
        this.mod = mod;
        this.scheduler = mod.scheduler();
    }

    private ConfigSection config() {
        return mod.config();
    }

    public void start() {
        stop();
        if (config().getBoolean("decoration.enabled", true)) spawnTask = scheduler.runTimer(20L, 20L, this::spawnTick);
        if (sweepTask == null) sweepTask = scheduler.runTimer(20L, 20L, this::sweep);
    }

    /** Stops spawning; existing items keep their lifetime. */
    public void stop() {
        if (spawnTask != null) spawnTask.cancel();
        spawnTask = null;
        nextSpawn.clear();
    }

    public void shutdown() {
        stop();
        if (sweepTask != null) sweepTask.cancel();
        sweepTask = null;
        tracked.clear();
    }

    public void onPlayerQuit(UUID player) {
        nextSpawn.remove(player);
    }

    public int getTrackedCount() {
        return tracked.size();
    }

    public static boolean isDecoration(Entity entity) {
        return entity instanceof ItemEntity && Markers.has(entity, MARK);
    }

    private void spawnTick() {
        MinecraftServer server = mod.server();
        if (server == null) return;
        long now = scheduler.currentTick();
        long interval = Math.max(5, config().getInt("decoration.intervalSeconds", 35)) * 20L;
        double chance = config().getDouble("decoration.spawnChance", 0.35);
        for (ServerLevel level : Worlds.snowWorlds(server, config())) {
            for (ServerPlayer player : level.players()) {
                long at = nextSpawn.computeIfAbsent(player.getUUID(), k -> now + 40L);
                if (now < at) continue;
                nextSpawn.put(player.getUUID(), now + interval);
                if (ThreadLocalRandom.current().nextDouble() <= chance) spawnNear(player, level);
            }
        }
    }

    private void spawnNear(ServerPlayer player, ServerLevel level) {
        List<String> drops = config().getStringList("decoration.drops");
        if (drops.isEmpty()) return;
        BlockPos place = SpawnUtil.findSafeSpawn(level, player.blockPosition(), 7, 5, false);
        if (place == null || !mod.regions().canSpawnAt(level, place)) return;
        String[] entry = LootManager.splitItemAmount(drops.get(ThreadLocalRandom.current().nextInt(drops.size())));
        Item item = LootManager.resolveItem(entry[0]);
        if (item == null) return;
        ItemStack stack = new ItemStack(item);
        stack.setCount(Math.max(1, Math.min(stack.getMaxStackSize(), entry[1] == null ? 1 : Integer.parseInt(entry[1]))));
        stack.set(DataComponents.CUSTOM_NAME, mod.lang().get("entity.decoration"));
        // Optional resource pack model per material (decoration.models)
        net.minecraft.resources.Identifier model = mod.appearance().decorationModel(item);
        if (model != null) stack.set(DataComponents.ITEM_MODEL, model);

        ItemEntity drop = new ItemEntity(level, place.getX() + 0.5, place.getY() + 0.5, place.getZ() + 0.5, stack, 0, 0, 0);
        drop.setCustomName(mod.lang().get("entity.decoration"));
        drop.setCustomNameVisible(true);
        drop.setPickUpDelay(Math.max(0, config().getInt("decoration.pickupDelayTicks", 0)));
        drop.setGlowingTag(config().getBoolean("decoration.glow", true));
        Markers.set(drop, MARK, "1");
        long lifetime = Math.max(5, config().getInt("decoration.lifetimeSeconds", 180)) * 1000L;
        Markers.set(drop, MARK_EXPIRES, Long.toString(System.currentTimeMillis() + lifetime));
        level.addFreshEntity(drop);
        tracked.put(drop.getUUID(), Worlds.id(level));
    }

    /** Removes expired items and forgets items that are gone (picked up, despawned). */
    private void sweep() {
        MinecraftServer server = mod.server();
        if (server == null || tracked.isEmpty()) return;
        long now = System.currentTimeMillis();
        for (Map.Entry<UUID, String> entry : new ArrayList<>(tracked.entrySet())) {
            ServerLevel level = Worlds.find(server, entry.getValue());
            Entity entity = level != null ? level.getEntity(entry.getKey()) : null;
            if (entity == null || !entity.isAlive()) {
                tracked.remove(entry.getKey());
            } else if (expired(entity, now)) {
                tracked.remove(entry.getKey());
                entity.discard();
            }
        }
    }

    private static boolean expired(Entity entity, long now) {
        try {
            return Long.parseLong(Markers.get(entity, MARK_EXPIRES)) <= now;
        } catch (NumberFormatException | NullPointerException e) {
            return true;
        }
    }

    /** Adopts (event active, not expired) or removes one decoration item. */
    public void sync(ServerLevel level, Entity entity, boolean active) {
        if (!isDecoration(entity)) return;
        if (!active || expired(entity, System.currentTimeMillis())) {
            tracked.remove(entity.getUUID());
            entity.discard();
        } else if (tracked.put(entity.getUUID(), Worlds.id(level)) == null) {
            mod.debug("Adopted decoration item " + entity.getUUID());
        }
    }

    public void onUnload(Entity entity) {
        tracked.remove(entity.getUUID());
    }

    /** Removes all tracked items ({@code /xmas off}); unloaded ones go when they load. */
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
        mod.lang().logInfo("log.cleanup.decorations", removed);
    }
}
