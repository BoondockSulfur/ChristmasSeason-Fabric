package de.boondocksulfur.christmas.fabric.mixin;

import de.boondocksulfur.christmas.fabric.mob.EventMobs;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.item.ItemStack;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Wichtel never attack anyone and do not burn in daylight (fire from players and blocks still
 * works); event snow golems leave target selection to the mod. Wichtel and elves only hold what
 * the mod gives them.
 */
@Mixin(Mob.class)
public abstract class MobMixin {

    @Inject(method = "setTarget", at = @At("HEAD"), cancellable = true)
    private void christmasSeason$noTarget(LivingEntity target, CallbackInfo ci) {
        Mob self = (Mob) (Object) this;
        if (target != null && (EventMobs.isWichtel(self) || EventMobs.isSnowman(self))) ci.cancel();
    }

    @Inject(method = "burnUndead", at = @At("HEAD"), cancellable = true)
    private void christmasSeason$noSunburn(CallbackInfo ci) {
        if (EventMobs.isWichtel((Mob) (Object) this)) ci.cancel();
    }

    @Inject(method = "wantsToPickUp", at = @At("HEAD"), cancellable = true)
    private void christmasSeason$noPickup(ServerLevel level, ItemStack stack, CallbackInfoReturnable<Boolean> cir) {
        if (EventMobs.isHelperMob((Mob) (Object) this)) cir.setReturnValue(false);
    }
}
