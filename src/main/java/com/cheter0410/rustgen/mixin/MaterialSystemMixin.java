package com.cheter0410.rustgen.mixin;

import com.cheter0410.rustgen.NativeSurface;
import java.util.Set;
import net.minecraft.core.Holder;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeManager;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.levelgen.NoiseChunk;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.WorldGenerationContext;
import net.minecraft.world.level.levelgen.material.MaterialSystem;
import net.minecraft.world.level.levelgen.material.rule.MaterialRule;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(MaterialSystem.class)
abstract class MaterialSystemMixin {
	@Inject(method = "buildSurface", at = @At("HEAD"), cancellable = true)
	private void wg$buildSurfaceHead(
		RandomState randomState, BiomeManager biomeManager, WorldGenerationContext generationContext, ChunkAccess protoChunk,
		NoiseChunk noiseChunk, MaterialRule ruleSource, Set<Holder<Biome>> possibleBiomes, CallbackInfo ci
	) {
		if (NativeSurface.head((MaterialSystem) (Object) this, randomState, biomeManager, generationContext, protoChunk, noiseChunk, ruleSource, possibleBiomes)) {
			ci.cancel();
		}
	}

	@Inject(method = "buildSurface", at = @At("TAIL"))
	private void wg$buildSurfaceTail(
		RandomState randomState, BiomeManager biomeManager, WorldGenerationContext generationContext, ChunkAccess protoChunk,
		NoiseChunk noiseChunk, MaterialRule ruleSource, Set<Holder<Biome>> possibleBiomes, CallbackInfo ci
	) {
		NativeSurface.tail(protoChunk);
	}
}
