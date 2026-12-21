package com.cheter0410.rustgen.mixin;

import com.cheter0410.rustgen.NativeNoisePlacementCount;
import net.minecraft.core.BlockPos;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.levelgen.placement.NoiseBasedCountPlacement;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(NoiseBasedCountPlacement.class)
abstract class NoiseBasedCountPlacementMixin {
	@Shadow public abstract int noiseToCountRatio();
	@Shadow public abstract double noiseFactor();
	@Shadow public abstract double noiseOffset();

	@Inject(method = "count(Lnet/minecraft/util/RandomSource;Lnet/minecraft/core/BlockPos;)I", at = @At("HEAD"), cancellable = true)
	private void wg$count(RandomSource random, BlockPos origin, CallbackInfoReturnable<Integer> ci) {
		Integer count = NativeNoisePlacementCount.tryRatio(origin, noiseFactor(), noiseOffset(), noiseToCountRatio());
		if (count != null) ci.setReturnValue(count);
	}
}
