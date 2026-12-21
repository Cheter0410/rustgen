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
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.levelgen.feature.SpringFeature;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_INT;

/** Stock fluid springs: Rust owns the ordered decisions, Java keeps live world and registry access. */
public final class NativeSpring {
	private static final boolean ENABLED = Boolean.getBoolean("rustgen.springFeature");
	private static final boolean REUSE = Boolean.getBoolean("rustgen.springReuseCallback");
	private static final boolean PREFILTER = Boolean.getBoolean("rustgen.springPrefilter");
	private static final boolean TAPE = Boolean.getBoolean("rustgen.springNeighborTape");
	private static final boolean TAPE_PREFLIGHT = Boolean.getBoolean("rustgen.springTapePreflight");
	private static final boolean WITNESS = Boolean.getBoolean("rustgen.springCallbackWitness");
	private static final String MODE = System.getProperty("rustgen.mode", "native");
	private static final int VALID = 0, AIR_OR_VALID = 1, EMPTY = 2, WRITE = 3, TICK = 4, NEIGHBOR_TAPE = 5;
	private static final int[] SIDES_AND_BELOW = {3, 4, 5, 6, 2};
	private static final FunctionDescriptor CALLBACK = FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_INT);
	private static final LongAdder COMPLETE = new LongAdder(), UNSUITABLE = new LongAdder(), ABORTED = new LongAdder();
	private static final LongAdder STUBS = new LongAdder(), REUSED = new LongAdder(), REENTRANT = new LongAdder();
	private static final LongAdder PREFIX_REJECTED = new LongAdder(), AFTER_PREFIX = new LongAdder();
	private static final LongAdder TAPE_CALLS = new LongAdder(), SCAN_CALLS = new LongAdder();
	private static final LongAdder PREFLIGHT_TAPES = new LongAdder(), PREFLIGHT_REJECTED = new LongAdder(), PREFLIGHT_CALLS = new LongAdder();
	private static final ThreadLocal<Call> FRAME = ThreadLocal.withInitial(Call::new);

	private NativeSpring() {}

	private record Hooks(Linker linker, MethodHandle place, MethodHandle afterPrefix, MethodHandle suppliedTape,
		MethodHandle callback, MemorySegment reusable) {
		static final Hooks INSTANCE = bind();

		private static Hooks bind() {
			try {
				if (!"26.3".equals(SharedConstants.getCurrentVersion().id())) return null;
				var library = Native.optionalSymbols();
				if (library == null) return null;
				var symbol = library.find("wg_spring_feature_v1");
				if (symbol.isEmpty()) return null;
				var linker = Linker.nativeLinker();
				var place = linker.downcallHandle(symbol.get(), FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, ADDRESS));
				MethodHandle afterPrefix = null;
				if (PREFILTER) {
					var next = TAPE ? library.find("wg_spring_feature_v3") : java.util.Optional.<MemorySegment>empty();
					if (next.isEmpty()) next = library.find("wg_spring_feature_v2");
					if (next.isPresent()) {
						afterPrefix = linker.downcallHandle(next.get(), FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_INT, ADDRESS));
					}
				}
				MethodHandle suppliedTape = null;
				if (afterPrefix != null && TAPE && TAPE_PREFLIGHT) {
					var entry = library.find("wg_spring_feature_v4");
					if (entry.isPresent()) suppliedTape = linker.downcallHandle(entry.get(),
						FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, ADDRESS));
				}
				var callback = MethodHandles.lookup().findVirtual(Call.class, "dispatch",
					MethodType.methodType(int.class, int.class, int.class));
				MemorySegment reusable = MemorySegment.NULL;
				if (REUSE) {
					var target = MethodHandles.lookup().findStatic(NativeSpring.class, "dispatchReused",
						MethodType.methodType(int.class, int.class, int.class));
					try {
						reusable = linker.upcallStub(target, CALLBACK, Arena.global());
						if (WITNESS) STUBS.increment();
					} catch (RuntimeException | LinkageError unavailable) {
						Rustgen.warnOnce("reused spring callback unavailable, using the scoped callback: " + unavailable);
					}
				}
				return new Hooks(linker, place, afterPrefix, suppliedTape, callback, reusable);
			} catch (Exception | LinkageError unavailable) {
				Rustgen.warnOnce("native spring feature unavailable, using Java: " + unavailable);
				return null;
			}
		}
	}

	/** -1 falls back before world access; 0 and 1 are completed original outcomes. */
	public static int tryPlace(SpringFeature feature, WorldGenLevel level, BlockPos origin) {
		if (!ENABLED || !"native".equalsIgnoreCase(MODE) || origin.getClass() != BlockPos.class ||
			level.getClass() != WorldGenRegion.class) return -1;
		var hooks = Hooks.INSTANCE;
		if (hooks == null) return -1;
		try {
			// The adapter owns the prefix only when Rust can resume after it. If
			// it rejects there is no need for a frame or native round trip.
			if (hooks.afterPrefix != null && !passesPrefix(feature, level, origin)) {
				if (WITNESS) PREFIX_REJECTED.increment();
				UNSUITABLE.increment();
				return 0;
			}
			int observations = 0;
			if (hooks.suppliedTape != null) {
				// At the same original observation point, read both complete passes.
				// A pure failed predicate needs no callback frame or FFM round trip.
				if (WITNESS) PREFLIGHT_TAPES.increment();
				observations = neighborTape(feature, level, origin);
				if (Integer.bitCount(observations & 31) != feature.rockCount() ||
					Integer.bitCount(observations >>> 5) != feature.holeCount()) {
					if (WITNESS) PREFLIGHT_REJECTED.increment();
					UNSUITABLE.increment();
					return 0;
				}
			}
			if (hooks.reusable().address() != 0) {
				var frame = FRAME.get();
				if (frame.feature == null) {
					frame.open(feature, level, origin);
					if (WITNESS) REUSED.increment();
					try {
						return invoke(hooks, frame, observations, hooks.reusable());
					} finally {
						frame.clear();
					}
				}
				// A live callback may re-enter Java placement. Do not overwrite
				// its world, position, or Throwable while the outer native frame is on stack.
				if (WITNESS) REENTRANT.increment();
			}
			var call = new Call();
			call.open(feature, level, origin);
			try (Arena arena = Arena.ofConfined()) {
				var cb = hooks.linker.upcallStub(hooks.callback.bindTo(call), CALLBACK, arena);
				if (WITNESS) STUBS.increment();
				return invoke(hooks, call, observations, cb);
			}
		} catch (Throwable failure) {
			ABORTED.increment();
			if (failure instanceof RuntimeException runtime) throw runtime;
			if (failure instanceof Error error) throw error;
			throw new IllegalStateException("native spring feature failed", failure);
		}
	}

	private static boolean passesPrefix(SpringFeature feature, WorldGenLevel level, BlockPos origin) {
		if (!level.getBlockState(origin.above()).is(feature.validBlocks())) return false;
		if (feature.requiresBlockBelow() && !level.getBlockState(origin.below()).is(feature.validBlocks())) return false;
		var state = level.getBlockState(origin);
		return state.isAir() || state.is(feature.validBlocks());
	}

	private static int invoke(Hooks hooks, Call call, int observations, MemorySegment cb) throws Throwable {
		var feature = call.feature;
		int result;
		if (hooks.suppliedTape != null) {
			if (WITNESS) {
				AFTER_PREFIX.increment();
				PREFLIGHT_CALLS.increment();
			}
			result = (int) hooks.suppliedTape.invokeExact(feature.rockCount(), feature.holeCount(), observations, cb);
		} else if (hooks.afterPrefix != null) {
			if (WITNESS) AFTER_PREFIX.increment();
			result = (int) hooks.afterPrefix.invokeExact(feature.rockCount(), feature.holeCount(), cb);
		} else {
			result = (int) hooks.place.invokeExact(
				feature.requiresBlockBelow() ? 1 : 0, feature.rockCount(), feature.holeCount(), cb);
		}
		if (call.error != null) throw call.error;
		if (result == 0) UNSUITABLE.increment();
		else if (result == 1) COMPLETE.increment();
		else throw new IllegalStateException("native spring feature returned " + result);
		return result;
	}

	private static int dispatchReused(int op, int pos) {
		var frame = FRAME.get();
		return frame.feature == null ? Integer.MIN_VALUE : frame.dispatch(op, pos);
	}

	private static BlockPos position(BlockPos origin, int pos) {
		return switch (pos) {
			case 0 -> origin;
			case 1 -> origin.above();
			case 2 -> origin.below();
			case 3 -> origin.west();
			case 4 -> origin.east();
			case 5 -> origin.north();
			case 6 -> origin.south();
			default -> throw new IllegalArgumentException("unknown spring position " + pos);
		};
	}

	private static int neighborTape(SpringFeature feature, WorldGenLevel level, BlockPos origin) {
		int observations = 0;
		for (int i = 0; i < SIDES_AND_BELOW.length; ++i) {
			if (level.getBlockState(position(origin, SIDES_AND_BELOW[i])).is(feature.validBlocks())) observations |= 1 << i;
		}
		for (int i = 0; i < SIDES_AND_BELOW.length; ++i) {
			// This is a fresh live pass, never reuse the earlier block state's answer.
			if (level.isEmptyBlock(position(origin, SIDES_AND_BELOW[i]))) observations |= 1 << (i + SIDES_AND_BELOW.length);
		}
		return observations;
	}

	private static final class Call {
		SpringFeature feature;
		WorldGenLevel level;
		BlockPos origin;
		Throwable error;

		void open(SpringFeature feature, WorldGenLevel level, BlockPos origin) {
			this.level = level;
			this.origin = origin;
			this.feature = feature;
		}

		void clear() {
			this.feature = null;
			this.level = null;
			this.origin = null;
			this.error = null;
		}


		int dispatch(int op, int pos) {
			try {
				if (op == NEIGHBOR_TAPE) {
					if (WITNESS) TAPE_CALLS.increment();
					return neighborTape(feature, level, origin);
				}
				if (WITNESS && (op == VALID || op == EMPTY)) SCAN_CALLS.increment();
				var p = position(origin, pos);
				return switch (op) {
					case VALID -> level.getBlockState(p).is(feature.validBlocks()) ? 1 : 0;
					case AIR_OR_VALID -> {
						var state = level.getBlockState(p);
						yield state.isAir() || state.is(feature.validBlocks()) ? 1 : 0;
					}
					case EMPTY -> level.isEmptyBlock(p) ? 1 : 0;
					case WRITE -> level.setBlock(p, feature.state().createLegacyBlock(), Block.UPDATE_CLIENTS) ? 1 : 0;
					case TICK -> {
						level.scheduleTick(p, feature.state().getType(), 0);
						yield 1;
					}
					default -> throw new IllegalArgumentException("unknown spring operation " + op);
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
	static long setups() { return STUBS.sum(); }
	static long reused() { return REUSED.sum(); }
	static long reentrant() { return REENTRANT.sum(); }
	static long prefixRejected() { return PREFIX_REJECTED.sum(); }
	static long afterPrefix() { return AFTER_PREFIX.sum(); }
	static long tapeCalls() { return TAPE_CALLS.sum(); }
	static long scanCalls() { return SCAN_CALLS.sum(); }
	static long preflightTapes() { return PREFLIGHT_TAPES.sum(); }
	static long preflightRejected() { return PREFLIGHT_REJECTED.sum(); }
	static long preflightCalls() { return PREFLIGHT_CALLS.sum(); }
}
