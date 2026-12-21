package com.cheter0410.rustgen;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Function;
import net.minecraft.SharedConstants;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.LegacyRandomSource;
import net.minecraft.world.level.levelgen.PositionalRandomFactory;
import net.minecraft.world.level.levelgen.XoroshiroRandomSource;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_BYTE;
import static java.lang.foreign.ValueLayout.JAVA_INT;

/** Optional 26.3 Rust clay bands; Java owns the world RNG and BlockState objects. */
public final class NativeClayBands {
	private static final boolean ENABLED = StockFeatureScope.enabled("rustgen.surfaceClayBands");
	private static final String SURFACE_MODE = System.getProperty("rustgen.mode", "native");
	private static final int COUNT = 192;
	private static final int INT = 0, INCLUSIVE = 1, BOOLEAN = 2;
	private static final FunctionDescriptor DRAW_DESC = FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT);
	private static final LongAdder NATIVE = new LongAdder(), VERIFIED = new LongAdder(), FALLBACK = new LongAdder(), MISMATCH = new LongAdder();

	private NativeClayBands() {}

	private record Hooks(Linker linker, MethodHandle generate, MethodHandle draw, BlockState[] palette) {
		static final Hooks INSTANCE = bind();

		private static Hooks bind() {
			try {
				if (!"26.3".equals(SharedConstants.getCurrentVersion().id())) return null;
				var library = Native.optionalSymbols();
				if (library == null) return null;
				var symbol = library.find("wg_clay_bands_v1");
				if (symbol.isEmpty()) return null;
				var linker = Linker.nativeLinker();
				var generate = linker.downcallHandle(symbol.get(), FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, JAVA_INT));
				var draw = MethodHandles.lookup().findVirtual(Call.class, "draw", MethodType.methodType(int.class, int.class, int.class, int.class));
				var colors = Blocks.DYED_TERRACOTTA;
				return new Hooks(linker, generate, draw, new BlockState[]{Blocks.TERRACOTTA.defaultBlockState(),
					colors.orange().defaultBlockState(), colors.yellow().defaultBlockState(), colors.brown().defaultBlockState(),
					colors.red().defaultBlockState(), colors.white().defaultBlockState(), colors.lightGray().defaultBlockState()});
			} catch (Exception | LinkageError unavailable) {
				Rustgen.warnOnce("native clay bands unavailable, using Java: " + unavailable);
				return null;
			}
		}
	}

	/** Java owns the RNG; once a draw occurred no repeat or native-to-Java rerun is permitted. */
	public static BlockState[] route(RandomSource random, Function<RandomSource, BlockState[]> original) {
		if (!ENABLED || "off".equalsIgnoreCase(SURFACE_MODE)) return original.apply(random);
		Class<?> type = random.getClass();
		var hooks = Hooks.INSTANCE;
		if (hooks == null || type != LegacyRandomSource.class && type != XoroshiroRandomSource.class) {
			FALLBACK.increment();
			return original.apply(random);
		}
		if ("verify".equalsIgnoreCase(SURFACE_MODE)) {
			var recorder = new Recorder(random);
			BlockState[] reference = original.apply(recorder);
			var replay = new Replay(recorder.trace);
			try {
				if (!Arrays.equals(reference, nativeBands(replay::draw)) || replay.cursor != recorder.trace.size()) {
					throw new IllegalStateException("different clay bands or draw count");
				}
				VERIFIED.increment();
			} catch (RuntimeException | LinkageError mismatch) {
				MISMATCH.increment();
				Rustgen.warnOnce("clay bands MISMATCH: " + mismatch);
			}
			return reference;
		}
		BlockState[] bands = nativeBands(random);
		NATIVE.increment();
		return bands;
	}

	static BlockState[] nativeBands(RandomSource random) {
		return nativeBands((kind, a, b) -> switch (kind) {
			case INT -> random.nextInt(a);
			case INCLUSIVE -> random.nextIntBetweenInclusive(a, b);
			case BOOLEAN -> random.nextBoolean() ? 1 : 0;
			default -> throw new IllegalArgumentException("unknown clay band RNG operation " + kind);
		});
	}

	private static BlockState[] nativeBands(Draws draws) {
		var hooks = Hooks.INSTANCE;
		var call = new Call(draws);
		try (Arena arena = Arena.ofConfined()) {
			// This callback belongs to the current synchronous invocation, not shared RNG state.
			var stub = hooks.linker.upcallStub(hooks.draw.bindTo(call), DRAW_DESC, arena);
			MemorySegment out = arena.allocate(COUNT);
			int count = (int) hooks.generate.invokeExact(stub, out, COUNT);
			if (call.failure != null) throw call.failure;
			if (count != COUNT) throw new IllegalStateException("native clay bands returned " + count);
			var result = new BlockState[COUNT];
			for (int i = 0; i < COUNT; i++) result[i] = hooks.palette[out.getAtIndex(JAVA_BYTE, i)];
			return result;
		} catch (Throwable failure) {
			if (failure instanceof RuntimeException runtime) throw runtime;
			if (failure instanceof Error error) throw error;
			throw new IllegalStateException("native clay bands failed", failure);
		}
	}

	@FunctionalInterface private interface Draws { int draw(int kind, int a, int b); }

	private static final class Call {
		final Draws draws;
		Throwable failure;
		Call(Draws draws) { this.draws = draws; }
		int draw(int kind, int a, int b) {
			try {
				return draws.draw(kind, a, b);
			} catch (Throwable t) {
				failure = t;
				return -1; // Never unwind through the native callback.
			}
		}
	}

	record Draw(int kind, int a, int b, int value) {}

	static final class Recorder implements RandomSource {
		private final RandomSource source;
		final List<Draw> trace = new ArrayList<>();
		Recorder(RandomSource source) { this.source = source; }
		private int record(int kind, int a, int b, int value) {
			trace.add(new Draw(kind, a, b, value));
			return value;
		}
		@Override public int nextInt(int bound) { return record(INT, bound, 0, source.nextInt(bound)); }
		@Override public int nextIntBetweenInclusive(int a, int b) { return record(INCLUSIVE, a, b, source.nextIntBetweenInclusive(a, b)); }
		@Override public boolean nextBoolean() { return record(BOOLEAN, 0, 0, source.nextBoolean() ? 1 : 0) != 0; }
		@Override public RandomSource fork() { return source.fork(); }
		@Override public PositionalRandomFactory forkPositional() { return source.forkPositional(); }
		@Override public void setSeed(long seed) { source.setSeed(seed); }
		@Override public int nextInt() { return source.nextInt(); }
		@Override public long nextLong() { return source.nextLong(); }
		@Override public float nextFloat() { return source.nextFloat(); }
		@Override public double nextDouble() { return source.nextDouble(); }
		@Override public double nextGaussian() { return source.nextGaussian(); }
	}

	private static final class Replay {
		final List<Draw> trace;
		int cursor;
		Replay(List<Draw> trace) { this.trace = trace; }
		int draw(int kind, int a, int b) {
			if (cursor >= trace.size()) throw new IllegalStateException("extra draw at " + cursor);
			var expect = trace.get(cursor++);
			if (kind != expect.kind || a != expect.a || b != expect.b) throw new IllegalStateException("different draw at " + (cursor - 1));
			return expect.value;
		}
	}

	static long nativeCalls() { return NATIVE.sum(); }
	static long verifiedCalls() { return VERIFIED.sum(); }
	static long fallbacks() { return FALLBACK.sum(); }
	static long mismatches() { return MISMATCH.sum(); }
}
