package com.cheter0410.rustgen.mixin;

import net.minecraft.world.level.chunk.LevelChunkSection;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(LevelChunkSection.class)
public interface SectionCountAccess {
	@Accessor("nonEmptyBlockCount") short wg$nonEmptyBlockCount();
	@Accessor("nonEmptyBlockCount") void wg$nonEmptyBlockCount(short value);
	@Accessor("fluidCount") short wg$fluidCount();
	@Accessor("fluidCount") void wg$fluidCount(short value);
	@Accessor("tickingBlockCount") short wg$tickingBlockCount();
	@Accessor("tickingBlockCount") void wg$tickingBlockCount(short value);
	@Accessor("tickingFluidCount") short wg$tickingFluidCount();
	@Accessor("tickingFluidCount") void wg$tickingFluidCount(short value);
}
