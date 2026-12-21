package com.cheter0410.rustgen;

import java.lang.foreign.MemorySegment;
import java.util.Arrays;
import java.util.concurrent.atomic.LongAdder;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.MultifaceSpreader.SpreadPos;
import net.minecraft.world.level.block.MultifaceSpreader.SpreadType;

/** All possible source masks plus the non-vein source. No world data is cached. */
public final class SculkPlan {
	public static final Direction[] DIRECTIONS = Direction.values();
	public static final boolean VERIFY = "verify".equalsIgnoreCase(System.getProperty("rustgen.mode"));
	static final LongAdder CALLS = new LongAdder();
	public static final long[][] REJECT = new long[65][];
	public static final int[][] PLANS = build();

	private static int[][] build() {
		if (!Native.AVAILABLE || !Boolean.parseBoolean(System.getProperty("rustgen.sculk", "true"))) return null;
		try {
			int[][] result = new int[65][];
			int[] buffer = new int[72];
			for (int mask = 0; mask <= 64; mask++) {
				int n = (int) Native.SCULK_PLAN.invokeExact(mask, MemorySegment.ofArray(buffer));
				result[mask] = Arrays.copyOf(buffer, n);
				validate(mask, result[mask]);
				long[] rejected = REJECT[mask] = new long[n];
				for (int i = 0; i < n; i++) {
					SpreadPos target = target(BlockPos.ZERO, buffer[i]);
					rejected[i] = (1L << cell(target.pos())) | (1L << (19 + cell(target.pos().relative(target.face()))));
				}
			}
			return result;
		} catch (Throwable failure) {
			Rustgen.warnOnce("sculk plans unavailable: " + failure);
			return null;
		}
	}

	private static int cell(BlockPos pos) {
		if (pos.equals(BlockPos.ZERO)) return 18;
		int i = 0;
		for (int z = -1; z <= 1; z++) for (int y = -1; y <= 1; y++) for (int x = -1; x <= 1; x++) {
			if (x * y * z != 0 || (x | y | z) == 0) continue;
			if (pos.getX() == x && pos.getY() == y && pos.getZ() == z) return i;
			i++;
		}
		throw new IllegalStateException("unknown sculk offset " + pos);
	}

	// Validate against the runtime direction order and Minecraft's geometry once.
	private static void validate(int mask, int[] plan) {
		int i = 0;
		for (Direction from : DIRECTIONS) {
			if (mask != 64 && (mask & 1 << from.ordinal()) == 0) continue;
			for (Direction toward : DIRECTIONS) {
				if (from.getAxis() == toward.getAxis() || (mask & 1 << toward.ordinal()) != 0) continue;
				for (SpreadType type : SpreadType.values()) {
					if (!type.getSpreadPos(BlockPos.ZERO, toward, from).equals(target(BlockPos.ZERO, plan[i++]))) {
						throw new IllegalStateException("sculk geometry MISMATCH");
					}
				}
			}
		}
		if (i != plan.length) throw new IllegalStateException("sculk plan length MISMATCH");
	}

	public static SpreadPos target(BlockPos origin, int code) {
		int first = (code >> 3) & 7, second = code >> 6;
		BlockPos pos = first == 0 ? origin : origin.relative(DIRECTIONS[first - 1]);
		if (second != 0) pos = pos.relative(DIRECTIONS[second - 1]);
		return new SpreadPos(pos, DIRECTIONS[code & 7]);
	}

	public static void record() {
		if (VERIFY) CALLS.increment();
	}
}
