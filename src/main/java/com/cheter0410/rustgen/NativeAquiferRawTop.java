package com.cheter0410.rustgen;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemoryLayout;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.util.concurrent.atomic.AtomicLong;
import net.minecraft.world.level.levelgen.densityfunction.DensitySampler;

/** Binds a stock FindTop point plan once per chunk, without evaluating any prospective miss. */
final class NativeAquiferRawTop {
	private static final MethodHandle FILL = Boolean.getBoolean("rustgen.aquiferRawFindTop")
		&& System.getenv("RUSTGEN_RECORD") == null ? lookup() : null;
	static final boolean TRACE = Boolean.getBoolean("rustgen.aquiferRawFindTopTrace");
	static final AtomicLong BOUND = new AtomicLong(), NATIVE = new AtomicLong(), PEEKS = new AtomicLong();
	private static final MemoryLayout DESC = MemoryLayout.structLayout(
		ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS);

	private NativeAquiferRawTop() {}

	private static MethodHandle lookup() {
		try {
			var symbols = Native.optionalSymbols();
			if (symbols == null) return null;
			return symbols.find("wg_fill_aquifer_raw_top_v1")
				.map(p -> Linker.nativeLinker().downcallHandle(p, FunctionDescriptor.of(ValueLayout.JAVA_INT,
					ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS)))
				.orElse(null);
		} catch (Exception | LinkageError unavailable) {
			return null;
		}
	}

	static boolean available() {
		return FILL != null;
	}

	static final class Worker {
		private MemorySegment descriptor = MemorySegment.NULL, modes, values;
		private MemorySegment count = MemorySegment.NULL;

		MemorySegment prepare(Arena arena, DensitySampler.Bound bound) {
			if (!available()) return MemorySegment.NULL;
			NativeRouter.ScalarPreliminary plan;
			try {
				plan = NativeRouter.bindScalarPreliminary(bound);
			} catch (RuntimeException | LinkageError unavailable) {
				Rustgen.warnOnce("aquifer scalar FindTop binding unavailable, using Java: " + unavailable);
				return MemorySegment.NULL;
			}
			if (plan == null) return MemorySegment.NULL;
			if (TRACE) BOUND.incrementAndGet();
			if (this.descriptor.address() == 0) {
				this.descriptor = arena.allocate(DESC);
				this.modes = arena.allocate(ValueLayout.JAVA_INT, 16);
				this.values = arena.allocate(ValueLayout.JAVA_FLOAT, 16);
				if (TRACE) this.count = arena.allocate(ValueLayout.JAVA_LONG);
			}
			int n = plan.modes().length;
			for (int i = 0; i < n; ++i) {
				this.modes.setAtIndex(ValueLayout.JAVA_INT, i, plan.modes()[i]);
				this.values.setAtIndex(ValueLayout.JAVA_FLOAT, i, plan.values()[i]);
			}
			this.descriptor.set(ValueLayout.ADDRESS, 0, plan.program());
			this.descriptor.set(ValueLayout.JAVA_INT, 8, plan.root());
			this.descriptor.set(ValueLayout.JAVA_INT, 12, n);
			this.descriptor.set(ValueLayout.ADDRESS, 16, this.modes);
			this.descriptor.set(ValueLayout.ADDRESS, 24, this.values);
			return this.descriptor;
		}

		int fill(MemorySegment input, MemorySegment scalar, MemorySegment graph, boolean verify, MemorySegment scalarCounts) throws Throwable {
			int result = (int) FILL.invokeExact(input, scalar, graph, verify ? 1 : 0, scalarCounts, this.count);
			collect();
			return result;
		}

		MemorySegment count() { return this.count; }

		void collect() {
			if (TRACE) NATIVE.addAndGet(this.count.get(ValueLayout.JAVA_LONG, 0));
		}
	}
}
