package com.cheter0410.rustgen;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.util.BitSet;
import java.util.concurrent.atomic.AtomicLong;
import net.minecraft.world.level.chunk.CarvingMask;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;

/** Only the Rust-independent mask traversal; the original Java visitor owns every world callback. */
public final class NativeCarvingMaskTraversal {
	private static final boolean ENABLED = Boolean.getBoolean("rustgen.carverMaskSpans");
	private static final long MAX_HEIGHT = 4096;
	private static final AtomicLong CALLS = new AtomicLong(), SPANS = new AtomicLong(), FALLBACKS = new AtomicLong();

	private record Bound(MethodHandle mask, MethodHandle decode) {
		static Bound bind() {
			try {
				var library = Native.optionalSymbols();
				if (library == null) return null;
				var symbol = library.find("wg_carving_mask_spans_v1");
				if (symbol.isEmpty()) return null;
				return new Bound(MethodHandles.privateLookupIn(CarvingMask.class, MethodHandles.lookup())
					.findGetter(CarvingMask.class, "mask", BitSet.class),
					Linker.nativeLinker().downcallHandle(symbol.get(), FunctionDescriptor.of(JAVA_INT,
						JAVA_INT, JAVA_INT, ADDRESS, JAVA_INT, ADDRESS, JAVA_INT)));
			} catch (Exception | LinkageError unavailable) {
				return null;
			}
		}
	}

	private static final class Binding {
		static final Bound NATIVE = Bound.bind();
	}

	private NativeCarvingMaskTraversal() { }

	/** Only the stock applyCarvingMask call uses this adapter. Its unfiltered
	 *  visitor never receives or changes the private mask. */
	public static boolean visit(CarvingMask mask, CarvingMask.Visitor visitor, CarvingMask.Filter filter) {
		if (!ENABLED) return false;
		if (mask == null || mask.getClass() != CarvingMask.class || visitor == null || filter != null
				|| !CarverRuntimeShadow.stockLoader() || Binding.NATIVE == null) return fallback();
		int min = mask.minY(), max = mask.maxY();
		long height = (long) max - min + 1;
		if (height < 1 || height > MAX_HEIGHT) return fallback();
		int[] spans;
		try {
			var bound = Binding.NATIVE;
			var bits = (BitSet) bound.mask().invokeExact(mask);
			if (bits.length() > 256 * height) return fallback();
			int cardinality = bits.cardinality();
			long[] snapshot = bits.toLongArray();
			int limit = Math.min(cardinality, (int) ((height + 1) / 2 * 256));
			try (var arena = Arena.ofConfined()) {
				var words = snapshot.length == 0 ? MemorySegment.NULL : arena.allocateFrom(JAVA_LONG, snapshot);
				var plan = limit == 0 ? MemorySegment.NULL : arena.allocate(JAVA_INT, 4L * limit);
				int n = (int) bound.decode().invokeExact(min, (int) height, words, snapshot.length, plan, limit * 4);
				if (n < 0 || n > limit) return fallback();
				spans = n == 0 ? new int[0] : plan.asSlice(0, n * 4L * Integer.BYTES).toArray(JAVA_INT);
			}
			if (!valid(spans, min, max, cardinality)) return fallback();
		} catch (Throwable failure) {
			if (failure instanceof Error error) throw error;
			return fallback();
		}
		// Do not catch exceptions from the visitor or retry it through Java.
		// Material, fluid and postprocess changes may already be committed.
		CALLS.incrementAndGet();
		SPANS.addAndGet(spans.length / 4L);
		for (int i = 0; i < spans.length; i += 4) {
			visitor.visitColumn(spans[i], spans[i + 1], spans[i + 2], spans[i + 3]);
		}
		return true;
	}

	private static boolean valid(int[] spans, int min, int max, int cardinality) {
		int previousColumn = -1, previousHigh = 0;
		long count = 0;
		for (int i = 0; i < spans.length; i += 4) {
			int x = spans[i], z = spans[i + 1], lo = spans[i + 2], hi = spans[i + 3];
			if (x < 0 || x >= 16 || z < 0 || z >= 16 || lo < min || lo > hi || hi > max) return false;
			int column = x << 4 | z;
			if (column < previousColumn || (column == previousColumn && lo <= (long) previousHigh + 1)) return false;
			previousColumn = column;
			previousHigh = hi;
			count += (long) hi - lo + 1;
		}
		return count == cardinality;
	}

	static long[] counters() { return new long[] {CALLS.get(), SPANS.get(), FALLBACKS.get()}; }

	private static boolean fallback() {
		FALLBACKS.incrementAndGet();
		return false;
	}
}
