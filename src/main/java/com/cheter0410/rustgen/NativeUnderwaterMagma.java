package com.cheter0410.rustgen;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Predicate;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Column;
import net.minecraft.world.level.levelgen.feature.UnderwaterMagmaFeature;
import net.minecraft.world.phys.shapes.Shapes;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_FLOAT;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;

/** Synchronous vanilla region, fluid-shape and RNG access for the native underwater magma traversal. */
public final class NativeUnderwaterMagma {
	private static final boolean ENABLED = Boolean.getBoolean("rustgen.underwaterMagma");
	private static final boolean SHARE_CALLBACK = Boolean.getBoolean("rustgen.underwaterMagmaSharedCallback");
	private static final boolean JVM_ORIGIN = Boolean.getBoolean("rustgen.underwaterMagmaJvmOrigin");
	private static final boolean BATCH_FACES = Boolean.getBoolean("rustgen.underwaterMagmaBatchFaces");
	private static final boolean FACE_WITNESS = Boolean.getBoolean("rustgen.underwaterMagmaFaceWitness");
	private static final boolean ORIGIN_WITNESS = Boolean.getBoolean("rustgen.underwaterMagmaOriginWitness");
	private static final boolean WITNESS = Boolean.getBoolean("rustgen.underwaterMagmaCallbackWitness");
	private static final ThreadLocal<Call> FRAME = ThreadLocal.withInitial(Call::new);
	private static final String MODE = System.getProperty("rustgen.mode", "native");
	private static final int SCAN_ORIGIN = 0, SCAN_WATER = 1, SCAN_BOUNDARY = 2, DRAW = 3, TARGET = 4,
		FACE_UP = 5, FACE_SOUTH = 6, FACE_WEST = 7, FACE_NORTH = 8, FACE_EAST = 9, WRITE = 10, INVALID_COLUMN = 11, TARGET_FACES = 12;
	private static final Predicate<BlockState> WATER = state -> state.is(Blocks.WATER);
	private static final Predicate<BlockState> NOT_WATER = WATER.negate();
	private static final FunctionDescriptor CALLBACK = FunctionDescriptor.of(JAVA_LONG, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT);
	private static final LongAdder COMPLETE = new LongAdder(), EMPTY = new LongAdder(), ABORTED = new LongAdder();
	private static final LongAdder SHARED_STUBS = new LongAdder(), SHARED_CALLS = new LongAdder(),
		LEGACY_STUBS = new LongAdder(), REENTRANT_CALLS = new LongAdder();

	private static final class OriginReceipt {
		static final LongAdder V1_DRY = new LongAdder(), V1_WET = new LongAdder(), JVM_DRY = new LongAdder(), JVM_WET = new LongAdder(),
			V1_DOWN = new LongAdder(), V2_DOWN = new LongAdder();

		static {
			Runtime.getRuntime().addShutdownHook(new Thread(() -> System.out.printf(
				"WG_MAGMA_ORIGIN v1dry=%d v1wet=%d jvmdry=%d jvmwet=%d v1down=%d v2down=%d complete=%d empty=%d aborted=%d%n",
				V1_DRY.sum(), V1_WET.sum(), JVM_DRY.sum(), JVM_WET.sum(), V1_DOWN.sum(), V2_DOWN.sum(),
				COMPLETE.sum(), EMPTY.sum(), ABORTED.sum()), "wg-magma-origin-receipt"));
		}
	}

	private static final class FaceReceipt {
		static final LongAdder UPCALLS = new LongAdder(), TARGETS = new LongAdder(), FACES = new LongAdder(),
			BUNDLED = new LongAdder();

		static {
			Runtime.getRuntime().addShutdownHook(new Thread(() -> System.out.println(String.format(
				"WG_MAGMA_FACE_CALLBACKS upcalls=%d targets=%d faces=%d bundled=%d",
				UPCALLS.sum(), TARGETS.sum(), FACES.sum(), BUNDLED.sum())), "wg-magma-face-receipt"));
		}
	}

