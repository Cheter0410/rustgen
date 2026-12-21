package com.cheter0410.rustgen;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.Arrays;
import java.util.concurrent.atomic.LongAdder;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_INT;

/** A single original 26.3 blue-ice attempt stream, with the live JVM world and RNG. */
public final class NativeBlueIce {
	private static final boolean ENABLED = Boolean.getBoolean("rustgen.blueIce");
	private static final boolean SHARE_CALLBACK = Boolean.getBoolean("rustgen.blueIceSharedCallback");
	private static final boolean WITNESS = Boolean.getBoolean("rustgen.blueIceCallbackWitness");
	private static final boolean BATCH_ANCHOR = Boolean.getBoolean("rustgen.blueIceBatchAnchor");
	private static final boolean BATCH_NEIGHBORS = Boolean.getBoolean("rustgen.blueIceBatchNeighbors");
	private static final Direction[] PROPAGATION_DIRECTIONS = Direction.values();
	private static final Direction[] ANCHOR_DIRECTIONS = {Direction.UP, Direction.NORTH, Direction.SOUTH, Direction.WEST, Direction.EAST};
	private static final boolean BATCH_ATTEMPT = Boolean.getBoolean("rustgen.blueIceBatchAttempt");
	private static final boolean BATCH_DRAWS = Boolean.getBoolean("rustgen.blueIceBatchDraws");
	private static final boolean DRAW_WITNESS = Boolean.getBoolean("rustgen.blueIceDrawWitness");
	private static final ThreadLocal<Call> FRAME = ThreadLocal.withInitial(Call::new);
	private static final String MODE = System.getProperty("rustgen.mode", "native");
	private static final int SEA_LEVEL = 0, IS_WATER = 1, IS_PACKED_ICE = 2, NEXT_INT = 3, REPLACEABLE = 4, IS_BLUE_ICE = 5, WRITE = 6, DRAW_Y = 7, DRAW_XZ = 8, ANCHOR = 9, PROPAGATE = 10, DRAW_ATTEMPT = 11;
	private static final FunctionDescriptor CALLBACK = FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT);
	private static final LongAdder COMPLETE = new LongAdder(), UNSUITABLE = new LongAdder(), ABORTED = new LongAdder();
	private static final LongAdder SHARED_STUBS = new LongAdder(), SHARED_CALLS = new LongAdder(),
		LEGACY_STUBS = new LongAdder(), REENTRANT_CALLS = new LongAdder();

	private static final class DrawReceipt {
		static final LongAdder DRAWS = new LongAdder(), PAIRS = new LongAdder(), QUADS = new LongAdder(), UP = new LongAdder();
		static final LongAdder CANDIDATES = new LongAdder(), REJECTS = new LongAdder(), NEIGHBORS = new LongAdder(),
			HITS = new LongAdder(), PROPAGATIONS = new LongAdder();
		static final LongAdder ATTEMPTS = new LongAdder();
		static final LongAdder ANCHORS = new LongAdder(), ANCHOR_READS = new LongAdder();
		static {
			Runtime.getRuntime().addShutdownHook(new Thread(() -> System.out.printf(
				"WG_BLUE_DRAWS live=%d pairs=%d quads=%d upcalls=%d complete=%d unsuitable=%d aborted=%d anchors=%d anchor_reads=%d candidates=%d rejects=%d neighbors=%d hits=%d propagations=%d attempts=%d%n",
				DRAWS.sum(), PAIRS.sum(), QUADS.sum(), UP.sum(), COMPLETE.sum(), UNSUITABLE.sum(), ABORTED.sum(), ANCHORS.sum(), ANCHOR_READS.sum(), CANDIDATES.sum(), REJECTS.sum(), NEIGHBORS.sum(), HITS.sum(), PROPAGATIONS.sum(), ATTEMPTS.sum()), "wg-blue-draws"));
		}
	}

	private NativeBlueIce() {}

	private record Hooks(Linker linker, MethodHandle place, MethodHandle anchor, MethodHandle propagation, MethodHandle attempt, MethodHandle callback, MemorySegment sharedCallback) {
		static final Hooks INSTANCE = bind();
		private static Hooks bind() {
			try {
				if (!"26.3".equals(SharedConstants.getCurrentVersion().id()) || !Arrays.equals(Direction.values(), new Direction[]{
					Direction.DOWN, Direction.UP, Direction.NORTH, Direction.SOUTH, Direction.WEST, Direction.EAST})) return null;
				var library = Native.optionalSymbols();
				if (library == null) return null;
				var symbol = library.find("wg_blue_ice_v1");
				if (symbol.isEmpty()) return null;
				var linker = Linker.nativeLinker();
				var entry = BATCH_DRAWS ? library.find("wg_blue_ice_v2").orElse(symbol.get()) : symbol.get();
				var place = linker.downcallHandle(entry, FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, ADDRESS));
				var anchor = BATCH_ANCHOR ? library.find("wg_blue_ice_v3").map(address -> linker.downcallHandle(address,
					FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, ADDRESS))).orElse(null) : null;
				var propagation = BATCH_NEIGHBORS ? library.find("wg_blue_ice_v4").map(address -> linker.downcallHandle(address,
					FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, ADDRESS))).orElse(null) : null;
				var attempt = BATCH_ATTEMPT ? library.find("wg_blue_ice_v5").map(address -> linker.downcallHandle(address,
					FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, ADDRESS))).orElse(null) : null;
				var callback = MethodHandles.lookup().findVirtual(Call.class, "dispatch",
					MethodType.methodType(int.class, int.class, int.class, int.class, int.class));
				return new Hooks(linker, place, anchor, propagation, attempt, callback, sharedStub(linker));
			} catch (Exception | LinkageError unavailable) {
				Rustgen.warnOnce("native blue ice unavailable, using Java: " + unavailable);
				return null;
			}
		}
	}

	private static MemorySegment sharedStub(Linker linker) {
		if (!SHARE_CALLBACK) return null;
		try {
			var callback = MethodHandles.lookup().findStatic(NativeBlueIce.class, "sharedDispatch",
				MethodType.methodType(int.class, int.class, int.class, int.class, int.class));
			var stub = linker.upcallStub(callback, CALLBACK, Arena.global());
			if (WITNESS) SHARED_STUBS.increment();
			return stub;
		} catch (Exception | LinkageError unavailable) {
			Rustgen.warnOnce("shared blue-ice callback unavailable; retaining per-call callback: " + unavailable);
			return null;
		}
	}

	// The native algorithm visits on the calling Java thread and never retains this callback.
	private static int sharedDispatch(int op, int x, int y, int z) {
		try {
			var frame = FRAME.get();
			return frame.active ? frame.dispatch(op, x, y, z) : Integer.MIN_VALUE;
		} catch (Throwable failure) {
			// Do not unwind across FFM. Actual callback failures are saved on the frame.
			return Integer.MIN_VALUE;
		}
	}

	/** -1 selects Java before reads or draws; 0 and 1 are completed original outcomes. */
	public static int tryPlace(WorldGenLevel level, RandomSource random, BlockPos origin) {
		if (!ENABLED || !"native".equalsIgnoreCase(MODE) || origin.getClass() != BlockPos.class || level.getClass() != WorldGenRegion.class ||
			!Level.OVERWORLD.equals(((WorldGenRegion) level).getLevel().dimension())) return -1;
		var hooks = Hooks.INSTANCE;
		if (hooks == null) return -1;
		try {
			if (hooks.sharedCallback != null) {
				var frame = FRAME.get();
				if (!frame.active) {
					frame.begin(level, random);
					try {
						if (WITNESS) SHARED_CALLS.increment();
						return place(hooks, frame, origin, hooks.sharedCallback);
					} finally {
						frame.clear();
					}
				}
				// Reentrant Java world/RNG calls get the old bound stub and an
				// independent frame without replacing this active outer frame.
				if (WITNESS) REENTRANT_CALLS.increment();
			}
			var call = new Call();
			call.begin(level, random);
			try (Arena arena = Arena.ofConfined()) {
				var cb = hooks.linker.upcallStub(hooks.callback.bindTo(call), CALLBACK, arena);
				if (WITNESS) LEGACY_STUBS.increment();
				return place(hooks, call, origin, cb);
			}
		} catch (Throwable failure) {
			ABORTED.increment();
			if (failure instanceof RuntimeException runtime) throw runtime;
			if (failure instanceof Error error) throw error;
			throw new IllegalStateException("native blue ice failed", failure);
		}
	}

	private static int place(Hooks hooks, Call call, BlockPos origin, MemorySegment callback) throws Throwable {
		int result = hooks.attempt != null
			? (int) hooks.attempt.invokeExact(origin.getX(), origin.getY(), origin.getZ(),
				(BATCH_ANCHOR ? 1 : 0) | (BATCH_NEIGHBORS ? 2 : 0), callback)
			: hooks.propagation != null
			? (int) hooks.propagation.invokeExact(origin.getX(), origin.getY(), origin.getZ(),
				(BATCH_DRAWS ? 1 : 0) | (BATCH_ANCHOR ? 2 : 0), callback)
			: hooks.anchor == null
			? (int) hooks.place.invokeExact(origin.getX(), origin.getY(), origin.getZ(), callback)
			: (int) hooks.anchor.invokeExact(origin.getX(), origin.getY(), origin.getZ(), BATCH_DRAWS ? 1 : 0, callback);
		if (call.error != null) throw call.error;
		if (result == 0) UNSUITABLE.increment();
		else if (result == 1) COMPLETE.increment();
		else throw new IllegalStateException("native blue ice returned " + result);
		return result;
	}

	private static final class Call {
		WorldGenLevel level;
		RandomSource random;
		Throwable error;
		boolean active;

		void begin(WorldGenLevel level, RandomSource random) {
			this.level = level;
			this.random = random;
			active = true;
		}

		void clear() {
			level = null;
			random = null;
			error = null;
			active = false;
		}

		int dispatch(int op, int x, int y, int z) {
			if (DRAW_WITNESS) {
				DrawReceipt.UP.increment();
				if (op == ANCHOR) DrawReceipt.ANCHORS.increment();
			}
			try {
				return switch (op) {
					case SEA_LEVEL -> level.getSeaLevel();
					case NEXT_INT -> draw(x);
					case DRAW_Y -> drawY();
					case DRAW_XZ -> drawXZ(x);
					case DRAW_ATTEMPT -> drawAttempt();
					case ANCHOR -> anchor(x, y, z);
					case PROPAGATE -> propagate(new BlockPos(x, y, z));
					default -> world(op, new BlockPos(x, y, z));
				};
			} catch (Throwable failure) {
				error = failure;
				return Integer.MIN_VALUE;
			}
		}

		private int draw(int bound) {
			if (DRAW_WITNESS) DrawReceipt.DRAWS.increment();
			return random.nextInt(bound);
		}

		private int checkedDraw(int bound) {
			int value = draw(bound);
			return value >= 0 && value < bound ? value : -1;
		}

		private int drawY() {
			if (DRAW_WITNESS) DrawReceipt.PAIRS.increment();
			return drawYValues();
		}

		private int drawYValues() {
			int a = checkedDraw(5);
			if (a < 0) return Integer.MIN_VALUE;
			int b = checkedDraw(6);
			return b < 0 ? Integer.MIN_VALUE : a - b;
		}

		private int drawXZ(int width) {
			if (DRAW_WITNESS) DrawReceipt.QUADS.increment();
			return drawXZValues(width);
		}

		private int drawXZValues(int width) {
			if (width < 1 || width > 3) return Integer.MIN_VALUE;
			int a = checkedDraw(width);
			if (a < 0) return Integer.MIN_VALUE;
			int b = checkedDraw(width);
			if (b < 0) return Integer.MIN_VALUE;
			int c = checkedDraw(width);
			if (c < 0) return Integer.MIN_VALUE;
			int d = checkedDraw(width);
			return d < 0 ? Integer.MIN_VALUE : (a - b + 2) * 5 + c - d + 2;
		}

		private int drawAttempt() {
			if (DRAW_WITNESS) DrawReceipt.ATTEMPTS.increment();
			int dy = drawYValues();
			if (dy == Integer.MIN_VALUE) return Integer.MIN_VALUE;
			// Original Java integer division truncates towards zero. A valid dy
			// in [-5,4] always yields width 1..3; there are no intervening world reads.
			int width = dy < 2 ? 3 + dy / 2 : 3;
			int xz = drawXZValues(width);
			return xz == Integer.MIN_VALUE ? Integer.MIN_VALUE : (dy + 5) * 25 + xz;
		}

		private int anchor(int x, int y, int z) {
			countAnchorRead();
			int sea = level.getSeaLevel();
			if (sea == Integer.MIN_VALUE) return Integer.MIN_VALUE;
			if (y > sea - 1) return 0;
			var pos = new BlockPos(x, y, z);
			if (!anchorBlock(pos, Blocks.WATER) && !anchorBlock(pos.below(), Blocks.WATER)) return 0;
			for (Direction dir : ANCHOR_DIRECTIONS) {
				if (anchorBlock(pos.relative(dir), Blocks.PACKED_ICE)) return 1;
			}
			return 0;
		}

		private boolean anchorBlock(BlockPos pos, Block block) {
			countAnchorRead();
			return level.getBlockState(pos).is(block);
		}

		private void countAnchorRead() {
			if (DRAW_WITNESS) DrawReceipt.ANCHOR_READS.increment();
		}

		private int propagate(BlockPos target) {
			if (DRAW_WITNESS) DrawReceipt.PROPAGATIONS.increment();
			if (!replaceable(target)) return 0;
			for (Direction dir : PROPAGATION_DIRECTIONS) {
				if (isBlueIce(target.relative(dir))) return 1;
			}
			return 0;
		}

		private boolean replaceable(BlockPos pos) {
			if (DRAW_WITNESS) DrawReceipt.CANDIDATES.increment();
			var state = level.getBlockState(pos);
			boolean pass = state.isAir() || state.is(Blocks.WATER) || state.is(Blocks.PACKED_ICE) || state.is(Blocks.ICE);
			if (DRAW_WITNESS && !pass) DrawReceipt.REJECTS.increment();
			return pass;
		}

		private boolean isBlueIce(BlockPos pos) {
			if (DRAW_WITNESS) DrawReceipt.NEIGHBORS.increment();
			boolean hit = level.getBlockState(pos).is(Blocks.BLUE_ICE);
			if (DRAW_WITNESS && hit) DrawReceipt.HITS.increment();
			return hit;
		}

		int world(int op, BlockPos pos) {
			return switch (op) {
				case IS_WATER -> level.getBlockState(pos).is(Blocks.WATER) ? 1 : 0;
				case IS_PACKED_ICE -> level.getBlockState(pos).is(Blocks.PACKED_ICE) ? 1 : 0;
				case REPLACEABLE -> replaceable(pos) ? 1 : 0;
				case IS_BLUE_ICE -> isBlueIce(pos) ? 1 : 0;
				case WRITE -> level.setBlock(pos, Blocks.BLUE_ICE.defaultBlockState(), Block.UPDATE_CLIENTS) ? 1 : 0;
				default -> throw new IllegalArgumentException("unknown blue ice operation " + op);
			};
		}
	}

	static long completed() { return COMPLETE.sum(); }
	static long unsuitable() { return UNSUITABLE.sum(); }
	static long aborted() { return ABORTED.sum(); }
	static long sharedStubs() { return SHARED_STUBS.sum(); }
	static long sharedCalls() { return SHARED_CALLS.sum(); }
	static long legacyStubs() { return LEGACY_STUBS.sum(); }
	static long reentrantCalls() { return REENTRANT_CALLS.sum(); }

	static boolean frameCleared() {
		var frame = FRAME.get();
		return !frame.active && frame.level == null && frame.random == null && frame.error == null;
	}
}
