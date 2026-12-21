package com.cheter0410.rustgen.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.cheter0410.rustgen.NativeOldChunkDistance;
import java.util.Map;
import net.minecraft.core.CompositeDirection.Direction8;
import net.minecraft.world.level.levelgen.blending.Blender;
import net.minecraft.world.level.levelgen.blending.Blender.DistanceGetter;
import net.minecraft.world.level.levelgen.blending.BlendingData;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(Blender.class)
abstract class OldChunkDistanceMixin {
    @WrapOperation(method = "createAroundOldChunksCarvingMaskFilter", at = @At(value = "INVOKE", target =
        "Lnet/minecraft/world/level/levelgen/blending/Blender;makeOldChunkDistanceGetter(" +
        "Lnet/minecraft/world/level/levelgen/blending/BlendingData;Ljava/util/Map;)" +
        "Lnet/minecraft/world/level/levelgen/blending/Blender$DistanceGetter;"), require = 0)
    private static DistanceGetter rustgen$distance(BlendingData center, Map<Direction8, BlendingData> neighbors,
                                                    Operation<DistanceGetter> original) {
        var replacement = NativeOldChunkDistance.create(center, neighbors);
        return replacement == null ? original.call(center, neighbors) : replacement;
    }
}
