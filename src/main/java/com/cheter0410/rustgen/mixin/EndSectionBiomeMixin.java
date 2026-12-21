package com.cheter0410.rustgen.mixin;

import com.cheter0410.rustgen.NativeEndSectionBiome;
import java.util.List;
import net.minecraft.core.Holder;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeResolver;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.biome.TheEndBiomeSource;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(TheEndBiomeSource.class)
abstract class EndSectionBiomeMixin {
    @Shadow @Final private Holder<Biome> end;
    @Shadow @Final private Holder<Biome> highlands;
    @Shadow @Final private Holder<Biome> midlands;
    @Shadow @Final private Holder<Biome> islands;
    @Shadow @Final private Holder<Biome> barrens;

    @Inject(method = "createResolver", at = @At("RETURN"), cancellable = true)
    private void wg$endSections(Climate.Sampler sampler, CallbackInfoReturnable<BiomeResolver> callback) {
        if (!NativeEndSectionBiome.enabled() || !TheEndBiomeSource.class.equals(getClass())) return;
        var original = callback.getReturnValue();
        var resolved = NativeEndSectionBiome.wrap(original, sampler, List.of(end, highlands, midlands, islands, barrens));
        if (resolved != original) callback.setReturnValue(resolved);
    }
}
