package com.cheter0410.rustgen.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.cheter0410.rustgen.NativeAquiferPreliminary;
import net.minecraft.world.level.levelgen.Aquifer;
import net.minecraft.world.level.levelgen.densityfunction.DensitySampler;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.densityfunction.ScopedDensityBuffer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(Aquifer.NoiseBasedAquifer.class)
abstract class NoiseBasedAquiferPreliminaryMixin {
	@WrapOperation(method = "maxSurfaceLevel", at = @At(value = "INVOKE",
		target = "Lnet/minecraft/world/level/levelgen/densityfunction/DensitySampler$Bound;sampleVolume(Lnet/minecraft/world/level/levelgen/densityfunction/DensityVolume;)Lnet/minecraft/world/level/levelgen/densityfunction/ScopedDensityBuffer;"))
	private ScopedDensityBuffer wg$constructorSurface(DensitySampler.Bound bound, DensityVolume volume, Operation<ScopedDensityBuffer> original) {
		if (!NativeAquiferPreliminary.enabled()) {
			return original.call(bound, volume);
		}
		return NativeAquiferPreliminary.sampleVolume(bound, volume, () -> original.call(bound, volume));
	}
}
