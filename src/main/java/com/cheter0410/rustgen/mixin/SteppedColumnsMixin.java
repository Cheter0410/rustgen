package com.cheter0410.rustgen.mixin;

import com.cheter0410.rustgen.NativeSteppedColumns;
import net.minecraft.core.BlockPos;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.feature.SteppedColumnClusterFeature;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(SteppedColumnClusterFeature.class)
abstract class SteppedColumnsMixin {
	@Inject(method = "place", at = @At("HEAD"), cancellable = true)
	private void wg$placeSteppedColumns(WorldGenLevel level, ChunkGenerator generator, RandomSource random, BlockPos origin,
	                                   CallbackInfoReturnable<Boolean> info) {
		int result = NativeSteppedColumns.tryPlace((SteppedColumnClusterFeature) (Object) this, level, generator, random, origin);
		if (result >= 0) info.setReturnValue(result == 1);
	}
}
