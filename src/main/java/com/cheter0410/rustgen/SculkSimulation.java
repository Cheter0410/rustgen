package com.cheter0410.rustgen;

import com.cheter0410.rustgen.mixin.SculkBlockAccess;
import com.cheter0410.rustgen.mixin.SculkCursorAccess;
import com.cheter0410.rustgen.mixin.SculkVeinAccess;
import java.util.Set;
import java.util.concurrent.atomic.LongAdder;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Vec3i;
import net.minecraft.world.level.levelgen.LegacyRandomSource;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.block.*;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.feature.SculkPatchFeature;

/** World adapter for the synchronous Rust patch loop. No particle maps or
 * sound calls are needed in WorldGenRegion, where the handlers are empty. */
public final class SculkSimulation {
	private static final ThreadLocal<SculkSimulation> CURRENT = new ThreadLocal<>();
	private static final boolean VERIFY = "verify".equalsIgnoreCase(System.getProperty("rustgen.mode"));
	static final LongAdder PATCHES = new LongAdder(), STEPS = new LongAdder();
	private static final int KEEP = 0, DEFAULT = 1, SPEND_ONE = 2, HALVE = 3, DECAY = 4, GROW = 5;

	private static class Enabled {
		static final Vec3i[] OFFSETS = SculkCursorAccess.wg$offsets().toArray(Vec3i[]::new);
		static boolean standardOffsets() {
			int i = 0;
			for (int z = -1; z <= 1; z++) for (int y = -1; y <= 1; y++) for (int x = -1; x <= 1; x++) {
				if (x * y * z != 0 || (x | y | z) == 0) continue;
				if (i >= OFFSETS.length || !OFFSETS[i++].equals(new Vec3i(x, y, z))) return false;
			}
			return i == OFFSETS.length;
		}

		static final boolean VALUE = Native.AVAILABLE && standardOffsets() && Boolean.parseBoolean(System.getProperty("rustgen.sculkSimulation", "true"))
			&& Blocks.SCULK.getClass() == SculkBlock.class && Blocks.SCULK_VEIN.getClass() == SculkVeinBlock.class
			&& BuiltInRegistries.BLOCK.stream().noneMatch(b -> b instanceof SculkBehaviour && b != Blocks.SCULK && b != Blocks.SCULK_VEIN);
	}

	private final SculkNeighborhood neighborhood = SculkNeighborhood.ENABLED ? new SculkNeighborhood() : null;

	public static long exclusions(WorldGenRegion level, BlockPos center) {
		SculkSimulation sim = CURRENT.get();
		return sim == null || sim.level != level || sim.neighborhood == null ? 0 : sim.neighborhood.scan(level, center);
	}

	private final WorldGenRegion level;
	private final BlockPos origin;
	private final RandomSource random;
	private final SculkSpreader spreader = SculkSpreader.createWorldGenSpreader();
	@SuppressWarnings("unchecked")
	private final Set<Direction>[] faces = (Set<Direction>[]) new Set<?>[32];
	private BlockPos pos;
	private BlockState state;
	private SculkBehaviour behaviour;
	private Throwable error;
	private int expectedCharge;
	private boolean expectedGrowth;

	private SculkSimulation(WorldGenRegion level, BlockPos origin, RandomSource random) {
		this.level = level;
		this.origin = origin;
		this.random = random;
	}

	public static boolean run(SculkPatchFeature patch, WorldGenRegion level, BlockPos origin, RandomSource random) {
		if (!Enabled.VALUE || CURRENT.get() != null || patch.chargeCount() < 1 || patch.chargeCount() > 32
				|| patch.amountPerCharge() < 1 || patch.amountPerCharge() > 500 || patch.spreadAttempts() < 1
				|| patch.spreadAttempts() > 64 || patch.spreadRounds() < 0 || patch.spreadRounds() > 8
				|| patch.growthRounds() < 0 || patch.growthRounds() > 8) return false;
		SculkSimulation sim = new SculkSimulation(level, origin, random);
		CURRENT.set(sim);
		try {
			int steps = (int) Native.SCULK_PATCH.invokeExact(patch.chargeCount(), patch.amountPerCharge(), patch.spreadAttempts(),
				patch.spreadRounds(), patch.growthRounds(), sim.spreader.growthSpawnCost(), sim.spreader.noGrowthRadius(), Native.SCULK_WORLD);
			if (steps < 0) throw new IllegalStateException("sculk simulation aborted", sim.error);
			if (VERIFY) {
				PATCHES.increment();
				STEPS.add(steps);
			}
			return true;
		} catch (Throwable t) {
			// A patch may already have consumed random numbers or written blocks.
			throw new IllegalStateException("sculk simulation failed", t);
		} finally {
			CURRENT.remove();
		}
	}

	// Exceptions must never unwind through a native frame.
	static int world(int op, int slot, int xyz, int charge, int flags) {
		SculkSimulation sim = CURRENT.get();
		if (sim == null) return -2;
		try {
			return op == 0 ? sim.begin(slot, xyz, charge, flags) : sim.finish(slot, charge, flags);
		} catch (Throwable t) {
			sim.error = t;
			return -2;
		}
	}

