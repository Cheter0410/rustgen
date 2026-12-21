package com.cheter0410.rustgen;

import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.invoke.MethodHandle;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Consumer;
import net.minecraft.core.BlockPos;
import net.minecraft.util.RandomSource;

import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;

/** Rust maps the two live offsets; Java keeps the original interleaved getter/RNG order. */
public final class NativeInSquarePlacement {
	private static final boolean ENABLED = Boolean.getBoolean("rustgen.inSquarePlacement");
	private static final boolean WITNESS = Boolean.getBoolean("rustgen.inSquarePlacementWitness");
	static final LongAdder CALLS = new LongAdder(), VERIFIED = new LongAdder(), MISMATCHES = new LongAdder();

	private NativeInSquarePlacement() { }

	private static final class Binding {
		static final MethodHandle POS = bind();

		private static MethodHandle bind() {
			try {
				var lib = Native.optionalSymbols();
				return lib == null ? null : lib.find("wg_stock_in_square_v1")
					.map(symbol -> Linker.nativeLinker().downcallHandle(symbol,
						FunctionDescriptor.of(JAVA_LONG, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT),
						Linker.Option.critical(false)))
					.orElse(null);
			} catch (Exception | LinkageError error) {
				Rustgen.warnOnce("native in-square placement ABI unavailable: " + error);
				return null;
			}
		}
	}

	public static boolean tryPlace(RandomSource random, BlockPos origin, Consumer<BlockPos> downstream) {
		if (!ENABLED || NativeSurface.MODE == NativeSurface.Mode.OFF || Binding.POS == null) return false;
		int dx = random.nextInt(16);
		int x = origin.getX();
		int dz = random.nextInt(16);
		int z = origin.getZ();
		int y = origin.getY();
		boolean nativeResult = true;
		long pair = 0;
		try {
			pair = (long) Binding.POS.invokeExact(x, z, dx, dz);
			if (WITNESS) CALLS.increment();
		} catch (Throwable failure) {
			nativeResult = false;
			Rustgen.warnOnce("native in-square placement failed: " + failure);
		}
		int placedX = (int) (pair >>> 32), placedZ = (int) pair;
		if (!nativeResult || NativeSurface.MODE == NativeSurface.Mode.VERIFY) {
			int refX = x + dx, refZ = z + dz;
			if (nativeResult) {
				VERIFIED.increment();
				if (placedX != refX || placedZ != refZ) {
					MISMATCHES.increment();
					Rustgen.warnOnce("in-square placement MISMATCH: Java coordinates retained");
				}
			}
			placedX = refX; placedZ = refZ;
		}
		// Unlike BlockPos.offset(0,0,0), this modifier always makes a new position.
		downstream.accept(new BlockPos(placedX, y, placedZ));
		return true;
	}
}
