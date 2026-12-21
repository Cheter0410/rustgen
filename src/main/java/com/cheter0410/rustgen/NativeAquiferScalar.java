package com.cheter0410.rustgen;

import com.cheter0410.rustgen.mixin.NoiseBasedAquiferAccess;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemoryLayout;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicLongArray;
import net.minecraft.world.level.levelgen.NoiseChunk;
import net.minecraft.world.level.levelgen.densityfunction.DensitySampler;
import net.minecraft.world.level.levelgen.densityfunction.generator.NoiseFunction;
import net.minecraft.world.level.levelgen.synth.NoiseStack;

/** One immutable set of stock scalar sampler bindings per fill; no sampling or mutation during export. */
final class NativeAquiferScalar {
	static final int BARRIER = 0, FLOODEDNESS = 1, SPREAD = 2, LAVA = 3, LANES = 4;
	static final boolean TRACE = Boolean.getBoolean("rustgen.aquiferScalarTrace");
	private static final MethodHandle FILL = StockFeatureScope.enabled("rustgen.aquiferScalarNoise") ? bind() : null;
	private static final long XZ = ValueLayout.ADDRESS.byteSize(), Y = XZ + ValueLayout.JAVA_DOUBLE.byteSize();
	private static final String STOCK_PERLIN = NoiseStack.class.getName() + "$Perlin";
	private static final MemoryLayout BINDING = MemoryLayout.structLayout(ValueLayout.ADDRESS, ValueLayout.JAVA_DOUBLE, ValueLayout.JAVA_DOUBLE);
	static final AtomicLongArray LEGACY = new AtomicLongArray(LANES), COMPARED = new AtomicLongArray(LANES);
	static final AtomicLongArray NATIVE = new AtomicLongArray(LANES);
	record Sample(int lane, int x, int y, int z, int bits) {}
	static final ConcurrentLinkedQueue<Sample> SAMPLES = TRACE ? new ConcurrentLinkedQueue<>() : null;

	private NativeAquiferScalar() {}

	private static MethodHandle bind() {
		try {
			var lib = Native.optionalSymbols();
			if (lib == null) return null;
			return lib.find("wg_fill_aquifer_scalar_v1")
				.map(symbol -> Linker.nativeLinker().downcallHandle(symbol,
					FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS,
						ValueLayout.JAVA_INT, ValueLayout.ADDRESS)))
				.orElse(null);
		} catch (Exception | LinkageError unavailable) {
			return null;
		}
	}

	private static boolean vanillaPerlin(NoiseStack stack) {
		var type = stack.getClass();
		// NormalNoise.create builds NoiseStack$Perlin, not the base class. The
		// original specialization still uses dmul for coordinates and ordered fmul/fadd per layer.
		return type.getNestHost() == NoiseStack.class && type.getName().equals(STOCK_PERLIN);
	}

	private static DensitySampler.Bound bound(NoiseBasedAquiferAccess aquifer, int lane) {
		return switch (lane) {
			case BARRIER -> aquifer.wg$barrierNoise();
			case FLOODEDNESS -> aquifer.wg$fluidLevelFloodednessNoise();
			case SPREAD -> aquifer.wg$fluidLevelSpreadNoise();
			case LAVA -> aquifer.wg$lavaNoise();
			default -> throw new IllegalArgumentException("invalid aquifer scalar noise lane");
		};
	}

	static double original(NoiseBasedAquiferAccess aquifer, int lane, int x, int y, int z, boolean compare) {
		float value = bound(aquifer, lane).sampleValue(x, y, z);
		int bits = Float.floatToRawIntBits(value);
		if (TRACE) {
			(compare ? COMPARED : LEGACY).incrementAndGet(lane);
			SAMPLES.add(new Sample(lane, x, y, z, bits));
		}
		return compare ? (double) bits : (double) value;
	}

	static final class Worker {
		private MemorySegment bindings = MemorySegment.NULL;
		private MemorySegment counts = MemorySegment.NULL;
		private final NativeAquiferRawTop.Worker rawTop = new NativeAquiferRawTop.Worker();
		private final NativeAquiferExclusion.Worker exclusion = new NativeAquiferExclusion.Worker();
		private final NativeAquiferQuartSnapshot.Worker snapshot = new NativeAquiferQuartSnapshot.Worker();

		int fill(Arena arena, MemorySegment input, NoiseChunk noiseChunk, NoiseBasedAquiferAccess aquifer, boolean verify) throws Throwable {
			if ((FILL == null && !NativeAquiferRawTop.available() && !NativeAquiferExclusion.available()) || aquifer == null) {
				return (int) Native.FILL.invokeExact(input);
			}
			var graph = this.rawTop.prepare(arena, aquifer.wg$surfaceLevelSampler());
			var exclude = this.exclusion.prepare(arena, aquifer.wg$exclusion());
			boolean any = FILL != null && bindNoise(arena, aquifer);
			boolean top = graph.address() != 0;
			boolean hasExclusion = exclude.address() != 0;
			boolean snapshot = this.snapshot.prepare(arena, noiseChunk, aquifer, top) != 0;
			var scalars = any ? this.bindings : MemorySegment.NULL;
			var scalarCounts = any ? this.counts : MemorySegment.NULL;
			int result;
			if (snapshot) {
				result = this.snapshot.fill(input, scalars, graph, exclude, verify, scalarCounts,
					this.rawTop.count(), hasExclusion ? this.exclusion.counts() : MemorySegment.NULL);
				this.rawTop.collect();
				if (hasExclusion) this.exclusion.collect();
			} else if (hasExclusion) {
				result = this.exclusion.fill(input, scalars, graph, exclude, verify, scalarCounts, top ? this.rawTop.count() : MemorySegment.NULL);
				if (top) this.rawTop.collect();
			} else if (top) {
				result = this.rawTop.fill(input, scalars, graph, verify, scalarCounts);
			} else if (any) {
				result = (int) FILL.invokeExact(input, this.bindings, verify ? 1 : 0, this.counts);
			} else {
				return (int) Native.FILL.invokeExact(input);
			}
			if (TRACE && any) {
				for (int lane = 0; lane < LANES; lane++) {
					NATIVE.addAndGet(lane, this.counts.getAtIndex(ValueLayout.JAVA_LONG, lane));
				}
			}
			return result;
		}

		private boolean bindNoise(Arena arena, NoiseBasedAquiferAccess aquifer) {
			if (this.bindings.address() == 0) {
				this.bindings = arena.allocate(BINDING, LANES);
				if (TRACE) this.counts = arena.allocate(ValueLayout.JAVA_LONG, LANES);
			}
			boolean any = false;
			for (int lane = 0; lane < LANES; lane++) {
				long at = lane * BINDING.byteSize();
				this.bindings.set(ValueLayout.ADDRESS, at, MemorySegment.NULL);
				// No unwrapping of context, caches, shifted, modded or constant samplers.
				if (!(bound(aquifer, lane).sampler() instanceof NoiseFunction.Sampler sampler)
					|| !(sampler.noise() instanceof NoiseStack stack) || !vanillaPerlin(stack)
					|| !Double.isFinite(sampler.xzScale()) || !Double.isFinite(sampler.yScale())) continue;
				var handle = NativeNoise.handle(stack);
				if (handle.address() == 0) continue;
				this.bindings.set(ValueLayout.ADDRESS, at, handle);
				this.bindings.set(ValueLayout.JAVA_DOUBLE, at + XZ, sampler.xzScale());
				this.bindings.set(ValueLayout.JAVA_DOUBLE, at + Y, sampler.yScale());
				any = true;
			}
			return any;
		}
	}
}
