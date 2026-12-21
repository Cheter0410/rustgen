package com.cheter0410.rustgen.mixin;

import net.minecraft.world.level.levelgen.LegacyRandomSource;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(LegacyRandomSource.LegacyPositionalRandomFactory.class)
public interface LegacyFactoryAccess {
	@Accessor("seed")
	long wg$seed();
}
