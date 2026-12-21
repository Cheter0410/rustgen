package com.cheter0410.rustgen.mixin;

import java.util.Map;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.levelgen.Heightmap;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(ChunkAccess.class)
public interface ChunkAccessAccess {
	@Accessor("heightmaps")
	Map<Heightmap.Types, Heightmap> wg$heightmaps();
}
