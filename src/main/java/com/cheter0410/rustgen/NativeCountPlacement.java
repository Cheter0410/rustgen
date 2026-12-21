package com.cheter0410.rustgen;

import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.invoke.VarHandle;
import java.util.concurrent.atomic.LongAdder;
import net.minecraft.util.RandomSource;
import net.minecraft.util.random.WeightedList;
import net.minecraft.util.valueproviders.BiasedToBottomInt;
import net.minecraft.util.valueproviders.ClampedInt;
import net.minecraft.util.valueproviders.ConstantInt;
import net.minecraft.util.valueproviders.IntProvider;
import net.minecraft.util.valueproviders.UniformInt;
import net.minecraft.util.valueproviders.WeightedListInt;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;

/** Stock counts in Rust; the live bounded draw and original emitter remain Java. */
public final class NativeCountPlacement {
	private static final boolean ENABLED = Boolean.getBoolean("rustgen.countPlacement");
	private static final boolean WITNESS = Boolean.getBoolean("rustgen.countPlacementWitness");
	private static final int CONSTANT = 1, UNIFORM = 2, WEIGHTED = 3, LIMIT = 256;
	private static final int CLAMP = 1, SECOND_BOUND = 2;
	static final LongAdder PLANNED = new LongAdder(), SELECTED = new LongAdder(),
		PLANS_VERIFIED = new LongAdder(), RESULTS_VERIFIED = new LongAdder(), MISMATCHES = new LongAdder();
	static final LongAdder ADJUSTED = new LongAdder(), ADJUSTMENTS_VERIFIED = new LongAdder();

	private NativeCountPlacement() { }

	private record Calls(MethodHandle bound, MethodHandle result, MethodHandle adjust) { }
	private static final class Binding {
		static final Calls CALLS = bind();

