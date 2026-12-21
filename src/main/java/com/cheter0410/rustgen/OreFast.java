package com.cheter0410.rustgen;

import com.cheter0410.rustgen.mixin.CompositeRuleAccess;
import com.cheter0410.rustgen.mixin.NotRuleAccess;
import com.cheter0410.rustgen.mixin.TagMatchTestAccess;
import java.lang.foreign.MemorySegment;
import java.util.List;
import java.util.concurrent.atomic.LongAdder;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.tags.TagKey;
import net.minecraft.util.Mth;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.levelgen.feature.AbstractOreFeature;
import net.minecraft.world.level.levelgen.feature.BlockReplacement;
import net.minecraft.world.level.levelgen.structure.templatesystem.AllOfRuleTest;
import net.minecraft.world.level.levelgen.structure.templatesystem.AnyOfRuleTest;
import net.minecraft.world.level.levelgen.structure.templatesystem.NotRuleTest;
import net.minecraft.world.level.levelgen.structure.templatesystem.HeightMatchTest;
import net.minecraft.world.level.levelgen.structure.templatesystem.RuleTest;
import net.minecraft.world.level.levelgen.structure.templatesystem.TagMatchTest;
import org.jspecify.annotations.Nullable;

/**
 * Exact re-implementation of {@code OreFeature.doPlace}.
 *
 * <p>Same arithmetic, same iteration order, same random calls, same section
 * acquire/release and same writes. What changes: sections are found in a small local table instead of
 * {@code BulkSectionAccess}'s hash map and interface calls, and the build-height bounds are read once.
 */
public final class OreFast {
	private static final boolean NATIVE = Native.AVAILABLE && Boolean.parseBoolean(System.getProperty("rustgen.orePositions", "true"));
	private static final boolean VERIFY = "verify".equalsIgnoreCase(System.getProperty("rustgen.mode"));
	static final LongAdder VERIFIED = new LongAdder(), MISMATCHED = new LongAdder();
	private static final boolean REUSE_SEGMENTS = Boolean.getBoolean("rustgen.oreReuseSegments");
	private static final boolean SEGMENT_WITNESS = Boolean.getBoolean("rustgen.oreSegmentWitness");
	private static final boolean SHARE_PALETTE_POSITIONS = REUSE_SEGMENTS
		&& Boolean.parseBoolean(System.getProperty("rustgen.orePalettePositionView", "true"));
	static final LongAdder POSITION_CALLS = new LongAdder(), ARRAY_WRAPPERS = new LongAdder();
	private static final boolean REUSE_NEIGHBOR_SECTION = Boolean.getBoolean("rustgen.oreNeighborReuse");
	private static final boolean NEIGHBOR_WITNESS = Boolean.getBoolean("rustgen.oreNeighborWitness");
	static final LongAdder SECTION_LOOKUPS = new LongAdder(), NEIGHBOR_READS = new LongAdder(), REUSED_READS = new LongAdder();
	private static final boolean REUSE_ORIGIN_SECTION = Boolean.getBoolean("rustgen.oreOriginReuse");
	private static final boolean ORIGIN_WITNESS = Boolean.getBoolean("rustgen.oreOriginReuseWitness");
	static final LongAdder ORIGIN_LOOKUPS = new LongAdder(), ORIGIN_REUSED = new LongAdder(),
		ORIGIN_DENIAL_GAPS = new LongAdder(), ORIGIN_REUSED_AFTER_DENIAL = new LongAdder();

	private static final double[][] SINE = new double[65][];
	static {
		for (int n = 0; n <= 64; n++) {
			SINE[n] = new double[n];
			for (int i = 0; i < n; i++) SINE[n][i] = Mth.sin((float) Math.PI * ((float) i / n)) + 1.0F;
		}
	}

	private static final Direction[] DIRECTIONS = Direction.values();
	private static final ThreadLocal<Scratch> SCRATCH = ThreadLocal.withInitial(Scratch::new);

	private static final class Scratch {
		double[] draws = new double[70];
		final PaletteRun batch = new PaletteRun();
		long[] tested = new long[64];
		double[] data = new double[64 * 4];
		int[] positions = new int[3 * 256];
		int[] reference = new int[0];
		MemorySegment drawView, positionView;
		MemorySegment[] sineViews;
		long[] keys = new long[16];
		LevelChunkSection[] sections = new LevelChunkSection[16];
		Target[] rules = new Target[2];
		NativeOreDecisions.Program nativeRules;
		boolean busy;

