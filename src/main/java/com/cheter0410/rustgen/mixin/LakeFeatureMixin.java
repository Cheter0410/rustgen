package com.cheter0410.rustgen.mixin;

import com.cheter0410.rustgen.NativeLakeFeature;
import net.minecraft.core.BlockPos;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.feature.LakeFeature;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(LakeFeature.class)
abstract class LakeFeatureMixin {
    @Inject(method = "place", at = @At("HEAD"), cancellable = true)
    private void rustgen$place(WorldGenLevel level, ChunkGenerator generator, RandomSource random, BlockPos origin,
                                CallbackInfoReturnable<Boolean> result) {
        Boolean placed = NativeLakeFeature.tryPlace((LakeFeature) (Object) this, level, random, origin);
        if (placed != null) result.setReturnValue(placed);
    }
}
