package com.cheter0410.rustgen.mixin;

import com.cheter0410.rustgen.NativeNoise;
import net.minecraft.world.level.levelgen.densityfunction.DensityBuffer;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.synth.NoiseStack;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(targets = {"net.minecraft.world.level.levelgen.synth.NoiseStack$Perlin", "net.minecraft.world.level.levelgen.synth.NoiseStack$SmearedPerlin"})
public abstract class NoiseStackSubMixin {
	@Inject(method = "addToVolume", at = @At("HEAD"), cancellable = true)
	private void wg$addToVolume(DensityBuffer buffer, DensityVolume volume, double xzScale, double yScale, float amplitude, CallbackInfo ci) {
		if (NativeNoise.addToVolume((NoiseStack) (Object) this, buffer, volume, xzScale, yScale, amplitude)) {
			ci.cancel();
		}
	}
}
