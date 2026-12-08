package de.boondocksulfur.christmas.fabric.mixin;

import de.boondocksulfur.christmas.fabric.ChristmasSeasonMod;
import de.boondocksulfur.christmas.fabric.gift.GiftManager;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ServerExplosion;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.List;

/** Protects gifts from explosions and lets the biome manager re-check opened cave biomes. */
@Mixin(ServerExplosion.class)
public abstract class ServerExplosionMixin {

    @Shadow
    @Final
    private ServerLevel level;

    @Inject(method = "interactWithBlocks", at = @At("HEAD"))
    private void christmasSeason$beforeBlocks(List<BlockPos> positions, CallbackInfo ci) {
        ChristmasSeasonMod mod = ChristmasSeasonMod.get();
        if (mod == null || positions.isEmpty()) return;
        // Explosions do not destroy gift chests (gifts.protectChests)
        if (mod.config().getBoolean("gifts.protectChests", true)) {
            positions.removeIf(pos -> GiftManager.isGiftChest(level.getBlockEntity(pos)));
        }
        // Gifts that do blow up (protection off, decoration gifts) leave no look or tracking behind
        for (BlockPos pos : positions) {
            var blockEntity = level.getBlockEntity(pos);
            if (GiftManager.isGiftChest(blockEntity) || GiftManager.isDecorGift(blockEntity)) mod.gifts().onDestroyed(level, pos);
        }
        for (BlockPos pos : positions) mod.biomes().requestSurfaceRecheck(level, pos);
    }
}
