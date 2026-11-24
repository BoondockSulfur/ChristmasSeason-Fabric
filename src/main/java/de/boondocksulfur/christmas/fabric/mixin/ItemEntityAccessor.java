package de.boondocksulfur.christmas.fabric.mixin;

import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityReference;
import net.minecraft.world.entity.item.ItemEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** Pickup delay (display items of other mods never expire) and thrower of dropped items. */
@Mixin(ItemEntity.class)
public interface ItemEntityAccessor {

    @Accessor("pickupDelay")
    int christmasSeason$getPickupDelay();

    @Accessor("thrower")
    EntityReference<Entity> christmasSeason$getThrower();
}
