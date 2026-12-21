package com.cheter0410.rustgen;

import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.invoke.MethodHandle;
import java.util.Arrays;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Consumer;
import net.minecraft.core.BlockPos;
import net.minecraft.util.RandomSource;
import net.minecraft.util.valueproviders.ConstantInt;
import net.minecraft.util.valueproviders.IntProvider;
import net.minecraft.util.valueproviders.TrapezoidInt;
import net.minecraft.util.valueproviders.UniformInt;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_INT;

/** Native X/Y/Z stock offset sampling, with Java's live RandomSource and position identity. */
public final class NativeOffsetPlacement {
	private static final boolean ENABLED = Boolean.getBoolean("rustgen.offsetPlacement");
	private static final boolean WITNESS = Boolean.getBoolean("rustgen.offsetPlacementWitness");
	private static final int CONSTANT = 1, UNIFORM = 2, TRAPEZOID = 3;
	private static final int VALUE = 0, ADD = 1, DIFFERENCE = 2;
	static final LongAdder PLANS = new LongAdder(), FINISHES = new LongAdder(),
		PLANS_VERIFIED = new LongAdder(), FINISHES_VERIFIED = new LongAdder(), MISMATCHES = new LongAdder();

	private NativeOffsetPlacement() { }

	private record Handles(MethodHandle plan, MethodHandle finish) { }

	private static final class Binding {
		static final Handles HANDLES = lookup();

		static Handles lookup() {
			try {
				var lib = Native.optionalSymbols();
				if (lib == null) return null;
				var plan = lib.find("wg_stock_offset_plan_v1");
				var finish = lib.find("wg_stock_offset_finish_v1");
				if (plan.isEmpty() || finish.isEmpty()) return null;
				var linker = Linker.nativeLinker();
				return new Handles(linker.downcallHandle(plan.orElseThrow(),
					FunctionDescriptor.of(JAVA_INT, ADDRESS), Linker.Option.critical(true)),
					linker.downcallHandle(finish.orElseThrow(),
						FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, JAVA_INT, JAVA_INT, JAVA_INT),
						Linker.Option.critical(true)));
			} catch (Exception | LinkageError error) {
				Rustgen.warnOnce("native offset placement ABI unavailable: " + error);
				return null;
			}
		}
	}

	public static boolean tryPlace(IntProvider x, IntProvider y, IntProvider z, RandomSource random, BlockPos origin,
			Consumer<BlockPos> downstream) {
		if (!ENABLED || NativeSurface.MODE == NativeSurface.Mode.OFF || Binding.HANDLES == null || origin == null) return false;
		boolean immutable = origin.getClass() == BlockPos.class;
		if (!immutable && origin.getClass() != BlockPos.MutableBlockPos.class) return false;
		int[] data = new int[12];
		if (!encode(data, 0, x) || !encode(data, 4, y) || !encode(data, 8, z)) return false;
		boolean verify = NativeSurface.MODE == NativeSurface.Mode.VERIFY;
		int[] reference = verify ? data.clone() : null;
		try {
			if ((int) Binding.HANDLES.plan().invokeExact(MemorySegment.ofArray(data)) != 0) return false;
		} catch (Throwable failure) {
			Rustgen.warnOnce("native offset placement plan failed: " + failure);
			return false;
		}
		for (int i = 0; i < data.length; i += 4) {
			int op = data[i], a = data[i+2], b = data[i+3];
			if (op < VALUE || op > DIFFERENCE || a < 0 || b < 0
					|| (op == VALUE ? a != 0 || b != 0 : a == 0)
					|| (op == DIFFERENCE && b == 0)) return false;
		}
		if (WITNESS) PLANS.increment();
		if (verify) {
			PLANS_VERIFIED.increment();
			referencePlan(reference);
			if (!Arrays.equals(data, reference)) {
				MISMATCHES.increment();
				Rustgen.warnOnce("offset placement plan MISMATCH: original placement retained");
				return false;
			}
		}
		for (int i = 0; i < data.length; i += 4) {
			int bound1 = data[i+2], bound2 = data[i+3];
			data[i+2] = bound1 == 0 ? 0 : random.nextInt(bound1);
			data[i+3] = bound2 == 0 ? 0 : random.nextInt(bound2);
		}
		// In vanilla the original BlockPos.offset call happens only now.
		// In particular, a custom RNG may have moved a stock mutable position.
		int ox = origin.getX(), oy = origin.getY(), oz = origin.getZ();
		int[] coords = new int[3];
		int same = -1;
		try {
			same = (int) Binding.HANDLES.finish().invokeExact(MemorySegment.ofArray(data), MemorySegment.ofArray(coords),
				ox, oy, oz);
		} catch (Throwable failure) {
			Rustgen.warnOnce("native offset placement coordinates failed: " + failure);
		}
		boolean valid = same == 0 || same == 1;
		if (valid && WITNESS) FINISHES.increment();
		if (!valid || verify) {
			int dx = relative(data, 0), dy = relative(data, 4), dz = relative(data, 8);
			int actual = dx == 0 && dy == 0 && dz == 0 ? 1 : 0;
			if (valid) {
				FINISHES_VERIFIED.increment();
				if (same != actual || coords[0] != ox + dx || coords[1] != oy + dy || coords[2] != oz + dz) {
					MISMATCHES.increment();
					Rustgen.warnOnce("offset placement coordinates MISMATCH: Java coordinates retained");
				}
			}
			same = actual;
			coords[0] = ox + dx; coords[1] = oy + dy; coords[2] = oz + dz;
		}
		downstream.accept(immutable && same == 1 ? origin : new BlockPos(coords[0], coords[1], coords[2]));
		return true;
	}

	private static boolean encode(int[] data, int i, IntProvider provider) {
		if (provider instanceof ConstantInt c) {
			data[i] = CONSTANT; data[i+1] = c.value();
		} else if (provider instanceof UniformInt u) {
			data[i] = UNIFORM; data[i+1] = u.minInclusive(); data[i+2] = u.maxInclusive();
		} else if (provider instanceof TrapezoidInt t) {
			data[i] = TRAPEZOID; data[i+1] = t.minInclusive(); data[i+2] = t.maxInclusive(); data[i+3] = t.plateau();
		} else return false;
		return true;
	}

	private static void referencePlan(int[] data) {
		for (int i = 0; i < data.length; i += 4) {
			int op = data[i], min = data[i+1], max = data[i+2], plateau = data[i+3];
			int spread = max - min;
			if (op == CONSTANT) {
				data[i] = VALUE; data[i+2] = data[i+3] = 0;
			} else if (op == TRAPEZOID && plateau == 0 && max == -min) {
				data[i] = DIFFERENCE; data[i+1] = 0; data[i+2] = data[i+3] = max + 1;
			} else if (op == UNIFORM || plateau == spread) {
				data[i] = ADD; data[i+2] = spread + 1; data[i+3] = 0;
			} else {
				int side = (spread - plateau) / 2;
				data[i] = ADD; data[i+2] = spread - side + 1; data[i+3] = side + 1;
			}
		}
	}

	private static int relative(int[] data, int i) {
		return switch (data[i]) {
			case VALUE -> data[i+1];
			case ADD -> data[i+1] + data[i+2] + data[i+3];
			case DIFFERENCE -> data[i+2] - data[i+3];
			default -> throw new AssertionError("Invalid stock offset plan");
		};
	}
}
