package de.boondocksulfur.christmas.fabric.mixin;

import net.minecraft.world.entity.decoration.ItemFrame;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** Fixed item frames (set by map makers) are never robbed. */
@Mixin(ItemFrame.class)
public interface ItemFrameAccessor {

    @Accessor("fixed")
    boolean christmasSeason$isFixed();
}
