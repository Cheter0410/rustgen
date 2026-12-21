package com.cheter0410.rustgen.mixin;

import com.cheter0410.rustgen.NativePlacementGates;
import java.util.function.Consumer;
import net.minecraft.core.BlockPos;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.placement.HeightmapPlacement;
import net.minecraft.world.level.levelgen.placement.PlacementContext;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(HeightmapPlacement.class)
abstract class HeightmapPlacementMixin {
	@Shadow public abstract Heightmap.Types heightmap();

	@Inject(method = "modify", at = @At("HEAD"), cancellable = true)
	private void wg$modify(PlacementContext context, RandomSource random, BlockPos origin,
			Consumer<BlockPos> downstream, CallbackInfo ci) {
		if (NativePlacementGates.enabled()) {
			NativePlacementGates.height(context, origin, heightmap(), downstream);
			ci.cancel();
		}
	}
}
