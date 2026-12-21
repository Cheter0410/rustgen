package com.cheter0410.rustgen.mixin;

import com.cheter0410.rustgen.NativePlacementGates;
import net.minecraft.core.BlockPos;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.levelgen.placement.PlacementContext;
import net.minecraft.world.level.levelgen.placement.RarityFilter;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(RarityFilter.class)
abstract class RarityFilterMixin {
	@Shadow public abstract int chance();

	@Inject(method = "shouldPlace", at = @At("HEAD"), cancellable = true)
	private void wg$shouldPlace(PlacementContext context, RandomSource random, BlockPos origin,
			CallbackInfoReturnable<Boolean> ci) {
		if (NativePlacementGates.enabled()) {
			float draw = random.nextFloat();
			ci.setReturnValue(NativePlacementGates.rarity(chance(), draw));
		}
	}
}
