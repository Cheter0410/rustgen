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
import net.minecraft.tags.BlockTags;
import net.minecraft.util.RandomSource;
import net.minecraft.util.valueproviders.ConstantInt;
import net.minecraft.util.valueproviders.IntProvider;
import net.minecraft.util.valueproviders.UniformInt;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.levelgen.blockpredicates.AnyOfPredicate;
import net.minecraft.world.level.levelgen.blockpredicates.MatchingBlocksPredicate;
import net.minecraft.world.level.levelgen.feature.SteppedColumnClusterFeature;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;

/** The ordered native traversal keeps original live basalt predicates, providers and world access. */
public final class NativeSteppedColumns {
	private static final boolean ENABLED = Boolean.getBoolean("rustgen.steppedColumns");
	private static final String MODE = System.getProperty("rustgen.mode", "native");
	private static final int SEA_LEVEL = 0, REPLACEABLE = 1, GROUND = 2, SAMPLE_HEIGHT = 3,
		SAMPLE_CLUSTER_REACH = 4, SAMPLE_COUNT = 5, NEXT_INT = 6, SAMPLE_COLUMN_REACH = 7, MIN_Y = 8,
		MAX_Y = 9, SEEK_AIR = 10, THROUGH = 11, WRITE = 12;
	private static final FunctionDescriptor CALLBACK = FunctionDescriptor.of(JAVA_LONG, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT);
	private static final LongAdder COMPLETE = new LongAdder(), EMPTY = new LongAdder(), ABORTED = new LongAdder();

	private NativeSteppedColumns() {}

	private record Hooks(Linker linker, MethodHandle place, MethodHandle callback) {
		static final Hooks INSTANCE = bind();

		private static Hooks bind() {
			try {
				if (!"26.3".equals(SharedConstants.getCurrentVersion().id())) return null;
				var library = Native.optionalSymbols();
				if (library == null) return null;
				var symbol = library.find("wg_stepped_columns_v1");
				if (symbol.isEmpty()) return null;
				var linker = Linker.nativeLinker();
				var place = linker.downcallHandle(symbol.get(), FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, ADDRESS));
				var callback = MethodHandles.lookup().findVirtual(Call.class, "dispatch",
					MethodType.methodType(long.class, int.class, int.class, int.class, int.class));
				return new Hooks(linker, place, callback);
			} catch (Exception | LinkageError unavailable) {
				Rustgen.warnOnce("native stepped columns unavailable, using Java: " + unavailable);
				return null;
			}
		}
	}

	private static boolean constant(IntProvider provider, int value) {
		return provider instanceof ConstantInt c && c.value() == value;
	}

	private static boolean uniform(IntProvider provider, int low, int high) {
		return provider instanceof UniformInt range && range.minInclusive() == low && range.maxInclusive() == high;
	}

	private static boolean stockInputs(SteppedColumnClusterFeature feature) {
		var replace = feature.canReplace();
		var through = feature.continueThrough();
		var forbidden = feature.cannotPlaceOn();
		if (replace == null || replace.getClass() != AnyOfPredicate.class ||
			through == null || through.getClass() != MatchingBlocksPredicate.class || forbidden == null ||
			forbidden.unwrapKey().filter(BlockTags.CANNOT_PLACE_BASALT_PILLAR_ON::equals).isEmpty()) return false;
		if (!(constant(feature.clusterReach(), 5) && constant(feature.columnCount(), 50)) &&
			!(constant(feature.clusterReach(), 8) && constant(feature.columnCount(), 15))) return false;
		return (uniform(feature.height(), 1, 4) && constant(feature.columnReach(), 1)) ||
			(uniform(feature.height(), 5, 10) && uniform(feature.columnReach(), 2, 3));
	}

	/** -1 declines without a region read or RNG draw; 0 and 1 are real outcomes. */
	public static int tryPlace(SteppedColumnClusterFeature feature, WorldGenLevel level, ChunkGenerator generator,
	                           RandomSource random, BlockPos origin) {
		if (!ENABLED || !"native".equalsIgnoreCase(MODE) || origin.getClass() != BlockPos.class ||
			level.getClass() != WorldGenRegion.class || !Level.NETHER.equals(((WorldGenRegion) level).getLevel().dimension()) ||
			!stockInputs(feature)) return -1;
		var hooks = Hooks.INSTANCE;
		if (hooks == null) return -1;
		var call = new Call(feature, level, generator, random);
		try (Arena arena = Arena.ofConfined()) {
			var cb = hooks.linker.upcallStub(hooks.callback.bindTo(call), CALLBACK, arena);
			int result = (int) hooks.place.invokeExact(origin.getX(), origin.getY(), origin.getZ(), cb);
			if (call.error != null) throw call.error;
			if (result == -1 && !call.started) return -1;
			if (result == 0) EMPTY.increment();
			else if (result == 1) COMPLETE.increment();
			else throw new IllegalStateException("native stepped columns returned " + result);
			return result;
		} catch (Throwable failure) {
			ABORTED.increment();
			if (failure instanceof RuntimeException runtime) throw runtime;
			if (failure instanceof Error error) throw error;
			throw new IllegalStateException("native stepped column placement failed", failure);
		}
	}

	private static final class Call {
		final SteppedColumnClusterFeature feature;
		final WorldGenLevel level;
		final ChunkGenerator generator;
		final RandomSource random;
		final BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
		Throwable error;
		boolean started;

		Call(SteppedColumnClusterFeature feature, WorldGenLevel level, ChunkGenerator generator, RandomSource random) {
			this.feature = feature;
			this.level = level;
			this.generator = generator;
			this.random = random;
		}

		long dispatch(int op, int x, int y, int z) {
			started = true;
			try {
				return switch (op) {
					case SEA_LEVEL -> generator.getSeaLevel();
					case SAMPLE_HEIGHT -> feature.height().sample(random);
					case SAMPLE_CLUSTER_REACH -> feature.clusterReach().sample(random);
					case SAMPLE_COUNT -> feature.columnCount().sample(random);
					case SAMPLE_COLUMN_REACH -> feature.columnReach().sample(random);
					case NEXT_INT -> random.nextInt(x);
					case MIN_Y -> level.getMinY();
					case MAX_Y -> level.getMaxY();
					case REPLACEABLE -> feature.canReplace().test(level, cursor.set(x, y, z)) ? 1 : 0;
					case GROUND -> {
						var state = level.getBlockState(cursor.set(x, y, z));
						yield !state.isAir() && !state.is(feature.cannotPlaceOn()) ? 1 : 0;
					}
					case SEEK_AIR -> {
						var state = level.getBlockState(cursor.set(x, y, z));
						yield state.is(feature.cannotPlaceOn()) ? 2 : state.isAir() ? 1 : 0;
					}
					case THROUGH -> feature.continueThrough().test(level, cursor.set(x, y, z)) ? 1 : 0;
					case WRITE -> {
						cursor.set(x, y, z);
						feature.setBlock(level, cursor, feature.block().value().getState(level, random, cursor));
						yield 1;
					}
					default -> throw new IllegalArgumentException("unknown stepped columns operation " + op);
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
