package com.cheter0410.rustgen.mixin;

import com.llamalad7.mixinextras.sugar.Local;
import com.cheter0410.rustgen.NativeCarverNeighbors;
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.BiomeGenerationSettings;
import net.minecraft.world.level.biome.BiomeResolver;
import net.minecraft.world.level.chunk.CarvingMask;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.WorldGenerationContext;
import net.minecraft.world.level.levelgen.WorldgenRandom;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Constant;
import org.spongepowered.asm.mixin.injection.ModifyConstant;
import org.spongepowered.asm.mixin.injection.Slice;

@Mixin(NoiseBasedChunkGenerator.class)
abstract class CarverNeighborsMixin {
    @Shadow private BiomeGenerationSettings getBiomeGenerationSettingsForCarver(BiomeResolver resolver, ChunkPos pos) {
        throw new AssertionError();
    }

    @ModifyConstant(method = "generateCarvers", constant = @Constant(intValue = -8, ordinal = 0),
        slice = @Slice(
            from = @At(value = "INVOKE", target = "Lnet/minecraft/world/level/chunk/CarvingMask;<init>(II)V",
                shift = At.Shift.AFTER),
            to = @At(value = "INVOKE", target = "Lnet/minecraft/world/level/chunk/CarvingMask;isEmpty()Z")),
        require = 0)
    private int rustgen$visitStockNeighbors(int firstX,
            @Local(argsOnly = true) ChunkAccess chunk, @Local(argsOnly = true) RandomState state,
            @Local(argsOnly = true) WorldGenRegion region, @Local BiomeResolver resolver,
            @Local WorldgenRandom rng, @Local ChunkPos target,
            @Local WorldGenerationContext context, @Local CarvingMask mask) {
        // When the replacement succeeds it has completed the exact neighbor
        // loop; leave the game's original mask check, profiler and apply intact.
        return NativeCarverNeighbors.scan(chunk, state, region, rng, target, context, mask,
            pos -> getBiomeGenerationSettingsForCarver(resolver, pos)) ? 9 : firstX;
    }
}
