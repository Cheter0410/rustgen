package com.cheter0410.rustgen.mixin;

import com.cheter0410.rustgen.NativeDisk;
import net.minecraft.core.BlockPos;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.feature.DiskFeature;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(DiskFeature.class)
abstract class DiskFeatureMixin {
	@Inject(method = "place", at = @At("HEAD"), cancellable = true)
	private void wg$placeDisk(WorldGenLevel level, ChunkGenerator generator, RandomSource random, BlockPos origin,
	                          CallbackInfoReturnable<Boolean> info) {
		int result = NativeDisk.tryPlace((DiskFeature) (Object) this, level, random, origin);
		if (result >= 0) info.setReturnValue(result == 1);
	}
}