		void ensureDraws(int min) {
			if (draws.length < min) {
				draws = new double[min];
				drawView = null;
			}
		}

		void ensurePositions(int min) {
			if (positions.length < min) {
				positions = new int[min];
				positionView = null;
			}
		}

		MemorySegment drawsView() {
			if (drawView == null) {
				drawView = MemorySegment.ofArray(draws);
				if (SEGMENT_WITNESS) ARRAY_WRAPPERS.increment();
			}
			return drawView;
		}

		MemorySegment positionsView() {
			if (positionView == null) {
				positionView = MemorySegment.ofArray(positions);
				if (SEGMENT_WITNESS) ARRAY_WRAPPERS.increment();
			}
			return positionView;
		}

		/** Never create a new view merely to pass it through. The stock
		 * comparison path can replace positions with the separate reference. */
		@Nullable MemorySegment cachedPositionsView(int[] current) {
			return positions == current ? positionView : null;
		}

		MemorySegment sineView(int size) {
			if (sineViews == null) sineViews = new MemorySegment[SINE.length];
			var view = sineViews[size];
			if (view == null) {
				view = MemorySegment.ofArray(SINE[size]);
				sineViews[size] = view;
				if (SEGMENT_WITNESS) ARRAY_WRAPPERS.increment();
			}
			return view;
		}
	}

	/** One placement only. Vanilla uses (H && height) || (!H && material).
	 * Cache the tag decisions, leaving the height check at the actual block position.
	 * Unknown rules (including randomized ones) always run unmodified. */
	static final class Target {
		private final BlockState[] states = new BlockState[4];
		private final byte[] results = new byte[4];
		private int next;
		private RuleTest test, height;
		private BlockState replacement;
		private TagKey<Block> special, material;
		private Block nativeBlock;
		private BlockState nativeState;
		private boolean nativeHeightOnly;

		private static TagKey<Block> tag(RuleTest rule) {
			return rule.getClass() == TagMatchTest.class ? ((TagMatchTestAccess) rule).wg$tag() : null;
		}

		void reset(BlockReplacement target) {
			test = target.target();
			replacement = target.state();
			java.util.Arrays.fill(states, null);
			next = 0;
			special = null;
			height = null;
			material = tag(test);
			if (test.getClass() != AnyOfRuleTest.class) return;
			var branches = ((CompositeRuleAccess) test).wg$rules();
			if (branches.size() != 2 || branches.get(0).getClass() != AllOfRuleTest.class
					|| branches.get(1).getClass() != AllOfRuleTest.class) return;
			var a = ((CompositeRuleAccess) branches.get(0)).wg$rules();
			var b = ((CompositeRuleAccess) branches.get(1)).wg$rules();
			if (a.size() != 2 || b.size() != 2 || a.get(1).getClass() != HeightMatchTest.class
					|| b.get(0).getClass() != NotRuleTest.class) return;
			var h = tag(a.get(0));
			if (h == null || h != tag(((NotRuleAccess) b.get(0)).wg$rule())) return;
			special = h;
			height = a.get(1);
			material = tag(b.get(1));
		}

		boolean matches(BlockState state, BlockPos pos, RandomSource random) {
			if (material == null) return test.test(state, pos, random);
			byte result = classifyTag(state);
			return result == 1 || (result == 2 && height.test(state, pos, random));
		}

		private byte classifyTag(BlockState state) {
			int slot = 0;
			while (slot < states.length && states[slot] != state) slot++;
			if (slot == states.length) {
				slot = next;
				next = (next + 1) & 3;
				states[slot] = state;
				results[slot] = (byte) (special != null && state.is(special) ? 2 : state.is(material) ? 1 : 0);
			}
			return results[slot];
		}

