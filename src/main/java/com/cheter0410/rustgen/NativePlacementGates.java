package com.cheter0410.rustgen;

import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.invoke.MethodHandle;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Consumer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.placement.PlacementContext;

import static java.lang.foreign.ValueLayout.JAVA_FLOAT;
import static java.lang.foreign.ValueLayout.JAVA_INT;

/** Keep stock placement observations in Java and decide their boundary predicates in Rust. */
public final class NativePlacementGates {
	private static final boolean ENABLED = Boolean.getBoolean("rustgen.placementGates");
	private static final boolean WITNESS = Boolean.getBoolean("rustgen.placementGatesWitness");
	private static final int HEIGHTMAP = 1, RARITY = 2;
	static final LongAdder HEIGHT = new LongAdder(), RARE = new LongAdder(),
		VERIFIED = new LongAdder(), MISMATCHES = new LongAdder();

	private NativePlacementGates() { }

	public static boolean enabled() {
		return ENABLED && NativeSurface.MODE != NativeSurface.Mode.OFF && Binding.CHECK != null;
	}

	private static final class Binding {
		static final MethodHandle CHECK = bind();

		private static MethodHandle bind() {
			try {
				var lib = Native.optionalSymbols();
				return lib == null ? null : lib.find("wg_stock_placement_gate_v1")
					.map(symbol -> Linker.nativeLinker().downcallHandle(symbol,
						FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_FLOAT),
						Linker.Option.critical(false)))
					.orElse(null);
			} catch (Exception | LinkageError failure) {
				Rustgen.warnOnce("stock placement gate ABI unavailable: " + failure);
				return null;
			}
		}
	}

	public static void height(PlacementContext context, BlockPos origin, Heightmap.Types map, Consumer<BlockPos> downstream) {
		// Vanilla snapshots X/Z before exposing the original query to the level.
		int x = origin.getX(), z = origin.getZ();
		int y = context.getHeight(map, x, z);
		int minY = context.getMinY();
		if (decide(HEIGHTMAP, y, minY, 0.0F)) downstream.accept(new BlockPos(x, y, z));
	}

	public static boolean rarity(int chance, float draw) {
		return decide(RARITY, chance, 0, draw);
	}

	private static boolean decide(int op, int first, int minY, float draw) {
		int result = -1;
		try {
			result = (int) Binding.CHECK.invokeExact(op, first, minY, draw);
		} catch (Throwable failure) {
			Rustgen.warnOnce("native stock placement gate failed: " + failure);
		}
		boolean valid = result == 0 || result == 1;
		if (valid && WITNESS) {
			if (op == HEIGHTMAP) HEIGHT.increment();
			else RARE.increment();
		}
		if (!valid || NativeSurface.MODE == NativeSurface.Mode.VERIFY) {
			// The observation has already happened: never run an original
			// method which would query the world or RNG a second time.
			boolean java = op == HEIGHTMAP ? first > minY : draw < 1.0F / first;
			if (valid) {
				VERIFIED.increment();
				if ((result != 0) != java) {
					MISMATCHES.increment();
					Rustgen.warnOnce("stock placement gate MISMATCH: Java result retained");
				}
			}
			return java;
		}
		return result != 0;
	}
}
