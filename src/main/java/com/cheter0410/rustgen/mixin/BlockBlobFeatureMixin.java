package com.cheter0410.rustgen.mixin;

import com.cheter0410.rustgen.NativeBlockBlob;
import net.minecraft.core.BlockPos;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.feature.BlockBlobFeature;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(BlockBlobFeature.class)
abstract class BlockBlobFeatureMixin {
	@Inject(method = "place", at = @At("HEAD"), cancellable = true)
	private void wg$placeBlockBlob(WorldGenLevel level, ChunkGenerator generator, RandomSource random, BlockPos origin,
	                               CallbackInfoReturnable<Boolean> info) {
		int result = NativeBlockBlob.tryPlace((BlockBlobFeature) (Object) this, level, random, origin);
		if (result >= 0) info.setReturnValue(result == 1);
	}
}
