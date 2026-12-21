package com.cheter0410.rustgen;

import com.cheter0410.rustgen.mixin.HeightmapAccess;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import net.minecraft.world.level.levelgen.Heightmap;

final class HeightmapAccessBridge {
	private HeightmapAccessBridge() {
	}

	/** Write heightmap {@code k} of the native output into {@code hm} (only the columns that changed). */
	static void set(Heightmap hm, MemorySegment values, int k) {
		HeightmapAccess access = (HeightmapAccess) hm;
		for (int z = 0; z < 16; z++) {
			for (int x = 0; x < 16; x++) {
				int v = values.getAtIndex(ValueLayout.JAVA_INT, k * 256L + x + z * 16);
				if (hm.getFirstAvailable(x, z) != v) {
					access.wg$setHeight(x, z, v);
				}
			}
		}
	}
}
