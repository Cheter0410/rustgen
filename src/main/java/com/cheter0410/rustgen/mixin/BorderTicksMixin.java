package com.cheter0410.rustgen.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.cheter0410.rustgen.NativeBorderTicks;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.levelgen.blending.Blender;
import net.minecraft.world.level.levelgen.blending.BlendingData;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(Blender.class)
abstract class BorderTicksMixin {
    @WrapOperation(method = "generateBorderTicks", at = @At(value = "INVOKE", target =
        "Lnet/minecraft/world/level/chunk/ChunkAccess;getBlendingData()Lnet/minecraft/world/level/levelgen/blending/BlendingData;"), require = 0)
    private static BlendingData rustgen$borderTicks(ChunkAccess chunk, Operation<BlendingData> original,
            @Local(argsOnly = true) WorldGenRegion world, @Local ChunkPos pos,
            @Local BlockPos.MutableBlockPos sample, @Local BlockPos origin) {
        var data = original.call(chunk);
        // The original branch returns early when data is null. Do so only
        // after Rust completed the entire scan with the original locals.
        return data != null && NativeBorderTicks.scan(world, chunk, pos, sample, origin, data) ? null : data;
    }
}
