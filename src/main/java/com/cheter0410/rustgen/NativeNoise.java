package com.cheter0410.rustgen;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

import com.cheter0410.rustgen.mixin.DensityBufferAccess;
import net.minecraft.world.level.levelgen.densityfunction.DensityBuffer;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.synth.Noise;
import net.minecraft.world.level.levelgen.synth.NoiseStack;
import net.minecraft.world.level.levelgen.synth.PerlinNoise;
import net.minecraft.world.level.levelgen.synth.SmearedPerlinNoise;

/** Native {@code NoiseStack.addToVolume} (Perlin / smeared Perlin stacks), see native/src/noise.rs. */
public final class NativeNoise {
	/** Implemented by the NoiseStack mixin: per-stack native handle (null = not created yet, NULL = unsupported). */
	public interface Handle {
		MemorySegment wg$noiseHandle();

		void wg$setNoiseHandle(MemorySegment handle);
	}

	static final boolean ENABLED = Native.AVAILABLE && Boolean.parseBoolean(System.getProperty("rustgen.noise", "false"));
	static final boolean VERIFY = "verify".equals(System.getProperty("rustgen.mode"));

	static final AtomicLong CALLS = new AtomicLong(), UNSUPPORTED = new AtomicLong();
	// Report-only. VERIFY still uses the original atomic CALLS for ordering.
	static final LongAdder POINTS = new LongAdder();
	static final AtomicLong LAYER_POINTS = new AtomicLong();
	static final AtomicLong VERIFIED = new AtomicLong(), MISMATCHED = new AtomicLong(), NATIVE_NS = new AtomicLong(), JAVA_NS = new AtomicLong();

	private static final Field LAYERS, PERMS, OFFSET_X, OFFSET_Y, OFFSET_Z, FUDGE;
	private static final Method LAYER_NOISE, LAYER_FREQUENCY, LAYER_AMPLITUDE;

	static {
		try {
			LAYERS = field(NoiseStack.class, "layers");
			Class<?> layer = LAYERS.getType().getComponentType();
			LAYER_NOISE = method(layer, "noise");
			LAYER_FREQUENCY = method(layer, "frequency");
			LAYER_AMPLITUDE = method(layer, "amplitude");
			Class<?> gradient = PerlinNoise.class.getSuperclass();
			PERMS = field(gradient, "perms");
			OFFSET_X = field(gradient, "offsetX");
			OFFSET_Y = field(gradient, "offsetY");
			OFFSET_Z = field(gradient, "offsetZ");
			FUDGE = field(SmearedPerlinNoise.class, "fudgeYScale");
		} catch (ReflectiveOperationException e) {
			throw new IllegalStateException(e);
		}
	}

	private static Field field(Class<?> c, String name) throws ReflectiveOperationException {
		Field f = c.getDeclaredField(name);
		f.setAccessible(true);
		return f;
	}

	private static Method method(Class<?> c, String name) throws ReflectiveOperationException {
		Method m = c.getDeclaredMethod(name);
		m.setAccessible(true);
		return m;
	}

	private NativeNoise() {
	}

	/** Called at the head of every {@code NoiseStack.addToVolume}; true = done natively (skip the Java body). */
	public static boolean addToVolume(NoiseStack stack, DensityBuffer buffer, DensityVolume v, double xzScale, double yScale, float amplitude) {
		if (!ENABLED) {
			return false;
		}
		MemorySegment handle = handle(stack);
		if (handle.address() == 0) {
			UNSUPPORTED.incrementAndGet();
			return false;
		}
		int n = v.size();
		float[] values = ((DensityBufferAccess) buffer).wg$values();
		CALLS.incrementAndGet();
		POINTS.add(n);
		if (!VERIFY) {
			invoke(handle, values, v, xzScale, yScale, amplitude);
			return true;
		}
		float[] mine = values.clone();
		LAYER_POINTS.addAndGet((long) n * layerCount(stack));
		// alternate the order so neither side always runs with the other's warm caches
		if ((CALLS.get() & 1) == 0) {
			long t0 = System.nanoTime();
			invoke(handle, mine, v, xzScale, yScale, amplitude);
			long t1 = System.nanoTime();
			javaAddToVolume(stack, buffer, v, xzScale, yScale, amplitude);
			long t2 = System.nanoTime();
			NATIVE_NS.addAndGet(t1 - t0);
			JAVA_NS.addAndGet(t2 - t1);
		} else {
			long t0 = System.nanoTime();
			javaAddToVolume(stack, buffer, v, xzScale, yScale, amplitude);
			long t1 = System.nanoTime();
			invoke(handle, mine, v, xzScale, yScale, amplitude);
			long t2 = System.nanoTime();
			JAVA_NS.addAndGet(t1 - t0);
			NATIVE_NS.addAndGet(t2 - t1);
		}
		VERIFIED.incrementAndGet();
		for (int i = 0; i < n; i++) {
			if (Float.floatToRawIntBits(mine[i]) != Float.floatToRawIntBits(values[i])) {
				if (MISMATCHED.incrementAndGet() <= 5) {
					Rustgen.LOGGER.warn("[rustgen] noise MISMATCH at {} of {} ({}): native {} java {}", i, v, stackInfo(stack), mine[i], values[i]);
				}
				break;
			}
		}
		return true;
	}

