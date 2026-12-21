package com.cheter0410.rustgen;

import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.invoke.MethodHandle;
import java.util.List;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Consumer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;

/** Fixed x/z membership is Rust; original immutable position objects are emitted by Java. */
public final class NativeFixedPlacement {
	private static final boolean ENABLED = Boolean.getBoolean("rustgen.fixedPlacement");
	private static final boolean WITNESS = Boolean.getBoolean("rustgen.fixedPlacementWitness");
	private static final Class<?> SMALL = List.of(BlockPos.ZERO).getClass(), MANY = List.of().getClass();
	static final LongAdder HITS = new LongAdder(), VERIFIED = new LongAdder(), MISMATCHES = new LongAdder();

	private NativeFixedPlacement() { }

	private static final class Binding {
		static final MethodHandle MASK = bind();

		static MethodHandle bind() {
			try {
				var lib = Native.optionalSymbols();
				return lib == null ? null : lib.find("wg_stock_fixed_placement_mask_v1")
					.map(symbol -> Linker.nativeLinker().downcallHandle(symbol,
						FunctionDescriptor.of(JAVA_LONG, JAVA_INT, JAVA_INT, ADDRESS, JAVA_INT),
						Linker.Option.critical(true)))
					.orElse(null);
			} catch (Exception | LinkageError failure) {
				Rustgen.warnOnce("native fixed placement ABI unavailable: " + failure);
				return null;
			}
		}
	}

	public static final class Plan {
		private final List<BlockPos> positions;
		private final MemorySegment xz;

		private Plan(List<BlockPos> positions, MemorySegment xz) {
			this.positions = positions;
			this.xz = xz;
		}
	}
	private static final Plan JAVA = new Plan(List.of(), null);

	public static boolean enabled() {
		return ENABLED && NativeSurface.MODE != NativeSurface.Mode.OFF && Binding.MASK != null;
	}

	public static Plan snapshot(List<BlockPos> positions) {
		// Stock bootstraps use List.of, the pinned codec uses List.copyOf. No user-defined
		// List methods or position getters execute during a failed eligibility check.
		if (positions == null || (positions.getClass() != SMALL && positions.getClass() != MANY)
				|| positions.size() > 63) return JAVA;
		int n = positions.size();
		for (Object candidate : positions) {
			if (candidate == null || candidate.getClass() != BlockPos.class) return JAVA;
		}
		int[] xz = new int[n * 2];
		for (int i = 0; i < n; i++) {
			BlockPos candidate = positions.get(i);
			xz[2 * i] = candidate.getX();
			xz[2 * i + 1] = candidate.getZ();
		}
		return new Plan(positions, n == 0 ? MemorySegment.NULL : MemorySegment.ofArray(xz));
	}

	public static boolean tryModify(Plan plan, BlockPos origin, Consumer<BlockPos> emit) {
		if (plan == JAVA || origin == null || emit == null) return false;
		int x = origin.getX(), z = origin.getZ();
		int size = plan.positions.size();
		long selected;
		try {
			selected = (long) Binding.MASK.invokeExact(x, z, plan.xz, size);
		} catch (Throwable failure) {
			Rustgen.warnOnce("native fixed placement failed: " + failure);
			selected = -1L;
		}
		boolean valid = selected >= 0 && (selected >>> size) == 0;
		if (valid && WITNESS) HITS.increment();
		if (!valid || NativeSurface.MODE == NativeSurface.Mode.VERIFY) {
			// Reuse the already sampled origin and emit once; never repeat consumer effects.
			int cx = SectionPos.blockToSectionCoord(x), cz = SectionPos.blockToSectionCoord(z);
			long javaMask = 0L;
			for (int i = 0; i < size; i++) {
				BlockPos p = plan.positions.get(i);
				if (cx == SectionPos.blockToSectionCoord(p.getX()) && cz == SectionPos.blockToSectionCoord(p.getZ())) {
					javaMask |= 1L << i;
				}
			}
			if (valid) {
				VERIFIED.increment();
				if (selected != javaMask) {
					MISMATCHES.increment();
					Rustgen.warnOnce("fixed placement MISMATCH: Java selection retained");
				}
			}
			selected = javaMask;
		}
		while (selected != 0) {
			int i = Long.numberOfTrailingZeros(selected);
			emit.accept(plan.positions.get(i));
			selected &= selected - 1;
		}
		return true;
	}
}
