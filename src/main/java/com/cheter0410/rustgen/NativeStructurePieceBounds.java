package com.cheter0410.rustgen;

import com.cheter0410.rustgen.mixin.StructurePieceBoxAccess;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.invoke.MethodHandle;
import java.util.Iterator;
import java.util.Optional;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Consumer;
import java.util.function.Function;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import org.jspecify.annotations.Nullable;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_INT;

/** One-pass piece box snapshots, with no structure or box cache of our own. */
public final class NativeStructurePieceBounds {
	private static final boolean ENABLED = Boolean.getBoolean("rustgen.structurePieceBounds");
	private static final boolean WITNESS = Boolean.getBoolean("rustgen.structurePieceBoundsWitness");
	private static final int STRIDE = 6;
	private static final int BATCH = 64;
	static final LongAdder NATIVE_BATCHES = new LongAdder();
	static final LongAdder NATIVE_MEMBERS = new LongAdder();
	static final LongAdder MISMATCHES = new LongAdder();

	private NativeStructurePieceBounds() { }

	private static final class Binding {
		static final @Nullable MethodHandle FOLD = bind();
		private static @Nullable MethodHandle bind() {
			try {
				var library = Native.optionalSymbols();
				if (library == null) return null;
				return library.find("wg_structure_piece_bounds_v1").map(symbol -> Linker.nativeLinker().downcallHandle(symbol,
					FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT), Linker.Option.critical(true))).orElse(null);
			} catch (Exception | LinkageError failure) {
				Rustgen.warnOnce("native structure piece bounds unavailable: " + failure);
				return null;
			}
		}
	}

	public static boolean direct() {
		return ENABLED && NativeSurface.MODE == NativeSurface.Mode.NATIVE && Binding.FOLD != null;
	}

	public static boolean verify() {
		return ENABLED && NativeSurface.MODE == NativeSurface.Mode.VERIFY && Binding.FOLD != null;
	}

	public static Optional<BoundingBox> reduce(Iterable<BoundingBox> source,
			Function<Iterable<BoundingBox>, Optional<BoundingBox>> javaFallback) {
		var boxes = source.iterator();
		if (!boxes.hasNext()) return Optional.empty();
		BoundingBox first = boxes.next();
		Window group = new Window();
		if (!group.first(first)) {
			// Keep vanilla's first-box validation/normalization (and exceptions)
			// for unknown shapes without consuming the original iterator twice.
			return javaFallback.apply(() -> new Iterator<>() {
				private boolean pending = true;
				@Override public boolean hasNext() { return pending || boxes.hasNext(); }
				@Override public BoundingBox next() {
					if (!pending) return boxes.next();
					pending = false;
					return first;
				}
				@Override public void forEachRemaining(Consumer<? super BoundingBox> action) {
					if (pending) action.accept(next());
					boxes.forEachRemaining(action);
				}
			});
		}
		BoundingBox firstCopy = group.box();
		boxes.forEachRemaining(box -> {
			if (box == null) firstCopy.encapsulate((BoundingBox) null); // original null failure
			group.add(box);
		});
		group.finish();
		if (!group.seenRest) return Optional.of(firstCopy);
		return Optional.of(group.box());
	}

	public static final class Window {
		private final int[] data = new int[STRIDE * (BATCH + 2)];
		private final MemorySegment segment = MemorySegment.ofArray(data);
		private int size;
		private boolean seenFirst;
		private boolean seenRest;
		private boolean javaOnly;

		private boolean first(@Nullable BoundingBox box) {
			seenFirst = true;
			if (box == null || box.getClass() != BoundingBox.class) {
				javaOnly = true;
				return false;
			}
			snapshot(box, 0);
			javaOnly = invalid(0);
			return !javaOnly;
		}

		private void snapshot(BoundingBox box, int i) {
			// The original reducer reads fields directly, even on subclasses.
			StructurePieceBoxAccess raw = (StructurePieceBoxAccess) box;
			data[i] = raw.rustgen$pieceMinX();
			data[i + 1] = raw.rustgen$pieceMinY();
			data[i + 2] = raw.rustgen$pieceMinZ();
			data[i + 3] = raw.rustgen$pieceMaxX();
			data[i + 4] = raw.rustgen$pieceMaxY();
			data[i + 5] = raw.rustgen$pieceMaxZ();
		}

		private boolean invalid(int i) {
			return data[i] > data[i + 3] || data[i + 1] > data[i + 4] || data[i + 2] > data[i + 5];
		}

		private void add(BoundingBox member) {
			seenRest = true;
			int start = (++size) * STRIDE;
			snapshot(member, start);
			if (member.getClass() != BoundingBox.class || invalid(start)) {
				javaOnly = true;
			}
			if (size == BATCH || javaOnly) finish();
		}

		private void observe(@Nullable BoundingBox box) {
			if (!seenFirst) first(box);
			else if (!javaOnly && box != null) add(box);
			else if (box == null) javaOnly = true;
		}

		private BoundingBox box() {
			return new BoundingBox(data[0], data[1], data[2], data[3], data[4], data[5]);
		}

		private void finish() {
			if (size == 0) return;
			if (!javaOnly) {
				try {
					if ((int) Binding.FOLD.invokeExact(segment, size) == size) {
						System.arraycopy(data, (size + 1) * STRIDE, data, 0, STRIDE);
						if (WITNESS) {
							NATIVE_BATCHES.increment();
							NATIVE_MEMBERS.add(size);
						}
						size = 0;
						return;
					}
				} catch (Throwable failure) {
					Rustgen.warnOnce("native structure piece bounds failed: " + failure);
				}
				javaOnly = true;
			}
			// No repeated piece callback, even on an ABI error or odd snapshot.
			for (int b = 1; b <= size; b++) {
				int at = b * STRIDE;
				for (int dim = 0; dim < 3; dim++) {
					data[dim] = Math.min(data[dim], data[at + dim]);
					data[dim + 3] = Math.max(data[dim + 3], data[at + dim + 3]);
				}
			}
			size = 0;
		}

		public Iterable<BoundingBox> observe(Iterable<BoundingBox> in) {
			return () -> new Iterator<>() {
				private final Iterator<BoundingBox> source = in.iterator();
				@Override public boolean hasNext() { return source.hasNext(); }
				@Override public BoundingBox next() {
					BoundingBox box = source.next();
					Window.this.observe(box);
					return box;
				}
				@Override public void forEachRemaining(Consumer<? super BoundingBox> action) {
					source.forEachRemaining(box -> {
						Window.this.observe(box);
						action.accept(box);
					});
				}
			};
		}

		public void check(Optional<BoundingBox> javaResult) {
			finish();
			if (!javaOnly && seenFirst && (javaResult.isEmpty() || !box().equals(javaResult.get()))) {
				MISMATCHES.increment();
				Rustgen.warnOnce("structure piece bounds MISMATCH: verified Java box retained");
			}
		}
	}
}
