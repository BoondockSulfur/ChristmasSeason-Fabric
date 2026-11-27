package de.boondocksulfur.christmas.fabric.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import de.boondocksulfur.christmas.fabric.ChristmasSeasonMod;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Hands snow layers and ice formed by the weather to the biome manager, so the restore removes
 * them even under blocks built on top later.
 */
@Mixin(ServerLevel.class)
public abstract class ServerLevelPrecipitationMixin {

    @WrapOperation(method = "tickPrecipitation", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/level/ServerLevel;setBlockAndUpdate(Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/state/BlockState;)Z"))
    private boolean christmasSeason$recordFormed(ServerLevel level, BlockPos pos, BlockState state, Operation<Boolean> original) {
        boolean changed = original.call(level, pos, state);
        if (changed && (state.is(Blocks.SNOW) || state.is(Blocks.ICE))) {
            ChristmasSeasonMod mod = ChristmasSeasonMod.get();
            if (mod != null) mod.biomes().recordFormed(level, pos, state.is(Blocks.ICE));
        }
        return changed;
    }
}
