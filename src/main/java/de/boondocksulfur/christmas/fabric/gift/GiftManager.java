package de.boondocksulfur.christmas.fabric.gift;

import de.boondocksulfur.christmas.fabric.ChristmasSeasonMod;
import de.boondocksulfur.christmas.fabric.api.ChristmasSeasonEvents;
import de.boondocksulfur.christmas.fabric.config.ConfigSection;
import de.boondocksulfur.christmas.fabric.data.Markers;
import de.boondocksulfur.christmas.fabric.util.LanguageManager;
import de.boondocksulfur.christmas.fabric.util.SpawnUtil;
import de.boondocksulfur.christmas.fabric.util.TaskScheduler;
import de.boondocksulfur.christmas.fabric.util.Worlds;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.component.DataComponentMap;
import net.minecraft.core.component.DataComponentPatch;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.world.level.block.BarrelBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.SnowLayerBlock;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.RandomizableContainerBlockEntity;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.item.ItemStack;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Spawns gifts near players and removes them after their lifetime. Gifts are chests, trapped
 * chests or barrels under a custom look (see {@link de.boondocksulfur.christmas.fabric.mob.Appearance}).
 *
 * <p>Every gift chest carries a marker with its expiry time, so the mod recognises its own
 * chests after a restart (adoption) and never deletes a player's chest that happens to stand
 * at a tracked position.
 */
public final class GiftManager {

    public static final String MARK_GIFT = "gift-chest";
    private static final String MARK_OPENED = "gift-opened";
    private static final String MARK_EXPIRES = "gift-expires";
    /** Layers of the snow layer the chest replaced (absent = none). */
    private static final String MARK_SNOW = "gift-snow";
    /** A gift barrel placed by a player from a gift item: keeps its look, never expires. */
    private static final String MARK_DECOR = "gift-decor";

    private final ChristmasSeasonMod mod;
    private final LanguageManager lang;
    private final TaskScheduler scheduler;

    private record GiftPos(String world, BlockPos pos) {
    }

    /** Live gift chests and their expiry (epoch millis). */
    private final Map<GiftPos, Long> tracked = new HashMap<>();
    /** Next spawn attempt per player (server tick). */
    private final Map<UUID, Long> nextSpawn = new HashMap<>();
    private TaskScheduler.Task spawnTask, sweepTask;
    private long lastBroadcast;

    public GiftManager(ChristmasSeasonMod mod) {
        this.mod = mod;
        this.lang = mod.lang();
        this.scheduler = mod.scheduler();
    }

    private ConfigSection config() {
        return mod.config();
    }

    // -------------------------------------------------------------- lifecycle

    /** Starts the lifetime sweep; runs for the whole server session. */
    public void startSweep() {
        if (sweepTask == null) sweepTask = scheduler.runTimer(20L, 20L, this::sweepExpired);
    }

    public void shutdown() {
        stop();
        if (sweepTask != null) {
            sweepTask.cancel();
            sweepTask = null;
        }
        tracked.clear();
    }

    /** Starts spawning (event active). */
    public void start() {
        stop();
        if (!config().getBoolean("gifts.enabled", true)) return;
        spawnTask = scheduler.runTimer(20L, 20L, this::spawnTick);
    }

    /**
     * Stops spawning. Existing chests and their lifetime are kept, so {@code /xmas reload}
     * does not orphan them.
     */
    public void stop() {
        if (spawnTask != null) {
            spawnTask.cancel();
            spawnTask = null;
        }
        nextSpawn.clear();
    }

    public void onPlayerQuit(UUID player) {
        nextSpawn.remove(player);
    }

    /** Every second: players whose interval elapsed roll for a gift (first roll 4 s after joining). */
    private void spawnTick() {
        MinecraftServer server = mod.server();
        if (server == null) return;
        long now = scheduler.currentTick();
        long interval = Math.max(5, config().getInt("gifts.globalIntervalSeconds", 160)) * 20L;
        double chance = config().getDouble("gifts.chancePerInterval", 1.0);
        for (ServerLevel level : Worlds.snowWorlds(server, config())) {
            for (ServerPlayer player : level.players()) {
                long next = nextSpawn.computeIfAbsent(player.getUUID(), k -> now + 80L);
                if (now < next) continue;
                nextSpawn.put(player.getUUID(), now + interval);
                if (ThreadLocalRandom.current().nextDouble() <= chance) spawnNear(player, level);
            }
        }
    }

