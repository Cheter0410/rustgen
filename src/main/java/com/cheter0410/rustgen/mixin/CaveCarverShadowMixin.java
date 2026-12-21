package com.cheter0410.rustgen.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.cheter0410.rustgen.CarverRuntimeShadow;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.CarverOutput;
import net.minecraft.world.level.levelgen.WorldGenerationContext;
import net.minecraft.world.level.levelgen.carver.CaveWorldCarver;
import net.minecraft.world.level.levelgen.carver.WorldCarver;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(CaveWorldCarver.class)
abstract class CaveCarverShadowMixin {
    @Inject(method = "carve", at = @At("HEAD"), cancellable = true)
    private void rustgen$recipe(WorldGenerationContext context, RandomSource random, ChunkPos target,
                                ChunkPos source, CarverOutput dst, CallbackInfoReturnable<Boolean> cir) {
        if (CarverRuntimeShadow.RECIPE_ENABLED && CarverRuntimeShadow.tryRecipe(
                (CaveWorldCarver) (Object) this, context, random, target, source, dst)) {
            cir.setReturnValue(true);
        }
    }

    @WrapOperation(method = "carve", at = @At(value = "INVOKE", target =
        "Lnet/minecraft/world/level/levelgen/carver/CaveWorldCarver;createRoom(" +
        "Lnet/minecraft/world/level/ChunkPos;DDDFDLnet/minecraft/world/level/chunk/CarverOutput;" +
        "Lnet/minecraft/world/level/levelgen/carver/WorldCarver$CarveSkipChecker;)V"))
    private void rustgen$room(CaveWorldCarver self, ChunkPos chunk, double x, double y, double z,
                              float thickness, double vertical, CarverOutput dst, WorldCarver.CarveSkipChecker predicate,
                              Operation<Void> original, @Local(index = 21) double floor) {
        if (!CarverRuntimeShadow.ROOM_ENABLED) {
            original.call(self, chunk, x, y, z, thickness, vertical, dst, predicate);
            return;
        }
        CarverRuntimeShadow.room(dst, chunk, x, y, z, thickness, vertical, floor,
            proxy -> original.call(self, chunk, x, y, z, thickness, vertical, proxy, predicate));
    }

    @WrapOperation(method = "carve", at = @At(value = "INVOKE", target =
        "Lnet/minecraft/world/level/levelgen/carver/CaveWorldCarver;createTunnel(" +
        "Lnet/minecraft/world/level/ChunkPos;JDDDDDFFFIIDLnet/minecraft/world/level/chunk/CarverOutput;" +
        "Lnet/minecraft/world/level/levelgen/carver/WorldCarver$CarveSkipChecker;)V"))
    private void rustgen$observe(CaveWorldCarver self, ChunkPos chunk, long seed,
                                 double x, double y, double z, double hr, double vr,
                                 float thickness, float yaw, float pitch, int step, int distance, double scale,
                                 CarverOutput dst, WorldCarver.CarveSkipChecker predicate, Operation<Void> original,
                                 @Local(index = 21) double floor) {
        if (!CarverRuntimeShadow.ENABLED) {
            original.call(self, chunk, seed, x, y, z, hr, vr, thickness, yaw, pitch, step, distance, scale, dst, predicate);
            return;
        }
        CarverRuntimeShadow.cave(dst, chunk, seed, x, y, z, hr, vr, thickness, yaw, pitch, step, distance,
            scale, floor, proxy -> original.call(self, chunk, seed, x, y, z, hr, vr, thickness, yaw, pitch,
                step, distance, scale, proxy, predicate));
    }
}
