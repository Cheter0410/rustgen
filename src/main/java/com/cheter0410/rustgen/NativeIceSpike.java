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
import net.minecraft.world.level.Level;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.levelgen.blockpredicates.MatchingBlockTagPredicate;
import net.minecraft.world.level.levelgen.blockpredicates.MatchingBlocksPredicate;
import net.minecraft.world.level.levelgen.feature.SpikeFeature;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_INT;

/** One live 26.3 packed-ice spike, without extra RNG draws, reads, or replicated writes. */
public final class NativeIceSpike {
	private static final boolean ENABLED = Boolean.getBoolean("rustgen.iceSpike");
	private static final String MODE = System.getProperty("rustgen.mode", "native");
	private static final int EMPTY = 0, MIN_Y = 1, CAN_PLACE = 2, NEXT_INT = 3, NEXT_FLOAT = 4, CAN_REPLACE = 5, CAN_ROOT = 6, WRITE = 7;
	private static final FunctionDescriptor CALLBACK = FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT);
	private static final LongAdder COMPLETE = new LongAdder(), UNSUITABLE = new LongAdder(), ABORTED = new LongAdder();

	private NativeIceSpike() {}

	private record Hooks(Linker linker, MethodHandle place, MethodHandle callback) {
		static final Hooks INSTANCE = bind();
		private static Hooks bind() {
			try {
				if (!"26.3".equals(SharedConstants.getCurrentVersion().id())) return null;
				var library = Native.optionalSymbols();
				if (library == null) return null;
				var symbol = library.find("wg_ice_spike_v1");
				if (symbol.isEmpty()) return null;
				var linker = Linker.nativeLinker();
				var place = linker.downcallHandle(symbol.get(), FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, ADDRESS));
				var callback = MethodHandles.lookup().findVirtual(Call.class, "dispatch",
					MethodType.methodType(int.class, int.class, int.class, int.class, int.class));
				return new Hooks(linker, place, callback);
			} catch (Exception | LinkageError unavailable) {
				Rustgen.warnOnce("native ice spike unavailable, using Java: " + unavailable);
				return null;
			}
		}
	}

	/** -1 selects Java before any feature side effects; 0 and 1 are completed vanilla results. */
	public static int tryPlace(SpikeFeature feature, WorldGenLevel level, RandomSource random, BlockPos origin) {
		// Verify stays original; the test uses an independent reference region with its own RNG.
		if (!ENABLED || !"native".equalsIgnoreCase(MODE) || feature.state() != Blocks.PACKED_ICE.defaultBlockState() ||
			feature.canPlaceOn().getClass() != MatchingBlocksPredicate.class || feature.canReplace().getClass() != MatchingBlockTagPredicate.class ||
			origin.getClass() != BlockPos.class || origin.getY() < -4096 || origin.getY() > 4096 || level.getClass() != WorldGenRegion.class ||
			!Level.OVERWORLD.equals(((WorldGenRegion) level).getLevel().dimension())) return -1;
		var hooks = Hooks.INSTANCE;
		if (hooks == null) return -1;
		var call = new Call(feature, level, random);
		try (Arena arena = Arena.ofConfined()) {
			var callback = hooks.linker.upcallStub(hooks.callback.bindTo(call), CALLBACK, arena);
			int result = (int) hooks.place.invokeExact(origin.getX(), origin.getY(), origin.getZ(), callback);
			if (call.error != null) throw call.error;
			if (result == 0) UNSUITABLE.increment();
			else if (result == 1) COMPLETE.increment();
			else throw new IllegalStateException("native ice spike returned " + result);
			return result;
		} catch (Throwable failure) {
			ABORTED.increment();
			if (failure instanceof RuntimeException runtime) throw runtime;
			if (failure instanceof Error error) throw error;
			throw new IllegalStateException("native ice spike failed", failure);
		}
	}

	private static final class Call {
		final SpikeFeature feature;
		final WorldGenLevel level;
		final RandomSource random;
		Throwable error;
		Call(SpikeFeature feature, WorldGenLevel level, RandomSource random) {
			this.feature = feature; this.level = level; this.random = random;
		}

		int dispatch(int op, int x, int y, int z) {
			try {
				return switch (op) {
					case NEXT_INT -> random.nextInt(x);
					case NEXT_FLOAT -> Float.floatToRawIntBits(random.nextFloat());
					case MIN_Y -> level.getMinY();
					default -> world(op, new BlockPos(x, y, z));
				};
			} catch (Throwable failure) {
				error = failure;
				return Integer.MIN_VALUE;
			}
		}

		int world(int op, BlockPos pos) {
			return switch (op) {
				case EMPTY -> level.isEmptyBlock(pos) ? 1 : 0;
				case CAN_PLACE -> feature.canPlaceOn().test(level, pos) ? 1 : 0;
				case CAN_REPLACE, CAN_ROOT -> {
					var state = level.getBlockState(pos);
					yield state.isAir() || feature.canReplace().test(level, pos) || op == CAN_ROOT && state == feature.state() ? 1 : 0;
				}
				case WRITE -> {
					feature.setBlock(level, pos, feature.state()); // original flags and ignored boolean result
					yield 1;
				}
				default -> throw new IllegalArgumentException("unknown spike operation " + op);
			};
		}
	}

	static long completed() { return COMPLETE.sum(); }
	static long unsuitable() { return UNSUITABLE.sum(); }
	static long aborted() { return ABORTED.sum(); }
}
