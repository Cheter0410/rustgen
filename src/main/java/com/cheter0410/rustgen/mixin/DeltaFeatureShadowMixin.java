package com.cheter0410.rustgen.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.google.common.collect.ImmutableList;
import com.cheter0410.rustgen.DeltaShadow;
import com.cheter0410.rustgen.NativeDeltaFeature;
import net.minecraft.core.BlockPos;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.feature.DeltaFeature;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

@Mixin(DeltaFeature.class)
abstract class DeltaFeatureShadowMixin {
    @Shadow @Final private static ImmutableList<Block> CANNOT_REPLACE;
    @WrapMethod(method = "place")
    private boolean rustgen$observe(WorldGenLevel level, ChunkGenerator generator, RandomSource random,
                                     BlockPos origin, Operation<Boolean> original) {
        var feature = (DeltaFeature) (Object) this;
        if (DeltaShadow.enabled()) {
            return DeltaShadow.place(feature, level, generator, random, origin,
                (observedLevel, observedRandom) -> original.call(observedLevel, generator, observedRandom, origin));
        }
        Boolean placed = NativeDeltaFeature.tryPlace(feature, level, generator, random, origin, CANNOT_REPLACE);
        return placed != null ? placed : original.call(level, generator, random, origin);
    }
}
