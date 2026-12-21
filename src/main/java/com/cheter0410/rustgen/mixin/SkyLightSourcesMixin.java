package com.cheter0410.rustgen.mixin;

import com.cheter0410.rustgen.NativeSkyLightSources;
import net.minecraft.util.BitStorage;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.lighting.ChunkSkyLightSources;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ChunkSkyLightSources.class)
abstract class SkyLightSourcesMixin {
    @Shadow @Final private BitStorage heightmap;
    @Shadow @Final private int minY;
    @Shadow private static boolean isEdgeOccluded(BlockState above, BlockState below) {
        throw new AssertionError("Original light occlusion operation was not transformed");
    }

    @Inject(method = "fillFrom", at = @At("HEAD"), cancellable = true)
    private void rustgen$fill(ChunkAccess chunk, CallbackInfo ci) {
        if (NativeSkyLightSources.fill((ChunkSkyLightSources)(Object)this, chunk, heightmap, minY,
            SkyLightSourcesMixin::isEdgeOccluded)) ci.cancel();
    }
    @Inject(method = "fillFrom", at = @At("RETURN"))
    private void rustgen$verify(ChunkAccess chunk, CallbackInfo ci) {
        NativeSkyLightSources.verify((ChunkSkyLightSources)(Object)this, heightmap, minY);
    }
}
