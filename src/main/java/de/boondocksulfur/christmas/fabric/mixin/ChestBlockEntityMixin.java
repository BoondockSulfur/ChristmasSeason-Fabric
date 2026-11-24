package de.boondocksulfur.christmas.fabric.mixin;

import de.boondocksulfur.christmas.fabric.ChristmasSeasonMod;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.ContainerUser;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Detects the first opening of a gift chest (statistics, effects, message). */
@Mixin(ChestBlockEntity.class)
public abstract class ChestBlockEntityMixin {

    @Inject(method = "startOpen", at = @At("HEAD"))
    private void christmasSeason$onOpen(ContainerUser user, CallbackInfo ci) {
        ChristmasSeasonMod mod = ChristmasSeasonMod.get();
        if (mod != null && user.getLivingEntity() instanceof ServerPlayer player) {
            mod.gifts().onOpen(player, (ChestBlockEntity) (Object) this);
        }
    }
}