    private void spawnNear(ServerPlayer player, ServerLevel level) {
        int maxPerWorld = config().getInt("gifts.maxPerWorld", 40);
        if (maxPerWorld > 0 && countIn(level) >= maxPerWorld) return;
        BlockPos pos = SpawnUtil.findSafeSpawn(level, player.blockPosition(), 8, 5, false);
        if (pos == null) {
            mod.debug("No safe gift spot near " + player.getPlainTextName());
            return;
        }
        if (!mod.regions().canSpawnAt(level, pos)) return;
        spawnGift(level, pos);
    }

    private long countIn(ServerLevel level) {
        String world = Worlds.id(level);
        return tracked.keySet().stream().filter(g -> g.world.equals(world)).count();
    }

    public int getTrackedCount() {
        return tracked.size();
    }

    /** Closest tracked gift within {@code maxDistance} blocks in the same world, or {@code null}. */
    public BlockPos nearestGift(ServerLevel level, BlockPos from, double maxDistance) {
        String world = Worlds.id(level);
        BlockPos best = null;
        double bestSq = maxDistance * maxDistance;
        for (GiftPos gift : tracked.keySet()) {
            if (!gift.world.equals(world)) continue;
            double d = gift.pos.distSqr(from);
            if (d <= bestSq) {
                bestSq = d;
                best = gift.pos;
            }
        }
        return best;
    }

    // --------------------------------------------------------------- spawning

    /**
     * Places a gift at {@code pos}.
     *
     * @return {@code false} if a chest stands next to it (never merge with a player's chest)
     */
    public boolean spawnGift(ServerLevel level, BlockPos pos) {
        Block type = mod.appearance().giftBlock();
        for (Direction dir : type == Blocks.BARREL ? new Direction[0] : Direction.Plane.HORIZONTAL.stream().toArray(Direction[]::new)) {
            BlockState neighbour = level.getBlockState(pos.relative(dir));
            if (neighbour.is(Blocks.CHEST) || neighbour.is(Blocks.TRAPPED_CHEST)) {
                mod.debug("Gift spawn skipped: chest next to " + pos.toShortString());
                return false;
            }
        }
        BlockState replaced = level.getBlockState(pos);
        if (!replaced.isAir() && !replaced.is(Blocks.SNOW)) {
            mod.debug("Gift spawn skipped: " + pos.toShortString() + " is not free");
            return false;
        }
        if (!ChristmasSeasonEvents.ALLOW_GIFT_SPAWN.invoker().allowGiftSpawn(level, pos)) return false;
        int replacedSnow = replaced.is(Blocks.SNOW) ? replaced.getValue(SnowLayerBlock.LAYERS) : 0;
        BlockState state = type == Blocks.BARREL
                ? Blocks.BARREL.defaultBlockState().setValue(BarrelBlock.FACING, Direction.UP)
                : type.defaultBlockState();
        level.setBlock(pos, state, Block.UPDATE_CLIENTS);
        if (!(level.getBlockEntity(pos) instanceof RandomizableContainerBlockEntity chest)) return false;

        chest.applyComponents(DataComponentMap.builder().set(DataComponents.CUSTOM_NAME, lang.get("entity.gift-chest")).build(),
                DataComponentPatch.EMPTY);
        long expires = System.currentTimeMillis() + Math.max(10, config().getInt("gifts.lifetimeSeconds", 300)) * 1000L;
        Markers.set(chest, MARK_GIFT, "1");
        Markers.set(chest, MARK_EXPIRES, Long.toString(expires));
        if (replacedSnow > 0) Markers.set(chest, MARK_SNOW, Integer.toString(replacedSnow));
        fill(chest);
        chest.setChanged();
        tracked.put(new GiftPos(Worlds.id(level), pos.immutable()), expires);
        refreshLook(level, pos);

        if (config().getBoolean("gifts.broadcastOnSpawn", true) && claimBroadcastSlot()) {
            level.getServer().getPlayerList().broadcastSystemMessage(lang.get("broadcast.gift-spawned",
                    Worlds.id(level), pos.getX(), pos.getY(), pos.getZ()), false);
        }
        playSound(level, pos, config().getString("gifts.effects.spawnSound", "block.bell.use"), 1.0f);
        if (config().getBoolean("gifts.effects.spawnParticles", true)) {
            level.sendParticles(ParticleTypes.SNOWFLAKE, pos.getX() + 0.5, pos.getY() + 1.0, pos.getZ() + 0.5, 25, 0.4, 0.4, 0.4, 0.01);
        }
        return true;
    }

