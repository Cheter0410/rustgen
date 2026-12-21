package com.cheter0410.rustgen.mixin;

import com.cheter0410.rustgen.NativeOldBiome;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.core.Holder;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.levelgen.blending.Blender;
import net.minecraft.world.level.levelgen.blending.BlendingData;
import net.minecraft.world.level.levelgen.synth.Noise;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(Blender.class)
abstract class OldBiomeMixin {
    @Shadow @Final private static Noise SHIFT_NOISE;
    @Shadow @Final private static int HEIGHT_BLENDING_RANGE_CELLS;
    @Shadow @Final private Long2ObjectOpenHashMap<BlendingData> heightAndBiomeBlendingData;

    @Inject(method = "blendBiome", at = @At("HEAD"), cancellable = true, require = 0)
    private void rustgen$oldBiome(int x, int y, int z, CallbackInfoReturnable<Holder<Biome>> ci) {
        var result = NativeOldBiome.select(heightAndBiomeBlendingData, SHIFT_NOISE, HEIGHT_BLENDING_RANGE_CELLS, x, y, z);
        if (result != null) ci.setReturnValue(result.biome());
    }
}
