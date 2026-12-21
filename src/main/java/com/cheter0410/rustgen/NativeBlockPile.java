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
import net.minecraft.core.Direction;
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.levelgen.feature.BlockPileFeature;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;

/** Java owns the live RNG, original placement support checks and the configured state provider. */
public final class NativeBlockPile {
	private static final boolean ENABLED = Boolean.getBoolean("rustgen.blockPile");
	private static final String MODE = System.getProperty("rustgen.mode", "native");
	private static final int MIN_Y = 0, NEXT_INT = 1, FIRST_FLOAT = 2, NEXT_FLOAT = 3, EMPTY = 4, SUPPORT = 5, NEXT_BOOL = 6, WRITE = 7;
	private static final FunctionDescriptor CALLBACK = FunctionDescriptor.of(JAVA_LONG, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT);
	private static final LongAdder COMPLETE = new LongAdder(), BELOW_FLOOR = new LongAdder(), ABORTED = new LongAdder();

	private NativeBlockPile() {}

	private record Hooks(Linker linker, MethodHandle place, MethodHandle callback) {
		static final Hooks INSTANCE = bind();

		private static Hooks bind() {
			try {
				if (!"26.3".equals(SharedConstants.getCurrentVersion().id())) return null;
				var library = Native.optionalSymbols();
				if (library == null) return null;
				var symbol = library.find("wg_block_pile_v1");
				if (symbol.isEmpty()) return null;
				var linker = Linker.nativeLinker();
				var place = linker.downcallHandle(symbol.get(), FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, ADDRESS));
				var callback = MethodHandles.lookup().findVirtual(Call.class, "dispatch",
					MethodType.methodType(long.class, int.class, int.class, int.class, int.class));
				return new Hooks(linker, place, callback);
			} catch (Exception | LinkageError unavailable) {
				Rustgen.warnOnce("native block pile unavailable, using Java: " + unavailable);
				return null;
			}
		}
	}

	/** -1 falls back before first original access; 0 and 1 are completed original outcomes. */
	public static int tryPlace(BlockPileFeature feature, WorldGenLevel level, RandomSource random, BlockPos origin) {
		if (!ENABLED || !"native".equalsIgnoreCase(MODE) || origin.getClass() != BlockPos.class ||
			level.getClass() != WorldGenRegion.class) return -1;
		var hooks = Hooks.INSTANCE;
		if (hooks == null) return -1;
		var call = new Call(feature, level, random);
		try (Arena arena = Arena.ofConfined()) {
			var cb = hooks.linker.upcallStub(hooks.callback.bindTo(call), CALLBACK, arena);
			int result = (int) hooks.place.invokeExact(origin.getX(), origin.getY(), origin.getZ(), cb);
			if (call.error != null) throw call.error;
			if (result == -1 && !call.started) return -1;
			if (result == 0) BELOW_FLOOR.increment();
			else if (result == 1) COMPLETE.increment();
			else throw new IllegalStateException("native block pile returned " + result);
			return result;
		} catch (Throwable failure) {
			ABORTED.increment();
			if (failure instanceof RuntimeException runtime) throw runtime;
			if (failure instanceof Error error) throw error;
			throw new IllegalStateException("native block pile failed", failure);
		}
	}

	private static final class Call {
		final BlockPileFeature feature;
		final WorldGenLevel level;
		final RandomSource random;
		BlockPos.MutableBlockPos cursor;
		Throwable error;
		boolean started;

		Call(BlockPileFeature feature, WorldGenLevel level, RandomSource random) {
			this.feature = feature;
			this.level = level;
			this.random = random;
		}

		long dispatch(int op, int x, int y, int z) {
			started = true;
			try {
				return switch (op) {
					case MIN_Y -> level.getMinY();
					case NEXT_INT -> random.nextInt(2);
					case FIRST_FLOAT -> {
						if (cursor == null) cursor = new BlockPos.MutableBlockPos();
						cursor.set(x, y, z);
						yield Integer.toUnsignedLong(Float.floatToRawIntBits(random.nextFloat()));
					}
					case NEXT_FLOAT -> Integer.toUnsignedLong(Float.floatToRawIntBits(random.nextFloat()));
					case EMPTY -> level.isEmptyBlock(cursor) ? 1 : 0;
					case SUPPORT -> {
						var ground = cursor.below();
						var state = level.getBlockState(ground);
						yield state.is(Blocks.DIRT_PATH) ? 2 : state.isFaceSturdy(level, ground, Direction.UP) ? 1 : 0;
					}
					case NEXT_BOOL -> random.nextBoolean() ? 1 : 0;
					case WRITE -> {
						var state = feature.stateProvider().value().getState(level, random, cursor);
						yield level.setBlock(cursor, state, Block.UPDATE_NONE) ? 1 : 0;
					}
					default -> throw new IllegalArgumentException("unknown block-pile operation " + op);
				};
			} catch (Throwable failure) {
				error = failure;
				return Long.MIN_VALUE;
			}
		}
	}

	static long completed() { return COMPLETE.sum(); }
	static long belowFloor() { return BELOW_FLOOR.sum(); }
	static long aborted() { return ABORTED.sum(); }
}