    private boolean claimBroadcastSlot() {
        long now = System.currentTimeMillis();
        long minInterval = config().getLong("gifts.broadcastMinIntervalSeconds", 10) * 1000L;
        if (now - lastBroadcast < minInterval) return false;
        lastBroadcast = now;
        return true;
    }

    /** Fills the chest from the three loot tables ({@code gifts.contents.*}). */
    private void fill(RandomizableContainerBlockEntity chest) {
        LootManager loot = mod.loot();
        List<LootManager.LootEntry> common = loot.getList("gifts.lootTables.common");
        List<LootManager.LootEntry> extra = loot.getList("gifts.lootTables.extra");
        List<LootManager.LootEntry> rare = loot.getList("gifts.lootTables.rare");
        ThreadLocalRandom random = ThreadLocalRandom.current();

        int base = LootManager.randomInRange(config().getString("gifts.contents.commonItems", null), 4, 7);
        for (int i = 0; i < base; i++) add(chest, loot, common);
        int deco = LootManager.randomInRange(config().getString("gifts.contents.extraItems", null), 1, 3);
        for (int i = 0; i < deco; i++) add(chest, loot, extra);
        int rares = 0;
        if (!rare.isEmpty()) {
            if (random.nextDouble() < config().getDouble("gifts.contents.rareChance", 0.6)) rares = 1;
            if (rares == 1 && random.nextDouble() < config().getDouble("gifts.contents.secondRareChance", 0.25)) rares = 2;
        }
        for (int i = 0; i < rares; i++) add(chest, loot, rare);
    }

    private static void add(RandomizableContainerBlockEntity chest, LootManager loot, List<LootManager.LootEntry> list) {
        LootManager.LootEntry entry = loot.pick(list);
        if (entry == null) return;
        ItemStack stack = loot.build(entry);
        if (stack != null) LootManager.addToContainer(chest, stack);
    }

    /** Plays a sound by key ({@code block.bell.use}); empty or {@code none} plays nothing. */
    public void playSound(ServerLevel level, BlockPos pos, String key, float pitch) {
        if (key == null || key.isBlank() || key.equalsIgnoreCase("none")) return;
        String k = key.trim().toLowerCase(Locale.ROOT);
        Identifier id = Identifier.tryParse(k.contains(":") ? k : "minecraft:" + k);
        SoundEvent sound = id != null ? BuiltInRegistries.SOUND_EVENT.getOptional(id).orElse(null) : null;
        if (sound == null) {
            lang.logWarning("log.config.unknown-sound", key);
            return;
        }
        level.playSound(null, pos, sound, SoundSource.BLOCKS, 1.0f, pitch);
    }

    // --------------------------------------------------------------- opening

    public static boolean isGiftChest(BlockEntity blockEntity) {
        return blockEntity instanceof RandomizableContainerBlockEntity && Markers.has(blockEntity, MARK_GIFT);
    }

    /** @return {@code true} for a decoration gift a player placed from a gift item */
    public static boolean isDecorGift(BlockEntity blockEntity) {
        return blockEntity instanceof RandomizableContainerBlockEntity && blockEntity.getBlockState().is(Blocks.BARREL)
                && Markers.has(blockEntity, MARK_DECOR);
    }

    /** @return {@code true} for the item a broken gift barrel drops */
    public static boolean isGiftItem(ItemStack stack) {
        return stack.is(Items.BARREL)
                && stack.getOrDefault(DataComponents.CUSTOM_DATA, CustomData.EMPTY).copyTag().contains(de.boondocksulfur.christmas.fabric.mob.Appearance.GIFT_ITEM_KEY);
    }

