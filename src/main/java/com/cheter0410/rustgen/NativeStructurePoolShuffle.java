package com.cheter0410.rustgen;

import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.invoke.MethodHandle;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Function;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.levelgen.LegacyRandomSource;
import net.minecraft.world.level.levelgen.PositionalRandomFactory;
import net.minecraft.world.level.levelgen.WorldgenRandom;
import net.minecraft.world.level.levelgen.structure.pools.StructureTemplatePool;
import org.jspecify.annotations.Nullable;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_INT;

/** Rust permutes base and fallback jigsaw pool copies; the actual Java RNG retains every draw. */
public final class NativeStructurePoolShuffle {
	private static final boolean ENABLED = Boolean.getBoolean("rustgen.structurePoolShuffle");
	private static final boolean WITNESS = Boolean.getBoolean("rustgen.structurePoolShuffleWitness");
	private static final int MAX = 16_384;
	static final LongAdder BATCHES = new LongAdder();
	static final LongAdder ENTRIES = new LongAdder();
	static final LongAdder VERIFIED = new LongAdder();
	static final LongAdder MISMATCHES = new LongAdder();

	private NativeStructurePoolShuffle() {}

	private static final class Binding {
		static final @Nullable MethodHandle SHUFFLE = bind();
		private static @Nullable MethodHandle bind() {
			try {
				var lib = Native.optionalSymbols();
				if (lib == null) return null;
				return lib.find("wg_structure_pool_shuffle_v1").map(symbol -> Linker.nativeLinker().downcallHandle(
					symbol, FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, JAVA_INT),
					Linker.Option.critical(true))).orElse(null);
			} catch (Exception | LinkageError failure) {
				Rustgen.warnOnce("native stock jigsaw pool shuffle unavailable: " + failure);
				return null;
			}
		}
	}

	public static boolean eligible(Object pool, ObjectArrayList<?> items, RandomSource random) {
		if (!ENABLED || NativeSurface.MODE == NativeSurface.Mode.OFF || Binding.SHUFFLE == null
				|| pool.getClass() != StructureTemplatePool.class || items == null || items.getClass() != ObjectArrayList.class
				|| random == null) return false;
		int size = items.size();
		var rng = random.getClass();
		return size >= 2 && size <= MAX && (rng == WorldgenRandom.class || rng == LegacyRandomSource.class);
	}

	public static boolean verifying() { return NativeSurface.MODE == NativeSurface.Mode.VERIFY; }

	private static int @Nullable [] nativeOrder(int[] draws, int size) {
		var order = new int[size];
		Arrays.fill(order,-1);
		try {
			if ((int) Binding.SHUFFLE.invokeExact(MemorySegment.ofArray(draws),MemorySegment.ofArray(order),size) != size) {
				return null;
			}
		} catch (Throwable failure) {
			Rustgen.warnOnce("native stock jigsaw pool shuffle failed: " + failure);
			return null;
		}
		boolean[] seen = new boolean[size];
		for (int dest : order) {
			if (dest < 0 || dest >= size || seen[dest]) return null;
			seen[dest] = true;
		}
		if (WITNESS) {
			BATCHES.increment();
			ENTRIES.add(size);
		}
		return order;
	}

	private static <T> void javaSwap(ObjectArrayList<T> copy, int bound, int draw) {
		int last = bound - 1;
		copy.set(last,copy.set(draw,copy.get(last)));
	}

	public static <T> ObjectArrayList<T> shuffle(ObjectArrayList<T> templates, RandomSource originalRandom) {
		// Original Util.shuffledCopy duplicates the weighted list before any
		// draws. This exact Fastutil copy is private until it is returned.
		var copy = new ObjectArrayList<T>(templates);
		int size = copy.size();
		var draws = new int[size-1];
		for (int bound = size; bound > 1; bound--) {
			int draw = originalRandom.nextInt(bound);
			draws[size-bound] = draw;
			if (draw < 0 || draw >= bound) {
				// Abnormal delegate: replay only existing private swaps, then
				// resume the original coupling; never hide its exception/extra index.
				for (int replay = size; replay >= bound; replay--) javaSwap(copy,replay,draws[size-replay]);
				for (int rest = bound - 1; rest > 1; rest--) javaSwap(copy,rest,originalRandom.nextInt(rest));
				return copy;
			}
		}
		var order = nativeOrder(draws,size);
		if (order == null) {
			for (int bound = size; bound > 1; bound--) javaSwap(copy,bound,draws[size-bound]);
			return copy;
		}
		var originalOrder = Arrays.copyOf(copy.elements(),size);
		for (int i = 0; i < size; i++) copy.set(i,originalOrder[order[i]]);
		return copy;
	}

	public static <T> List<T> verify(ObjectArrayList<T> source, RandomSource originalRandom,
			Function<RandomSource,List<T>> original) {
		int size = source.size();
		var originalOrder = Arrays.copyOf(source.elements(),size);
		var tape = new DrawTape(originalRandom,size);
		// Use the real Util.shuffledCopy and its actual swaps; forwarding the
		// RNG records without changing its draw API, counts or resulting state.
		var java = original.apply(tape);
		if (!tape.valid || tape.saw != size-1) return java;
		var order = nativeOrder(tape.draws,size);
		if (order == null) return java;
		boolean same = java.size() == size;
		for (int i = 0; same && i < size; i++) same = java.get(i) == originalOrder[order[i]];
		if (WITNESS) VERIFIED.increment();
		if (!same) {
			MISMATCHES.increment();
			Rustgen.warnOnce("native Jigsaw pool shuffle MISMATCH: kept original Java order");
		}
		return java;
	}

	private static final class DrawTape implements RandomSource {
		private final RandomSource original;
		private final int[] draws;
		private final int size;
		private int saw;
		private boolean valid = true;

		private DrawTape(RandomSource original, int size) {
			this.original = original;
			this.size = size;
			this.draws = new int[size-1];
		}

		@Override public int nextInt(int bound) {
			int result = original.nextInt(bound);
			if (saw >= draws.length || bound != size - saw || result < 0 || result >= bound) valid = false;
			if (valid) draws[saw] = result;
			saw++;
			return result;
		}

		// The pinned Util.shuffle calls nextInt(bound) only. If a different
		// Java delegate adds another API, keep forwarding but discard the tape.
		@Override public RandomSource fork() { valid = false; return original.fork(); }
		@Override public PositionalRandomFactory forkPositional() { valid = false; return original.forkPositional(); }
		@Override public void setSeed(long seed) { valid = false; original.setSeed(seed); }
		@Override public int nextInt() { valid = false; return original.nextInt(); }
		@Override public long nextLong() { valid = false; return original.nextLong(); }
		@Override public boolean nextBoolean() { valid = false; return original.nextBoolean(); }
		@Override public float nextFloat() { valid = false; return original.nextFloat(); }
		@Override public double nextDouble() { valid = false; return original.nextDouble(); }
		@Override public double nextGaussian() { valid = false; return original.nextGaussian(); }
	}
}
