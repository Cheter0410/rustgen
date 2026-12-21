package com.cheter0410.rustgen.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.cheter0410.rustgen.NativeCarverSeed;
import com.cheter0410.rustgen.NativeCarverStart;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.WorldgenRandom;
import net.minecraft.world.level.levelgen.carver.WorldCarver;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(NoiseBasedChunkGenerator.class)
abstract class CarverSourceSeedMixin {
    @WrapOperation(method = "generateCarvers", at = @At(value = "INVOKE", target =
        "Lnet/minecraft/world/level/levelgen/WorldgenRandom;setLargeFeatureSeed(JII)V"))
    private void rustgen$seed(WorldgenRandom rng, long world, int x, int z, Operation<Void> original) {
        if (!NativeCarverSeed.tryOwnedSeed(rng, world, x, z)) original.call(rng, world, x, z);
    }

    @WrapOperation(method = "generateCarvers", at = @At(value = "INVOKE", target =
        "Lnet/minecraft/world/level/levelgen/carver/WorldCarver;isStartChunk(Lnet/minecraft/util/RandomSource;)Z"), require = 0)
    private boolean rustgen$start(WorldCarver carver, RandomSource random, Operation<Boolean> original) {
        int result = NativeCarverStart.decide(carver, random);
        return result < 0 ? original.call(carver, random) : result != 0;
    }
}
