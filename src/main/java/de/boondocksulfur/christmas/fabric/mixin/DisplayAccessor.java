package de.boondocksulfur.christmas.fabric.mixin;

import com.mojang.math.Transformation;
import net.minecraft.world.entity.Display;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

/** Display setters are private in vanilla; the look displays need them. */
@Mixin(Display.class)
public interface DisplayAccessor {

    @Invoker("setTransformation")
    void christmasSeason$setTransformation(Transformation transformation);

    @Invoker("setTransformationInterpolationDuration")
    void christmasSeason$setInterpolationDuration(int ticks);

    @Invoker("setTransformationInterpolationDelay")
    void christmasSeason$setInterpolationDelay(int ticks);

    @Invoker("setPosRotInterpolationDuration")
    void christmasSeason$setPosRotInterpolationDuration(int ticks);

    @Invoker("setBillboardConstraints")
    void christmasSeason$setBillboardConstraints(Display.BillboardConstraints constraints);
}
