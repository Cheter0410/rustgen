package com.cheter0410.rustgen;

import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.invoke.MethodHandle;
import java.util.concurrent.atomic.LongAdder;
import net.minecraft.core.Direction;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import org.jspecify.annotations.Nullable;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_INT;

/** Directional stock geometry only. Java still constructs and normalizes the box. */
public final class NativeStructureBoxOrientation {
	private static final boolean ENABLED = Boolean.getBoolean("rustgen.structureOrientation");
	private static final boolean WITNESS = Boolean.getBoolean("rustgen.structureOrientationWitness");
	public static final int ORIENT = 0;
	public static final int MAKE = 1;
	private static final int WORDS = 17;
	private static final int OUT = 11;
	static final LongAdder NATIVE_ORIENT = new LongAdder();
	static final LongAdder NATIVE_MAKE = new LongAdder();
	static final LongAdder MISMATCHES = new LongAdder();

	private NativeStructureBoxOrientation() { }

	private record Buffer(int[] words, MemorySegment segment) {
		static Buffer create() {
			var words = new int[WORDS];
			return new Buffer(words, MemorySegment.ofArray(words));
		}
	}

	private static final class Binding {
		static final @Nullable MethodHandle BOX = bind();
		static final ThreadLocal<Buffer> BUFFER = ThreadLocal.withInitial(Buffer::create);
		private static @Nullable MethodHandle bind() {
			try {
				var lib = Native.optionalSymbols();
				if (lib == null) return null;
				return lib.find("wg_structure_box_orientation_v1").map(symbol -> Linker.nativeLinker().downcallHandle(
					symbol, FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT), Linker.Option.critical(true))).orElse(null);
			} catch (Exception | LinkageError failure) {
				Rustgen.warnOnce("native structure box orientation unavailable: " + failure);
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

	private static @Nullable int[] geometry(int mode, Direction direction,
			int x, int y, int z, int dx, int dy, int dz, int sx, int sy, int sz) {
		if (direction == null || Binding.BOX == null) return null;
		int code = switch (direction) {
			case SOUTH -> 0;
			case NORTH -> 1;
			case WEST -> 2;
			case EAST -> 3;
			case UP -> 4;
			case DOWN -> 5;
		};
		Buffer buffer = Binding.BUFFER.get();
		int[] words = buffer.words();
		words[0] = mode; words[1] = code;
		words[2] = x; words[3] = y; words[4] = z;
		words[5] = dx; words[6] = dy; words[7] = dz;
		words[8] = sx; words[9] = sy; words[10] = sz;
		try {
			if ((int) Binding.BOX.invokeExact(buffer.segment(), WORDS) != 0) return null;
			if (WITNESS) (mode == ORIENT ? NATIVE_ORIENT : NATIVE_MAKE).increment();
			return words;
		} catch (Throwable failure) {
			Rustgen.warnOnce("native structure box orientation failed: " + failure);
			return null;
		}
	}

	public static @Nullable BoundingBox box(int mode, Direction dir,
			int x, int y, int z, int dx, int dy, int dz, int sx, int sy, int sz) {
		int[] w = geometry(mode, dir, x, y, z, dx, dy, dz, sx, sy, sz);
		if (w == null) return null;
		// Read all primitive arguments before entering the original constructor,
		// which owns wrapping normalization and any diagnostics.
		return new BoundingBox(w[OUT], w[OUT+1], w[OUT+2], w[OUT+3], w[OUT+4], w[OUT+5]);
	}

	public static void check(int mode, Direction dir, BoundingBox original,
			int x, int y, int z, int dx, int dy, int dz, int sx, int sy, int sz) {
		if (original == null || original.getClass() != BoundingBox.class) return;
		int[] w = geometry(mode, dir, x, y, z, dx, dy, dz, sx, sy, sz);
		if (w == null) return;
		// Verify must not construct a second potentially-invalid box and log again.
		if (original.minX() != Math.min(w[OUT], w[OUT+3]) || original.maxX() != Math.max(w[OUT], w[OUT+3])
				|| original.minY() != Math.min(w[OUT+1], w[OUT+4]) || original.maxY() != Math.max(w[OUT+1], w[OUT+4])
				|| original.minZ() != Math.min(w[OUT+2], w[OUT+5]) || original.maxZ() != Math.max(w[OUT+2], w[OUT+5])) {
			MISMATCHES.increment();
			Rustgen.warnOnce("structure box orientation MISMATCH: verified Java box retained");
		}
	}
}
