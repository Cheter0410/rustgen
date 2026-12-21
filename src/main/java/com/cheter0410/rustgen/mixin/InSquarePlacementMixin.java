package com.cheter0410.rustgen.mixin;

import com.cheter0410.rustgen.NativeInSquarePlacement;
import java.util.function.Consumer;
import net.minecraft.core.BlockPos;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.levelgen.placement.InSquarePlacement;
import net.minecraft.world.level.levelgen.placement.PlacementContext;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(InSquarePlacement.class)
abstract class InSquarePlacementMixin {
	@Inject(method = "modify", at = @At("HEAD"), cancellable = true)
	private void wg$modify(PlacementContext context, RandomSource random, BlockPos origin,
			Consumer<BlockPos> downstream, CallbackInfo ci) {
		if (((Object) this).getClass() == InSquarePlacement.class && NativeInSquarePlacement.tryPlace(random, origin, downstream)) ci.cancel();
	}
}
