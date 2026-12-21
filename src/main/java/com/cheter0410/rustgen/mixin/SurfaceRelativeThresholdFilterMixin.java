package com.cheter0410.rustgen.mixin;

import com.cheter0410.rustgen.NativePlacementHeightFilters;
import net.minecraft.core.BlockPos;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.placement.PlacementContext;
import net.minecraft.world.level.levelgen.placement.SurfaceRelativeThresholdFilter;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(SurfaceRelativeThresholdFilter.class)
abstract class SurfaceRelativeThresholdFilterMixin {
	@Shadow public abstract Heightmap.Types heightmap();
	@Shadow public abstract int minInclusive();
	@Shadow public abstract int maxInclusive();

	@Inject(method = "shouldPlace", at = @At("HEAD"), cancellable = true)
	private void wg$shouldPlace(PlacementContext context, RandomSource random, BlockPos pos, CallbackInfoReturnable<Boolean> ci) {
		if (NativePlacementHeightFilters.enabled()) {
			ci.setReturnValue(NativePlacementHeightFilters.relative(context, pos, heightmap(), minInclusive(), maxInclusive()));
		}
	}
}