    /** Barrels carry the custom look; chests never get a display (their lid would poke through). */
    private void refreshLook(ServerLevel level, BlockPos pos) {
        if (level.getBlockState(pos).is(Blocks.BARREL)) mod.appearance().ensureGiftDisplay(level, pos);
    }

    /** Turns a barrel placed from a gift item into a decoration gift. */
    public void placeDecorGift(ServerLevel level, BlockPos pos) {
        if (!(level.getBlockEntity(pos) instanceof RandomizableContainerBlockEntity barrel)) return;
        Markers.set(barrel, MARK_DECOR, "1");
        barrel.applyComponents(DataComponentMap.builder().set(DataComponents.CUSTOM_NAME, lang.get("entity.gift-chest")).build(),
                DataComponentPatch.EMPTY);
        barrel.setChanged();
        mod.appearance().ensureGiftDisplay(level, pos);
    }

    /**
     * A player broke a block: a gift stops being tracked and loses its look; a gift barrel drops a
     * gift item instead of a plain barrel (the contents drop as usual).
     */
    public void onBroken(ServerLevel level, BlockPos pos, BlockState state, BlockEntity blockEntity) {
        boolean gift = isGiftChest(blockEntity);
        boolean decor = isDecorGift(blockEntity);
        if (!gift && !decor) return;
        onDestroyed(level, pos);
        if (!state.is(Blocks.BARREL)) return;
        ItemStack giftItem = mod.appearance().giftItem(lang.get("entity.gift-chest"));
        if (giftItem == null) return;
        // The block drops its item only after this event
        mod.scheduler().runSync(() -> {
            for (ItemEntity drop : level.getEntitiesOfClass(ItemEntity.class, new AABB(pos).inflate(0.5))) {
                ItemStack stack = drop.getItem();
                if (drop.tickCount <= 2 && stack.is(Items.BARREL) && stack.getCount() == 1 && !isGiftItem(stack)) {
                    drop.setItem(giftItem);
                    return;
                }
            }
        });
    }

    /** A gift or decoration gift is gone (broken or blown up): stop tracking it and remove its look. */
    public void onDestroyed(ServerLevel level, BlockPos pos) {
        tracked.remove(new GiftPos(Worlds.id(level), pos.immutable()));
        mod.appearance().removeGiftDisplay(level, pos);
    }

    /** First player to open a gift: statistics, effects, message. */
    public void onOpen(ServerPlayer player, RandomizableContainerBlockEntity chest) {
        if (!isGiftChest(chest) || Markers.has(chest, MARK_OPENED)) return;
        Markers.set(chest, MARK_OPENED, "1");
        chest.setChanged();
        mod.stats().incrementGiftsOpened(player.getUUID(), player.getPlainTextName());
        ChristmasSeasonEvents.GIFT_OPENED.invoker().onGiftOpened(player, chest.getBlockPos());

        ServerLevel level = player.level();
        BlockPos pos = chest.getBlockPos();
        playSound(level, pos, config().getString("gifts.effects.openSound", "entity.player.levelup"), 1.3f);
        if (config().getBoolean("gifts.effects.openParticles", true)) {
            level.sendParticles(ParticleTypes.HAPPY_VILLAGER, pos.getX() + 0.5, pos.getY() + 1.2, pos.getZ() + 0.5, 20, 0.4, 0.4, 0.4, 0.0);
        }
        if (config().getBoolean("gifts.broadcastOnOpen", false)) {
            level.getServer().getPlayerList().broadcastSystemMessage(lang.get("broadcast.gift-opened",
                    player.getPlainTextName(), pos.getX(), pos.getY(), pos.getZ()), false);
        } else {
            player.sendSystemMessage(lang.get("gift.opened", mod.stats().getGiftsOpened(player.getUUID())));
        }
    }

    // --------------------------------------------------------------- tracking

