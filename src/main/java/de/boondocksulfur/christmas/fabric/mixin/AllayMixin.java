package de.boondocksulfur.christmas.fabric.mixin;

import de.boondocksulfur.christmas.fabric.mob.EventMobs;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.animal.allay.Allay;
import net.minecraft.world.item.ItemStack;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Elves (allays) do not collect items on their own; they only carry what the mod gives them. */
@Mixin(Allay.class)
public abstract class AllayMixin {

    @Inject(method = "wantsToPickUp", at = @At("HEAD"), cancellable = true)
    private void christmasSeason$noPickup(ServerLevel level, ItemStack stack, CallbackInfoReturnable<Boolean> cir) {
        if (EventMobs.isElf((Allay) (Object) this)) cir.setReturnValue(false);
    }

    @Inject(method = "canPickUpLoot", at = @At("HEAD"), cancellable = true)
    private void christmasSeason$noLoot(CallbackInfoReturnable<Boolean> cir) {
        if (EventMobs.isElf((Allay) (Object) this)) cir.setReturnValue(false);
    }
}
