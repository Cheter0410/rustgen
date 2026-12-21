package com.cheter0410.rustgen;

import java.io.BufferedWriter;
import java.io.FileWriter;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.UncheckedIOException;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.levelgen.feature.AbstractOreFeature;
import net.minecraft.world.level.levelgen.feature.BlockReplacement;

/** Debug trace of ore placements, enabled with -Drustgen.oreTrace=file.
 * One line per OreFeature.doPlace call, written identically by the vanilla
 * and the fast path: call key (replacement states, box, start doubles),
 * hash of the box before and after the call and the number of changed blocks.
 * Equal "before" with different "after" means the call itself diverged;
 * different "before" means an earlier write (order or another feature). */
public final class OreTrace {
	public static final PrintWriter OUT = open();
	private static final ThreadLocal<long[]> BEFORE = new ThreadLocal<>();

	private static PrintWriter open() {
		String path = System.getProperty("rustgen.oreTrace");
		if (path == null || path.isEmpty()) return null;
		try {
			PrintWriter out = new PrintWriter(new BufferedWriter(new FileWriter(path), 1 << 20));
			Runtime.getRuntime().addShutdownHook(new Thread(() -> { synchronized (out) { out.flush(); } }));
			return out;
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

	/** Registry ids of all blocks in the call's box, -1 for chunks the region does not hold. */
	public static long[] snapshot(WorldGenLevel level, int x0, int y0, int z0, int sxz, int sy) {
		long[] ids = new long[sxz * sy * sxz];
		BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
		int i = 0;
		for (int x = x0; x < x0 + sxz; x++)
			for (int z = z0; z < z0 + sxz; z++) {
				boolean loaded = level.hasChunk(x >> 4, z >> 4);
				for (int y = y0; y < y0 + sy; y++)
					ids[i++] = loaded ? Block.getId(level.getBlockState(pos.set(x, y, z))) : -1;
			}
		return ids;
	}

	public static void before(long[] ids) {
		BEFORE.set(ids);
	}

	public static void after(AbstractOreFeature self, WorldGenLevel level, double x0, double x1, double z0, double z1,
			double y0, double y1, int xs, int ys, int zs, int sxz, int sy, boolean result) {
		long[] before = BEFORE.get();
		BEFORE.remove();
		if (before == null) return;
		long[] after = snapshot(level, xs, ys, zs, sxz, sy);
		int changed = 0;
		for (int i = 0; i < after.length; i++) if (after[i] != before[i]) changed++;
		StringBuilder key = new StringBuilder("O");
		for (BlockReplacement t : self.targetStates()) key.append(t == self.targetStates().get(0) ? " " : ",").append(Block.getId(t.state()));
		key.append(' ').append(self.size()).append(' ').append(xs).append(' ').append(ys).append(' ').append(zs)
			.append(' ').append(sxz).append(' ').append(sy);
		for (double d : new double[] {x0, x1, z0, z1, y0, y1}) key.append(' ').append(Long.toHexString(Double.doubleToRawLongBits(d)));
		synchronized (OUT) {
			OUT.println(key + " | " + Long.toHexString(hash(before)) + " " + Long.toHexString(hash(after)) + " " + changed + " " + result);
		}
	}

	private static long hash(long[] ids) {
		long h = 0xcbf29ce484222325L;
		for (long v : ids) h = (h ^ v) * 0x100000001b3L;
		return h;
	}

	private OreTrace() {
	}
}
