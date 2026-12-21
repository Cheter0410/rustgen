package com.cheter0410.rustgen.mixin;

import com.cheter0410.rustgen.NativeCarverMaterial;
import java.util.function.Function;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.chunk.CarvingMask;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.levelgen.Aquifer;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseChunk;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.WorldGenerationContext;
import net.minecraft.world.level.levelgen.material.rule.MaterialRule;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(NoiseBasedChunkGenerator.class)
abstract class CarverMaterialSpanMixin {
	@Inject(method = "lambda$applyCarvingMask$0", at = @At("HEAD"), cancellable = true)
	private static void rustgen$materialSpan(ChunkPos pos, CarvingMask.Filter filter, BlockPos.MutableBlockPos blockPos,
		ChunkAccess chunk, Aquifer aquifer, BlockPos.MutableBlockPos belowPos, RandomState state, MaterialRule rule,
		WorldGenerationContext context, Function<BlockPos, Holder<Biome>> biomes, NoiseChunk noise, int localX,
		int localZ, int low, int high, CallbackInfo ci) {
		if (NativeCarverMaterial.apply(pos, filter, blockPos, chunk, aquifer, belowPos, state, rule, context,
				biomes, noise, localX, localZ, low, high)) {
			ci.cancel();
		}
	}
}
