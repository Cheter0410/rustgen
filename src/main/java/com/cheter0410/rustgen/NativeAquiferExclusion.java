package com.cheter0410.rustgen;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemoryLayout;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicLong;
import net.minecraft.world.level.levelgen.densityfunction.DensityBuffer;
import net.minecraft.world.level.levelgen.densityfunction.DensitySampler;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import net.minecraft.world.level.levelgen.densityfunction.op.BinaryFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.SliceFunction;

/** The exact 26.3 deep-dark exclusion, with the original branches still evaluated on demand. */
final class NativeAquiferExclusion {
	static final boolean TRACE = Boolean.getBoolean("rustgen.aquiferExclusionTrace");
	private static final MethodHandle FILL = Boolean.getBoolean("rustgen.aquiferExclusion")
		&& System.getenv("RUSTGEN_RECORD") == null ? lookup() : null;
	private static final MemoryLayout DESC = MemoryLayout.structLayout(ValueLayout.ADDRESS, ValueLayout.JAVA_INT,
		ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_INT, MemoryLayout.paddingLayout(4));
	static final AtomicLong BOUND = new AtomicLong(), EROSION = new AtomicLong(), DEPTH = new AtomicLong();
	static final AtomicLong LEGACY = new AtomicLong(), COMPARED = new AtomicLong(), UNSHAPED = new AtomicLong();
	record TraceSample(int x, int y, int z, int order, int value, int erosion, int depth) {}
	static final ConcurrentLinkedQueue<TraceSample> SAMPLES = TRACE ? new ConcurrentLinkedQueue<>() : null;

	private NativeAquiferExclusion() {}

