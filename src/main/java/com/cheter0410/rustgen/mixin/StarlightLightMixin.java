package com.cheter0410.rustgen.mixin;

import com.cheter0410.rustgen.NativeStarlight;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LightChunkGetter;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Initial lighting of new chunks under ScalableLux/Starlight; only applied when that mod is present. */
@Pseudo
@Mixin(targets = "ca.spottedleaf.starlight.common.light.StarLightEngine", remap = false)
abstract class StarlightLightMixin {
    @Inject(method = "light(Lnet/minecraft/world/level/chunk/LightChunkGetter;Lnet/minecraft/world/level/chunk/ChunkAccess;[Ljava/lang/Boolean;)V",
        at = @At("HEAD"), cancellable = true, require = 0)
    private void rustgen$light(LightChunkGetter lightAccess, ChunkAccess chunk, Boolean[] emptySections, CallbackInfo ci) {
        if (NativeStarlight.light(this, lightAccess, chunk, emptySections)) ci.cancel();
    }
}
