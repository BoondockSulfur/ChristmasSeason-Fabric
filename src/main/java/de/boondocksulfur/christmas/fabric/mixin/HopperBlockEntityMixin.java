package de.boondocksulfur.christmas.fabric.mixin;

import de.boondocksulfur.christmas.fabric.ChristmasSeasonMod;
import de.boondocksulfur.christmas.fabric.gift.GiftManager;
import net.minecraft.core.Direction;
import net.minecraft.world.Container;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.Hopper;
import net.minecraft.world.level.block.entity.HopperBlockEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Hoppers and hopper minecarts cannot take items out of gift chests ({@code gifts.protectChests}). */
@Mixin(HopperBlockEntity.class)
public abstract class HopperBlockEntityMixin {

    @Inject(method = "tryTakeInItemFromSlot", at = @At("HEAD"), cancellable = true)
    private static void christmasSeason$protectGifts(Hopper hopper, Container source, int slot, Direction direction,
                                                     CallbackInfoReturnable<Boolean> cir) {
        ChristmasSeasonMod mod = ChristmasSeasonMod.get();
        if (mod == null || !mod.config().getBoolean("gifts.protectChests", true)) return;
        if (source instanceof BlockEntity blockEntity && GiftManager.isGiftChest(blockEntity)) {
            cir.setReturnValue(false);
        }
    }
}
