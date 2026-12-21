package com.cheter0410.rustgen;

import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.invoke.MethodHandle;
import java.util.concurrent.atomic.LongAdder;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.placement.PlacementContext;

import static java.lang.foreign.ValueLayout.JAVA_INT;

/** Read world heights at the original call site; evaluate filter bounds in Rust. */
public final class NativePlacementHeightFilters {
	private static final boolean ENABLED = StockFeatureScope.enabled("rustgen.surfacePlacementFilters");
	private static final boolean WITNESS = Boolean.getBoolean("rustgen.surfacePlacementFiltersWitness");
	private static final int RELATIVE_LOWER = 1, RELATIVE_UPPER = 2, WATER_DEPTH = 3;
	static final LongAdder RELATIVE = new LongAdder(), DEPTH = new LongAdder(), STEPS = new LongAdder(),
		VERIFIED = new LongAdder(), MISMATCHES = new LongAdder();

	private NativePlacementHeightFilters() { }

	public static boolean enabled() {
		return ENABLED && NativeSurface.MODE != NativeSurface.Mode.OFF && Binding.FILTER != null;
	}

	private static final class Binding {
		static final MethodHandle FILTER = bind();

		private static MethodHandle bind() {
			try {
				var lib = Native.optionalSymbols();
				return lib == null ? null : lib.find("wg_placement_height_filter_v1")
					.map(symbol -> Linker.nativeLinker().downcallHandle(symbol,
						FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT),
						Linker.Option.critical(false)))
					.orElse(null);
			} catch (Exception | LinkageError failure) {
				Rustgen.warnOnce("native placement height filter ABI unavailable: " + failure);
				return null;
			}
		}
	}

	public static boolean relative(PlacementContext context, BlockPos pos, Heightmap.Types type, int min, int max) {
		if (WITNESS) RELATIVE.increment();
		int base = context.getHeight(type, pos.getX(), pos.getZ());
		// The 26.3 original only reads Y a second time if its lower bound passes.
		return decide(RELATIVE_LOWER, base, min, pos.getY()) && decide(RELATIVE_UPPER, base, max, pos.getY());
	}

	public static boolean waterDepth(PlacementContext context, BlockPos pos, int max) {
		if (WITNESS) DEPTH.increment();
		int floor = context.getHeight(Heightmap.Types.OCEAN_FLOOR, pos.getX(), pos.getZ());
		int surface = context.getHeight(Heightmap.Types.WORLD_SURFACE, pos.getX(), pos.getZ());
		return decide(WATER_DEPTH, floor, surface, max);
	}

	private static boolean decide(int op, int a, int b, int c) {
		int result = -1;
		try {
			result = (int) Binding.FILTER.invokeExact(op, a, b, c);
		} catch (Throwable failure) {
			Rustgen.warnOnce("native placement height decision failed: " + failure);
		}
		boolean valid = result == 0 || result == 1;
		if (valid && WITNESS) STEPS.increment();
		if (!valid || NativeSurface.MODE == NativeSurface.Mode.VERIFY) {
			boolean java = switch (op) {
				case RELATIVE_LOWER -> (long) a + b <= c;
				case RELATIVE_UPPER -> c <= (long) a + b;
				case WATER_DEPTH -> b - a <= c;
				default -> throw new AssertionError("Invalid placement height filter " + op);
			};
			if (valid) {
				VERIFIED.increment();
				if ((result != 0) != java) {
					MISMATCHES.increment();
					Rustgen.warnOnce("placement height filter MISMATCH: Java result retained");
				}
			}
			return java;
		}
		return result != 0;
	}
}
