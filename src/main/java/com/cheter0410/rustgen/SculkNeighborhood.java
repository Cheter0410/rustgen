package com.cheter0410.rustgen;

import java.lang.foreign.MemorySegment;
import java.util.concurrent.atomic.LongAdder;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.util.BitStorage;
import net.minecraft.util.SimpleBitStorage;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.SculkBehaviour;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.Palette;
import net.minecraft.world.level.chunk.ProtoChunk;

/** Per-patch palette metadata. The packed words are read afresh for every
 * query and the returned mask is usable only until the next world write. */
final class SculkNeighborhood {
	static final boolean ENABLED = Boolean.parseBoolean(System.getProperty("rustgen.sculkPalette", "true"));
	static final LongAdder CHECKS = new LongAdder();
	private final Entry[] entries = new Entry[8];

	// A zero bit always means "let the vanilla predicate decide".
	private static byte classify(BlockState state) {
		int flags = !state.canBeReplaced() && !state.isAir() && !state.is(Blocks.SCULK_VEIN)
			&& !state.is(Blocks.WATER) ? 1 : 0;
		// Vanilla air and veins have neither a full support face nor a full
		// collision face. Leave other blocks (including modded air) to Minecraft.
		if (state.is(Blocks.SCULK) || state.is(Blocks.SCULK_CATALYST) || state.is(Blocks.MOVING_PISTON)
				|| state.is(Blocks.AIR) || state.is(Blocks.CAVE_AIR) || state.is(Blocks.VOID_AIR)
				|| state.is(Blocks.SCULK_VEIN)) flags |= 2;
		if (!(state.getBlock() instanceof SculkBehaviour)) flags |= 4;
		return (byte) flags;
	}

	private static final class Entry {
		final byte[] flags = new byte[256];
		final MemorySegment classes = MemorySegment.ofArray(flags);
		Object data;
		Palette<BlockState> palette;
		MemorySegment words;
		int length, bits, known;

		@SuppressWarnings("unchecked")
		long scan(Object current, int index) throws Throwable {
			if (data != current) {
				BitStorage storage = (BitStorage) (Object) NativeSurface.DATA_STORAGE.invokeExact(current);
				if (!(storage instanceof SimpleBitStorage) || storage.getBits() < 4 || storage.getBits() > 8) return 0;
				palette = (Palette<BlockState>) (Object) NativeSurface.DATA_PALETTE.invokeExact(current);
				long[] raw = storage.getRaw();
				bits = storage.getBits();
				length = raw.length;
				words = MemorySegment.ofArray(raw);
				java.util.Arrays.fill(flags, (byte) 0);
				known = 0;
				data = current;
			}
			// Section palettes append ids until resize replaces the container data.
			int size = palette.getSize();
			if (size > flags.length || size < known) return 0;
			while (known < size) {
				flags[known] = classify(palette.valueFor(known));
				known++;
			}
			return (long) Native.SCULK_NEIGHBORHOOD.invokeExact(words, length, bits, index, classes);
		}
	}

	long scan(WorldGenRegion region, BlockPos center) {
		int x = center.getX(), y = center.getY(), z = center.getZ();
		ChunkAccess chunk = ((RegionSections) (Object) region).wg$localChunk(x >> 4, z >> 4);
		if (chunk == null || chunk.getClass() != ProtoChunk.class) return 0;
		int sy = chunk.getSectionIndex(y);
		if (sy < 0 || sy >= chunk.getSections().length) return 0;
		var section = chunk.getSection(sy);
		if (section.hasOnlyAir()) return 0;
		int slot = ((x >> 4) & 1) | ((z >> 3) & 2) | ((sy & 1) << 2);
		Entry entry = entries[slot];
		if (entry == null) entries[slot] = entry = new Entry();
		int index = (x & 15) | ((z & 15) << 4) | ((y & 15) << 8);
		long mask;
		try {
			Object data = NativeSurface.CONTAINER_DATA.getVolatile(section.getStates());
			mask = entry.scan(data, index);
		} catch (Throwable t) {
			throw new IllegalStateException("sculk palette read failed", t);
		}
		if (SculkPlan.VERIFY && mask != 0) verify(region, center, mask);
		return mask;
	}

	private static void verify(WorldGenRegion region, BlockPos center, long mask) {
		int i = 0;
		for (int z = -1; z <= 1; z++) for (int y = -1; y <= 1; y++) for (int x = -1; x <= 1; x++) {
			if (x * y * z != 0) continue;
			int bit = (x | y | z) == 0 ? 18 : i++;
			int flags = (int) ((mask >>> bit & 1) | (mask >>> (18 + bit) & 2) | (mask >>> (36 + bit) & 4));
			if (flags == 0) continue;
			BlockPos pos = center.offset(x, y, z);
			if (classify(region.getBlockState(pos)) != flags) throw new IllegalStateException("sculk palette MISMATCH at " + pos);
		}
		CHECKS.increment();
	}
}
