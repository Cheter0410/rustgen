package com.cheter0410.rustgen.mixin;

import com.cheter0410.rustgen.NativePlacementPredicate;
import net.minecraft.core.BlockPos;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.levelgen.blockpredicates.BlockPredicate;
import net.minecraft.world.level.levelgen.placement.BlockPredicateFilter;
import net.minecraft.world.level.levelgen.placement.PlacementContext;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(BlockPredicateFilter.class)
abstract class BlockPredicateFilterMixin {
	@Shadow @Final private BlockPredicate predicate;
	@Unique private volatile NativePlacementPredicate.Plan rustgen$predicatePlan;

	@Inject(method = "shouldPlace", at = @At("HEAD"), cancellable = true)
	private void rustgen$predicate(PlacementContext context, RandomSource random, BlockPos origin,
			CallbackInfoReturnable<Boolean> ci) {
		if (!NativePlacementPredicate.enabled()) return;
		var plan = rustgen$predicatePlan;
		if (plan == null) rustgen$predicatePlan = plan = NativePlacementPredicate.snapshot(predicate);
		var result = NativePlacementPredicate.tryTest(plan, context, origin);
		if (result != null) ci.setReturnValue(result);
	}
}
