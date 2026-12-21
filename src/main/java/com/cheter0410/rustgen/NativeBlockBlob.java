package com.cheter0410.rustgen;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.concurrent.atomic.LongAdder;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.levelgen.feature.BlockBlobFeature;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_INT;

/** Rust drives the forest-rock traversal using the original live JVM predicate, RNG and writes. */
public final class NativeBlockBlob {
	private static final boolean ENABLED = Boolean.getBoolean("rustgen.blockBlobFeature");
	private static final boolean TRIPLE = Boolean.getBoolean("rustgen.blockBlobTripleDraw");
	private static final boolean WITNESS = Boolean.getBoolean("rustgen.blockBlobDrawWitness");
	private static final String MODE = System.getProperty("rustgen.mode", "native");
	private static final int MIN_Y = 0, GROUND = 1, NEXT_INT = 2, BEGIN_BLOB = 3, WRITE = 4, NEXT_TRIPLE = 5;
	private static final FunctionDescriptor CALLBACK = FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT);
	private static final LongAdder COMPLETE = new LongAdder(), UNSUITABLE = new LongAdder(), ABORTED = new LongAdder();

	private static final LongAdder DRAWS = new LongAdder(), TRIPLE_CALLS = new LongAdder(), SCALAR_CALLS = new LongAdder();

	private NativeBlockBlob() {}

	private record Hooks(Linker linker, MethodHandle place, MethodHandle callback) {
		static final Hooks INSTANCE = bind();

		private static Hooks bind() {
			try {
				if (!"26.3".equals(SharedConstants.getCurrentVersion().id())) return null;
				var library = Native.optionalSymbols();
				if (library == null) return null;
				var symbol = library.find("wg_block_blob_feature_v1");
				if (symbol.isEmpty()) return null;
				var linker = Linker.nativeLinker();
				var entry = TRIPLE ? library.find("wg_block_blob_feature_v2").orElse(symbol.get()) : symbol.get();
				var place = linker.downcallHandle(entry, FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, ADDRESS));
				var callback = MethodHandles.lookup().findVirtual(Call.class, "dispatch",
					MethodType.methodType(int.class, int.class, int.class, int.class, int.class));
				return new Hooks(linker, place, callback);
			} catch (Exception | LinkageError unavailable) {
				Rustgen.warnOnce("native block blob unavailable, using Java: " + unavailable);
				return null;
			}
		}
	}

	/** -1 declines before any vanilla access; 0 and 1 are original completed outcomes. */
	public static int tryPlace(BlockBlobFeature feature, WorldGenLevel level, RandomSource random, BlockPos origin) {
		if (!ENABLED || !"native".equalsIgnoreCase(MODE) || origin.getClass() != BlockPos.class ||
			level.getClass() != WorldGenRegion.class || feature.state() != Blocks.MOSSY_COBBLESTONE.defaultBlockState()) return -1;
		var hooks = Hooks.INSTANCE;
		if (hooks == null) return -1;
		var call = new Call(feature, level, random);
		try (Arena arena = Arena.ofConfined()) {
			var cb = hooks.linker.upcallStub(hooks.callback.bindTo(call), CALLBACK, arena);
			int result = (int) hooks.place.invokeExact(origin.getX(), origin.getY(), origin.getZ(), cb);
			if (call.error != null) throw call.error;
			if (result == -1 && !call.started) return -1;
			if (result == 0) UNSUITABLE.increment();
			else if (result == 1) COMPLETE.increment();
			else throw new IllegalStateException("native block blob returned " + result);
			return result;
		} catch (Throwable failure) {
			ABORTED.increment();
			if (failure instanceof RuntimeException runtime) throw runtime;
			if (failure instanceof Error error) throw error;
			throw new IllegalStateException("native block blob failed", failure);
		}
	}

	private static final class Call {
		final BlockBlobFeature feature;
		final WorldGenLevel level;
		final RandomSource random;
		BlockPos.MutableBlockPos cursor;
		Throwable error;
		boolean started;

		Call(BlockBlobFeature feature, WorldGenLevel level, RandomSource random) {
			this.feature = feature;
			this.level = level;
			this.random = random;
		}

		private int draw() {
			if (WITNESS) DRAWS.increment();
			return random.nextInt(2);
		}

		private int drawTriple() {
			if (WITNESS) TRIPLE_CALLS.increment();
			int bits = 0;
			for (int i = 0; i < 3; i++) {
				int value = draw();
				// Never consume a later draw after the first invalid result.
				if (value < 0 || value > 1) return Integer.MIN_VALUE;
				bits |= value << i;
			}
			return bits;
		}

		int dispatch(int op, int x, int y, int z) {
			started = true;
			try {
				return switch (op) {
					case MIN_Y -> level.getMinY();
					case GROUND -> feature.canPlaceOn().test(level, new BlockPos(x, y, z)) ? 1 : 0;
					case NEXT_INT -> {
						if (WITNESS) SCALAR_CALLS.increment();
						yield draw();
					}
					case NEXT_TRIPLE -> drawTriple();
					case BEGIN_BLOB -> {
						cursor = new BlockPos.MutableBlockPos();
						yield 1;
					}
					case WRITE -> level.setBlockAndUpdate(cursor.set(x, y, z), feature.state()) ? 1 : 0;
					default -> throw new IllegalArgumentException("unknown block-blob operation " + op);
				};
			} catch (Throwable failure) {
				error = failure;
				return Integer.MIN_VALUE;
			}
		}
	}

	static long completed() { return COMPLETE.sum(); }
	static long unsuitable() { return UNSUITABLE.sum(); }
	static long aborted() { return ABORTED.sum(); }
	static long draws() { return DRAWS.sum(); }
	static long tripleCalls() { return TRIPLE_CALLS.sum(); }
	static long scalarCalls() { return SCALAR_CALLS.sum(); }
}
