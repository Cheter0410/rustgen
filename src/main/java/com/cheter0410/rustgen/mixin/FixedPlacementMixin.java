package com.cheter0410.rustgen.mixin;

import com.cheter0410.rustgen.NativeFixedPlacement;
import java.util.List;
import java.util.function.Consumer;
import net.minecraft.core.BlockPos;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.levelgen.placement.FixedPlacement;
import net.minecraft.world.level.levelgen.placement.PlacementContext;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(FixedPlacement.class)
abstract class FixedPlacementMixin {
	@Shadow @Final private List<BlockPos> positions;
	@Unique private volatile NativeFixedPlacement.Plan rustgen$fixedPlan;

	@Inject(method = "modify", at = @At("HEAD"), cancellable = true)
	private void rustgen$fixed(PlacementContext context, RandomSource random, BlockPos origin,
			Consumer<BlockPos> emit, CallbackInfo ci) {
		if (!NativeFixedPlacement.enabled()) return;
		var plan = rustgen$fixedPlan;
		if (plan == null) rustgen$fixedPlan = plan = NativeFixedPlacement.snapshot(positions);
		if (NativeFixedPlacement.tryModify(plan, origin, emit)) ci.cancel();
	}
}
