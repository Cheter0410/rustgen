package com.cheter0410.rustgen;

import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.invoke.MethodHandle;
import java.util.concurrent.atomic.LongAdder;
import org.jspecify.annotations.Nullable;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;

/** One read-only plan for the stock concentric-ring parent RNG and arithmetic. */
public final class NativeStructureRings {
	private static final boolean ENABLED = Boolean.getBoolean("rustgen.structureRings");
	private static final boolean WITNESS = Boolean.getBoolean("rustgen.structureRingsWitness");
	private static final int STRIDE = 3;
	private static final long MASK = (1L << 48) - 1;
	private static final long MULTIPLIER = 25_214_903_917L;
	static final LongAdder NATIVE_PLANS = new LongAdder();
	static final LongAdder NATIVE_CANDIDATES = new LongAdder();
	static final LongAdder VERIFIED_FORKS = new LongAdder();
	static final LongAdder MISMATCHES = new LongAdder();

	private NativeStructureRings() { }

	private static final class Binding {
		static final @Nullable MethodHandle PLAN = bind();

		private static @Nullable MethodHandle bind() {
			try {
				var library = Native.optionalSymbols();
				if (library == null) return null;
				return library.find("wg_structure_ring_plan_v1").map(symbol -> Linker.nativeLinker().downcallHandle(symbol,
					FunctionDescriptor.of(JAVA_INT, JAVA_LONG, JAVA_INT, JAVA_INT, JAVA_INT, ADDRESS, JAVA_INT),
					Linker.Option.critical(true))).orElse(null);
			} catch (Exception | LinkageError failure) {
				Rustgen.warnOnce("native structure ring plan unavailable: " + failure);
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

	public static @Nullable Plan plan(long seed, long originalLcg, int radius, int spread, int count) {
		if (originalLcg != ((seed ^ MULTIPLIER) & MASK) || radius < 0 || radius > 1023 || spread < 1 || spread > 1023 || count < 1 || count > 4095
				|| Binding.PLAN == null) return null;
		try {
			var records = new long[count * STRIDE + 1];
			if ((int) Binding.PLAN.invokeExact(seed, radius, spread, count, MemorySegment.ofArray(records), records.length) != count) return null;
			if (WITNESS) {
				NATIVE_PLANS.increment();
				NATIVE_CANDIDATES.add(count);
			}
			return new Plan(records);
		} catch (Throwable failure) {
			Rustgen.warnOnce("native structure ring plan failed: " + failure);
			return null;
		}
	}

	public static final class Plan {
		private final long[] data;
		private int verified;

		private Plan(long[] data) {
			this.data = data;
		}

		public int count() { return (data.length - 1) / STRIDE; }
		public double angle(int i) { return Double.longBitsToDouble(data[STRIDE * i]); }
		public double distance(int i) { return Double.longBitsToDouble(data[STRIDE * i + 1]); }
		public long childSeed(int i) { return data[STRIDE * i + 2]; }
		public long finalParentSeed() { return data[data.length - 1]; }

		public void check(double angle, double distance, long forkLcg) {
			int i = verified++;
			if (i >= count() || Double.doubleToRawLongBits(angle) != data[STRIDE * i]
					|| Double.doubleToRawLongBits(distance) != data[STRIDE * i + 1]
					|| forkLcg != ((childSeed(i) ^ MULTIPLIER) & MASK)) {
				mismatch("angle, distance or independent fork RNG");
			}
			if (WITNESS) VERIFIED_FORKS.increment();
		}

		public void finish(long parentLcg) {
			if (verified != count() || parentLcg != finalParentSeed()) {
				mismatch("fork count or final parent RNG");
			}
		}
	}

	private static void mismatch(String field) {
		MISMATCHES.increment();
		Rustgen.warnOnce("structure ring plan MISMATCH (" + field + "): verified Java plan retained");
	}
}