	private static void invoke(MemorySegment handle, float[] values, DensityVolume v, double xzScale, double yScale, float amplitude) {
		try {
			Native.NOISE_ADD_VOLUME.invokeExact(handle, MemorySegment.ofArray(values), v.sizeX(), v.sizeY(), v.sizeZ(), v.minBlockX(), v.minBlockY(),
				v.minBlockZ(), v.stepBlockX(), v.stepBlockY(), v.stepBlockZ(), xzScale, yScale, amplitude);
		} catch (Throwable t) {
			throw new IllegalStateException(t);
		}
	}

	/** The body of {@code NoiseStack.addToVolume}, for verification. */
	private static void javaAddToVolume(NoiseStack stack, DensityBuffer buffer, DensityVolume v, double xzScale, double yScale, float amplitude) {
		try {
			for (Object layer : (Object[]) LAYERS.get(stack)) {
				double frequency = (double) LAYER_FREQUENCY.invoke(layer);
				((Noise) LAYER_NOISE.invoke(layer)).addToVolume(buffer, v, xzScale * frequency, yScale * frequency,
					amplitude * (float) LAYER_AMPLITUDE.invoke(layer));
			}
		} catch (ReflectiveOperationException e) {
			throw new IllegalStateException(e);
		}
	}

	private static int layerCount(NoiseStack stack) {
		try {
			return ((Object[]) LAYERS.get(stack)).length;
		} catch (ReflectiveOperationException e) {
			return 0;
		}
	}

	private static String stackInfo(NoiseStack stack) {
		try {
			Object[] layers = (Object[]) LAYERS.get(stack);
			return layers.length + " layers, first " + LAYER_NOISE.invoke(layers[0]).getClass().getSimpleName();
		} catch (ReflectiveOperationException e) {
			return "?";
		}
	}

	static MemorySegment handle(NoiseStack stack) {
		Handle h = (Handle) stack;
		MemorySegment handle = h.wg$noiseHandle();
		if (handle == null) {
			synchronized (stack) {
				handle = h.wg$noiseHandle();
				if (handle == null) {
					handle = create(stack);
					h.wg$setNoiseHandle(handle);
				}
			}
		}
		return handle;
	}

	private static MemorySegment create(NoiseStack stack) {
		try (Arena arena = Arena.ofConfined()) {
			Object[] layers = (Object[]) LAYERS.get(stack);
			int n = layers.length;
			MemorySegment perms = arena.allocate(256L * n);
			MemorySegment doubles = arena.allocate(ValueLayout.JAVA_DOUBLE, 5L * n);
			MemorySegment amps = arena.allocate(ValueLayout.JAVA_FLOAT, n);
			MemorySegment kinds = arena.allocate(n);
			for (int i = 0; i < n; i++) {
				Object noise = LAYER_NOISE.invoke(layers[i]);
				int kind;
				if (noise.getClass() == PerlinNoise.class) {
					kind = 0;
				} else if (noise.getClass() == SmearedPerlinNoise.class) {
					kind = 1;
					doubles.setAtIndex(ValueLayout.JAVA_DOUBLE, i * 5L + 4, FUDGE.getDouble(noise));
				} else {
					return MemorySegment.NULL;
				}
				byte[] p = (byte[]) PERMS.get(noise);
				MemorySegment.copy(p, 0, perms, ValueLayout.JAVA_BYTE, 256L * i, 256);
				doubles.setAtIndex(ValueLayout.JAVA_DOUBLE, i * 5L, OFFSET_X.getDouble(noise));
				doubles.setAtIndex(ValueLayout.JAVA_DOUBLE, i * 5L + 1, OFFSET_Y.getDouble(noise));
				doubles.setAtIndex(ValueLayout.JAVA_DOUBLE, i * 5L + 2, OFFSET_Z.getDouble(noise));
				doubles.setAtIndex(ValueLayout.JAVA_DOUBLE, i * 5L + 3, (double) LAYER_FREQUENCY.invoke(layers[i]));
				amps.setAtIndex(ValueLayout.JAVA_FLOAT, i, (float) LAYER_AMPLITUDE.invoke(layers[i]));
				kinds.set(ValueLayout.JAVA_BYTE, i, (byte) kind);
			}
			return (MemorySegment) Native.NOISE_NEW.invokeExact(n, perms, doubles, amps, kinds);
		} catch (Throwable t) {
			Rustgen.LOGGER.error("[rustgen] noise stack export failed", t);
			return MemorySegment.NULL;
		}
	}

	static String report() {
		String s = String.format("noise: %d native calls, %d points (%.0f/call), %d unsupported", CALLS.get(), POINTS.sum(),
			POINTS.sum() / (double) Math.max(1, CALLS.get()), UNSUPPORTED.get());
		if (VERIFY) {
			s += String.format(" | verify %d, %d mismatched | native %.0f ns/call vs java %.0f ns/call (%.2fx)", VERIFIED.get(), MISMATCHED.get(),
				NATIVE_NS.get() / (double) Math.max(1, VERIFIED.get()), JAVA_NS.get() / (double) Math.max(1, VERIFIED.get()),
				JAVA_NS.get() / (double) Math.max(1, NATIVE_NS.get()));
			s += String.format(" | %.2f layers/point, native %.2f vs java %.2f ns/layer-point", LAYER_POINTS.get() / (double) Math.max(1, POINTS.sum()),
				NATIVE_NS.get() / (double) Math.max(1, LAYER_POINTS.get()), JAVA_NS.get() / (double) Math.max(1, LAYER_POINTS.get()));
		}
		return s;
	}
}
