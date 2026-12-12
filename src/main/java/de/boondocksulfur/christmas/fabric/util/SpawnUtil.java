package de.boondocksulfur.christmas.fabric.util;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;

import java.util.concurrent.ThreadLocalRandom;

/** Finds safe surface positions for gifts, decorations and event mobs in loaded chunks. */
public final class SpawnUtil {

    /** A candidate is rejected when it lies more than this many blocks above the centre (roofs, tree tops). */
    private static final int MAX_HEIGHT_ABOVE_CENTER = 24;

    private SpawnUtil() {
    }

    /**
     * Finds a safe spawn position near {@code center}.
     *
     * @param noWater {@code true} = reject candidates with water/lava within 3 blocks (snow golems)
     * @return a safe position, or {@code null} if none of the candidates qualified (callers skip
     *         the spawn then - never fall back to the player position)
     */
    public static BlockPos findSafeSpawn(ServerLevel level, BlockPos center, int radius, int attempts, boolean noWater) {
        ThreadLocalRandom random = ThreadLocalRandom.current();
        for (int i = 0; i < attempts; i++) {
            int x = center.getX() + random.nextInt(radius * 2 + 1) - radius;
            int z = center.getZ() + random.nextInt(radius * 2 + 1) - radius;
            if (level.getChunkSource().getChunkNow(x >> 4, z >> 4) == null) continue;
            BlockPos surface = findSurface(level, x, z);
            if (surface != null && isSafe(level, surface, center, noWater)) return surface;
        }
        return null;
    }

    /**
     * Walks down from the highest motion-blocking block until good ground is found and returns
     * the first position above it that is free (air or a snow layer) with air above.
     */
    public static BlockPos findSurface(ServerLevel level, int x, int z) {
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos(x, level.getHeight(Heightmap.Types.MOTION_BLOCKING, x, z) - 1, z);
        while (pos.getY() > level.getMinY() && !isGoodGround(level, pos)) pos.move(0, -1, 0);
        if (!isGoodGround(level, pos)) return null;
        pos.move(0, 1, 0);
        int maxY = level.getMaxY() - 1;
        while ((!isFree(level.getBlockState(pos)) || !level.getBlockState(pos.above()).isAir()) && pos.getY() < maxY) {
            pos.move(0, 1, 0);
        }
        if (!isFree(level.getBlockState(pos)) || !level.getBlockState(pos.above()).isAir()) return null;
        return pos.immutable();
    }

    /**
     * Free spot (air or a snow layer) with air above, good ground, not walled in (at most two solid sides), not far above the
     * centre, open sky and optionally no liquid nearby.
     */
    private static boolean isSafe(ServerLevel level, BlockPos pos, BlockPos center, boolean noWater) {
        if (pos.getY() > center.getY() + MAX_HEIGHT_ABOVE_CENTER) return false;
        if (!isFree(level.getBlockState(pos)) || !level.getBlockState(pos.above()).isAir()) return false;
        if (!isGoodGround(level, pos.below())) return false;
        int solidSides = 0;
        for (Direction direction : Direction.Plane.HORIZONTAL) {
            BlockPos side = pos.relative(direction);
            if (level.getBlockState(side).isFaceSturdy(level, side, direction.getOpposite())) solidSides++;
        }
        if (solidSides >= 3) return false;
        if (noWater && hasLiquidNearby(level, pos, 3)) return false;
        // 15 = full daylight, 12+ = most likely outdoors, below = under a roof or tree
        return level.getBrightness(LightLayer.SKY, pos) >= 12;
    }

    private static boolean hasLiquidNearby(ServerLevel level, BlockPos center, int radius) {
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        for (int dx = -radius; dx <= radius; dx++) {
            for (int dz = -radius; dz <= radius; dz++) {
                for (int dy = -1; dy <= 1; dy++) {
                    pos.set(center.getX() + dx, center.getY() + dy, center.getZ() + dz);
                    if (!level.getFluidState(pos).isEmpty()) return true;
                }
            }
        }
        return false;
    }

    /** Air, or a snow layer that a chest replaces and mobs and items stand in. */
    private static boolean isFree(BlockState state) {
        return state.isAir() || state.is(Blocks.SNOW);
    }

    private static boolean isGoodGround(ServerLevel level, BlockPos pos) {
        BlockState state = level.getBlockState(pos);
        if (!state.isFaceSturdy(level, pos, Direction.UP) || !state.getFluidState().isEmpty()) return false;
        if (state.is(Blocks.CACTUS) || state.is(Blocks.FIRE) || state.is(Blocks.MAGMA_BLOCK) || state.is(Blocks.POWDER_SNOW)) {
            return false;
        }
        return !state.is(BlockTags.LEAVES) && !state.is(BlockTags.LOGS);
    }
}
