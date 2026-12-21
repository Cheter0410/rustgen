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
import net.minecraft.util.valueproviders.ConstantInt;
import net.minecraft.util.valueproviders.UniformInt;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.levelgen.feature.ReplaceBlobsFeature;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;

/** Java keeps the original Nether region access, radius provider and feature update. */
public final class NativeReplaceBlobs {
	private static final boolean ENABLED = Boolean.getBoolean("rustgen.replaceBlobs");
	private static final String MODE = System.getProperty("rustgen.mode", "native");
	private static final int MIN_Y = 0, MAX_Y = 1, DESCEND_TARGET = 2, RADIUS = 3, CELL_TARGET = 4, WRITE = 5;
	private static final FunctionDescriptor CALLBACK = FunctionDescriptor.of(JAVA_LONG, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT);
	private static final LongAdder COMPLETE = new LongAdder(), EMPTY = new LongAdder(), ABORTED = new LongAdder();

	private NativeReplaceBlobs() {}

	private record Hooks(Linker linker, MethodHandle place, MethodHandle callback) {
		static final Hooks INSTANCE = bind();

		private static Hooks bind() {
			try {
				if (!"26.3".equals(SharedConstants.getCurrentVersion().id())) return null;
				var library = Native.optionalSymbols();
				if (library == null) return null;
				var symbol = library.find("wg_replace_blobs_v1");
				if (symbol.isEmpty()) return null;
				var linker = Linker.nativeLinker();
				var place = linker.downcallHandle(symbol.get(), FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, ADDRESS));
				var callback = MethodHandles.lookup().findVirtual(Call.class, "dispatch",
					MethodType.methodType(long.class, int.class, int.class, int.class, int.class));
				return new Hooks(linker, place, callback);
			} catch (Exception | LinkageError unavailable) {
				Rustgen.warnOnce("native replacement blobs unavailable, using Java: " + unavailable);
				return null;
			}
		}
	}

	/** -1 declines before any vanilla access; 0 and 1 are completed original outcomes. */
	public static int tryPlace(ReplaceBlobsFeature feature, WorldGenLevel level, RandomSource random, BlockPos origin) {
		if (!ENABLED || !"native".equalsIgnoreCase(MODE) || origin.getClass() != BlockPos.class ||
			level.getClass() != WorldGenRegion.class) return -1;
		var radius = feature.radius();
		if (!(radius instanceof ConstantInt || radius instanceof UniformInt) ||
			radius.minInclusive() < 0 || radius.maxInclusive() > 12 || radius.minInclusive() > radius.maxInclusive()) return -1;
		var hooks = Hooks.INSTANCE;
		if (hooks == null) return -1;
		var call = new Call(feature, level, random, origin);
		try (Arena arena = Arena.ofConfined()) {
			var cb = hooks.linker.upcallStub(hooks.callback.bindTo(call), CALLBACK, arena);
			int result = (int) hooks.place.invokeExact(origin.getX(), origin.getY(), origin.getZ(), cb);
			if (call.error != null) throw call.error;
			if (result == -1 && call.descend == null) return -1;
			if (result == 0) EMPTY.increment();
			else if (result == 1) COMPLETE.increment();
			else throw new IllegalStateException("native replacement blobs returned " + result);
			return result;
		} catch (Throwable failure) {
			ABORTED.increment();
			if (failure instanceof RuntimeException runtime) throw runtime;
			if (failure instanceof Error error) throw error;
			throw new IllegalStateException("native replacement blobs failed", failure);
		}
	}

	private static final class Call {
		final ReplaceBlobsFeature feature;
		final WorldGenLevel level;
		final RandomSource random;
		final BlockPos origin;
		final Block target;
		BlockPos.MutableBlockPos descend, raster;
		Throwable error;

		Call(ReplaceBlobsFeature feature, WorldGenLevel level, RandomSource random, BlockPos origin) {
			this.feature = feature;
			this.level = level;
			this.random = random;
			this.origin = origin;
			this.target = feature.targetState().getBlock();
		}

		long dispatch(int op, int x, int y, int z) {
			try {
				return switch (op) {
					case MIN_Y -> {
						if (descend == null) descend = origin.mutable();
						yield level.getMinY();
					}
					case MAX_Y -> level.getMaxY();
					case DESCEND_TARGET -> level.getBlockState(descend.setY(y)).is(target) ? 1 : 0;
					case RADIUS -> feature.radius().sample(random);
					case CELL_TARGET -> {
						if (raster == null) raster = new BlockPos.MutableBlockPos();
						yield level.getBlockState(raster.set(x, y, z)).is(target) ? 1 : 0;
					}
					case WRITE -> {
						feature.setBlock(level, raster, feature.replaceState());
						yield 1;
					}
					default -> throw new IllegalArgumentException("unknown replacement blob operation " + op);
				};
			} catch (Throwable failure) {
				error = failure;
				return Long.MIN_VALUE;
			}
		}
	}

	static long completed() { return COMPLETE.sum(); }
	static long empty() { return EMPTY.sum(); }
	static long aborted() { return ABORTED.sum(); }
}
