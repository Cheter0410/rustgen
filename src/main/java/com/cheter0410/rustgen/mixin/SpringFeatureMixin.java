package com.cheter0410.rustgen.mixin;

import com.cheter0410.rustgen.NativeSpring;
import net.minecraft.core.BlockPos;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.feature.SpringFeature;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(SpringFeature.class)
abstract class SpringFeatureMixin {
	@Inject(method = "place", at = @At("HEAD"), cancellable = true)
	private void wg$placeSpring(WorldGenLevel level, ChunkGenerator generator, RandomSource random, BlockPos origin,
	                            CallbackInfoReturnable<Boolean> info) {
		int result = NativeSpring.tryPlace((SpringFeature) (Object) this, level, origin);
		if (result >= 0) info.setReturnValue(result == 1);
	}
}
