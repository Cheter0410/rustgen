package com.cheter0410.rustgen;

import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.invoke.MethodHandle;
import java.util.Arrays;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Consumer;
import net.minecraft.core.BlockPos;
import net.minecraft.util.RandomSource;
import net.minecraft.util.valueproviders.IntProvider;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.placement.PlacementContext;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_INT;

/** Rust owns the nested layer, attempt and floor loops; the original Java caller owns every observation. */
public final class NativeCountEveryLayer {
	private static final boolean ENABLED = StockFeatureScope.enabled("rustgen.countEveryLayer");
	private static final boolean WITNESS = Boolean.getBoolean("rustgen.countEveryLayerWitness");
	static final LongAdder CALLS = new LongAdder(), STEPS = new LongAdder(), VERIFIED = new LongAdder(), MISMATCHES = new LongAdder();
	private static final int START = 0, SAMPLE = 1, DRAW_X = 2, DRAW_Z = 3, HEIGHT = 4,
		TOP = 5, MIN_Y = 6, BELOW = 7, EMIT = 8, DONE = 9;
	private static final int PHASE = 0, X = 1, Y = 2, Z = 3, LAYER = 4, ATTEMPT = 5, ANY = 6, FLOORS = 7, ABOVE = 8, LEN = 9;
	private static final int EMPTY = 0, SOLID = 1, BEDROCK = 2;

	private NativeCountEveryLayer() { }

	private static final class Binding {
		static final MethodHandle STEP = bind();

		private static MethodHandle bind() {
			try {
				var lib = Native.optionalSymbols();
				return lib == null ? null : lib.find("wg_count_every_layer_step_v1")
					.map(symbol -> Linker.nativeLinker().downcallHandle(symbol,
						FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT, JAVA_INT), Linker.Option.critical(true)))
					.orElse(null);
			} catch (Exception | LinkageError failure) {
				Rustgen.warnOnce("native count-on-every-layer ABI unavailable: " + failure);
				return null;
			}
		}
	}

	public static boolean tryModify(IntProvider count, PlacementContext context, RandomSource random, BlockPos origin,
			Consumer<BlockPos> downstream) {
		if (!ENABLED || NativeSurface.MODE == NativeSurface.Mode.OFF || Binding.STEP == null) return false;
		if (WITNESS) CALLS.increment();
		boolean healthy = true;
		boolean verify = NativeSurface.MODE == NativeSurface.Mode.VERIFY;
		var state = new State();
		var scratch = new State();
		BlockPos.MutableBlockPos probe = null;
		int reply = 0, originAxis = 0;
		while (true) {
			int next = -1;
			if (healthy) {
				System.arraycopy(state.values, 0, scratch.values, 0, LEN);
				try {
					next = (int) Binding.STEP.invokeExact(scratch.segment, reply, originAxis);
				} catch (Throwable failure) {
					Rustgen.warnOnce("native count-on-every-layer call failed: " + failure);
				}
				healthy = next >= SAMPLE && next <= DONE && scratch.values[PHASE] == next;
				if (healthy && WITNESS) STEPS.increment();
			}
			if (verify || !healthy) {
				int expected = javaStep(state.values, reply, originAxis);
				if (healthy && verify) {
					VERIFIED.increment();
					if (expected != next || !Arrays.equals(state.values, scratch.values)) {
						MISMATCHES.increment();
						Rustgen.warnOnce("count-on-every-layer MISMATCH: Java step retained");
					}
				}
				next = expected;
			} else {
				var previous = state; state = scratch; scratch = previous;
			}
			int[] cursor = state.values;
			switch (next) {
				case SAMPLE -> reply = count.sample(random);
				case DRAW_X -> { reply = random.nextInt(16); originAxis = origin.getX(); }
				case DRAW_Z -> { reply = random.nextInt(16); originAxis = origin.getZ(); }
				case HEIGHT -> reply = context.getHeight(Heightmap.Types.MOTION_BLOCKING, cursor[X], cursor[Z]);
				case TOP -> {
					probe = new BlockPos.MutableBlockPos(cursor[X], cursor[Y], cursor[Z]);
					reply = kind(context.getBlockState(probe));
				}
				case MIN_Y -> reply = context.getMinY();
				case BELOW -> {
					reply = kind(context.getBlockState(probe.setY(cursor[Y])));
					originAxis = probe.getY();
				}
				case EMIT -> downstream.accept(new BlockPos(cursor[X], cursor[Y], cursor[Z]));
				case DONE -> { return true; }
				default -> throw new AssertionError("Invalid layer-placement step " + next);
			}
		}
	}

	private static int kind(BlockState state) {
		if (state.isAir() || state.is(Blocks.WATER) || state.is(Blocks.LAVA)) return EMPTY;
		return state.is(Blocks.BEDROCK) ? BEDROCK : SOLID;
	}

	private static final class State {
		final int[] values = new int[LEN];
		final MemorySegment segment = MemorySegment.ofArray(values);
	}

	// Exact continuation from the last live reply, never replaying a sample,
	// world read or downstream callback when native dispatch fails.
	private static int javaStep(int[] s, int reply, int originAxis) {
		int next;
		switch (s[PHASE]) {
			case START -> next = SAMPLE;
			case SAMPLE -> {
				if (s[ATTEMPT] < reply) next = DRAW_X;
				else if (s[ANY] != 0) { ++s[LAYER]; s[ATTEMPT] = s[ANY] = 0; next = SAMPLE; }
				else next = DONE;
			}
			case DRAW_X -> { s[X] = originAxis + reply; next = DRAW_Z; }
			case DRAW_Z -> { s[Z] = originAxis + reply; next = HEIGHT; }
			case HEIGHT -> { s[Y] = reply; s[FLOORS] = 0; next = TOP; }
			case TOP -> { s[ABOVE] = reply; next = MIN_Y; }
			case MIN_Y -> {
				if (s[Y] < reply + 1) { ++s[ATTEMPT]; next = SAMPLE; }
				else { --s[Y]; next = BELOW; }
			}
			case BELOW -> {
				if (reply == SOLID && s[ABOVE] == EMPTY && s[FLOORS] == s[LAYER]) {
					if ((s[Y] = originAxis + 1) == Integer.MAX_VALUE) { ++s[ATTEMPT]; next = SAMPLE; }
					else next = EMIT;
				} else {
					if (reply == SOLID && s[ABOVE] == EMPTY) ++s[FLOORS];
					s[ABOVE] = reply;
					next = MIN_Y;
				}
			}
			case EMIT -> { s[ANY] = 1; ++s[ATTEMPT]; next = SAMPLE; }
			case DONE -> next = DONE;
			default -> throw new AssertionError("Invalid layer-placement continuation");
		}
		return s[PHASE] = next;
	}
}
