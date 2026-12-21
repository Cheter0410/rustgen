package com.cheter0410.rustgen.mixin;

import net.minecraft.world.level.levelgen.Heightmap;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

@Mixin(Heightmap.class)
public interface HeightmapAccess {
	@Invoker("setHeight")
	void wg$setHeight(int x, int z, int height);
}