		boolean prepareNative(int[] bounds, int slot) {
			nativeBlock = null;
			nativeState = null;
			nativeHeightOnly = false;
			if (material != null) return height == null || NativeOreDecisions.bounds(height, bounds, slot);
			if (test.getClass() == HeightMatchTest.class) {
				nativeHeightOnly = NativeOreDecisions.bounds(test, bounds, slot);
				return nativeHeightOnly;
			}
			nativeBlock = NativeOreDecisions.block(test);
			nativeState = NativeOreDecisions.state(test);
			return nativeBlock != null || nativeState != null;
		}

		int nativeFlag(BlockState state) {
			if (material != null) return classifyTag(state);
			if (nativeHeightOnly) return 2;
			return (nativeBlock != null ? state.is(nativeBlock) : nativeState == state) ? 1 : 0;
		}
	}

	/** Sections acquired during one call, in the same way as BulkSectionAccess. */
	private static final class Sections {
		final WorldGenLevel level;
		final int minSectionY, sectionsCount;
		long[] keys;
		LevelChunkSection[] sections;
		int count;
		long lastKey;
		LevelChunkSection last;

		Sections(WorldGenLevel level, Scratch s, int minY, int maxY) {
			this.level = level;
			this.minSectionY = minY >> 4;
			this.sectionsCount = (maxY >> 4) - minSectionY + 1;
			this.keys = s.keys;
			this.sections = s.sections;
		}

		LevelChunkSection get(int x, int y, int z) {
			if (NEIGHBOR_WITNESS) SECTION_LOOKUPS.increment();
			int sectionY = y >> 4;
			int sectionIndex = sectionY - this.minSectionY;
			if (sectionIndex < 0 || sectionIndex >= this.sectionsCount) {
				return null;
			}
			int sx = x >> 4, sz = z >> 4;
			long key = net.minecraft.core.SectionPos.asLong(sx, sectionY, sz);
			if (this.last != null && this.lastKey == key) {
				return this.last;
			}
			LevelChunkSection found = null;
			for (int i = 0; i < this.count; i++) {
				if (this.keys[i] == key) {
					found = this.sections[i];
					break;
				}
			}
			if (found == null) {
				found = this.level.getChunk(sx, sz).getSection(sectionIndex);
				found.acquire();
				if (this.count == this.keys.length) {
					this.keys = java.util.Arrays.copyOf(this.keys, this.count * 2);
					this.sections = java.util.Arrays.copyOf(this.sections, this.count * 2);
				}
				this.keys[this.count] = key;
				this.sections[this.count++] = found;
			}
			this.last = found;
			this.lastKey = key;
			return found;
		}

		BlockState getBlockState(int x, int y, int z) {
			LevelChunkSection section = this.get(x, y, z);
			return section == null ? Blocks.AIR.defaultBlockState() : section.getBlockState(x & 15, y & 15, z & 15);
		}

		void close() {
			for (int i = 0; i < this.count; i++) {
				this.sections[i].release();
				this.sections[i] = null;
			}
			this.count = 0;
		}
	}

	private OreFast() {
	}

	public static boolean doPlace(AbstractOreFeature self, WorldGenLevel level, RandomSource random, double x0, double x1, double z0, double z1,
			double y0, double y1, int xStart, int yStart, int zStart, int sizeXZ, int sizeY) {
		Scratch scratch = SCRATCH.get();
		if (scratch.busy) {
			scratch = new Scratch();
		}
		scratch.busy = true;
		try {
			return run(self, level, random, scratch, x0, x1, z0, z1, y0, y1, xStart, yStart, zStart, sizeXZ, sizeY);
		} finally {
			scratch.busy = false;
		}
	}

