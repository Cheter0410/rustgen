package com.cheter0410.rustgen.mixin;

import com.cheter0410.rustgen.NativeOffsetPlacement;
import java.util.function.Consumer;
import net.minecraft.core.BlockPos;
import net.minecraft.util.RandomSource;
import net.minecraft.util.valueproviders.IntProvider;
import net.minecraft.world.level.levelgen.placement.OffsetPlacement;
import net.minecraft.world.level.levelgen.placement.PlacementContext;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(OffsetPlacement.class)
abstract class OffsetPlacementMixin {
	@Shadow public abstract IntProvider x();
	@Shadow public abstract IntProvider y();
	@Shadow public abstract IntProvider z();

	@Inject(method = "modify", at = @At("HEAD"), cancellable = true)
	private void wg$modify(PlacementContext context, RandomSource random, BlockPos origin,
			Consumer<BlockPos> downstream, CallbackInfo ci) {
		if (NativeOffsetPlacement.tryPlace(x(), y(), z(), random, origin, downstream)) ci.cancel();
	}
}
