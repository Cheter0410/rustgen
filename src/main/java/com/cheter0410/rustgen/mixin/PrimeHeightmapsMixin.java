package com.cheter0410.rustgen.mixin;

import com.cheter0410.rustgen.NativePrimeHeightmaps;
import java.util.Set;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.levelgen.Heightmap;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(Heightmap.class)
abstract class PrimeHeightmapsMixin {
    @Inject(method = "primeHeightmaps", at = @At("HEAD"), cancellable = true)
    private static void wg$prime(ChunkAccess chunk, Set<Heightmap.Types> types, CallbackInfo ci) {
        if (NativePrimeHeightmaps.prime(chunk, types)) ci.cancel();
    }

    @Inject(method = "primeHeightmaps", at = @At("RETURN"))
    private static void wg$verify(ChunkAccess chunk, Set<Heightmap.Types> types, CallbackInfo ci) {
        NativePrimeHeightmaps.verifyAfter(chunk);
    }
}
