package com.cheter0410.rustgen.mixin;

import com.cheter0410.rustgen.NativeHeightRange;
import java.util.function.Consumer;
import net.minecraft.core.BlockPos;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.levelgen.heightproviders.HeightProvider;
import net.minecraft.world.level.levelgen.placement.HeightRangePlacement;
import net.minecraft.world.level.levelgen.placement.PlacementContext;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(HeightRangePlacement.class)
abstract class HeightRangePlacementMixin {
	@Shadow public abstract HeightProvider height();

	@Inject(method = "modify", at = @At("HEAD"), cancellable = true)
	private void wg$modify(PlacementContext context, RandomSource random, BlockPos origin,
			Consumer<BlockPos> downstream, CallbackInfo ci) {
		if (NativeHeightRange.tryModify(height(), context, random, origin, downstream)) ci.cancel();
	}
}
