package com.cheter0410.rustgen;

import com.cheter0410.rustgen.mixin.DensityBufferAccess;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.List;
import net.minecraft.world.level.levelgen.Beardifier;
import net.minecraft.world.level.levelgen.densityfunction.DensityBuffer;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.structure.pools.JigsawJunction;
import org.jspecify.annotations.Nullable;

/** Flat input for the native structure adjustment pass. Only the affected volume is sampled. */
public final class NativeBeard {
	/** Implemented by the Beardifier mixin. False requests the ordinary sampler path. */
	public interface Direct {
		boolean wg$beardDirect(DensityVolume volume, MemorySegment target);
	}

	private static final boolean ENABLED = Native.AVAILABLE && Boolean.parseBoolean(System.getProperty("rustgen.nativeBeard", "true"));
	private static final ThreadLocal<NativeBeard> WORKER = ThreadLocal.withInitial(NativeBeard::new);
	private final SectionIo buffers = new SectionIo(Arena.ofAuto());
	private MemorySegment input = MemorySegment.NULL, output = MemorySegment.NULL, kernel = MemorySegment.NULL;

	private NativeBeard() {
	}

	public static long sample(DensityVolume v, @Nullable DensityBuffer out, @Nullable MemorySegment target, float[] weights,
			List<Beardifier.Rigid> pieces, List<JigsawJunction> junctions,
			int x0, int x1, int y0, int y1, int z0, int z1) {
		if (!ENABLED || weights.length != 13824 || v.size() > 262144 || pieces.size() + junctions.size() > 8192) return -1;
		if ((out == null) == (target == null)) return -1;
		try {
			if (target != null && (!target.isNative() || target.isReadOnly() || target.byteSize() != v.size() * 4L
					|| v.size() <= 0 || target.address() == 0 || (target.address() & 3L) != 0)) return -1;
			return WORKER.get().apply(v, out, target, weights, pieces, junctions, x0, x1, y0, y1, z0, z1);
		} catch (Throwable failure) {
			Rustgen.warnOnce("native beard failed: " + failure);
			return -1;
		}
	}

	private long apply(DensityVolume v, @Nullable DensityBuffer out, @Nullable MemorySegment target, float[] weights,
			List<Beardifier.Rigid> pieces, List<JigsawJunction> junctions,
			int x0, int x1, int y0, int y1, int z0, int z1) throws Throwable {
		if (kernel.byteSize() == 0) {
			kernel = buffers.ints(kernel, weights.length);
			MemorySegment.copy(weights, 0, kernel, ValueLayout.JAVA_FLOAT, 0, weights.length);
		}
		int n = pieces.size() + junctions.size();
		input = buffers.ints(input, 14L + 8L * n);
		if (target == null) {
			output = buffers.ints(output, v.size());
			target = output;
		}
		int[] header = {v.sizeX(), v.sizeY(), v.sizeZ(), v.minBlockX(), v.minBlockY(), v.minBlockZ(),
			v.stepBlockX(), v.stepBlockZ(), x0, x1, y0, y1, z0, z1};
		MemorySegment.copy(header, 0, input, ValueLayout.JAVA_INT, 0, header.length);
		int at = header.length;
		for (var rigid : pieces) {
			var box = rigid.box();
			int type = switch (rigid.terrainAdjustment()) {
				case NONE -> 0;
				case BURY -> 1;
				case BEARD_THIN -> 2;
				case BEARD_BOX -> 3;
				case ENCAPSULATE -> 4;
			};
			write(at, type, box.minX(), box.minY(), box.minZ(), box.maxX(), box.maxY(), box.maxZ(),
				box.minY() + rigid.groundLevelDelta());
			at += 8;
		}
		for (var junction : junctions) {
			write(at, 5, junction.getSourceX(), 0, junction.getSourceZ(), 0, 0, 0, junction.getSourceGroundY());
			at += 8;
		}
		// Rust zeroes the entire destination before accumulating contributions.
		long terms = (long) Native.BEARD.invokeExact(input, n, kernel, target, v.size());
		if (out != null) {
			MemorySegment.copy(target, ValueLayout.JAVA_FLOAT, 0, ((DensityBufferAccess) out).wg$values(), 0, v.size());
		}
		return terms;
	}

	private void write(int at, int type, int x, int y, int z, int maxX, int maxY, int maxZ, int ground) {
		input.setAtIndex(ValueLayout.JAVA_INT, at, type);
		input.setAtIndex(ValueLayout.JAVA_INT, at + 1, x);
		input.setAtIndex(ValueLayout.JAVA_INT, at + 2, y);
		input.setAtIndex(ValueLayout.JAVA_INT, at + 3, z);
		input.setAtIndex(ValueLayout.JAVA_INT, at + 4, maxX);
		input.setAtIndex(ValueLayout.JAVA_INT, at + 5, maxY);
		input.setAtIndex(ValueLayout.JAVA_INT, at + 6, maxZ);
		input.setAtIndex(ValueLayout.JAVA_INT, at + 7, ground);
	}
}
