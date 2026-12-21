package com.cheter0410.rustgen.mixin;

import com.cheter0410.rustgen.NativePlacementHeightFilters;
import net.minecraft.core.BlockPos;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.levelgen.placement.PlacementContext;
import net.minecraft.world.level.levelgen.placement.SurfaceWaterDepthFilter;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(SurfaceWaterDepthFilter.class)
abstract class SurfaceWaterDepthFilterMixin {
	@Shadow public abstract int maxWaterDepth();

	@Inject(method = "shouldPlace", at = @At("HEAD"), cancellable = true)
	private void wg$shouldPlace(PlacementContext context, RandomSource random, BlockPos pos, CallbackInfoReturnable<Boolean> ci) {
		if (NativePlacementHeightFilters.enabled()) {
			ci.setReturnValue(NativePlacementHeightFilters.waterDepth(context, pos, maxWaterDepth()));
		}
	}
}