		private static Calls bind() {
			try {
				var lib = Native.optionalSymbols();
				if (lib == null) return null;
				var bound = lib.find("wg_stock_count_bound_v1");
				var result = lib.find("wg_stock_count_result_v1");
				if (bound.isEmpty() || result.isEmpty()) return null;
				var linker = Linker.nativeLinker();
				return new Calls(linker.downcallHandle(bound.orElseThrow(),
					FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, ADDRESS, JAVA_INT),
					Linker.Option.critical(true)),
					linker.downcallHandle(result.orElseThrow(),
						FunctionDescriptor.of(JAVA_LONG, JAVA_INT, JAVA_INT, ADDRESS, JAVA_INT, JAVA_INT),
						Linker.Option.critical(true)),
					bindAdjust(lib, linker));
			} catch (Exception | LinkageError failure) {
				Rustgen.warnOnce("native CountPlacement ABI unavailable: " + failure);
				return null;
			}
		}
		private static MethodHandle bindAdjust(SymbolLookup lib, Linker linker) {
			try {
				return lib.find("wg_stock_count_adjust_v1").map(symbol -> linker.downcallHandle(symbol,
					FunctionDescriptor.of(JAVA_LONG, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT),
					Linker.Option.critical(false))).orElse(null);
			} catch (RuntimeException | LinkageError failure) {
				Rustgen.warnOnce("native count extensions unavailable: " + failure);
				return null;
			}
		}

	}

	private record WeightedFields(VarHandle distribution, VarHandle selector, VarHandle total, MethodHandle get) {
		private static final WeightedFields BOUND = lookup();

		private static WeightedFields lookup() {
			try {
				var caller = MethodHandles.lookup();
				var list = MethodHandles.privateLookupIn(WeightedList.class, caller);
				var distribution = MethodHandles.privateLookupIn(WeightedListInt.class, caller)
					.findVarHandle(WeightedListInt.class, "distribution", WeightedList.class);
				var selector = Class.forName("net.minecraft.util.random.WeightedList$Selector", false, WeightedList.class.getClassLoader());
				var getter = MethodHandles.privateLookupIn(selector, caller)
					.findVirtual(selector, "get", MethodType.methodType(Object.class, int.class))
					.asType(MethodType.methodType(Object.class, Object.class, int.class));
				return new WeightedFields(distribution, list.findVarHandle(WeightedList.class, "selector", selector),
					list.findVarHandle(WeightedList.class, "totalWeight", int.class), getter);
			} catch (ReflectiveOperationException | RuntimeException | LinkageError failure) {
				Rustgen.warnOnce("native weighted count metadata unavailable: " + failure);
				return null;
			}
		}
	}

	private record Weighted(Object selector, int bound, int[] pairs) {
		static Weighted prep(WeightedListInt provider) {
			var fields = WeightedFields.BOUND;
			if (fields == null) return null;
			var list = (WeightedList<?>) fields.distribution().get(provider);
			if (list == null) return null;
			var selector = fields.selector().get(list);
			int bound = (int) fields.total().get(list);
			var entries = list.unwrap();
			if (selector == null || bound <= 0 || entries.isEmpty() || entries.size() > LIMIT) return null;
			int[] pairs = new int[2 * entries.size()];
			for (int i = 0; i < entries.size(); i++) {
				var entry = entries.get(i);
				if (!(entry.value() instanceof ConstantInt c)) return null;
				pairs[2*i] = entry.weight();
				pairs[2*i+1] = c.value();
			}
			return new Weighted(selector,bound,pairs);
		}

		int stockResult(int roll) {
			// The immutable selector may handle alien RNG replies differently
			// (Flat vs Compact). This calls it with the original draw, not RNG.
			try {
				return ((ConstantInt) (Object) WeightedFields.BOUND.get().invokeExact(selector,roll)).value();
			} catch (RuntimeException | Error failure) {
				throw failure;
			} catch (Throwable failure) {
				throw new AssertionError("Unable to continue the original count selector",failure);
			}
		}
	}

	private static final class ClampFields {
		static final VarHandle MIN = field("minInclusive");
		static final VarHandle MAX = field("maxInclusive");

		private static VarHandle field(String name) {
			try {
				return MethodHandles.privateLookupIn(ClampedInt.class, MethodHandles.lookup())
					.findVarHandle(ClampedInt.class, name, int.class);
			} catch (ReflectiveOperationException | RuntimeException failure) {
				Rustgen.warnOnce("native count clamp metadata unavailable: " + failure);
				return null;
			}
		}
	}

	/** A null result means no draw was made and the original should run. */
	public static Integer tryCount(IntProvider provider, RandomSource random) {
		if (!ENABLED || NativeSurface.MODE == NativeSurface.Mode.OFF || Binding.CALLS == null || provider == null) return null;
		int kind, min = 0, max = 0, entries = 0;
		int extension = 0, clampLo = 0, clampHi = 0;
		Weighted weighted = null;
		MemorySegment data = MemorySegment.NULL;
		if (provider instanceof ConstantInt c) {
			kind = CONSTANT;
			min = c.value();
		} else if (provider instanceof UniformInt u) {
			kind = UNIFORM;
			min = u.minInclusive(); max = u.maxInclusive();
		} else if (provider.getClass() == WeightedListInt.class) {
			kind = WEIGHTED;
			weighted = Weighted.prep((WeightedListInt) provider);
			if (weighted == null) return null;
			data = MemorySegment.ofArray(weighted.pairs());
			entries = weighted.pairs().length / 2;
		} else if (provider instanceof ClampedInt c && Binding.CALLS.adjust() != null
				&& c.source() instanceof UniformInt u && ClampFields.MIN != null && ClampFields.MAX != null) {
			kind = UNIFORM; extension = CLAMP;
			min = u.minInclusive(); max = u.maxInclusive();
			clampLo = (int) ClampFields.MIN.get(c); clampHi = (int) ClampFields.MAX.get(c);
			if (clampLo > clampHi) return null;
		} else if (provider instanceof BiasedToBottomInt b && Binding.CALLS.adjust() != null) {
			kind = UNIFORM; extension = SECOND_BOUND;
			min = b.minInclusive(); max = b.maxInclusive();
		} else return null;

		int bound;
		try {
			bound = (int) Binding.CALLS.bound().invokeExact(kind,min,max,data,entries);
		} catch (Throwable failure) {
			Rustgen.warnOnce("native count plan failed: " + failure);
			return null;
		}
		if ((kind == CONSTANT ? bound != 0 : bound <= 0) || (weighted != null && bound != weighted.bound())) return null;
		if (WITNESS) PLANNED.increment();
		boolean verify = NativeSurface.MODE == NativeSurface.Mode.VERIFY;
		if (verify) {
			PLANS_VERIFIED.increment();
			int expected = kind == CONSTANT ? 0 : weighted != null ? weighted.bound() : max - min + 1;
			if (bound != expected) {
				MISMATCHES.increment();
				Rustgen.warnOnce("count plan MISMATCH: original provider retained");
				return null;
			}
		}
		int roll = bound == 0 ? 0 : random.nextInt(bound);
		if (extension == SECOND_BOUND) roll = random.nextInt(adjust(SECOND_BOUND, roll, 0, 0, verify));
		if (weighted != null && (roll < 0 || roll >= bound)) return weighted.stockResult(roll);
		long result = Long.MIN_VALUE;
		try {
			result = (long) Binding.CALLS.result().invokeExact(kind,min,data,entries,roll);
		} catch (Throwable failure) {
			Rustgen.warnOnce("native count result failed: " + failure);
		}
		boolean valid = result >= Integer.MIN_VALUE && result <= Integer.MAX_VALUE;
		if (valid && WITNESS) SELECTED.increment();
		int value;
		if (verify || !valid) {
			int java = kind == CONSTANT ? min : weighted == null ? min + roll : weighted.stockResult(roll);
			if (valid) {
				RESULTS_VERIFIED.increment();
				if (result != java) {
					MISMATCHES.increment();
					Rustgen.warnOnce("count result MISMATCH: Java result retained");
				}
			}
			value = java;
		} else value = (int) result;
		return extension == CLAMP ? adjust(CLAMP, value, clampLo, clampHi, verify) : value;
	}

	private static int adjust(int op, int observed, int lo, int hi, boolean verify) {
		long result = Long.MIN_VALUE;
		try {
			result = (long) Binding.CALLS.adjust().invokeExact(op, observed, lo, hi);
		} catch (Throwable failure) {
			Rustgen.warnOnce("native count adjustment failed: " + failure);
		}
		boolean valid = result >= Integer.MIN_VALUE && result <= Integer.MAX_VALUE;
		if (valid && WITNESS) ADJUSTED.increment();
		if (!valid || verify) {
			int java = op == CLAMP ? Math.min(Math.max(observed, lo), hi) : observed + 1;
			if (valid) {
				ADJUSTMENTS_VERIFIED.increment();
				if (result != java) {
					MISMATCHES.increment();
					Rustgen.warnOnce("count adjustment MISMATCH: Java result retained");
				}
			}
			return java;
		}
		return (int) result;
	}
}
