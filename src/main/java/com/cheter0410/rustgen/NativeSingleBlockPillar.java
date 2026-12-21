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
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.feature.SingleBlockPillarFeature;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_FLOAT;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;

/** Hold the original live mutable position and world calls while Rust drives the pillar. */
public final class NativeSingleBlockPillar {
	private static final boolean ENABLED = Boolean.getBoolean("rustgen.singleBlockPillar");
	private static final String MODE = System.getProperty("rustgen.mode", "native");
	private static final int REPLACEABLE = 0, DRAW = 1, OUTSIDE = 2, WRITE = 3, MOVE = 4, CAP = 5;
	private static final FunctionDescriptor CALLBACK = FunctionDescriptor.of(JAVA_LONG, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT);
	private static final LongAdder COMPLETE = new LongAdder(), ABORTED = new LongAdder();

	private NativeSingleBlockPillar() {}

	private record Hooks(Linker linker, MethodHandle place, MethodHandle callback) {
		static final Hooks INSTANCE = bind();

		private static Hooks bind() {
			try {
				if (!"26.3".equals(SharedConstants.getCurrentVersion().id())) return null;
				var library = Native.optionalSymbols();
				if (library == null) return null;
				var symbol = library.find("wg_single_block_pillar_v1");
				if (symbol.isEmpty()) return null;
				var linker = Linker.nativeLinker();
				var place = linker.downcallHandle(symbol.get(),
					FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_FLOAT, ADDRESS));
				var callback = MethodHandles.lookup().findVirtual(Call.class, "dispatch",
					MethodType.methodType(long.class, int.class, int.class, int.class, int.class));
				return new Hooks(linker, place, callback);
			} catch (Exception | LinkageError unavailable) {
				Rustgen.warnOnce("native single-block pillar unavailable, using Java: " + unavailable);
				return null;
			}
		}
	}

	/** -1 chooses Java before world/RNG access; stock returns 1 even for a cap-only placement. */
	public static int tryPlace(SingleBlockPillarFeature feature, WorldGenLevel level, ChunkGenerator generator,
	                           RandomSource random, BlockPos origin) {
		if (!ENABLED || !"native".equalsIgnoreCase(MODE) || level.getClass() != WorldGenRegion.class ||
			(origin.getClass() != BlockPos.class && origin.getClass() != BlockPos.MutableBlockPos.class)) return -1;
		var direction = feature.direction();
		if (direction == null) return -1;
		var hooks = Hooks.INSTANCE;
		if (hooks == null) return -1;
		var call = new Call(feature, level, generator, random, origin.mutable());
		try (Arena arena = Arena.ofConfined()) {
			var cb = hooks.linker.upcallStub(hooks.callback.bindTo(call), CALLBACK, arena);
			int result = (int) hooks.place.invokeExact(
				direction.getStepX(), direction.getStepY(), direction.getStepZ(), feature.chanceToContinue(), cb);
			if (call.error != null) throw call.error;
			if (result == -1 && !call.started) return -1;
			if (result != 1) throw new IllegalStateException("native single-block pillar returned " + result);
			COMPLETE.increment();
			return 1;
		} catch (Throwable failure) {
			ABORTED.increment();
			if (failure instanceof RuntimeException runtime) throw runtime;
			if (failure instanceof Error error) throw error;
			throw new IllegalStateException("native single-block pillar failed", failure);
		}
	}

	private static final class Call {
		final SingleBlockPillarFeature feature;
		final WorldGenLevel level;
		final ChunkGenerator generator;
		final RandomSource random;
		final BlockPos.MutableBlockPos cursor;
		Throwable error;
		boolean started;

		Call(SingleBlockPillarFeature feature, WorldGenLevel level, ChunkGenerator generator, RandomSource random,
		     BlockPos.MutableBlockPos cursor) {
			this.feature = feature;
			this.level = level;
			this.generator = generator;
			this.random = random;
			this.cursor = cursor;
		}

		long dispatch(int op, int x, int y, int z) {
			started = true;
			try {
				return switch (op) {
					case REPLACEABLE -> feature.canReplace().test(level, cursor) ? 1 : 0;
					case DRAW -> Integer.toUnsignedLong(Float.floatToRawIntBits(random.nextFloat()));
					case OUTSIDE -> level.isOutsideBuildHeight(cursor) ? 1 : 0;
					case WRITE -> {
						var state = feature.block().value().getState(level, random, cursor);
						yield level.setBlock(cursor, state, Block.UPDATE_CLIENTS) ? 1 : 0;
					}
					case MOVE -> {
						cursor.move(x, y, z);
						yield 1;
					}
					case CAP -> {
						var cap = feature.capFeature();
						if (cap.isPresent()) cap.get().value().place(level, generator, random, cursor);
						yield 1;
					}
					default -> throw new IllegalArgumentException("unknown single-block pillar operation " + op);
				};
			} catch (Throwable failure) {
				error = failure;
				return Long.MIN_VALUE;
			}
		}
	}

	static long completed() { return COMPLETE.sum(); }
	static long aborted() { return ABORTED.sum(); }
}
