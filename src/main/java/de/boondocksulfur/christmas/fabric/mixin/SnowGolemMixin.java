package de.boondocksulfur.christmas.fabric.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import de.boondocksulfur.christmas.fabric.mob.EventMobs;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.animal.golem.SnowGolem;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Event snow golems only leave their snow trail under the open sky, where the biome restore
 * removes it again; trail snow under leaves, roofs or overhangs would outlast the event.
 */
@Mixin(SnowGolem.class)
public abstract class SnowGolemMixin {

    @WrapOperation(method = "aiStep", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/Level;setBlockAndUpdate(Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/state/BlockState;)Z"))
    private boolean christmasSeason$trailOnlyOutside(Level level, BlockPos pos, BlockState state, Operation<Boolean> original) {
        if (EventMobs.isSnowman((SnowGolem) (Object) this)
                && pos.getY() <= level.getHeight(Heightmap.Types.WORLD_SURFACE, pos.getX(), pos.getZ()) - 1) {
            return false;
        }
        return original.call(level, pos, state);
    }
}
