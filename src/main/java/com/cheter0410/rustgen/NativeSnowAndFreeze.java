package com.cheter0410.rustgen;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.concurrent.atomic.LongAdder;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.block.SnowyBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.material.Fluids;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_INT;

/** Rust schedules one live pass, with original Java region/biome operations. */
public final class NativeSnowAndFreeze {
	private static final boolean ENABLED = StockFeatureScope.enabled("rustgen.snowAndFreeze");
	// Another mod may transform the internal predicate (for example, Lithium
	// obtains water from the block state already read by Biome.shouldFreeze).
	// In all non-stock loaders v1 calls those original live predicate methods
	// instead of replacing their observable read sequence, even with an opt-in.
	private static final boolean PREDICATES = StockFeatureScope.verified()
		&& StockFeatureScope.enabled("rustgen.snowAndFreezePredicates");
	private static final boolean BATCH_SNOW_SUPPORT = Boolean.getBoolean("rustgen.snowFreezeBatchSupport");
	private static final boolean DELEGATED_COMBO = Boolean.getBoolean("rustgen.snowFreezeDelegatedCombo");
	private static final boolean BATCH = Boolean.getBoolean("rustgen.snowAndFreezeBatch");
	private static final boolean REUSE = Boolean.getBoolean("rustgen.snowFreezeReuseCallback");
	private static final boolean BATCH_WITNESS = Boolean.getBoolean("rustgen.snowFreezeBatchWitness");
	private static final String MODE = System.getProperty("rustgen.mode", "native");
	private static final int BEGIN_FREEZE = 0, ICE = 1, SHOULD_SNOW = 2, SNOW = 3, READ_SUPPORT = 4, MARK_SNOWY = 5;
	private static final int BEGIN_WARM = 6, FREEZE_BOUNDS = 7, FREEZE_LIGHT = 8, FREEZE_MATERIAL = 9,
		SNOW_PRECIPITATION = 10, SNOW_COLD = 11, SNOW_BOUNDS = 12, SNOW_LIGHT = 13, SNOW_MATERIAL = 14, SNOW_SURVIVES = 15;
	private static final int FREEZE_CONTEXT = 16, SNOW_CLIMATE = 17, SNOW_CONTEXT = 18, DELEGATED_FREEZE_OR_SNOW = 19, SNOW_AND_SUPPORT = 20;
	private static final FunctionDescriptor COLUMN = FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT);
	private static final LongAdder COMPLETED = new LongAdder(), ABORTED = new LongAdder();
	private static final LongAdder PREDICATE_COMPLETED = new LongAdder(), PREDICATE_ABORTED = new LongAdder();
	private static final LongAdder BATCHED = new LongAdder(), CALLBACKS = new LongAdder();
	private static final LongAdder DELEGATED_PAIRS = new LongAdder(), SUPPORT_PAIRS = new LongAdder();
	private static final LongAdder STUBS = new LongAdder(), SHARED = new LongAdder(), NESTED = new LongAdder();
	private static final class Slot { Call active; }
	private static final ThreadLocal<Slot> SLOT = ThreadLocal.withInitial(Slot::new);

	private NativeSnowAndFreeze() {}

	private record Hooks(Linker linker, MethodHandle place, MethodHandle predicates, MethodHandle batch, MethodHandle callback,
		MemorySegment shared) {
		static final Hooks INSTANCE = bind();
		private static Hooks bind() {
			try {
				if (!"26.3".equals(SharedConstants.getCurrentVersion().id())) return null;
				var library = Native.optionalSymbols();
				if (library == null) return null;
				var symbol = library.find("wg_snow_and_freeze_v1");
				if (symbol.isEmpty()) return null;
				var linker = Linker.nativeLinker();
				var descriptor = FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_INT, ADDRESS);
				var entry = symbol.get();
				MethodHandle predicates = null;
				if (PREDICATES) {
					var predicateSymbol = library.find("wg_snow_and_freeze_v2");
					if (predicateSymbol.isPresent()) predicates = linker.downcallHandle(predicateSymbol.get(), descriptor);
				}
				MethodHandle batch = null;
				if (BATCH && predicates != null) {
					var batchSymbol = library.find("wg_snow_and_freeze_v3");
					if (batchSymbol.isPresent()) batch = linker.downcallHandle(batchSymbol.get(), descriptor);
				}
				if (predicates == null && DELEGATED_COMBO) {
					var delegated = library.find("wg_snow_and_freeze_v4");
					if (delegated.isPresent()) {
						entry = delegated.get();
						if (BATCH_SNOW_SUPPORT) entry = library.find("wg_snow_and_freeze_v5").orElse(entry);
					}
				}
				var place = linker.downcallHandle(entry, descriptor);
				var callback = MethodHandles.lookup().findVirtual(Call.class, "column", MethodType.methodType(int.class, int.class, int.class, int.class));
				return new Hooks(linker, place, predicates, batch, callback, sharedStub(linker));
			} catch (Exception | LinkageError unavailable) {
				Rustgen.warnOnce("native snow-and-freeze unavailable, using Java: " + unavailable);
				return null;
			}
		}
	}

	private static MemorySegment sharedStub(Linker linker) {
		if (!REUSE) return MemorySegment.NULL;
		try {
			var target = MethodHandles.lookup().findStatic(NativeSnowAndFreeze.class, "dispatchShared",
				MethodType.methodType(int.class, int.class, int.class, int.class));
			var stub = linker.upcallStub(target, COLUMN, Arena.global());
			if (BATCH_WITNESS) STUBS.increment();
			return stub;
		} catch (Exception | LinkageError unavailable) {
			Rustgen.warnOnce("shared snow-and-freeze callback unavailable, retaining the scoped callback: " + unavailable);
			return MemorySegment.NULL;
		}
	}

	private static int dispatchShared(int op, int x, int z) {
		Call call = SLOT.get().active;
		return call == null ? Integer.MIN_VALUE : call.column(op, x, z);
	}

	/** A false preflight selects vanilla. Once entered, never repeat any live reads or writes. */
	public static boolean tryPlace(WorldGenLevel level, BlockPos origin) {
		// Verify is Java-only here; comparison belongs to independent, fresh regions in the gate.
		if (!ENABLED || !"native".equalsIgnoreCase(MODE) || origin.getClass() != BlockPos.class || level.getClass() != WorldGenRegion.class ||
			!Level.OVERWORLD.equals(((WorldGenRegion) level).getLevel().dimension())) return false;
		var hooks = Hooks.INSTANCE;
		if (hooks == null) return false;
		var call = new Call(level);
		boolean nativePredicates = hooks.predicates != null;
		var place = hooks.batch != null ? hooks.batch : nativePredicates ? hooks.predicates : hooks.place;
		try {
			if (hooks.shared.address() != 0) {
				Slot slot = SLOT.get();
				if (slot.active == null) {
					slot.active = call;
					try {
						if (BATCH_WITNESS) SHARED.increment();
						return invoke(place, origin, call, hooks.shared, nativePredicates, hooks.batch != null);
					} finally {
						// Only the stub is long-lived; never retain a Region or a cursor.
						slot.active = null;
					}
				}
				if (BATCH_WITNESS) NESTED.increment();
			}
			try (Arena arena = Arena.ofConfined()) {
				var cb = hooks.linker.upcallStub(hooks.callback.bindTo(call), COLUMN, arena);
				if (BATCH_WITNESS) STUBS.increment();
				return invoke(place, origin, call, cb, nativePredicates, hooks.batch != null);
			}
		} catch (Throwable failure) {
			ABORTED.increment();
			if (nativePredicates) PREDICATE_ABORTED.increment();
			if (failure instanceof RuntimeException runtime) throw runtime;
			if (failure instanceof Error error) throw error;
			throw new IllegalStateException("native snow-and-freeze failed", failure);
		}
	}

	private static boolean invoke(MethodHandle place, BlockPos origin, Call call, MemorySegment cb,
		boolean nativePredicates, boolean batch) throws Throwable {
		int result = (int) place.invokeExact(origin.getX(), origin.getZ(), cb);
		if (call.error != null) throw call.error;
		if (result != 1) throw new IllegalStateException("native snow-and-freeze returned " + result);
		COMPLETED.increment();
		if (nativePredicates) PREDICATE_COMPLETED.increment();
		if (batch) BATCHED.increment();
		return true;
	}

	private static final class Call {
		private final WorldGenLevel level;
		private final BlockPos.MutableBlockPos at = new BlockPos.MutableBlockPos(), below = new BlockPos.MutableBlockPos();
		private Biome biome;
		private BlockState support;
		private int snowSea;
		Throwable error;

		Call(WorldGenLevel level) { this.level = level; }

		private void begin(int x, int z) {
			int height = level.getHeight(Heightmap.Types.MOTION_BLOCKING, x, z);
			at.set(x, height, z);
			below.set(at).move(Direction.DOWN, 1);
			biome = level.getBiome(at).value();
		}

		int column(int op, int x, int z) {
			if (BATCH_WITNESS) CALLBACKS.increment();
			try {
				return switch (op) {
					case BEGIN_FREEZE -> {
						begin(x, z);
						yield biome.shouldFreeze(level, below, false) ? 1 : 0;
					}
					case DELEGATED_FREEZE_OR_SNOW -> {
						begin(x, z);
						// Call the transformed originals. Result 2 defers snow until
						// after Rust has attempted the original ice write.
						if (biome.shouldFreeze(level, below, false)) yield 2;
						if (BATCH_WITNESS) DELEGATED_PAIRS.increment();
						yield biome.shouldSnow(level, at) ? 1 : 0;
					}
					case ICE -> level.setBlock(below, Blocks.ICE.defaultBlockState(), Block.UPDATE_CLIENTS) ? 1 : 0;
					case SHOULD_SNOW -> biome.shouldSnow(level, at) ? 1 : 0;
					case SNOW -> level.setBlock(at, Blocks.SNOW.defaultBlockState(), Block.UPDATE_CLIENTS) ? 1 : 0;
					case READ_SUPPORT -> readSupport();
					case SNOW_AND_SUPPORT -> {
						// Vanilla reads the support after even a denied write, but
						// not after a throwing write. Read live; do not reuse state.
						level.setBlock(at, Blocks.SNOW.defaultBlockState(), Block.UPDATE_CLIENTS);
						if (BATCH_WITNESS) SUPPORT_PAIRS.increment();
						yield readSupport();
					}
					case MARK_SNOWY -> level.setBlock(below, support.setValue(SnowyBlock.SNOWY, true), Block.UPDATE_CLIENTS) ? 1 : 0;
					case BEGIN_WARM -> {
						begin(x, z);
						yield biome.warmEnoughToRain(below, level.getSeaLevel()) ? 1 : 0;
					}
					case FREEZE_BOUNDS -> level.isInsideBuildHeight(below.getY()) ? 1 : 0;
					case FREEZE_LIGHT -> level.getBrightness(LightLayer.BLOCK, below);
					case FREEZE_MATERIAL -> {
						BlockState state = level.getBlockState(below); // original order: block before fluid
						var fluid = level.getFluidState(below);
						yield !fluid.is(Fluids.WATER) ? 0 : state.getBlock() instanceof LiquidBlock ? 2 : 1;
					}
					case SNOW_PRECIPITATION -> {
						snowSea = level.getSeaLevel(); // original obtains this even with no precipitation
						yield biome.hasPrecipitation() ? 1 : 0;
					}
					case SNOW_COLD -> biome.coldEnoughToSnow(at, snowSea) ? 1 : 0;
					case SNOW_BOUNDS -> level.isInsideBuildHeight(at.getY()) ? 1 : 0;
					case SNOW_LIGHT -> level.getBrightness(LightLayer.BLOCK, at);
					case SNOW_MATERIAL -> {
						BlockState state = level.getBlockState(at);
						yield state.isAir() ? 1 : state.is(Blocks.SNOW) ? 2 : 0;
					}
					case SNOW_SURVIVES -> Blocks.SNOW.defaultBlockState().canSurvive(level, at) ? 1 : 0;
					case FREEZE_CONTEXT -> snowBoundsAndLight(below);
					case SNOW_CLIMATE -> {
						// Keep the first sea-level read even when precipitation rejects.
						snowSea = level.getSeaLevel();
						yield biome.hasPrecipitation() && biome.coldEnoughToSnow(at, snowSea) ? 1 : 0;
					}
					case SNOW_CONTEXT -> snowBoundsAndLight(at);
					default -> throw new IllegalArgumentException("unknown snow-and-freeze op " + op);
				};
			} catch (Throwable failure) {
				error = failure;
				return Integer.MIN_VALUE;
			}
		}

		private int readSupport() {
			support = level.getBlockState(below);
			return support.hasProperty(SnowyBlock.SNOWY) ? 1 : 0;
		}

		private int snowBoundsAndLight(BlockPos position) {
			if (!level.isInsideBuildHeight(position.getY())) return 0;
			int light = level.getBrightness(LightLayer.BLOCK, position);
			return light == Integer.MIN_VALUE ? Integer.MIN_VALUE : light < 10 ? 1 : 0;
		}

	}

	static long completed() { return COMPLETED.sum(); }
	static long aborted() { return ABORTED.sum(); }
	static long predicateCompleted() { return PREDICATE_COMPLETED.sum(); }
	static long predicateAborted() { return PREDICATE_ABORTED.sum(); }
	static long batchedCompleted() { return BATCHED.sum(); }
	static long supportPairs() { return SUPPORT_PAIRS.sum(); }
	static long delegatedPairs() { return DELEGATED_PAIRS.sum(); }
	static long callbackOps() { return CALLBACKS.sum(); }
	static long callbackStubs() { return STUBS.sum(); }
	static long sharedCallbacks() { return SHARED.sum(); }
	static long nestedCallbacks() { return NESTED.sum(); }
	static boolean callbackSlotEmpty() { return SLOT.get().active == null; }
}
