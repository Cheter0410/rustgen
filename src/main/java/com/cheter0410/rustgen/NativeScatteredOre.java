package com.cheter0410.rustgen;

import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.invoke.MethodHandle;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Function;
import net.minecraft.core.BlockPos;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.feature.AbstractOreFeature;
import net.minecraft.world.level.levelgen.feature.ScatteredOreFeature;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_FLOAT;
import static java.lang.foreign.ValueLayout.JAVA_INT;

/** 26.3 scattered ore: Rust places each ordered attempt; Java owns engine reads, writes and RNG. */
public final class NativeScatteredOre {
	private static final boolean ENABLED = StockFeatureScope.enabled("rustgen.scatteredOre");
	private static final boolean WITNESS = Boolean.getBoolean("rustgen.scatteredOreWitness");
	static final LongAdder FEATURES = new LongAdder(), ATTEMPTS = new LongAdder(),
		VERIFIED = new LongAdder(), MISMATCHES = new LongAdder();

	private NativeScatteredOre() { }

	private static final class Binding {
		static final MethodHandle POSITION = bind();

		private static MethodHandle bind() {
			try {
				var lib = Native.optionalSymbols();
				return lib == null ? null : lib.find("wg_scattered_ore_position_v1")
					.map(symbol -> Linker.nativeLinker().downcallHandle(symbol,
						FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT,
							JAVA_FLOAT, JAVA_FLOAT, JAVA_FLOAT, JAVA_FLOAT, JAVA_FLOAT, JAVA_FLOAT),
						Linker.Option.critical(true)))
					.orElse(null);
			} catch (Exception | LinkageError failure) {
				Rustgen.warnOnce("native scattered ore ABI unavailable: " + failure);
				return null;
			}
		}
	}

	/** Returns true only if this invocation has been handled. Vanilla's own result is always true. */
	public static boolean tryPlace(ScatteredOreFeature feature, WorldGenLevel level, RandomSource random, BlockPos origin) {
		if (!ENABLED || feature.getClass() != ScatteredOreFeature.class || !NativeOreDecisions.bound()
				|| Binding.POSITION == null) return false;
		var targets = feature.targetStates();
		int size = feature.size(), count = targets.size();
		float discard = feature.discardChanceOnAirExposure();
		if (size < 0 || size == Integer.MAX_VALUE || count < 1 || count > NativeOreDecisions.LIMIT
				|| !(discard >= 0.0F && discard <= 1.0F)) return false;
		var program = new NativeOreDecisions.Program();
		var rules = new OreFast.Target[count];
		for (int slot = 0; slot < count; slot++) {
			var rule = new OreFast.Target();
			rule.reset(targets.get(slot));
			if (!rule.prepareNative(program.bounds, slot)) return false;
			rules[slot] = rule;
		}
		// A failed preflight never consumes the placement's original bounded draw.
		int attempts = random.nextInt(size + 1);
		if (WITNESS) FEATURES.increment();
		var pos = new BlockPos.MutableBlockPos();
		Function<BlockPos, BlockState> stateAt = level::getBlockState;
		int[] coords = new int[3];
		var output = MemorySegment.ofArray(coords);
		boolean healthy = true;
		for (int attempt = 0; attempt < attempts; attempt++) {
			float x0 = random.nextFloat(), x1 = random.nextFloat();
			float y0 = random.nextFloat(), y1 = random.nextFloat();
			float z0 = random.nextFloat(), z1 = random.nextFloat();
			int ox = origin.getX(), oy = origin.getY(), oz = origin.getZ();
			if (healthy) {
				try {
					int status = (int) Binding.POSITION.invokeExact(output, attempt,
						ox, oy, oz, x0, x1, y0, y1, z0, z1);
					healthy = status == 0;
				} catch (Throwable failure) {
					healthy = false;
					Rustgen.warnOnce("native scattered ore position call failed: " + failure);
				}
			}
			boolean verify = NativeSurface.MODE == NativeSurface.Mode.VERIFY;
			if (healthy && WITNESS) ATTEMPTS.increment();
			if (!healthy || verify) {
				int distance = Math.min(attempt, 7);
				int x = ox + Math.round((x0 - x1) * distance);
				int y = oy + Math.round((y0 - y1) * distance);
				int z = oz + Math.round((z0 - z1) * distance);
				if (healthy && verify) {
					VERIFIED.increment();
					if (coords[0] != x || coords[1] != y || coords[2] != z) {
						MISMATCHES.increment();
						Rustgen.warnOnce("scattered ore position MISMATCH: Java position retained");
					}
				}
				coords[0] = x; coords[1] = y; coords[2] = z;
			}
			pos.set(coords[0], coords[1], coords[2]);
			int target = select(program, rules, stateAt.apply(pos), pos, random, stateAt, discard);
			if (target >= 0) level.setBlock(pos, targets.get(target).state(), 2);
		}
		return true;
	}

	private static int select(NativeOreDecisions.Program program, OreFast.Target[] rules, BlockState state,
			BlockPos pos, RandomSource random, Function<BlockPos, BlockState> stateAt, float discard) {
		long flags = 0L;
		for (int slot = 0; slot < rules.length; slot++) flags |= (long) rules[slot].nativeFlag(state) << (2 * slot);
		int pending = 0;
		float reply = 0.0F;
		while (true) {
			int decision = program.step(flags, rules.length, pos.getY(), discard, pending, reply);
			if (decision == 0) return -1;
			switch (decision & ~NativeOreDecisions.SLOT_MASK) {
				case NativeOreDecisions.WRITE: return decision & NativeOreDecisions.SLOT_MASK;
				case NativeOreDecisions.DRAW: reply = random.nextFloat(); break;
				case NativeOreDecisions.AIR: reply = AbstractOreFeature.isAdjacentToAir(stateAt, pos) ? 1.0F : 0.0F; break;
				default: throw new AssertionError("Invalid scattered ore replacement decision: " + decision);
			}
			pending = decision;
		}
	}
}
