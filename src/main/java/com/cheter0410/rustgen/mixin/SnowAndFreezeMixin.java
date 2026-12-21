package com.cheter0410.rustgen.mixin;

import com.cheter0410.rustgen.NativeSnowAndFreeze;
import net.minecraft.core.BlockPos;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.feature.SnowAndFreezeFeature;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(SnowAndFreezeFeature.class)
abstract class SnowAndFreezeMixin {
	@Inject(method = "place", at = @At("HEAD"), cancellable = true)
	private void wg$placeSnowAndFreeze(WorldGenLevel level, ChunkGenerator generator, RandomSource random, BlockPos origin,
	                                  CallbackInfoReturnable<Boolean> info) {
		if (NativeSnowAndFreeze.tryPlace(level, origin)) info.setReturnValue(true);
	}
}
