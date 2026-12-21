package com.cheter0410.rustgen;

import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.invoke.MethodHandle;
import java.util.List;
import java.util.concurrent.atomic.LongAdder;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.levelgen.LegacyRandomSource;
import net.minecraft.world.level.levelgen.WorldgenRandom;
import net.minecraft.world.level.levelgen.structure.StructureSet.StructureSelectionEntry;
import org.jspecify.annotations.Nullable;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;

/** Native order for real Java attempts. No native call pre-draws an unused retry. */
public final class NativeStructureStartOrder {
	private static final boolean ENABLED = StockFeatureScope.enabled("rustgen.structureStarts");
	private static final boolean WITNESS = Boolean.getBoolean("rustgen.structureStartsWitness");
	private static final int HEADER = 3;
	private static final long RNG_MASK = (1L << 48) - 1;
	private static final long RNG_MULTIPLIER = 25_214_903_917L;
	static final LongAdder NATIVE_CURSORS = new LongAdder();
	static final LongAdder NATIVE_DRAWS = new LongAdder();
	static final LongAdder MISMATCHES = new LongAdder();

	private NativeStructureStartOrder() { }

	private static final class Binding {
		static final @Nullable MethodHandle NEXT = bind();

		private static @Nullable MethodHandle bind() {
			try {
				var library = Native.optionalSymbols();
				if (library == null) return null;
				return library.find("wg_structure_start_next_v1").map(symbol -> Linker.nativeLinker().downcallHandle(
					symbol, FunctionDescriptor.of(JAVA_INT, JAVA_LONG, JAVA_INT, JAVA_INT, ADDRESS, JAVA_INT),
					Linker.Option.critical(true))).orElse(null);
			} catch (Exception | LinkageError failure) {
				Rustgen.warnOnce("native structure start order unavailable: " + failure);
				return null;
			}
		}
	}

	public static boolean direct() {
		return ENABLED && NativeSurface.MODE == NativeSurface.Mode.NATIVE;
	}

	public static boolean verify() {
		return ENABLED && NativeSurface.MODE == NativeSurface.Mode.VERIFY;
	}

	public static @Nullable Cursor cursor(long seed, ChunkPos pos, List<StructureSelectionEntry> available) {
		int count = available.size();
		if (count < 2 || count > 32 || Binding.NEXT == null) return null;
		long[] data = new long[HEADER + count];
		long sum = 0L;
		for (int i = 0; i < count; i++) {
			var entry = available.get(i);
			if (entry == null || entry.weight() <= 0) return null;
			data[HEADER + i] = entry.weight();
			sum += entry.weight();
		}
		if (sum > Integer.MAX_VALUE) return null;
		data[1] = (1L << count) - 1;
		data[2] = sum;
		return new Cursor(seed, pos, data, available.toArray(StructureSelectionEntry[]::new));
	}

	public static final class Cursor {
		private final long seed;
		private final ChunkPos pos;
		private final long[] data;
		private final StructureSelectionEntry[] entries;
		private final MemorySegment segment;
		private @Nullable LegacyRandomSource fallback;

		private Cursor(long seed, ChunkPos pos, long[] data, StructureSelectionEntry[] entries) {
			this.seed = seed;
			this.pos = pos;
			this.data = data;
			this.entries = entries;
			this.segment = MemorySegment.ofArray(data);
		}

		public boolean hasNext() {
			return data[1] != 0;
		}

		public StructureSelectionEntry next() {
			if (!hasNext()) throw new IllegalStateException("Structure start cursor exhausted");
			if (fallback == null) {
				long encoded = data[0], active = data[1], total = data[2];
				try {
					int index = (int) Binding.NEXT.invokeExact(seed, pos.x(), pos.z(), segment, entries.length);
					if (index >= 0 && index < entries.length && (active & (1L << index)) != 0
							&& data[1] == (active & ~(1L << index)) && data[2] == total - data[HEADER + index]
							&& (data[0] & ~RNG_MASK) == (1L << 48)) {
						if (WITNESS) {
							if (encoded == 0) NATIVE_CURSORS.increment();
							NATIVE_DRAWS.increment();
						}
						return entries[index];
					}
				} catch (Throwable failure) {
					Rustgen.warnOnce("native structure start choice failed: " + failure);
				}
				// Resume the isolated RNG, not the Java calls that already ran.
				data[0] = encoded;
				data[1] = active;
				data[2] = total;
				if (encoded == 0) {
					var source = new LegacyRandomSource(0);
					new WorldgenRandom(source).setLargeFeatureSeed(seed, pos.x(), pos.z());
					fallback = source;
				} else {
					fallback = new LegacyRandomSource((encoded & RNG_MASK) ^ RNG_MULTIPLIER);
				}
			}
			int roll = fallback.nextInt((int) data[2]);
			for (int i = 0; i < entries.length; i++) {
				long bit = 1L << i;
				if ((data[1] & bit) == 0) continue;
				int weight = (int) data[HEADER + i];
				roll -= weight;
				if (roll < 0) {
					data[1] &= ~bit;
					data[2] -= weight;
					return entries[i];
				}
			}
			throw new IllegalStateException("Invalid structure start cursor");
		}
	}

	public static void check(Cursor cursor, StructureSelectionEntry original) {
		if (!cursor.hasNext() || cursor.next() != original) {
			MISMATCHES.increment();
			Rustgen.warnOnce("structure start order MISMATCH: verified Java attempt retained");
		}
	}
}
