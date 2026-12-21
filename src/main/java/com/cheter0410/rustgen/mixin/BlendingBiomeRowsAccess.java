package com.cheter0410.rustgen.mixin;

import java.util.List;
import net.minecraft.core.Holder;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.levelgen.blending.BlendingData;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(BlendingData.class)
public interface BlendingBiomeRowsAccess {
    @Accessor("biomes")
    List<List<Holder<Biome>>> wg$biomeRows();
}