	private static void observeOrigin(boolean java, boolean wet) {
		if (ORIGIN_WITNESS) {
			(java ? wet ? OriginReceipt.JVM_WET : OriginReceipt.JVM_DRY
				: wet ? OriginReceipt.V1_WET : OriginReceipt.V1_DRY).increment();
		}
	}

	private NativeUnderwaterMagma() {}

	private record Hooks(Linker linker, MethodHandle place, MethodHandle afterOrigin, MethodHandle callback, MemorySegment sharedCallback) {
		static final Hooks INSTANCE = bind();

		private static Hooks bind() {
			try {
				if (!"26.3".equals(SharedConstants.getCurrentVersion().id())) return null;
				var library = Native.optionalSymbols();
				if (library == null) return null;
				var symbol = library.find("wg_underwater_magma_v1");
				if (symbol.isEmpty()) return null;
				var linker = Linker.nativeLinker();
				var signature = FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_FLOAT, ADDRESS);
				var place = linker.downcallHandle(symbol.get(), signature);
				var afterOrigin = JVM_ORIGIN ? library.find("wg_underwater_magma_v2")
					.map(entry -> linker.downcallHandle(entry, signature)).orElse(null) : null;
				if (afterOrigin != null && BATCH_FACES) afterOrigin = library.find("wg_underwater_magma_v3")
					.map(entry -> linker.downcallHandle(entry, signature)).orElse(afterOrigin);
				var callback = MethodHandles.lookup().findVirtual(Call.class, "dispatch",
					MethodType.methodType(long.class, int.class, int.class, int.class, int.class));
				return new Hooks(linker, place, afterOrigin, callback, afterOrigin == null ? sharedStub(linker) : null);
			} catch (Exception | LinkageError unavailable) {
				Rustgen.warnOnce("native underwater magma unavailable, using Java: " + unavailable);
				return null;
			}
		}
	}

	private static final class DeferredShared {
		static final MemorySegment STUB = sharedStub(Hooks.INSTANCE.linker);
	}

	private static MemorySegment sharedStub(Linker linker) {
		if (!SHARE_CALLBACK) return null;
		try {
			var callback = MethodHandles.lookup().findStatic(NativeUnderwaterMagma.class, "sharedDispatch",
				MethodType.methodType(long.class, int.class, int.class, int.class, int.class));
			var stub = linker.upcallStub(callback, CALLBACK, Arena.global());
			if (WITNESS) SHARED_STUBS.increment();
			return stub;
		} catch (Exception | LinkageError unavailable) {
			Rustgen.warnOnce("shared underwater magma callback unavailable; retaining per-call callback: " + unavailable);
			return null;
		}
	}

	// The Rust v1 callback is synchronous and returns on its invoking Java thread.
	private static long sharedDispatch(int op, int x, int y, int z) {
		try {
			var frame = FRAME.get();
			return frame.active ? frame.dispatch(op, x, y, z) : -1;
		} catch (Throwable failure) {
			// An upcall must never unwind across the native boundary. Normal
			// world/RNG failures are stored by dispatch for exact propagation.
			return -1;
		}
	}

	/** -1 declines before any vanilla access; 0 and 1 are original completed outcomes. */
	public static int tryPlace(UnderwaterMagmaFeature feature, WorldGenLevel level, RandomSource random, BlockPos origin) {
		if (!ENABLED || !"native".equalsIgnoreCase(MODE) || origin.getClass() != BlockPos.class ||
			level.getClass() != WorldGenRegion.class) return -1;
		var hooks = Hooks.INSTANCE;
		if (hooks == null) return -1;
		try {
			var frame = SHARE_CALLBACK ? FRAME.get() : null;
			if (hooks.afterOrigin != null && (frame == null || !frame.active) && supportsOrigin(feature, origin)) {
				var call = frame == null ? new Call() : frame;
				call.begin(level, random, origin);
				try {
					if (!readOrigin(call)) return dryOrigin();
					var shared = DeferredShared.STUB;
					if (shared == null) return boundPlace(hooks, hooks.afterOrigin, feature, call, true);
					if (WITNESS) SHARED_CALLS.increment();
					return place(hooks.afterOrigin, feature, call, shared, true);
				} finally {
					call.clear();
				}
			}
			var shared = hooks.afterOrigin == null ? hooks.sharedCallback : DeferredShared.STUB;
			if (shared != null) {
				if (!frame.active) {
					frame.begin(level, random, origin);
					try {
						if (WITNESS) SHARED_CALLS.increment();
						return place(hooks.place, feature, frame, shared, false);
					} finally {
						frame.clear();
					}
				}
				// The outer frame remains live; a reentrant call retains the bound v1 path.
				if (WITNESS) REENTRANT_CALLS.increment();
			}
			var call = new Call();
			call.begin(level, random, origin);
			return boundPlace(hooks, hooks.place, feature, call, false);
		} catch (Throwable failure) {
			ABORTED.increment();
			if (failure instanceof RuntimeException runtime) throw runtime;
			if (failure instanceof Error error) throw error;
			throw new IllegalStateException("native underwater magma failed", failure);
		}
	}

	private static int boundPlace(Hooks hooks, MethodHandle method, UnderwaterMagmaFeature feature, Call call,
			boolean prechecked) throws Throwable {
		try (Arena arena = Arena.ofConfined()) {
			var cb = hooks.linker.upcallStub(hooks.callback.bindTo(call), CALLBACK, arena);
			if (WITNESS) LEGACY_STUBS.increment();
			return place(method, feature, call, cb, prechecked);
		}
	}

	private static boolean supportsOrigin(UnderwaterMagmaFeature feature, BlockPos p) {
		int range = feature.floorSearchRange(), radius = feature.placementRadiusAroundFloor();
		float probability = feature.placementProbabilityPerValidPosition();
		if (range < 0 || range > 512 || radius < 0 || radius > 64 || !(probability >= 0 && probability <= 1)) return false;
		return inside(p.getX(), radius + 1) && inside(p.getZ(), radius + 1) && inside(p.getY(), range + radius + 1);
	}

	private static boolean inside(int coordinate, int margin) {
		return coordinate >= Integer.MIN_VALUE + margin && coordinate <= Integer.MAX_VALUE - margin;
	}

	private static boolean readOrigin(Call call) {
		boolean wet = call.level.isStateAtPosition(call.origin, WATER);
		observeOrigin(true, wet);
		if (!wet) return false;
		call.column = call.origin.mutable();
		return true;
	}

	private static int dryOrigin() {
		EMPTY.increment();
		return 0;
	}

	private static int place(MethodHandle method, UnderwaterMagmaFeature feature, Call call, MemorySegment callback,
			boolean prechecked) throws Throwable {
		var origin = call.origin;
		if (ORIGIN_WITNESS) (prechecked ? OriginReceipt.V2_DOWN : OriginReceipt.V1_DOWN).increment();
		int result = (int) method.invokeExact(origin.getX(), origin.getY(), origin.getZ(),
			feature.floorSearchRange(), feature.placementRadiusAroundFloor(), feature.placementProbabilityPerValidPosition(), callback);
		if (call.error != null) throw call.error;
		if (!prechecked && result == -1 && call.column == null) return -1;
		if (result == 0) EMPTY.increment();
		else if (result == 1) COMPLETE.increment();
		else throw new IllegalStateException("native underwater magma returned " + result);
		return result;
	}

	private static final class Call {
		WorldGenLevel level;
		RandomSource random;
		BlockPos origin;
		BlockPos.MutableBlockPos column, raster;
		Throwable error;
		boolean active;

		void begin(WorldGenLevel level, RandomSource random, BlockPos origin) {
			this.level = level;
			this.random = random;
			this.origin = origin;
			this.active = true;
		}

		void clear() {
			level = null;
			random = null;
			origin = null;
			column = null;
			raster = null;
			error = null;
			active = false;
		}

		long dispatch(int op, int x, int y, int z) {
			if (FACE_WITNESS) FaceReceipt.UPCALLS.increment();
			try {
				return switch (op) {
					case SCAN_ORIGIN -> {
						column = origin.mutable();
						boolean wet = level.isStateAtPosition(origin, WATER);
						observeOrigin(false, wet);
						yield wet ? 1 : 0;
					}
					case SCAN_WATER -> level.isStateAtPosition(column.setY(y), WATER) ? 1 : 0;
					case SCAN_BOUNDARY -> level.isStateAtPosition(column.setY(y), NOT_WATER) ? 1 : 0;
					case DRAW -> {
						if (raster == null) raster = new BlockPos.MutableBlockPos();
						yield Integer.toUnsignedLong(Float.floatToRawIntBits(random.nextFloat()));
					}
					case TARGET -> target(x, y, z) ? 1 : 0;
					case TARGET_FACES -> targetFaces(x, y, z) ? 1 : 0;
					case FACE_UP -> visible(x, y, z, Direction.UP) ? 1 : 0;
					case FACE_SOUTH -> visible(x, y, z, Direction.SOUTH) ? 1 : 0;
					case FACE_WEST -> visible(x, y, z, Direction.WEST) ? 1 : 0;
					case FACE_NORTH -> visible(x, y, z, Direction.NORTH) ? 1 : 0;
					case FACE_EAST -> visible(x, y, z, Direction.EAST) ? 1 : 0;
					case WRITE -> level.setBlock(raster, Blocks.MAGMA_BLOCK.defaultBlockState(), Block.UPDATE_CLIENTS) ? 1 : 0;
					case INVALID_COLUMN -> {
						Column.inside(x, y); // Reproduce vanilla's exact error for a non-positive interval.
						yield 1;
					}
					default -> throw new IllegalArgumentException("unknown underwater magma operation " + op);
				};
			} catch (Throwable failure) {
				error = failure;
				return -1;
			}
		}

		private boolean target(int x, int y, int z) {
			if (FACE_WITNESS) FaceReceipt.TARGETS.increment();
			var state = level.getBlockState(raster.set(x, y, z));
			return !state.is(Blocks.WATER) && !state.isAir();
		}

		private boolean targetFaces(int x, int y, int z) {
			if (FACE_WITNESS) FaceReceipt.BUNDLED.increment();
			// Original below (UP face), then horizontal N/E/S/W, with no top
			// check and no later read after water/air or a visible face.
			return target(x, y, z)
				&& !visible(x, y - 1, z, Direction.UP)
				&& !visible(x, y, z - 1, Direction.SOUTH)
				&& !visible(x + 1, y, z, Direction.WEST)
				&& !visible(x, y, z + 1, Direction.NORTH)
				&& !visible(x - 1, y, z, Direction.EAST);
		}

		private boolean visible(int x, int y, int z, Direction face) {
			if (FACE_WITNESS) FaceReceipt.FACES.increment();
			var shape = level.getBlockState(new BlockPos(x, y, z)).getFaceOcclusionShape(face);
			return shape == Shapes.empty() || !Block.isShapeFullBlock(shape);
		}

	}

	static long completed() { return COMPLETE.sum(); }
	static long empty() { return EMPTY.sum(); }
	static long aborted() { return ABORTED.sum(); }
	static long sharedStubs() { return SHARED_STUBS.sum(); }
	static long sharedCalls() { return SHARED_CALLS.sum(); }
	static long legacyStubs() { return LEGACY_STUBS.sum(); }
	static long reentrantCalls() { return REENTRANT_CALLS.sum(); }

	static boolean frameCleared() {
		var frame = FRAME.get();
		return !frame.active && frame.level == null && frame.random == null && frame.origin == null
			&& frame.column == null && frame.raster == null && frame.error == null;
	}
}
