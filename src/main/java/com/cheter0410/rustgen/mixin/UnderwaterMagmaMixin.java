package com.cheter0410.rustgen.mixin;

import com.cheter0410.rustgen.NativeUnderwaterMagma;
import net.minecraft.core.BlockPos;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.feature.UnderwaterMagmaFeature;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(UnderwaterMagmaFeature.class)
abstract class UnderwaterMagmaMixin {
	@Inject(method = "place", at = @At("HEAD"), cancellable = true)
	private void wg$placeMagma(WorldGenLevel level, ChunkGenerator generator, RandomSource random, BlockPos origin,
	                           CallbackInfoReturnable<Boolean> info) {
		int result = NativeUnderwaterMagma.tryPlace((UnderwaterMagmaFeature) (Object) this, level, random, origin);
		if (result >= 0) info.setReturnValue(result == 1);
	}
}
