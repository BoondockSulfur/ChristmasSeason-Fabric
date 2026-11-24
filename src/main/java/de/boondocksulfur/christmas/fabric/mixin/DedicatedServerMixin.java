package de.boondocksulfur.christmas.fabric.mixin;

import de.boondocksulfur.christmas.fabric.ChristmasSeasonMod;
import net.minecraft.server.dedicated.DedicatedServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * An empty server pauses ticking after {@code pause-when-empty-seconds}. While the mod has
 * background work (biome restore, comparison, conversion), pausing is postponed so the work
 * finishes; afterwards the server pauses as usual.
 */
@Mixin(DedicatedServer.class)
public abstract class DedicatedServerMixin {

    @Inject(method = "pauseWhenEmptySeconds", at = @At("HEAD"), cancellable = true)
    private void christmasSeason$keepTickingWhileBusy(CallbackInfoReturnable<Integer> cir) {
        ChristmasSeasonMod mod = ChristmasSeasonMod.get();
        if (mod != null && mod.hasBackgroundWork()) cir.setReturnValue(0);
    }
}
