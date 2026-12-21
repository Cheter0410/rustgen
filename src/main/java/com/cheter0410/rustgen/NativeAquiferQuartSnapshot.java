package com.cheter0410.rustgen;

import com.cheter0410.rustgen.mixin.NoiseBasedAquiferAccess;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.util.concurrent.atomic.AtomicLong;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.levelgen.NoiseChunk;

/** Read-only handoff of one pristine stock constructor's existing quart heights. */
final class NativeAquiferQuartSnapshot {
	private static final int LIMIT = 1024;
	private static final MethodHandle FILL = Boolean.getBoolean("rustgen.aquiferQuartSnapshot")
		&& System.getenv("RUSTGEN_RECORD") == null ? lookup() : null;
	static final boolean TRACE = Boolean.getBoolean("rustgen.aquiferQuartSnapshotTrace");
	static final AtomicLong BOUND = new AtomicLong(), COPIED = new AtomicLong(), HITS = new AtomicLong(), PEEKS_AVOIDED = new AtomicLong();
	static final AtomicLong WARM = new AtomicLong(), NOT_RECTANGLE = new AtomicLong(), JAVA_HOPS = new AtomicLong();

	private NativeAquiferQuartSnapshot() {}

	private static MethodHandle lookup() {
		try {
			var symbols = Native.optionalSymbols();
			if (symbols == null) return null;
			return symbols.find("wg_fill_aquifer_quart_snapshot_v1").map(p -> Linker.nativeLinker().downcallHandle(p,
				FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS,
					ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.ADDRESS,
					ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.ADDRESS)))
				.orElse(null);
		} catch (Exception | LinkageError unavailable) {
			return null;
		}
	}

	static final class Worker {
		private MemorySegment values = MemorySegment.NULL, counts = MemorySegment.NULL;
		private int size;

		int prepare(Arena arena, NoiseChunk noiseChunk, NoiseBasedAquiferAccess aquifer, boolean rawTop) {
			// Require the already qualified stock, no-Blender point graph as well as the exact NoiseChunk.
			if (FILL == null || !rawTop || noiseChunk.getClass() != NoiseChunk.class || noiseChunk.aquifer() != aquifer
				|| !StockFeatureScope.verified()) return 0;
			if (!NativeAquiferColdCells.pristine(aquifer)) {
				if (TRACE) WARM.incrementAndGet();
				return 0;
			}
			var map = aquifer.wg$surfaceLevelCache();
			long nx = 4L * aquifer.wg$gridSizeX() - 1, nz = 4L * aquifer.wg$gridSizeZ() - 1;
			long minX = 16L * aquifer.wg$minGridX(), minZ = 16L * aquifer.wg$minGridZ();
			// Original maxSurfaceLevel ends at last grid origin +9 inclusive; quart quantization makes that +8.
			if (map.getClass() != Long2IntOpenHashMap.class || nx < 1 || nx > LIMIT || nz < 1 || nz > LIMIT || nx * nz > LIMIT
				|| minX < Integer.MIN_VALUE || minZ < Integer.MIN_VALUE
				|| minX + 4 * (nx - 1) > Integer.MAX_VALUE || minZ + 4 * (nz - 1) > Integer.MAX_VALUE
				|| nx * nz != map.size()) return reject();
			if (this.values.address() == 0) {
				this.values = arena.allocate(ValueLayout.JAVA_INT, LIMIT);
				if (TRACE) this.counts = arena.allocate(ValueLayout.JAVA_LONG, 2);
			}
			int offset = 0, missing = map.defaultReturnValue();
			for (int z = 0; z < nz; ++z) {
				for (int x = 0; x < nx; ++x) {
					long key = ChunkPos.pack((int) minX + x * 4, (int) minZ + z * 4);
					int value = map.get(key);
					if (value == missing && !map.containsKey(key)) return reject();
					this.values.setAtIndex(ValueLayout.JAVA_INT, offset++, value);
				}
			}
			// No callback, sampler, cache insertion, RNG, or other world access during export.
			this.size = offset;
			if (TRACE) {
				BOUND.incrementAndGet();
				COPIED.addAndGet(offset);
			}
			return offset;
		}

		private static int reject() {
			if (TRACE) NOT_RECTANGLE.incrementAndGet();
			return 0;
		}

		int fill(MemorySegment input, MemorySegment scalars, MemorySegment top, MemorySegment exclusion,
				boolean verify, MemorySegment noiseCounts, MemorySegment topCount, MemorySegment exclusionCounts) throws Throwable {
			int result = (int) FILL.invokeExact(input, scalars, top, exclusion, verify ? 1 : 0,
				noiseCounts, topCount, exclusionCounts, this.values, this.size, this.counts);
			if (TRACE) {
				HITS.addAndGet(this.counts.getAtIndex(ValueLayout.JAVA_LONG, 0));
				PEEKS_AVOIDED.addAndGet(this.counts.getAtIndex(ValueLayout.JAVA_LONG, 1));
			}
			return result;
		}
	}
}
