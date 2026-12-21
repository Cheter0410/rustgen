package com.cheter0410.rustgen.mixin;

import net.minecraft.world.level.levelgen.XoroshiroRandomSource;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(XoroshiroRandomSource.XoroshiroPositionalRandomFactory.class)
public interface XoroshiroFactoryAccess {
	@Accessor("seedLo")
	long wg$seedLo();

	@Accessor("seedHi")
	long wg$seedHi();
}