	private void read() {
		state = level.getBlockState(pos);
		behaviour = state.getBlock() instanceof SculkBehaviour b ? b : SculkBehaviour.DEFAULT;
	}

	private int begin(int slot, int xyz, int charge, int flags) {
		boolean spread = (flags & 1) != 0;
		if ((flags & 2) != 0) faces[slot] = null;
		pos = origin.offset((byte) xyz, (byte) (xyz >> 8), (byte) (xyz >> 16));
		if (SculkTrace.OUT != null) SculkTrace.step(pos, charge, (flags & 4) != 0 ? 1 : 0, faces[slot]);
		read();
		if (spread && behaviour.attemptSpreadVein(level, pos, state, faces[slot], true)
				&& behaviour.canChangeBlockStateOnSpread()) read();
		if (VERIFY) {
			expectedCharge = charge;
			expectedGrowth = false;
		}
		if (behaviour == SculkBehaviour.DEFAULT) {
			if (VERIFY && (flags & 4) == 0) expectedCharge = 0;
			return DEFAULT;
		}
		if (behaviour == Blocks.SCULK_VEIN) {
			if (spread && ((SculkVeinAccess) behaviour).wg$place(spreader, level, pos, random)) {
				if (VERIFY) expectedCharge--;
				return SPEND_ONE;
			}
			if (random.nextInt(spreader.chargeDecayRate()) != 0) return KEEP;
			if (VERIFY) expectedCharge = (int) (charge * 0.5F);
			return HALVE;
		}
		if (random.nextInt(spreader.chargeDecayRate()) != 0) return KEEP;
		boolean close = pos.closerThan(origin, spreader.noGrowthRadius());
		if (close || !SculkBlockAccess.wg$canGrow(level, pos)) {
			if (random.nextInt(spreader.additionalDecayRate()) != 0) return KEEP;
			if (VERIFY) expectedCharge -= close ? 1 : SculkBlockAccess.wg$penalty(spreader, pos, origin, charge);
			return close ? SPEND_ONE : DECAY;
		}
		int draw = random.nextInt(spreader.growthSpawnCost());
		if (VERIFY) {
			expectedGrowth = draw < charge;
			expectedCharge = Math.max(0, charge - spreader.growthSpawnCost());
		}
		return GROW + draw;
	}

	// Replay the same Fisher-Yates draws through the original movement method
	// during verification, before onDischarged can modify the neighbourhood.
	private static final class Replay extends LegacyRandomSource {
		final int[] draws = new int[19];
		int bound;
		Replay() { super(0); }
		@Override public int nextInt(int n) {
			if (n != bound--) throw new IllegalStateException("sculk shuffle MISMATCH");
			return draws[n];
		}
	}

	private final Replay replay = VERIFY ? new Replay() : null;
	private final int[] order = new int[18];
	private final BlockPos.MutableBlockPos neighbour = new BlockPos.MutableBlockPos();

	private BlockPos move(int allowed) {
		for (int i = 0; i < 18; i++) order[i] = i;
		for (int n = 18; n > 1; n--) {
			int j = random.nextInt(n);
			if (VERIFY) replay.draws[n] = j;
			int tmp = order[j];
			order[j] = order[n - 1];
			order[n - 1] = tmp;
		}
		// Prefer the first neighbour with substrate, otherwise the last valid one.
		if (neighborhood != null) allowed &= ~(int) (neighborhood.scan(level, pos) >>> 38);
		Vec3i best = null;
		for (int i : order) {
			if ((allowed & 1 << i) == 0) continue;
			Vec3i offset = Enabled.OFFSETS[i];
			neighbour.setWithOffset(pos, offset);
			BlockState target = level.getBlockState(neighbour);
			if (!(target.getBlock() instanceof SculkBehaviour) || !SculkCursorAccess.wg$open(level, pos, neighbour)) continue;
			best = offset;
			if (SculkVeinBlock.hasSubstrateAccess(level, target, neighbour)) break;
		}
		return best == null ? null : pos.offset(best);
	}

	private int finish(int slot, int charge, int flags) {
		boolean grow = (flags & 1) != 0;
		if (VERIFY && (charge != expectedCharge || grow != expectedGrowth)) {
			throw new IllegalStateException("sculk charge MISMATCH at " + pos);
		}
		if (grow) {
			BlockPos above = pos.above();
			level.setBlockAndUpdate(above, ((SculkBlockAccess) behaviour).wg$growth(level, above, random, true));
		}
		BlockPos dest = charge <= 0 ? null : move(flags >>> 1);
		if (VERIFY && charge > 0) {
			replay.bound = 18;
			BlockPos expected = SculkCursorAccess.wg$move(level, pos, replay, origin, spreader);
			if (replay.bound != 1 || !java.util.Objects.equals(dest, expected)) {
				throw new IllegalStateException("sculk movement MISMATCH at " + pos);
			}
		}
		behaviour.onDischarged(level, state, pos, random);
		if (dest == null) return -1;
		BlockState target = level.getBlockState(dest);
		if (target.getBlock() instanceof SculkBehaviour) faces[slot] = MultifaceBlock.availableFaces(target);
		return ((dest.getX() - origin.getX()) & 255) | ((dest.getY() - origin.getY()) & 255) << 8
			| ((dest.getZ() - origin.getZ()) & 255) << 16;
	}
}
