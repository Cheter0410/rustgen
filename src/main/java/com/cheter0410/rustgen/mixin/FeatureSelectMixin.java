package com.cheter0410.rustgen.mixin;

import com.cheter0410.rustgen.NativeFeatureSelect;
import net.minecraft.core.BlockPos;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.feature.Feature;
import net.minecraft.world.level.levelgen.feature.RandomBooleanSelectorFeature;
import net.minecraft.world.level.levelgen.feature.RandomSelectorFeature;
import net.minecraft.world.level.levelgen.feature.SimpleRandomSelectorFeature;
import net.minecraft.world.level.levelgen.feature.WeightedRandomSelectorFeature;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin({RandomSelectorFeature.class, WeightedRandomSelectorFeature.class, SimpleRandomSelectorFeature.class,
    RandomBooleanSelectorFeature.class})
abstract class FeatureSelectMixin {
    @Inject(method = "place", at = @At("HEAD"), cancellable = true)
    private void rustgen$select(WorldGenLevel level, ChunkGenerator generator, RandomSource random, BlockPos origin,
                                  CallbackInfoReturnable<Boolean> result) {
        Boolean placed = NativeFeatureSelect.tryPlace((Feature) (Object) this, level, generator, random, origin);
        if (placed != null) result.setReturnValue(placed);
    }
}