	private static boolean run(AbstractOreFeature self, WorldGenLevel level, RandomSource random, Scratch scratch, double x0, double x1, double z0,
			double z1, double y0, double y1, int xStart, int yStart, int zStart, int sizeXZ, int sizeY) {
		final int size = self.size();
		final float discard = self.discardChanceOnAirExposure();
		final List<BlockReplacement> targets = self.targetStates();
		final int nTargets = targets.size();
		if (scratch.rules.length < nTargets) scratch.rules = new Target[nTargets];
		Target[] rules = scratch.rules;
		// Unknown rule implementations may change other blocks during a test.
		boolean gather = PaletteRun.ENABLED;
		for (int t = 0; t < nTargets; t++) {
			if (rules[t] == null) rules[t] = new Target();
			rules[t].reset(targets.get(t));
			gather &= rules[t].material != null;
		}

		NativeOreDecisions.Program nativeRules = null;
		if (nTargets > 0 && nTargets <= NativeOreDecisions.LIMIT && discard >= 0.0F && discard <= 1.0F
				&& NativeOreDecisions.available()) {
			if (scratch.nativeRules == null) scratch.nativeRules = new NativeOreDecisions.Program(true);
			nativeRules = scratch.nativeRules;
			for (int t = 0; t < nTargets; t++) {
				if (!rules[t].prepareNative(nativeRules.bounds, t)) {
					// A custom rule may use the RNG or change the world inside
					// test(). Do not pre-evaluate any rule of such a feature.
					nativeRules = null;
					break;
				}
			}
		}

		int nbits = sizeXZ * sizeY * sizeXZ;
		scratch.ensurePositions(3 * nbits);
		if (scratch.data.length < size * 4) {
			scratch.data = new double[size * 4];
		}
		double[] data = scratch.data;

		scratch.ensureDraws(size + 6);
		double[] draws = scratch.draws;
		draws[0] = x0;
		draws[1] = x1;
		draws[2] = y0;
		draws[3] = y1;
		draws[4] = z0;
		draws[5] = z1;
		for (int i = 0; i < size; i++) draws[6 + i] = random.nextDouble();

		final int minY = level.getMinY();
		final int maxY = level.getMaxY();
		int[] positions = scratch.positions;
		int count = -1;
		if (NATIVE && size <= 64 && nbits > 0 && nbits <= 16384) {
			try {
				// Heap views wrap the exact same arrays; they never escape the
				// calling worker's scratch. A nested placement has its own Scratch.
				var input = REUSE_SEGMENTS ? scratch.drawsView() : MemorySegment.ofArray(draws);
				var factors = REUSE_SEGMENTS ? scratch.sineView(size) : MemorySegment.ofArray(SINE[size]);
				var output = REUSE_SEGMENTS ? scratch.positionsView() : MemorySegment.ofArray(positions);
				if (SEGMENT_WITNESS) {
					POSITION_CALLS.increment();
					if (!REUSE_SEGMENTS) ARRAY_WRAPPERS.add(3);
				}
				count = (int) Native.ORE_POSITIONS.invokeExact(input, factors, size, xStart, yStart, zStart,
					sizeXZ, sizeY, minY, maxY, output, positions.length / 3);
			} catch (Throwable failure) {
				Rustgen.warnOnce("ore position computation failed: " + failure);
			}
		}
		if (count < 0 || VERIFY) {
			for (int i = 0; i < size; i++) {
				float step = (float) i / size;
				double xx = Mth.lerp(step, x0, x1);
				double yy = Mth.lerp(step, y0, y1);
				double zz = Mth.lerp(step, z0, z1);
				double ss = draws[6 + i] * size / 16.0;
				double r = ((Mth.sin((float) Math.PI * step) + 1.0F) * ss + 1.0) / 2.0;
				data[i * 4 + 0] = xx;
				data[i * 4 + 1] = yy;
				data[i * 4 + 2] = zz;
				data[i * 4 + 3] = r;
			}
		}
		if (count < 0) {
			count = javaPositions(scratch, data, size, xStart, yStart, zStart, sizeXZ, sizeY, minY, maxY, positions);
		} else if (VERIFY) {
			if (scratch.reference.length < positions.length) scratch.reference = new int[positions.length];
			int expected = javaPositions(scratch, data, size, xStart, yStart, zStart, sizeXZ, sizeY, minY, maxY, scratch.reference);
			VERIFIED.increment();
			if (expected != count || !java.util.Arrays.equals(positions, 0, count * 3, scratch.reference, 0, expected * 3)) {
				MISMATCHED.increment();
				Rustgen.warnOnce("ore positions MISMATCH");
			}
			positions = scratch.reference;
			count = expected;
		}
		if (count == 0) return false;
		int placed = 0;
		PaletteRun batch = scratch.batch;
		MemorySegment positionInput = gather && SHARE_PALETTE_POSITIONS ? scratch.cachedPositionsView(positions) : null;
		batch.end = 0;
		Sections sections = new Sections(level, scratch, minY, maxY);
		LevelChunkSection originSection = null;
		int originX = 0, originY = 0, originZ = 0;
		long originKey = 0L;
		boolean originAdmitted = false, originGapPending = false;
		BlockPos.MutableBlockPos orePos = new BlockPos.MutableBlockPos();
		try {
			for (int i = 0; i < count * 3; i += 3) {
				int x = positions[i], y = positions[i + 1], z = positions[i + 2];
				orePos.set(x, y, z);
				if (level.ensureCanWrite(orePos)) {
					LevelChunkSection section;
					// Same signed section and exact existing last hit, not just an equal
					// packed key. Adjacent reads are free to displace this memo.
					if (REUSE_ORIGIN_SECTION && originSection != null
							&& (((x ^ originX) | (y ^ originY) | (z ^ originZ)) & ~15) == 0
							&& sections.last == originSection && sections.lastKey == originKey) {
						section = originSection;
						if (ORIGIN_WITNESS) {
							ORIGIN_REUSED.increment();
							if (originGapPending) ORIGIN_REUSED_AFTER_DENIAL.increment();
						}
					} else {
						if (ORIGIN_WITNESS) ORIGIN_LOOKUPS.increment();
						section = sections.get(x, y, z);
						if (REUSE_ORIGIN_SECTION) {
							originSection = section;
							if (section != null) {
								originX = x;
								originY = y;
								originZ = z;
								originKey = sections.lastKey;
							}
						}
					}
					if (section != null) {
						if (ORIGIN_WITNESS) {
							if (originGapPending) ORIGIN_DENIAL_GAPS.increment();
							originAdmitted = true;
							originGapPending = false;
						}
						int rx = x & 15, ry = y & 15, rz = z & 15;
						if (gather && i >= batch.end && count * 3 - i >= 48) {
							batch.load(section, positions, i, count * 3, positionInput);
						}
						BlockState blockState = i < batch.end ? batch.read(i) : section.getBlockState(rx, ry, rz);
						if (VERIFY && i < batch.end) {
							PaletteRun.CHECKED.increment();
							if (blockState != section.getBlockState(rx, ry, rz)) {
								throw new IllegalStateException("palette run MISMATCH");
							}
						}
						if (nativeRules != null) {
							int target = selectNative(nativeRules, rules, nTargets, blockState, sections, section, random, x, y, z, discard);
							if (target >= 0) {
								section.setBlockState(rx, ry, rz, rules[target].replacement, false);
								placed++;
							}
							continue;
						}
						for (int t = 0; t < nTargets; t++) {
							if (!rules[t].matches(blockState, orePos, random)) {
								continue;
							}
							boolean ok;
							if (discard <= 0.0F) {
								ok = true;
							} else if (discard < 1.0F && random.nextFloat() >= discard) {
								ok = true;
							} else {
								ok = !adjacentToAir(sections, section, x, y, z);
							}
							if (ok) {
								section.setBlockState(rx, ry, rz, rules[t].replacement, false);
								placed++;
								break;
							}
						}
					}
				} else {
					if (REUSE_ORIGIN_SECTION) originSection = null;
					if (ORIGIN_WITNESS && originAdmitted) originGapPending = true;
				}
			}
		} finally {
			batch.palette = null;
			sections.close();
		}
		return placed > 0;
	}

