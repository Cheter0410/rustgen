package com.cheter0410.rustgen.mixin;

import com.cheter0410.rustgen.NativeSingleBlockPillar;
import net.minecraft.core.BlockPos;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.feature.SingleBlockPillarFeature;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(SingleBlockPillarFeature.class)
abstract class SingleBlockPillarMixin {
	@Inject(method = "place", at = @At("HEAD"), cancellable = true)
	private void wg$placePillar(WorldGenLevel level, ChunkGenerator generator, RandomSource random, BlockPos origin,
	                            CallbackInfoReturnable<Boolean> info) {
		int result = NativeSingleBlockPillar.tryPlace((SingleBlockPillarFeature) (Object) this, level, generator, random, origin);
		if (result >= 0) info.setReturnValue(result == 1);
	}
}
