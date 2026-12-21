package com.cheter0410.rustgen;

import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Array;
import java.util.concurrent.atomic.LongAdder;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.levelgen.synth.GradientNoise;
import net.minecraft.world.level.levelgen.synth.Noise;
import net.minecraft.world.level.levelgen.synth.SimplexNoise;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_DOUBLE;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;

/** Native biome-info Simplex and repeating count; immutable live Java sampler state, no RNG draws. */
public final class NativeNoisePlacementCount {
	private static final boolean ENABLED = Boolean.getBoolean("rustgen.noisePlacementCount");
	private static final boolean WITNESS = Boolean.getBoolean("rustgen.noisePlacementCountWitness");
	static final int RATIO = 1, THRESHOLD = 2;
	static final long INVALID = -1L;
	static final LongAdder RATIO_HITS = new LongAdder(), THRESHOLD_HITS = new LongAdder(),
		VERIFIED = new LongAdder(), MISMATCHES = new LongAdder();

	private NativeNoisePlacementCount() { }

	private static final class Binding {
		static final MethodHandle COUNT = bind();

		static MethodHandle bind() {
			try {
				var lib = Native.optionalSymbols();
				return lib == null ? null : lib.find("wg_stock_noise_count_v1")
					.map(symbol -> Linker.nativeLinker().downcallHandle(symbol,
						FunctionDescriptor.of(JAVA_LONG, JAVA_INT, ADDRESS, ADDRESS, JAVA_INT, JAVA_INT,
							JAVA_DOUBLE, JAVA_DOUBLE, JAVA_DOUBLE, JAVA_DOUBLE, JAVA_INT, JAVA_INT),
						Linker.Option.critical(true)))
					.orElse(null);
			} catch (Exception | LinkageError failure) {
				Rustgen.warnOnce("native noise placement count ABI unavailable: " + failure);
				return null;
			}
		}
	}

	static record Snapshot(Noise owner, MemorySegment permutations, MemorySegment gradients, double ox, double oy) { }

	private static final class Stock {
		static final Snapshot SNAPSHOT = snapshot(Biome.BIOME_INFO_NOISE);
	}

	static Snapshot snapshot(Noise noise) {
		if (noise == null || noise.getClass() != SimplexNoise.class) return null;
		try {
			var caller = MethodHandles.lookup();
			var gradientNoise = MethodHandles.privateLookupIn(GradientNoise.class, caller);
			var perms = (byte[]) gradientNoise.findVarHandle(GradientNoise.class, "perms", byte[].class).get(noise);
			double ox = (double) gradientNoise.findVarHandle(GradientNoise.class, "offsetX", double.class).get(noise);
			double oy = (double) gradientNoise.findVarHandle(GradientNoise.class, "offsetY", double.class).get(noise);
			if (perms.length != 256 || !Double.isFinite(ox) || !Double.isFinite(oy)) return null;
			var gradientClass = Class.forName(GradientNoise.class.getName() + "$Gradient", false, GradientNoise.class.getClassLoader());
			var arrayClass = Array.newInstance(gradientClass, 0).getClass();
			var table = (Object[]) gradientNoise.findStaticVarHandle(GradientNoise.class, "GRADIENT", arrayClass).get();
			if (table.length < 12) return null;
			var gradient = MethodHandles.privateLookupIn(gradientClass, caller);
			var shape = MethodType.methodType(int.class, Object.class);
			var x = gradient.findVirtual(gradientClass, "x", MethodType.methodType(int.class)).asType(shape);
			var y = gradient.findVirtual(gradientClass, "y", MethodType.methodType(int.class)).asType(shape);
			var z = gradient.findVirtual(gradientClass, "z", MethodType.methodType(int.class)).asType(shape);
			var coefficients = new int[36];
			for (int i = 0; i < 12; i++) {
				coefficients[3*i] = (int) x.invokeExact(table[i]);
				coefficients[3*i+1] = (int) y.invokeExact(table[i]);
				coefficients[3*i+2] = (int) z.invokeExact(table[i]);
			}
			return new Snapshot(noise, MemorySegment.ofArray(perms.clone()), MemorySegment.ofArray(coefficients), ox, oy);
		} catch (Throwable failure) {
			Rustgen.warnOnce("native placement Simplex metadata unavailable: " + failure);
			return null;
		}
	}

	public static Integer tryRatio(BlockPos origin, double factor, double offset, int ratio) {
		return run(RATIO, origin, factor, offset, ratio, 0);
	}

	public static Integer tryThreshold(BlockPos origin, double level, int below, int above) {
		return run(THRESHOLD, origin, 200.0, level, below, above);
	}

	private static Integer run(int mode, BlockPos origin, double scale, double setting, int a, int b) {
		if (!ENABLED || NativeSurface.MODE == NativeSurface.Mode.OFF || Binding.COUNT == null
				|| !Double.isFinite(scale) || scale == 0.0) return null;
		var snapshot = Stock.SNAPSHOT;
		if (snapshot == null || snapshot.owner() != Biome.BIOME_INFO_NOISE) return null;
		int x = origin.getX(), z = origin.getZ();
		long packed = nativeSample(mode, snapshot, x, z, scale, setting, a, b);
		boolean valid = packed != INVALID;
		if (valid && WITNESS) {
			if (mode == RATIO) RATIO_HITS.increment();
			else THRESHOLD_HITS.increment();
		}
		if (!valid || NativeSurface.MODE == NativeSurface.Mode.VERIFY) {
			// Reuse the coordinates already observed; never repeat user/mixin getters.
			float noise = snapshot.owner().get(x / scale, z / scale);
			int reference = mode == RATIO ? (int) Math.ceil(((double) noise + setting) * a)
				: (double) noise < setting ? a : b;
			if (valid) {
				VERIFIED.increment();
				if ((int) (packed >>> 32) != Float.floatToRawIntBits(noise) || (int) packed != reference) {
					MISMATCHES.increment();
					Rustgen.warnOnce("noise placement Simplex/count MISMATCH: Java result retained");
				}
			}
			return reference;
		}
		return (int) packed;
	}

	static long nativeSample(int op, Snapshot sampler, int x, int z, double scale, double setting, int a, int b) {
		try {
			return (long) Binding.COUNT.invokeExact(op, sampler.permutations(), sampler.gradients(), x, z,
				sampler.ox(), sampler.oy(), scale, setting, a, b);
		} catch (Throwable failure) {
			Rustgen.warnOnce("native noise placement count failed: " + failure);
			return INVALID;
		}
	}
}