	private static MethodHandle lookup() {
		try {
			var symbols = Native.optionalSymbols();
			if (symbols == null) return null;
			return symbols.find("wg_fill_aquifer_exclusion_v1").map(p -> Linker.nativeLinker().downcallHandle(p,
				FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS,
					ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS)))
				.orElse(null);
		} catch (Exception | LinkageError unavailable) {
			return null;
		}
	}

	static boolean available() {
		return FILL != null;
	}

	record Shape(DensitySampler erosion, DensitySampler depth) {
		static Shape read(DensitySampler s) {
			// OverworldBiomeBuilder.deepDarkRegion, after the original compiler's ConstSub/ConstAdd fold.
			if (!(s instanceof BinaryFunction.MinSampler root) || !same(root.rightMinValue(), 0.0F)
				|| !(root.left() instanceof SliceFunction.YSampler slice) || slice.y() != 0
				|| !(slice.input() instanceof BinaryFunction.ConstSubSampler left) || !same(left.left(), -0.225F)
				|| !(root.right() instanceof BinaryFunction.ConstMaxSampler clamp) || !same(clamp.right(), 0.0F)
				|| !(clamp.left() instanceof BinaryFunction.ConstAddSampler depth) || !same(depth.right(), -0.9F)) return null;
			return new Shape(left.right(), depth.left());
		}
	}

	private static boolean same(float a, float b) {
		return Float.floatToRawIntBits(a) == Float.floatToRawIntBits(b);
	}

	/** Verification only: vanilla's own branch records invoke wrapped original leaves, not duplicate arithmetic. */
	static final class Witness {
		private DensitySampler.Bound original, probe;
		private int order, erosionBits, depthBits, pointX, pointY, pointZ;

		void clear() {
			this.original = null;
			this.probe = null;
		}

		private DensitySampler leaf(DensitySampler delegate, int lane) {
			return new DensitySampler() {
				@Override
				public void sampleVolume(SamplerContext context, DensityBuffer output, DensityVolume volume) {
					throw new AssertionError("aquifer exclusion witness must be scalar");
				}

				@Override
				public float sampleValue(SamplerContext context, int x, int y, int z) {
					if (x != Witness.this.pointX || y != (lane == 1 ? 0 : Witness.this.pointY) || z != Witness.this.pointZ) {
						throw new AssertionError("original exclusion changed its Erosion/Depth coordinates");
					}
					Witness.this.order = Witness.this.order * 4 + lane;
					float result = delegate.sampleValue(context, x, y, z);
					if (lane == 1) Witness.this.erosionBits = Float.floatToRawIntBits(result);
					else Witness.this.depthBits = Float.floatToRawIntBits(result);
					return result;
				}
			};
		}

		double sample(DensitySampler.Bound original, int x, int y, int z, boolean compare, MemorySegment output) {
			if (!TRACE && !compare) return original.sampleValue(x, y, z);
			if (TRACE) (compare ? COMPARED : LEGACY).incrementAndGet();
			if (this.original != original) {
				this.original = original;
				Shape shape = Shape.read(original.sampler());
				this.probe = shape == null ? null : new BinaryFunction.MinSampler(
					new SliceFunction.YSampler(new BinaryFunction.ConstSubSampler(-0.225F, leaf(shape.erosion(), 1)), 0),
					new BinaryFunction.ConstMaxSampler(new BinaryFunction.ConstAddSampler(leaf(shape.depth(), 2), -0.9F), 0.0F),
					0.0F).bind(original.context());
			}
			if (this.probe == null) {
				if (compare) throw new IllegalStateException("changed aquifer exclusion sampler");
				UNSHAPED.incrementAndGet();
				return original.sampleValue(x, y, z);
			}
			this.order = this.erosionBits = this.depthBits = 0;
			this.pointX = x; this.pointY = y; this.pointZ = z;
			float value = this.probe.sampleValue(x, y, z);
			int bits = Float.floatToRawIntBits(value);
			if (TRACE) SAMPLES.add(new TraceSample(x, y, z, this.order, bits, this.erosionBits, this.depthBits));
			if (!compare) return value;
			// Also check the unwrapped Bound used by the real original aquifer.
			if (!same(original.sampleValue(x, y, z), value)) throw new IllegalStateException("exclusion witness differs from the original bound");
			output.setAtIndex(ValueLayout.JAVA_DOUBLE, 0, this.order);
			output.setAtIndex(ValueLayout.JAVA_DOUBLE, 1, this.erosionBits);
			output.setAtIndex(ValueLayout.JAVA_DOUBLE, 2, this.depthBits);
			return bits;
		}
	}

	static final class Worker {
		private MemorySegment descriptor = MemorySegment.NULL, modes, values, counts = MemorySegment.NULL;

		MemorySegment prepare(Arena arena, DensitySampler.Bound bound) {
			if (!available() || !StockFeatureScope.verified()) return MemorySegment.NULL;
			Shape shape = Shape.read(bound.sampler());
			if (shape == null) return MemorySegment.NULL;
			NativeRouter.ScalarPreliminary plan;
			try {
				plan = NativeRouter.bindScalarExclusion(bound, shape.erosion(), shape.depth());
			} catch (RuntimeException | LinkageError unavailable) {
				Rustgen.warnOnce("aquifer exclusion binding unavailable, using Java: " + unavailable);
				return MemorySegment.NULL;
			}
			if (plan == null) return MemorySegment.NULL;
			if (TRACE) BOUND.incrementAndGet();
			if (this.descriptor.address() == 0) {
				this.descriptor = arena.allocate(DESC);
				this.modes = arena.allocate(ValueLayout.JAVA_INT, 16);
				this.values = arena.allocate(ValueLayout.JAVA_FLOAT, 16);
				if (TRACE) this.counts = arena.allocate(ValueLayout.JAVA_LONG, 2);
			}
			int n = plan.modes().length;
			for (int i = 0; i < n; ++i) {
				this.modes.setAtIndex(ValueLayout.JAVA_INT, i, plan.modes()[i]);
				this.values.setAtIndex(ValueLayout.JAVA_FLOAT, i, plan.values()[i]);
			}
			this.descriptor.set(ValueLayout.ADDRESS, 0, plan.program());
			this.descriptor.set(ValueLayout.JAVA_INT, 8, plan.root());
			this.descriptor.set(ValueLayout.JAVA_INT, 12, n);
			this.descriptor.set(ValueLayout.ADDRESS, 16, this.modes);
			this.descriptor.set(ValueLayout.ADDRESS, 24, this.values);
			this.descriptor.set(ValueLayout.JAVA_INT, 32, plan.secondRoot());
			return this.descriptor;
		}

		int fill(MemorySegment input, MemorySegment scalar, MemorySegment top, MemorySegment graph,
				boolean verify, MemorySegment noiseCounts, MemorySegment topCount) throws Throwable {
			int result = (int) FILL.invokeExact(input, scalar, top, graph, verify ? 1 : 0, noiseCounts, topCount, this.counts);
			collect();
			return result;
		}

		MemorySegment counts() { return this.counts; }

		void collect() {
			if (TRACE) {
				EROSION.addAndGet(this.counts.getAtIndex(ValueLayout.JAVA_LONG, 0));
				DEPTH.addAndGet(this.counts.getAtIndex(ValueLayout.JAVA_LONG, 1));
			}
		}
	}
}