    /** Removes expired gifts; a chest whose chunk is unloaded is removed when it loads again. */
    private void sweepExpired() {
        MinecraftServer server = mod.server();
        if (server == null || tracked.isEmpty()) return;
        long now = System.currentTimeMillis();
        Iterator<Map.Entry<GiftPos, Long>> it = tracked.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<GiftPos, Long> entry = it.next();
            if (entry.getValue() > now) continue;
            it.remove();
            ServerLevel level = Worlds.find(server, entry.getKey().world);
            BlockPos pos = entry.getKey().pos;
            if (level != null && level.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4) != null) {
                removeIfGift(level, pos);
            }
        }
    }

    /**
     * Removes a gift chest. While the event or a restore runs, the snow layer it replaced comes
     * back (the restore then judges it like any other snow); otherwise the spot becomes air and
     * the ground below loses its snowy top.
     */
    private void removeIfGift(ServerLevel level, BlockPos pos) {
        if (!(level.getBlockEntity(pos) instanceof RandomizableContainerBlockEntity chest) || !isGiftChest(chest)) return;
        mod.appearance().removeGiftDisplay(level, pos);
        int layers = 0;
        try {
            String mark = Markers.get(chest, MARK_SNOW);
            if (mark != null) layers = Integer.parseInt(mark);
        } catch (NumberFormatException ignored) {
        }
        // Contents vanish with the chest instead of spilling on the ground
        chest.clearContent();
        if (layers > 0 && (mod.isActive() || mod.biomes().isRestoring())) {
            level.setBlock(pos, Blocks.SNOW.defaultBlockState().setValue(SnowLayerBlock.LAYERS, Math.max(1, Math.min(8, layers))), Block.UPDATE_CLIENTS);
            return;
        }
        level.setBlock(pos, Blocks.AIR.defaultBlockState(), Block.UPDATE_CLIENTS);
        BlockPos below = pos.below();
        BlockState ground = level.getBlockState(below);
        if (ground.hasProperty(BlockStateProperties.SNOWY) && ground.getValue(BlockStateProperties.SNOWY)) {
            level.setBlock(below, ground.setValue(BlockStateProperties.SNOWY, false), Block.UPDATE_CLIENTS);
        }
    }

    /**
     * Brings the gift chests of a loaded chunk in line with the event state: tracked (with their
     * remaining lifetime) while it is active, removed otherwise or once expired.
     */
    public void syncChunk(ServerLevel level, LevelChunk chunk, boolean active) {
        List<BlockPos> gifts = new ArrayList<>();
        List<BlockPos> decor = new ArrayList<>();
        for (Map.Entry<BlockPos, BlockEntity> e : chunk.getBlockEntities().entrySet()) {
            if (isGiftChest(e.getValue())) gifts.add(e.getKey().immutable());
            else if (isDecorGift(e.getValue())) decor.add(e.getKey().immutable());
        }
        // Decoration gifts belong to players and keep their look independent of the event
        for (BlockPos pos : decor) mod.appearance().ensureGiftDisplay(level, pos);
        long now = System.currentTimeMillis();
        String world = Worlds.id(level);
        for (BlockPos pos : gifts) {
            GiftPos key = new GiftPos(world, pos);
            long expires = parseExpiry(chunk.getBlockEntity(pos));
            if (!active || expires <= now) {
                tracked.remove(key);
                removeIfGift(level, pos);
                mod.debug("Removed gift chest at " + pos.toShortString());
            } else {
                // Look displays do not survive a chunk unload: recreate it
                refreshLook(level, pos);
                if (tracked.put(key, expires) == null) mod.debug("Adopted gift chest at " + pos.toShortString());
            }
        }
    }

    private long parseExpiry(BlockEntity blockEntity) {
        try {
            return Long.parseLong(Markers.get(blockEntity, MARK_EXPIRES));
        } catch (NumberFormatException | NullPointerException e) {
            return 0L;
        }
    }

    /** Removes all tracked gift chests in loaded chunks ({@code /xmas off}); the others go when their chunk loads. */
    public void cleanup() {
        MinecraftServer server = mod.server();
        int removed = 0;
        if (server != null) {
            for (GiftPos gift : tracked.keySet()) {
                ServerLevel level = Worlds.find(server, gift.world);
                if (level != null && level.getChunkSource().getChunkNow(gift.pos.getX() >> 4, gift.pos.getZ() >> 4) != null) {
                    removeIfGift(level, gift.pos);
                }
                removed++;
            }
        }
        tracked.clear();
        lang.logInfo("log.cleanup.gifts", removed);
    }
}
