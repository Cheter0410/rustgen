package com.cheter0410.rustgen;

import net.minecraft.world.level.chunk.ChunkAccess;

/** Only exposes chunks already available in the region's write zone. */
public interface RegionSections {
	ChunkAccess wg$localChunk(int chunkX, int chunkZ);
}
