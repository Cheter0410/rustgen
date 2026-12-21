package com.cheter0410.rustgen;

import com.cheter0410.rustgen.mixin.DensityBufferAccess;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import net.minecraft.world.level.levelgen.densityfunction.DensitySampler;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import net.minecraft.world.level.levelgen.densityfunction.ScopedDensityBuffer;

/** Reuses the translated FindTop graph for the Aquifer constructor's existing bulk sample. */
public final class NativeAquiferPreliminary {
	private static final String MODE = System.getProperty("rustgen.aquiferPreliminary",
		StockFeatureScope.defaultsActive() ? "native" : "false");
	private static final boolean VERIFY = "verify".equals(MODE);
	static final AtomicLong APPLIED = new AtomicLong(), VERIFIED = new AtomicLong(), DIFFERENT = new AtomicLong();
	static final AtomicLong POINTS = new AtomicLong(), FALLBACK = new AtomicLong();

	private NativeAquiferPreliminary() {}

	public static boolean enabled() {
		return (VERIFY || "native".equals(MODE)) && NativeSurface.MODE != NativeSurface.Mode.OFF && NativeRouter.ENABLED;
	}

	/** Vanilla still owns the cache insertion, maximum, buffer close and scalar cache misses. */
	public static ScopedDensityBuffer sampleVolume(DensitySampler.Bound bound, DensityVolume volume, Supplier<ScopedDensityBuffer> original) {
		MemorySegment mine = MemorySegment.NULL;
		int n = volume.size();
		if (bound.context().getClass() == SamplerContext.class && volume.sizeY() == 1 && volume.minBlockY() == 0
			&& volume.stepBlockX() == 4 && volume.stepBlockY() == 1 && volume.stepBlockZ() == 4
			&& ((volume.minBlockX() | volume.minBlockZ()) & 3) == 0 && n > 0 && n <= 4096) {
			try {
				// Unknown graphs, unsupported older libraries, and nonempty Blender return NULL.
				mine = NativeRouter.samplePreliminary(bound, volume);
			} catch (VirtualMachineError | ThreadDeath fatal) {
				throw fatal;
			} catch (Throwable failure) {
				Rustgen.warnOnce("native aquifer constructor surface unavailable, using Java: " + failure);
			}
		}
		if (mine.address() == 0) {
			FALLBACK.incrementAndGet();
			return original.get();
		}
		POINTS.addAndGet(n);
		if (VERIFY || NativeRouter.VERIFY || NativeSurface.MODE == NativeSurface.Mode.VERIFY) {
			// Snapshot router scratch before the original may invoke other samplers on this thread.
			float[] actual = new float[n];
			MemorySegment.copy(mine, ValueLayout.JAVA_FLOAT, 0, actual, 0, n);
			ScopedDensityBuffer reference = original.get();
			for (int i = 0; i < n; i++) {
				float expected = reference.get(i);
				if (Float.floatToRawIntBits(actual[i]) != Float.floatToRawIntBits(expected)) {
					DIFFERENT.incrementAndGet();
					Rustgen.warnOnce("native aquifer constructor surface mismatch at " + i + " of " + volume);
					return reference;
				}
			}
			VERIFIED.incrementAndGet();
			return reference;
		}

		// Same scoped allocation and close responsibility as DensitySampler.Bound.sampleVolume.
		ScopedDensityBuffer buffer = bound.context().acquireBuffer(volume);
		try {
			MemorySegment.copy(mine, ValueLayout.JAVA_FLOAT, 0, ((DensityBufferAccess) buffer).wg$values(), 0, n);
		} catch (RuntimeException transport) {
			buffer.close();
			FALLBACK.incrementAndGet();
			Rustgen.warnOnce("could not copy native aquifer surface buffer, using Java: " + transport);
			return original.get();
		}
		APPLIED.incrementAndGet();
		return buffer;
	}
}
