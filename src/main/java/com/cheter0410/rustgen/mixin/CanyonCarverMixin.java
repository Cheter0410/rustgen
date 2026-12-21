package com.cheter0410.rustgen.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.cheter0410.rustgen.CarverRuntimeShadow;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.CarverOutput;
import net.minecraft.world.level.levelgen.WorldGenerationContext;
import net.minecraft.world.level.levelgen.carver.CanyonWorldCarver;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(CanyonWorldCarver.class)
abstract class CanyonCarverMixin {
    @Inject(method = "carve", at = @At("HEAD"), cancellable = true)
    private void rustgen$recipe(WorldGenerationContext context, RandomSource random, ChunkPos target,
                                ChunkPos source, CarverOutput dst, CallbackInfoReturnable<Boolean> cir) {
        if (CarverRuntimeShadow.CANYON_RECIPE_ENABLED && CarverRuntimeShadow.tryCanyonRecipe(
                (CanyonWorldCarver) (Object) this, context, random, target, source, dst)) {
            cir.setReturnValue(true);
        }
    }

    @WrapOperation(method = "carve", at = @At(value = "INVOKE", target =
        "Lnet/minecraft/world/level/levelgen/carver/CanyonWorldCarver;doCarve(" +
        "Lnet/minecraft/world/level/levelgen/WorldGenerationContext;Lnet/minecraft/world/level/ChunkPos;JDDDFFF" +
        "IIDLnet/minecraft/world/level/chunk/CarverOutput;)V"))
    private void rustgen$canyon(CanyonWorldCarver self, WorldGenerationContext context, ChunkPos chunk, long seed,
                                 double x, double y, double z, float thickness, float yaw, float pitch, int start,
                                 int distance, double scale, CarverOutput dst, Operation<Void> original) {
        if (!CarverRuntimeShadow.CANYON_ENABLED) {
            original.call(self, context, chunk, seed, x, y, z, thickness, yaw, pitch, start, distance, scale, dst);
            return;
        }
        CarverRuntimeShadow.canyon(dst, chunk, context, self.shape(), seed, x, y, z, thickness, yaw, pitch,
            start, distance, scale, proxy -> original.call(self, context, chunk, seed, x, y, z, thickness,
                yaw, pitch, start, distance, scale, proxy));
    }
}
