package com.cheter0410.rustgen.mixin;

import com.cheter0410.rustgen.NativeNoisePlacementCount;
import net.minecraft.core.BlockPos;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.levelgen.placement.NoiseThresholdCountPlacement;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(NoiseThresholdCountPlacement.class)
abstract class NoiseThresholdCountPlacementMixin {
	@Shadow public abstract double noiseLevel();
	@Shadow public abstract int belowNoise();
	@Shadow public abstract int aboveNoise();

	@Inject(method = "count(Lnet/minecraft/util/RandomSource;Lnet/minecraft/core/BlockPos;)I", at = @At("HEAD"), cancellable = true)
	private void wg$count(RandomSource random, BlockPos origin, CallbackInfoReturnable<Integer> ci) {
		Integer count = NativeNoisePlacementCount.tryThreshold(origin, noiseLevel(), belowNoise(), aboveNoise());
		if (count != null) ci.setReturnValue(count);
	}
}
