package com.cheter0410.rustgen;

import com.cheter0410.rustgen.mixin.StructurePieceBoxAccess;
import com.cheter0410.rustgen.mixin.StructurePieceCollisionAccess;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.invoke.MethodHandle;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.LongAdder;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.StructurePiece;
import org.jspecify.annotations.Nullable;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_INT;

/** Rust first-hit search only across stock, getter-free box snapshots. */
public final class NativeStructurePieceCollision {
	private static final boolean ENABLED = Boolean.getBoolean("rustgen.structurePieceCollision");
	private static final boolean WITNESS = Boolean.getBoolean("rustgen.structurePieceCollisionWitness");
	private static final int BATCH = 64;
	private static final int STRIDE = 6;
	static final LongAdder NATIVE_BATCHES = new LongAdder();
	static final LongAdder NATIVE_CANDIDATES = new LongAdder();
	static final LongAdder MISMATCHES = new LongAdder();

	private static final ClassValue<Boolean> STOCK_GETTER = new ClassValue<>() {
		@Override protected Boolean computeValue(Class<?> type) {
			try {
				return type.getMethod("getBoundingBox").getDeclaringClass() == StructurePiece.class;
			} catch (ReflectiveOperationException | SecurityException | LinkageError failure) {
				return false;
			}
		}
	};

	private NativeStructurePieceCollision() { }

	private static final class Binding {
		static final @Nullable MethodHandle FIRST = bind();
		private static @Nullable MethodHandle bind() {
			try {
				var lib = Native.optionalSymbols();
				if (lib == null) return null;
				return lib.find("wg_structure_piece_collision_v1").map(symbol -> Linker.nativeLinker().downcallHandle(
					symbol, FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT), Linker.Option.critical(true))).orElse(null);
			} catch (Exception | LinkageError failure) {
				Rustgen.warnOnce("native structure piece collision unavailable: " + failure);
				return null;
			}
		}
	}

	public static boolean direct() {
		return ENABLED && NativeSurface.MODE == NativeSurface.Mode.NATIVE && Binding.FIRST != null;
	}

	public static boolean verify() {
		return ENABLED && NativeSurface.MODE == NativeSurface.Mode.VERIFY && Binding.FIRST != null;
	}

	public static boolean eligible(List<StructurePiece> pieces, BoundingBox query) {
		return pieces != null && pieces.getClass() == ArrayList.class && pieces.size() >= 2 && exact(query);
	}

	private static boolean exact(@Nullable BoundingBox box) {
		return box != null && box.getClass() == BoundingBox.class;
	}

	private static boolean pure(@Nullable StructurePiece piece) {
		return piece != null && STOCK_GETTER.get(piece.getClass());
	}

	private static class Batch {
		private final int[] data = new int[STRIDE * (BATCH + 1)];
		private final MemorySegment segment = MemorySegment.ofArray(data);
		private final StructurePiece[] pieces = new StructurePiece[BATCH];
		private int size;

		private void snapshot(BoundingBox box, int offset) {
			var raw = (StructurePieceBoxAccess) box;
			data[offset] = raw.rustgen$pieceMinX();
			data[offset+1] = raw.rustgen$pieceMinY();
			data[offset+2] = raw.rustgen$pieceMinZ();
			data[offset+3] = raw.rustgen$pieceMaxX();
			data[offset+4] = raw.rustgen$pieceMaxY();
			data[offset+5] = raw.rustgen$pieceMaxZ();
		}

		private void add(StructurePiece piece, BoundingBox box, BoundingBox query) {
			if (size == 0) snapshot(query, 0);
			pieces[size++] = piece;
			snapshot(box, size * STRIDE);
		}

		private int firstIndex() {
			if (size >= 2) {
				try {
					int index = (int) Binding.FIRST.invokeExact(segment, size);
					if (index >= -1 && index < size) {
						if (WITNESS) {
							NATIVE_BATCHES.increment();
							NATIVE_CANDIDATES.add(size);
						}
						return index;
					}
				} catch (Throwable failure) {
					Rustgen.warnOnce("native structure piece collision failed: " + failure);
				}
			}
			// Single box or optional ABI error: only compare already-read raw
			// coordinates; never invoke any Piece a second time.
			for (int i = 0; i < size; i++) {
				int b = (i+1) * STRIDE;
				if (data[b+3] >= data[0] && data[b] <= data[3] && data[b+4] >= data[1]
						&& data[b+1] <= data[4] && data[b+5] >= data[2] && data[b+2] <= data[5]) return i;
			}
			return -1;
		}

		private @Nullable StructurePiece take() {
			int index = firstIndex();
			StructurePiece result = index < 0 ? null : pieces[index];
			Arrays.fill(pieces, 0, size, null);
			size = 0;
			return result;
		}
	}

	public static @Nullable StructurePiece find(List<StructurePiece> pieces, BoundingBox query) {
		var group = new Batch();
		for (Object element : pieces) {
			StructurePiece piece = element instanceof StructurePiece typed ? typed : null;
			// The inherited getBoundingBox is exactly a field read. Never call
			// a virtual getter past an earlier hit, even during preflight.
			BoundingBox raw = pure(piece) ? ((StructurePieceCollisionAccess) piece).rustgen$collisionBox() : null;
			if (exact(raw)) {
				group.add(piece, raw, query);
				if (group.size == BATCH) {
					StructurePiece hit = group.take();
					if (hit != null) return hit;
				}
			} else {
				StructurePiece hit = group.take();
				if (hit != null) return hit;
				// Null / overridden accessors / foreign bounding-box semantics
				// keep the original Java action at this exact decision point.
				StructurePiece original = (StructurePiece) element;
				if (original.getBoundingBox().intersects(query)) return original;
			}
		}
		return group.take();
	}

	public static final class Verification {
		private final Batch group = new Batch();
		private @Nullable StructurePiece originalHit;

		public void observe(StructurePiece piece, BoundingBox box, BoundingBox query, boolean original) {
			if (!pure(piece) || !exact(box)) {
				check();
				return;
			}
			group.add(piece, box, query);
			if (original) originalHit = piece;
			if (group.size == BATCH || original) check();
		}

		public void check() {
			if (group.take() != originalHit) {
				MISMATCHES.increment();
				Rustgen.warnOnce("structure piece collision MISMATCH: verified Java first hit retained");
			}
			originalHit = null;
		}
	}
}
