package com.cheter0410.rustgen.mixin;

import net.minecraft.world.level.levelgen.densityfunction.DensityBuffer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(DensityBuffer.class)
public interface DensityBufferAccess {
	@Accessor("values")
	float[] wg$values();
}
