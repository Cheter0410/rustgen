package com.cheter0410.rustgen;

import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.invoke.MethodHandle;
import java.util.concurrent.atomic.LongAdder;
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.world.level.LevelAccessor;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import org.jspecify.annotations.Nullable;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_INT;

/** Reduction only: Java retains the clipped columns, actual height reads, cache and move. */
public final class NativeStructureGroundHeight {
	private static final boolean ENABLED = Boolean.getBoolean("rustgen.structureGroundHeight");
	private static final boolean WITNESS = Boolean.getBoolean("rustgen.structureGroundHeightWitness");
	private static final int MAX_SIDE = 64;
	public static final int AVERAGE = 0;
	public static final int LOWEST = 1;
	static final LongAdder NATIVE_BATCHES = new LongAdder();
	static final LongAdder NATIVE_HEIGHTS = new LongAdder();
	static final LongAdder VERIFIED_MOVES = new LongAdder();
	static final LongAdder MISMATCHES = new LongAdder();

	private NativeStructureGroundHeight() { }

	private static final class Binding {
		static final @Nullable MethodHandle REDUCE = bind();
		private static @Nullable MethodHandle bind() {
			try {
				var lib = Native.optionalSymbols();
				if (lib == null) return null;
				return lib.find("wg_structure_ground_height_v1").map(symbol -> Linker.nativeLinker().downcallHandle(
					symbol, FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_INT, ADDRESS, JAVA_INT),
					Linker.Option.critical(true))).orElse(null);
			} catch (Exception | LinkageError failure) {
				Rustgen.warnOnce("native structure ground height unavailable: " + failure);
				return null;
			}
		}
	}

	public static boolean direct() {
		return ENABLED && NativeSurface.MODE == NativeSurface.Mode.NATIVE && Binding.REDUCE != null;
	}

	public static boolean verify() {
		return ENABLED && NativeSurface.MODE == NativeSurface.Mode.VERIFY && Binding.REDUCE != null;
	}

	public static @Nullable Heights heights(int mode, LevelAccessor level, BoundingBox box, @Nullable BoundingBox clip) {
		if (level == null || level.getClass() != WorldGenRegion.class || box == null || box.getClass() != BoundingBox.class
				|| (mode == AVERAGE && (clip == null || clip.getClass() != BoundingBox.class))) return null;
		long width = (long) box.maxX() - box.minX() + 1;
		long depth = (long) box.maxZ() - box.minZ() + 1;
		// Original signed loop counters are not replaced for pathological wrapping or oversized inputs.
		if (width < 1 || width > MAX_SIDE || depth < 1 || depth > MAX_SIDE
				|| box.maxX() == Integer.MAX_VALUE || box.maxZ() == Integer.MAX_VALUE) return null;
		return new Heights(mode, (int) (width * depth));
	}

	public static final class Heights {
		private final int mode;
		private final int[] data;
		private final MemorySegment segment;
		private int start;
		private int size;
		private boolean usable = true;
		private int overflowTotal;
		private int overflowValue;

		private Heights(int mode, int capacity) {
			this.mode = mode;
			data = new int[capacity+1];
			segment = MemorySegment.ofArray(data);
		}

		public boolean empty() { return size == 0; }
		public void start(int value) { start = value; }

		public void add(int height) {
			if (size < data.length-1) {
				data[size++] = height;
				return;
			}
			// If a mixed-in world unexpectedly changes the footprint during
			// this visit, still reduce every height without replaying any read.
			if (usable) {
				usable = false;
				overflowValue = mode == LOWEST ? start : 0;
				for (int i = 0; i < size; i++) appendOverflow(data[i]);
				overflowTotal = size;
			}
			appendOverflow(height);
		}

		private void appendOverflow(int height) {
			overflowValue = mode == LOWEST ? Math.min(overflowValue,height) : overflowValue + height;
			overflowTotal++;
		}

		public int finish() {
			if (!usable) return mode == LOWEST ? overflowValue : overflowValue / overflowTotal;
			try {
				if ((int) Binding.REDUCE.invokeExact(mode, start, segment, size) == 0) {
					if (WITNESS) {
						NATIVE_BATCHES.increment();
						NATIVE_HEIGHTS.add(size);
					}
					return data[size];
				}
			} catch (Throwable failure) {
				Rustgen.warnOnce("native structure ground height failed: " + failure);
			}
			// An optional ABI error after a read can only fall back on these
			// samples, never by replaying world lookups or the piece move.
			if (mode == LOWEST) {
				int low = start;
				for (int i = 0; i < size; i++) low = Math.min(low, data[i]);
				return low;
			}
			int sum = 0;
			for (int i = 0; i < size; i++) sum += data[i];
			return sum / size;
		}

		public void check(int javaHeight, BoundingBox box, int padding, int x, int delta, int z) {
			if (!usable || empty()) return;
			int height = finish();
			if (WITNESS) VERIFIED_MOVES.increment();
			if (javaHeight != height || x != 0 || z != 0 || delta != height - box.minY() + padding) {
				MISMATCHES.increment();
				Rustgen.warnOnce("structure ground height MISMATCH: verified Java result retained");
			}
		}
	}
}
