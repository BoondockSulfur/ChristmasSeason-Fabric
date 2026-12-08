package de.boondocksulfur.christmas.fabric.mixin;

import de.boondocksulfur.christmas.fabric.ChristmasSeasonMod;
import de.boondocksulfur.christmas.fabric.gift.GiftManager;
import net.minecraft.core.component.DataComponents;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.context.BlockPlaceContext;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Reports snow layers and ice placed by players, so the restore keeps them, and turns a placed
 * gift item into a decoration gift. Decoration items with a resource pack model cannot be placed:
 * as a block they would lose their look (a candy cane would become a candle).
 */
@Mixin(BlockItem.class)
public abstract class BlockItemMixin {

    /** The stack may be used up once placed: remember before placing whether it was a gift item. */
    @Unique
    private static final ThreadLocal<Boolean> christmasSeason$giftItem = ThreadLocal.withInitial(() -> false);

    @Inject(method = "place", at = @At("HEAD"), cancellable = true)
    private void christmasSeason$beforePlace(BlockPlaceContext context, CallbackInfoReturnable<InteractionResult> cir) {
        christmasSeason$giftItem.set(false);
        ChristmasSeasonMod mod = ChristmasSeasonMod.get();
        if (mod != null) {
            Identifier model = context.getItemInHand().get(DataComponents.ITEM_MODEL);
            if (model != null && model.equals(mod.appearance().decorationModel(context.getItemInHand().getItem()))) {
                cir.setReturnValue(InteractionResult.FAIL);
                return;
            }
        }
        christmasSeason$giftItem.set(GiftManager.isGiftItem(context.getItemInHand()));
    }

    @Inject(method = "place", at = @At("RETURN"))
    private void christmasSeason$afterPlace(BlockPlaceContext context, CallbackInfoReturnable<InteractionResult> cir) {
        boolean giftItem = christmasSeason$giftItem.get();
        christmasSeason$giftItem.set(false);
        if (context.getPlayer() == null || !cir.getReturnValue().consumesAction()) return;
        if (!(context.getLevel() instanceof ServerLevel level)) return;
        ChristmasSeasonMod mod = ChristmasSeasonMod.get();
        if (mod == null) return;
        BlockState placed = level.getBlockState(context.getClickedPos());
        if (giftItem && placed.is(Blocks.BARREL)) {
            mod.gifts().placeDecorGift(level, context.getClickedPos());
        } else if (placed.is(Blocks.SNOW) || placed.is(Blocks.ICE)) {
            mod.biomes().markPlayerPlaced(level, context.getClickedPos());
        }
    }
}
