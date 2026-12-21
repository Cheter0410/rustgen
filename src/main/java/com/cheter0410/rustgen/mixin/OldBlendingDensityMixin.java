package com.cheter0410.rustgen.mixin;

import com.cheter0410.rustgen.NativeOldBlendingDensity;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.levelgen.blending.BlendingData;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(BlendingData.class)
abstract class OldBlendingDensityMixin {
    @Shadow @Final private LevelHeightAccessor areaWithOldGeneration;

    @Shadow private static boolean isGround(ChunkAccess chunk, BlockPos pos) {
        throw new AssertionError();
    }

    @Inject(method = "getDensityColumn", at = @At("HEAD"), cancellable = true, require = 0)
    private void rustgen$oldDensity(ChunkAccess chunk, int x, int z, int surface, CallbackInfoReturnable<float[]> ci) {
        var values = NativeOldBlendingDensity.sample(chunk, areaWithOldGeneration, x, z, surface,
            pos -> isGround(chunk, pos));
        if (values != null) ci.setReturnValue(values);
    }
}