	private static int selectNative(NativeOreDecisions.Program program, Target[] rules, int count, BlockState state,
			Sections sections, LevelChunkSection section, RandomSource random, int x, int y, int z, float discard) {
		long flags = 0L;
		for (int slot = 0; slot < count; slot++) flags |= (long) rules[slot].nativeFlag(state) << (2 * slot);
		if (NativeOreDecisions.SINGLE_WRITE_HEAD && program.tryKnownSingleWriteHead(flags, count, discard)) return 0;
		int pending = 0;
		float reply = 0.0F;
		while (true) {
			int decision = program.step(flags, count, y, discard, pending, reply);
			if (decision == 0) return -1;
			switch (decision & ~NativeOreDecisions.SLOT_MASK) {
				case NativeOreDecisions.WRITE: return decision & NativeOreDecisions.SLOT_MASK;
				case NativeOreDecisions.DRAW: reply = random.nextFloat(); break;
				case NativeOreDecisions.AIR: reply = adjacentToAir(sections, section, x, y, z) ? 1.0F : 0.0F; break;
				default: throw new AssertionError("Invalid ore replacement decision: " + decision);
			}
			pending = decision;
		}
	}

	private static int javaPositions(Scratch scratch, double[] data, int size, int xStart, int yStart, int zStart,
			int sizeXZ, int sizeY, int minY, int maxY, int[] positions) {
		int words = (sizeXZ * sizeY * sizeXZ + 63) >>> 6;
		if (scratch.tested.length < words) scratch.tested = new long[words];
		long[] tested = scratch.tested;
		java.util.Arrays.fill(tested, 0, words, 0L);
		int next = 0;
		for (int i1 = 0; i1 < size - 1; i1++) {
			if (!(data[i1 * 4 + 3] <= 0.0)) {
				for (int i2 = i1 + 1; i2 < size; i2++) {
					if (!(data[i2 * 4 + 3] <= 0.0)) {
						double dx = data[i1 * 4 + 0] - data[i2 * 4 + 0];
						double dy = data[i1 * 4 + 1] - data[i2 * 4 + 1];
						double dz = data[i1 * 4 + 2] - data[i2 * 4 + 2];
						double dr = data[i1 * 4 + 3] - data[i2 * 4 + 3];
						if (dr * dr > dx * dx + dy * dy + dz * dz) {
							if (dr > 0.0) {
								data[i2 * 4 + 3] = -1.0;
							} else {
								data[i1 * 4 + 3] = -1.0;
							}
						}
					}
				}
			}
		}

		for (int i = 0; i < size; i++) {
			double r = data[i * 4 + 3];
			if (!(r < 0.0)) {
				double xx = data[i * 4 + 0];
				double yy = data[i * 4 + 1];
				double zz = data[i * 4 + 2];
				int xMin = Math.max(Mth.floor(xx - r), xStart);
				int yMin = Math.max(Mth.floor(yy - r), yStart);
				int zMin = Math.max(Mth.floor(zz - r), zStart);
				int xMax = Math.max(Mth.floor(xx + r), xMin);
				int yMax = Math.max(Mth.floor(yy + r), yMin);
				int zMax = Math.max(Mth.floor(zz + r), zMin);

				for (int x = xMin; x <= xMax; x++) {
					double xd = (x + 0.5 - xx) / r;
					if (xd * xd < 1.0) {
						for (int y = yMin; y <= yMax; y++) {
							double yd = (y + 0.5 - yy) / r;
							if (xd * xd + yd * yd < 1.0) {
								for (int z = zMin; z <= zMax; z++) {
									double zd = (z + 0.5 - zz) / r;
									if (xd * xd + yd * yd + zd * zd < 1.0 && !(y < minY || y > maxY)) {
										int bit = x - xStart + (y - yStart) * sizeXZ + (z - zStart) * sizeXZ * sizeY;
										long mask = 1L << bit;
										if ((tested[bit >>> 6] & mask) == 0) {
											tested[bit >>> 6] |= mask;
											positions[next++] = x;
											positions[next++] = y;
											positions[next++] = z;
										}
									}
								}
							}
						}
					}
				}
			}
		}
		return next / 3;
	}

	private static boolean adjacentToAir(Sections sections, LevelChunkSection origin, int x, int y, int z) {
		for (Direction d : DIRECTIONS) {
			if (NEIGHBOR_WITNESS) NEIGHBOR_READS.increment();
			int dx = d.getStepX(), dy = d.getStepY(), dz = d.getStepZ();
			BlockState state;
			if (REUSE_NEIGHBOR_SECTION) {
				int rx = (x & 15) + dx, ry = (y & 15) + dy, rz = (z & 15) + dz;
				// The exact same memoized section is already acquired. Keep the live
				// virtual read (and its palette/mixin semantics) at this exact point.
				if (((rx | ry | rz) & ~15) == 0) {
					if (NEIGHBOR_WITNESS) REUSED_READS.increment();
					state = origin.getBlockState(rx, ry, rz);
					if (state.isAir()) return true;
					continue;
				}
			}
			// This also preserves signed section borders and wrapped int offsets.
			state = sections.getBlockState(x + dx, y + dy, z + dz);
			if (state.isAir()) return true;
		}
		return false;
	}
}
