package com.cheter0410.rustgen.mixin;

import java.lang.foreign.MemorySegment;

import com.cheter0410.rustgen.NativeNoise;
import net.minecraft.world.level.levelgen.densityfunction.DensityBuffer;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.synth.NoiseStack;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Base NoiseStack: holds the native handle and routes addToVolume (the Perlin / SmearedPerlin subclasses override
 * addToVolume with the same body and are covered by {@link NoiseStackSubMixin}). */
@Mixin(NoiseStack.class)
public abstract class NoiseStackMixin implements NativeNoise.Handle {
	@Unique
	private volatile MemorySegment wg$handle;

	@Override
	public MemorySegment wg$noiseHandle() {
		return this.wg$handle;
	}

	@Override
	public void wg$setNoiseHandle(MemorySegment handle) {
		this.wg$handle = handle;
	}

	@Inject(method = "addToVolume", at = @At("HEAD"), cancellable = true)
	private void wg$addToVolume(DensityBuffer buffer, DensityVolume volume, double xzScale, double yScale, float amplitude, CallbackInfo ci) {
		if (NativeNoise.addToVolume((NoiseStack) (Object) this, buffer, volume, xzScale, yScale, amplitude)) {
			ci.cancel();
		}
	}
}
