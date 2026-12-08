package de.boondocksulfur.christmas.fabric.mixin;

import net.minecraft.world.entity.Display;
import net.minecraft.world.item.ItemDisplayContext;
import net.minecraft.world.item.ItemStack;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

/** Item display setters are private in vanilla; the look displays need them. */
@Mixin(Display.ItemDisplay.class)
public interface ItemDisplayAccessor {

    @Invoker("setItemStack")
    void christmasSeason$setItemStack(ItemStack stack);

    @Invoker("setItemTransform")
    void christmasSeason$setItemTransform(ItemDisplayContext context);
}
