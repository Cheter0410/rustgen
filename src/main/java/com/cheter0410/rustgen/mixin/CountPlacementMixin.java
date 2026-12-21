package com.cheter0410.rustgen.mixin;

import com.cheter0410.rustgen.NativeCountPlacement;
import net.minecraft.core.BlockPos;
import net.minecraft.util.RandomSource;
import net.minecraft.util.valueproviders.IntProvider;
import net.minecraft.world.level.levelgen.placement.CountPlacement;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(CountPlacement.class)
abstract class CountPlacementMixin {
	@Shadow public abstract IntProvider count();

	@Inject(method = "count(Lnet/minecraft/util/RandomSource;Lnet/minecraft/core/BlockPos;)I",
		at = @At("HEAD"), cancellable = true)
	private void wg$count(RandomSource random, BlockPos origin, CallbackInfoReturnable<Integer> ci) {
		var count = NativeCountPlacement.tryCount(count(), random);
		if (count != null) ci.setReturnValue(count);
	}
}
