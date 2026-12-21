package com.cheter0410.rustgen.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.cheter0410.rustgen.NativeBiomeTemperature;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.biome.Biome;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(Biome.class)
abstract class BiomeTemperatureMixin {
	// Only the calculation on the cache-miss side of Biome.getTemperature changes.
	@WrapOperation(method = "getTemperature", at = @At(value = "INVOKE", target =
		"Lnet/minecraft/world/level/biome/Biome;getHeightAdjustedTemperature(Lnet/minecraft/core/BlockPos;I)F"), require = 0)
	private float wg$surfaceTemperature(Biome biome, BlockPos pos, int seaLevel, Operation<Float> original) {
		float candidate = NativeBiomeTemperature.onCacheMiss(biome, pos, seaLevel);
		if (Float.isNaN(candidate)) return original.call(biome, pos, seaLevel);
		if (NativeBiomeTemperature.verifyMode()) {
			float reference = original.call(biome, pos, seaLevel);
			NativeBiomeTemperature.verify(candidate, reference);
			return reference;
		}
		NativeBiomeTemperature.consumed();
		return candidate;
	}
}
