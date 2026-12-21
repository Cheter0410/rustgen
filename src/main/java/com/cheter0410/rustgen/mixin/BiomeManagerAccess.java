package com.cheter0410.rustgen.mixin;

import net.minecraft.world.level.biome.BiomeManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(BiomeManager.class)
public interface BiomeManagerAccess {
	@Accessor("biomeZoomSeed")
	long wg$seed();
}
