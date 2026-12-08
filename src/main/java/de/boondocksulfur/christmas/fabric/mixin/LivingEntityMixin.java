package de.boondocksulfur.christmas.fabric.mixin;

import de.boondocksulfur.christmas.fabric.mob.Appearance;
import net.minecraft.world.entity.LivingEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Vanilla derives a mob's invisibility from its effects and resets it on the first tick: event
 * mobs whose look replaces their body stay invisible.
 */
@Mixin(LivingEntity.class)
public abstract class LivingEntityMixin {

    @Inject(method = "updateInvisibilityStatus", at = @At("HEAD"), cancellable = true)
    private void christmasSeason$keepHidden(CallbackInfo ci) {
        LivingEntity self = (LivingEntity) (Object) this;
        if (self.entityTags().contains(Appearance.TAG_HIDDEN)) {
            self.setInvisible(true);
            ci.cancel();
        }
    }
}
