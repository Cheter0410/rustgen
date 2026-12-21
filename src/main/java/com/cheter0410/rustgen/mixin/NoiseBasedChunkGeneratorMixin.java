package com.cheter0410.rustgen.mixin;

import com.cheter0410.rustgen.NativeFill;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseChunk;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(NoiseBasedChunkGenerator.class)
abstract class NoiseBasedChunkGeneratorMixin {
	@Inject(method = "doFill", at = @At("HEAD"), cancellable = true)
	private void wg$doFillHead(NoiseChunk noiseChunk, ChunkAccess chunk, CallbackInfo ci) {
		if (NativeFill.head((NoiseBasedChunkGenerator) (Object) this, noiseChunk, chunk)) {
			ci.cancel();
		}
	}

	@Inject(method = "doFill", at = @At("TAIL"))
	private void wg$doFillTail(NoiseChunk noiseChunk, ChunkAccess chunk, CallbackInfo ci) {
		NativeFill.tail(chunk);
	}
}
