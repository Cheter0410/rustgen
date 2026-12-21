package com.cheter0410.rustgen;

import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.invoke.MethodHandle;
import java.util.concurrent.atomic.LongAdder;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Vec3i;
import net.minecraft.world.level.block.Mirror;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructurePlaceSettings;
import org.jspecify.annotations.Nullable;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_INT;

/** Batch only the two-location template bounds and connector calls, never block transforms. */
public final class NativeStructureTemplatePair {
	private static final boolean ENABLED = Boolean.getBoolean("rustgen.structureTemplatePairs");
	private static final boolean WITNESS = Boolean.getBoolean("rustgen.structureTemplatePairsWitness");
	private static final int WORDS = 20;
	private static final int OUT = 14;
	static final LongAdder NATIVE_BOUNDS = new LongAdder();
	static final LongAdder NATIVE_CONNECTORS = new LongAdder();
	static final LongAdder MISMATCHES = new LongAdder();

	private NativeStructureTemplatePair() { }

	private record Buffer(int[] words, MemorySegment segment) {
		static Buffer create() {
			var words = new int[WORDS];
			return new Buffer(words, MemorySegment.ofArray(words));
		}
	}

	private static final class Binding {
		static final @Nullable MethodHandle PAIR = bind();
		static final ThreadLocal<Buffer> BUFFER = ThreadLocal.withInitial(Buffer::create);
		private static @Nullable MethodHandle bind() {
			try {
				var lib = Native.optionalSymbols();
				if (lib == null) return null;
				return lib.find("wg_structure_template_pair_v1").map(symbol -> Linker.nativeLinker().downcallHandle(
					symbol, FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT), Linker.Option.critical(true))).orElse(null);
			} catch (Exception | LinkageError failure) {
				Rustgen.warnOnce("native structure template pair unavailable: " + failure);
				return null;
			}
		}
	}

	public static boolean direct() {
		return ENABLED && NativeSurface.MODE == NativeSurface.Mode.NATIVE && Binding.PAIR != null;
	}

	public static boolean verify() {
		return ENABLED && NativeSurface.MODE == NativeSurface.Mode.VERIFY && Binding.PAIR != null;
	}

	private static boolean exact(@Nullable BlockPos position) {
		return position != null && position.getClass() == BlockPos.class;
	}

	private static boolean safe(@Nullable StructurePlaceSettings settings) {
		return settings != null && settings.getClass() == StructurePlaceSettings.class;
	}

	private static boolean write(int[] words, int at, BlockPos point, Mirror mirror, Rotation rot, BlockPos pivot) {
		if (!exact(point) || !exact(pivot) || mirror == null || rot == null) return false;
		words[at] = switch (mirror) { case NONE -> 0; case LEFT_RIGHT -> 1; case FRONT_BACK -> 2; };
		words[at+1] = switch (rot) {
			case NONE -> 0; case COUNTERCLOCKWISE_90 -> 1; case CLOCKWISE_90 -> 2; case CLOCKWISE_180 -> 3;
		};
		words[at+2] = point.getX();
		words[at+3] = point.getY();
		words[at+4] = point.getZ();
		words[at+5] = pivot.getX();
		words[at+6] = pivot.getZ();
		return true;
	}

	private static boolean call(Buffer buffer, LongAdder dispatches) {
		try {
			if ((int) Binding.PAIR.invokeExact(buffer.segment(), WORDS) != 0) return false;
			if (WITNESS) dispatches.increment();
			return true;
		} catch (Throwable failure) {
			Rustgen.warnOnce("native structure template pair failed: " + failure);
			return false;
		}
	}

	private static @Nullable int[] corners(BlockPos origin, Rotation rotation, BlockPos pivot, Mirror mirror, Vec3i size) {
		if (!exact(origin) || !exact(pivot) || size == null || size.getClass() != Vec3i.class
				|| rotation == null || mirror == null || Binding.PAIR == null) return null;
		var buffer = Binding.BUFFER.get();
		int[] w = buffer.words();
		BlockPos opposite = BlockPos.ZERO.offset(size.offset(-1, -1, -1));
		if (!write(w, 0, BlockPos.ZERO, mirror, rotation, pivot) || !write(w, 7, opposite, mirror, rotation, pivot)) return null;
		return call(buffer, NATIVE_BOUNDS) ? w : null;
	}

	private static BlockPos out(int[] w, int at) {
		return new BlockPos(w[at], w[at+1], w[at+2]);
	}

	public static @Nullable BoundingBox bounds(BlockPos origin, Rotation rotation, BlockPos pivot, Mirror mirror, Vec3i size) {
		int[] w = corners(origin, rotation, pivot, mirror, size);
		// Vanilla normalizes corner order before moving. Moving can wrap an
		// interval, and must not go through another box constructor.
		return w == null ? null : BoundingBox.fromCorners(out(w, OUT), out(w, OUT+3)).move(origin);
	}

	public static void checkBounds(BoundingBox javaBox, BlockPos origin, Rotation rotation, BlockPos pivot, Mirror mirror, Vec3i size) {
		if (javaBox == null || javaBox.getClass() != BoundingBox.class) return;
		int[] w = corners(origin, rotation, pivot, mirror, size);
		if (w == null) return;
		if (javaBox.minX() != (Math.min(w[OUT], w[OUT+3]) + origin.getX()) || javaBox.maxX() != (Math.max(w[OUT], w[OUT+3]) + origin.getX())
				|| javaBox.minY() != (Math.min(w[OUT+1], w[OUT+4]) + origin.getY()) || javaBox.maxY() != (Math.max(w[OUT+1], w[OUT+4]) + origin.getY())
				|| javaBox.minZ() != (Math.min(w[OUT+2], w[OUT+5]) + origin.getZ()) || javaBox.maxZ() != (Math.max(w[OUT+2], w[OUT+5]) + origin.getZ())) {
			mismatch("bounds");
		}
	}

	public static @Nullable BlockPos connectors(StructurePlaceSettings a, BlockPos pa, StructurePlaceSettings b, BlockPos pb) {
		if (!safe(a) || !safe(b) || !exact(pa) || !exact(pb) || Binding.PAIR == null) return null;
		var buffer = Binding.BUFFER.get();
		int[] w = buffer.words();
		if (!write(w, 0, pa, a.getMirror(), a.getRotation(), a.getRotationPivot())
				|| !write(w, 7, pb, b.getMirror(), b.getRotation(), b.getRotationPivot())) return null;
		if (!call(buffer, NATIVE_CONNECTORS)) return null;
		// Original no-transform returns the same BlockPos object. subtract()
		// also returns its receiver on zero, so keep that identity when relevant.
		BlockPos first = w[0] == 0 && w[1] == 0 ? pa : out(w, OUT);
		BlockPos second = w[7] == 0 && w[8] == 0 ? pb : out(w, OUT+3);
		return first.subtract(second);
	}

	public static void checkConnectors(BlockPos javaPos, StructurePlaceSettings a, BlockPos pa, StructurePlaceSettings b, BlockPos pb) {
		BlockPos expected = connectors(a, pa, b, pb);
		if (expected != null && !expected.equals(javaPos)) mismatch("connector pair");
	}

	private static void mismatch(String what) {
		MISMATCHES.increment();
		Rustgen.warnOnce("structure template pair MISMATCH (" + what + "): verified Java retained");
	}
}
