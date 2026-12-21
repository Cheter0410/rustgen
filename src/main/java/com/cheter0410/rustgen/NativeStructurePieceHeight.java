package com.cheter0410.rustgen;

import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.invoke.MethodHandle;
import java.util.concurrent.atomic.LongAdder;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import org.jspecify.annotations.Nullable;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_INT;

/** Native altitude arithmetic; the caller's RNG and actual piece mutations stay Java. */
public final class NativeStructurePieceHeight {
	private static final boolean ENABLED = Boolean.getBoolean("rustgen.structurePieceHeight");
	private static final boolean WITNESS = Boolean.getBoolean("rustgen.structurePieceHeightWitness");
	public static final int BELOW_SEA = 0;
	public static final int INSIDE_RANGE = 1;
	static final LongAdder NATIVE_PLANS = new LongAdder();
	static final LongAdder NATIVE_DRAW_BOUNDS = new LongAdder();
	static final LongAdder VERIFIED_MOVES = new LongAdder();
	static final LongAdder MISMATCHES = new LongAdder();

	private NativeStructurePieceHeight() { }

	private static final class Binding {
		static final @Nullable MethodHandle PLAN = bind();
		private static @Nullable MethodHandle bind() {
			try {
				var library = Native.optionalSymbols();
				if (library == null) return null;
				return library.find("wg_structure_piece_height_v1").map(symbol -> Linker.nativeLinker().downcallHandle(symbol,
					FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, ADDRESS),
					Linker.Option.critical(true))).orElse(null);
			} catch (Exception | LinkageError failure) {
				Rustgen.warnOnce("native structure piece height unavailable: " + failure);
				return null;
			}
		}
	}

	public static boolean direct() {
		return ENABLED && NativeSurface.MODE == NativeSurface.Mode.NATIVE && Binding.PLAN != null;
	}

	public static boolean verify() {
		return ENABLED && NativeSurface.MODE == NativeSurface.Mode.VERIFY && Binding.PLAN != null;
	}

	private record Shift(int base, int bound, boolean draw) { }
	public record Draw(int bound, int value) { }

	private static @Nullable Shift plan(int mode, int a, int b, int padding, BoundingBox box) {
		if (box.getClass() != BoundingBox.class || Binding.PLAN == null) return null;
		try {
			var out = new int[3];
			if ((int) Binding.PLAN.invokeExact(mode, a, b, padding, box.minY(), box.maxY(), MemorySegment.ofArray(out)) != 0
					|| (out[2] != 0 && out[2] != 1)) return null;
			if (WITNESS) {
				NATIVE_PLANS.increment();
				if (out[2] == 1) NATIVE_DRAW_BOUNDS.increment();
			}
			return new Shift(out[0], out[1], out[2] == 1);
		} catch (Throwable failure) {
			Rustgen.warnOnce("native structure piece height failed: " + failure);
			return null;
		}
	}

	public static int shift(int mode, int a, int b, int padding, BoundingBox box, RandomSource rng) {
		Shift plan = plan(mode, a, b, padding, box);
		if (plan != null) return plan.base() + (plan.draw() ? rng.nextInt(plan.bound()) : 0);
		// The original builder already looked up the bounds. Preserve its
		// signed overflowing arithmetic, and don't re-read any pieces.
		if (mode == BELOW_SEA) {
			int limit = a - padding;
			int ceiling = box.getYSpan() + b + 1;
			if (ceiling < limit) ceiling += rng.nextInt(limit - ceiling);
			return ceiling - box.maxY();
		}
		int free = b - a + 1 - box.getYSpan();
		int bottom = free > 1 ? a + rng.nextInt(free) : a;
		return bottom - box.minY();
	}

	public static void check(int mode, int a, int b, int padding, BoundingBox box, @Nullable Draw original, int delta) {
		Shift plan = plan(mode, a, b, padding, box);
		if (plan == null) return;
		if (WITNESS) VERIFIED_MOVES.increment();
		if ((plan.draw() != (original != null)) || (original != null && plan.bound() != original.bound())
				|| delta != plan.base() + (original != null ? original.value() : 0)) {
			MISMATCHES.increment();
			Rustgen.warnOnce("structure piece height MISMATCH: verified Java move retained");
		}
	}
}
