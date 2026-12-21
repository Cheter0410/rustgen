package com.cheter0410.rustgen;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

import net.minecraft.util.CubicSpline;
import net.minecraft.util.context.ContextKey;
import net.minecraft.world.level.levelgen.blending.Blender;
import net.minecraft.world.level.levelgen.densityfunction.ContextBoundSampler;
import net.minecraft.world.level.levelgen.densityfunction.DensityBuffer;
import net.minecraft.world.level.levelgen.densityfunction.DensitySampler;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import net.minecraft.world.level.levelgen.synth.NoiseStack;

/**
 * Native density router (see native/src/router.rs): a density sampler graph is translated once into a flat node
 * program and evaluated in Rust with each sampler's exact {@code sampleVolume} float semantics. Used for the cell
 * volumes of the {@code InterpolatedFunction} inputs, which is where the noise work of the overworld router is.
 */
public final class NativeRouter {
	/** {@code rustgen.router}: true (default), false, or verify (native and Java, bitwise compare, Java result used). */
	static final String MODE = System.getProperty("rustgen.router", "true");
	static final boolean ENABLED = Native.AVAILABLE && !"false".equals(MODE);
	static final boolean VERIFY = "verify".equals(MODE);
	// Scope this option to newly ported types. Existing graphs keep their
	// previous Java/native selection and Euclidean distance remains native.
	private static final boolean EXTENDED_MATH = Boolean.getBoolean("rustgen.routerMath");
	private static final boolean BLEND = StockFeatureScope.enabled("rustgen.routerBlend");

	static final AtomicLong CALLS = new AtomicLong(), POINTS = new AtomicLong(), FALLBACK = new AtomicLong();
	private static final AtomicLong BLEND_DENSITY = new AtomicLong(), BLEND_GRID = new AtomicLong(), BLEND_FALLBACK = new AtomicLong();
	static final AtomicLong VERIFIED = new AtomicLong(), MISMATCHED = new AtomicLong(), NATIVE_NS = new AtomicLong(), JAVA_NS = new AtomicLong();

	static final int OP_CONST = 0, OP_NOISE = 1, OP_NOISE_SXZ = 2, OP_NOISE_SXYZ = 3, OP_GRAD_CLAMP = 4, OP_GRAD_REPEAT = 5,
		OP_GRAD_MIRROR = 6, OP_SHIFT_B = 7, OP_ADD = 10, OP_SUB = 11, OP_MUL = 12, OP_DIV = 13, OP_MIN = 14, OP_MAX = 15,
		OP_CONST_ADD = 16, OP_CONST_MUL = 17, OP_CONST_MIN = 18, OP_CONST_MAX = 19, OP_CONST_SUB = 20, OP_CONST_DIV = 21,
		OP_ABS = 30, OP_SQUARE = 31, OP_CUBE = 32, OP_SQRT = 33, OP_LEAKY = 34, OP_RECIP = 35, OP_NEG = 36, OP_SQUEEZE = 37,
		OP_SIGN = 39, OP_CLAMP = 40, OP_RANGE = 41, OP_RANGE_CONST = 42, OP_LERP = 43, OP_LERP_CF = 44, OP_LERP_CS = 45,
		OP_ISEL1 = 46, OP_ISEL = 47, OP_SLICE_X = 50, OP_SLICE_Y = 51, OP_SLICE_Z = 52, OP_SLICE_XZ = 53, OP_CACHE = 60,
		OP_INTERP = 61, OP_PASS = 62, OP_CTX = 63, OP_SPLINE = 64, OP_END_ISLANDS = 65, OP_DISTANCE = 66,
		OP_DISTANCE_SQUARED = 67, OP_DISTANCE_MANHATTAN = 68, OP_DISTANCE_CHEBYSHEV = 69,
		OP_FLOOR = 70, OP_ROUND = 71, OP_CEIL = 72, OP_TRUNCATE = 73;

	/** A translated program: native handle, root node per translated sampler, context slots. */
	record Prog(MemorySegment handle, Map<DensitySampler, Integer> roots, ContextBoundSampler[] slots, boolean hasBlend) {
	}

	private static final Prog UNSUPPORTED = new Prog(MemorySegment.NULL, Map.of(), new ContextBoundSampler[0], false);
	private static final Set<String> WARNED = ConcurrentHashMap.newKeySet();

	// This opcode is never emitted for block-density or vein programs.
	private static final int OP_FIND_TOP = 74;
	private static final int OP_BLEND_DENSITY = 75;
	private static final int ERR_CONTEXT_MISS = -3;
	private static final String PRELIMINARY_MODE = System.getProperty("rustgen.routerPreliminary", StockFeatureScope.defaultsActive() ? "native" : "false");
	static final boolean VERIFY_PRELIMINARY = "verify".equals(PRELIMINARY_MODE);
	static final boolean USE_PRELIMINARY = VERIFY_PRELIMINARY || "native".equals(PRELIMINARY_MODE);

	private NativeRouter() {
	}

	// ---- translation ----------------------------------------------------------------------------------------------

	private static final Map<String, Method> ACCESSORS = new ConcurrentHashMap<>();

	private static Object comp(Object rec, String name) {
		Method m = ACCESSORS.computeIfAbsent(rec.getClass().getName() + "#" + name, k -> {
			try {
				Method acc = rec.getClass().getDeclaredMethod(name);
				acc.setAccessible(true);
				return acc;
			} catch (ReflectiveOperationException e) {
				throw new Unsupported(rec.getClass().getName() + "#" + name);
			}
		});
		try {
			return m.invoke(rec);
		} catch (ReflectiveOperationException e) {
			throw new IllegalStateException(e);
		}
	}

	/** The value of the first declared field of {@code o} whose value is an instance of {@code type}. */
	private static <T> T fieldOfType(Object o, Class<T> type) {
		for (Class<?> c = o.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
			for (Field f : c.getDeclaredFields()) {
				if (java.lang.reflect.Modifier.isStatic(f.getModifiers())) {
					continue;
				}
				try {
					f.setAccessible(true);
					Object v = f.get(o);
					if (type.isInstance(v)) {
						return type.cast(v);
					}
				} catch (ReflectiveOperationException | RuntimeException e) {
					// not accessible: skip
				}
			}
		}
		return null;
	}

	private static Float floatField(Object o) {
		for (Field f : o.getClass().getDeclaredFields()) {
			if (f.getType() == float.class && !java.lang.reflect.Modifier.isStatic(f.getModifiers())) {
				try {
					f.setAccessible(true);
					return f.getFloat(o);
				} catch (ReflectiveOperationException e) {
					return null;
				}
			}
		}
		return null;
	}

	static final class Unsupported extends RuntimeException {
		Unsupported(String what) {
			super(what, null, false, false);
		}
	}

	private static final class Builder {
		final List<int[]> nodes = new ArrayList<>();
		final List<Float> f32 = new ArrayList<>();
		final List<Double> f64 = new ArrayList<>();
		final List<Long> stacks = new ArrayList<>();
		final List<Integer> ints = new ArrayList<>();
		final Map<Object, Integer> ids = new IdentityHashMap<>();
		final List<ContextBoundSampler> slots = new ArrayList<>();
		boolean hasBlend;
		boolean allowTop;
		boolean scalarBounds;
		boolean hasTop;

		int f(float v) {
			f32.add(v);
			return f32.size() - 1;
		}

		int d(double v) {
			f64.add(v);
			return f64.size() - 1;
		}

		int stack(Object noise) {
			if (!(noise instanceof NoiseStack ns)) {
				throw new Unsupported("noise " + noise.getClass().getName());
			}
			MemorySegment h = NativeNoise.handle(ns);
			if (h.address() == 0) {
				throw new Unsupported("noise stack layers");
			}
			int i = stacks.indexOf(h.address());
			if (i < 0) {
				stacks.add(h.address());
				i = stacks.size() - 1;
			}
			return i;
		}

		int node(int op, int c0, int c1, int c2, int p0, int p1, int p2, int p3) {
			nodes.add(new int[] {op, c0, c1, c2, p0, p1, p2, p3});
			return nodes.size() - 1;
		}

		int walk(Object s) {
			Integer id = ids.get(s);
			if (id != null) {
				return id;
			}
			int n = translate(s);
			ids.put(s, n);
			return n;
		}

		private int w(Object s, String c) {
			return walk(comp(s, c));
		}

		private float fl(Object s, String c) {
			return (float) comp(s, c);
		}

		private int in(Object s, String c) {
			return (int) comp(s, c);
		}

		private int translate(Object s) {
			String n = s.getClass().getName();
			n = n.substring(n.lastIndexOf('.') + 1);
			switch (n) {
				case "DistanceToPointFunction$Sampler": {
					// Distinct opcodes prevent older libraries from treating new metrics as Euclidean.
					int op = switch (((Enum<?>) comp(s, "metric")).name()) {
						case "EUCLIDEAN" -> OP_DISTANCE;
						case "EUCLIDEAN_SQUARED" -> OP_DISTANCE_SQUARED;
						case "MANHATTAN" -> OP_DISTANCE_MANHATTAN;
						case "CHEBYSHEV" -> OP_DISTANCE_CHEBYSHEV;
						default -> throw new Unsupported("distance metric");
					};
					if (op != OP_DISTANCE && !EXTENDED_MATH) throw new Unsupported("distance metric");
					return node(op, -1, -1, -1, in(s, "x"), in(s, "y"), in(s, "z"), 0);
				}
				case "RoundFunction$IntegerMultipleSampler", "RoundFunction$Sampler": {
					if (!EXTENDED_MATH) throw new Unsupported(n);
					int op = switch (((Enum<?>) comp(s, "type")).name()) {
						case "FLOOR" -> OP_FLOOR;
						case "ROUND" -> OP_ROUND;
						case "CEIL" -> OP_CEIL;
						case "TRUNCATE" -> OP_TRUNCATE;
						default -> throw new Unsupported("round type");
					};
					int input = w(s, "input");
					int multiple = n.equals("RoundFunction$Sampler") ? w(s, "multiple") : -1;
					return node(op, input, multiple, -1, 0, 0, 0, 0);
				}
				case "EndIslandFunction$Sampler": {
					// EndIslandFunction constructs SimplexNoise with discarded offsets.
					byte[] perms = fieldOfType(comp(s, "islandNoise"), byte[].class);
					if (perms == null || perms.length != 256) throw new Unsupported("island permutation");
					int base = ints.size();
					for (byte value : perms) ints.add(value & 255);
					return node(OP_END_ISLANDS, -1, -1, -1, base, 0, 0, 0);
				}
				case "ConstantFunction$Sampler":
					return node(OP_CONST, -1, -1, -1, f(fl(s, "value")), 0, 0, 0);
				case "NoiseFunction$Sampler":
					return node(OP_NOISE, -1, -1, -1, stack(comp(s, "noise")), d((double) comp(s, "xzScale")), d((double) comp(s, "yScale")), 0);
				case "NoiseFunction$ShiftedXzSampler": {
					int sx = w(s, "shiftX"), sz = w(s, "shiftZ");
					return node(OP_NOISE_SXZ, sx, -1, sz, stack(comp(s, "noise")), d((double) comp(s, "xzScale")), d((double) comp(s, "yScale")), 0);
				}
				case "NoiseFunction$ShiftedXyzSampler": {
					int sx = w(s, "shiftX"), sy = w(s, "shiftY"), sz = w(s, "shiftZ");
					return node(OP_NOISE_SXYZ, sx, sy, sz, stack(comp(s, "noise")), d((double) comp(s, "xzScale")), d((double) comp(s, "yScale")), 0);
				}
				case "ShiftNoiseFunction$ShiftB$1": {
					Object noise = fieldOfType(s, NoiseStack.class);
					if (noise == null) {
						throw new Unsupported("shift_b noise");
					}
					return node(OP_SHIFT_B, -1, -1, -1, stack(noise), 0, 0, 0);
				}
				case "GradientFunction$ClampedSampler": {
					int fv = f(fl(s, "fromValue"));
					f(fl(s, "coordinateFactor"));
					return node(OP_GRAD_CLAMP, fv, -1, -1, ((Enum<?>) comp(s, "axis")).ordinal(), in(s, "fromCoordinate"), in(s, "minCoordinate"),
						in(s, "maxCoordinate"));
				}
				case "GradientFunction$RepeatSampler", "GradientFunction$MirroredRepeatSampler": {
					int fv = f(fl(s, "fromValue"));
					f(fl(s, "coordinateFactor"));
					return node(n.endsWith("$RepeatSampler") ? OP_GRAD_REPEAT : OP_GRAD_MIRROR, fv, -1, -1, ((Enum<?>) comp(s, "axis")).ordinal(),
						in(s, "fromCoordinate"), in(s, "coordinateRange"), 0);
				}
				case "BinaryFunction$AddSampler", "BinaryFunction$SubSampler", "BinaryFunction$MulSampler", "BinaryFunction$DivSampler",
					"BinaryFunction$MinSampler", "BinaryFunction$MaxSampler": {
					int op = switch (n) {
						case "BinaryFunction$AddSampler" -> OP_ADD;
						case "BinaryFunction$SubSampler" -> OP_SUB;
						case "BinaryFunction$MulSampler" -> OP_MUL;
						case "BinaryFunction$DivSampler" -> OP_DIV;
						case "BinaryFunction$MinSampler" -> OP_MIN;
						default -> OP_MAX;
					};
					int l = w(s, "left"), r = w(s, "right");
					// The volume evaluator ignores these words; the scalar plan needs the original lazy bound.
					if (scalarBounds && (op == OP_MIN || op == OP_MAX)) {
						return node(op, l, r, -1, f(fl(s, op == OP_MIN ? "rightMinValue" : "rightMaxValue")), 0, 0, 1);
					}
					return node(op, l, r, -1, 0, 0, 0, 0);
				}
				case "BinaryFunction$ConstAddSampler", "BinaryFunction$ConstMulSampler", "BinaryFunction$ConstMinSampler",
					"BinaryFunction$ConstMaxSampler": {
					int op = switch (n) {
						case "BinaryFunction$ConstAddSampler" -> OP_CONST_ADD;
						case "BinaryFunction$ConstMulSampler" -> OP_CONST_MUL;
						case "BinaryFunction$ConstMinSampler" -> OP_CONST_MIN;
						default -> OP_CONST_MAX;
					};
					return node(op, w(s, "left"), -1, -1, f(fl(s, "right")), 0, 0, 0);
				}
				case "BinaryFunction$ConstSubSampler", "BinaryFunction$ConstDivSampler":
					return node(n.endsWith("ConstSubSampler") ? OP_CONST_SUB : OP_CONST_DIV, w(s, "right"), -1, -1, f(fl(s, "left")), 0, 0, 0);
				case "UnaryFunction$AbsSampler", "UnaryFunction$SquareSampler", "UnaryFunction$CubeSampler", "UnaryFunction$SqrtSampler",
					"UnaryFunction$ReciprocalSampler", "UnaryFunction$NegateSampler", "UnaryFunction$SqueezeSampler", "UnaryFunction$SignSampler": {
					int op = switch (n) {
						case "UnaryFunction$AbsSampler" -> OP_ABS;
						case "UnaryFunction$SquareSampler" -> OP_SQUARE;
						case "UnaryFunction$CubeSampler" -> OP_CUBE;
						case "UnaryFunction$SqrtSampler" -> OP_SQRT;
						case "UnaryFunction$ReciprocalSampler" -> OP_RECIP;
						case "UnaryFunction$NegateSampler" -> OP_NEG;
						case "UnaryFunction$SqueezeSampler" -> OP_SQUEEZE;
						default -> OP_SIGN;
					};
					return node(op, w(s, "input"), -1, -1, -1, -1, 0, 0);
				}
				case "UnaryFunction$LeakyReLUSampler":
					return node(OP_LEAKY, w(s, "input"), -1, -1, f(fl(s, "negativeFactor")), -1, 0, 0);
				case "ClampFunction$Sampler":
					return node(OP_CLAMP, w(s, "input"), -1, -1, f(fl(s, "min")), f(fl(s, "max")), 0, 0);
				case "RangeChoiceFunction$Sampler": {
					int i = w(s, "input"), a = w(s, "whenInRange"), b = w(s, "whenOutOfRange");
					return node(OP_RANGE, i, a, b, f(fl(s, "minInclusive")), f(fl(s, "maxExclusive")), 0, 0);
				}
				case "RangeChoiceFunction$ConstSampler":
					return node(OP_RANGE_CONST, w(s, "input"), -1, -1, f(fl(s, "minInclusive")), f(fl(s, "maxExclusive")), f(fl(s, "whenInRange")),
						f(fl(s, "whenOutOfRange")));
				case "LerpFunction$Sampler": {
					int a = w(s, "alpha"), b = w(s, "first"), c = w(s, "second");
					return node(OP_LERP, a, b, c, 0, 0, 0, 0);
				}
				case "LerpFunction$ConstFirstSampler": {
					int a = w(s, "alpha"), c = w(s, "second");
					return node(OP_LERP_CF, a, -1, c, f(fl(s, "first")), 0, 0, 0);
				}
				case "LerpFunction$ConstSecondSampler": {
					int a = w(s, "alpha"), b = w(s, "first");
					return node(OP_LERP_CS, a, b, -1, f(fl(s, "second")), 0, 0, 0);
				}
				case "IntervalSelectFunction$SingleThresholdSampler": {
					int i = w(s, "input"), a = w(s, "ifBelow"), b = w(s, "ifAbove");
					return node(OP_ISEL1, i, a, b, f(fl(s, "threshold")), 0, 0, 0);
				}
				case "IntervalSelectFunction$Sampler": {
					int i = w(s, "input");
					float[] t = (float[]) comp(s, "thresholds");
					DensitySampler[] ss = (DensitySampler[]) comp(s, "samplers");
					int[] cs = new int[ss.length];
					for (int k = 0; k < ss.length; k++) {
						cs[k] = walk(ss[k]);
					}
					int base = ints.size();
					ints.add(t.length);
					for (float v : t) {
						ints.add(f(v));
					}
					for (int c : cs) {
						ints.add(c);
					}
					return node(OP_ISEL, i, -1, -1, base, 0, 0, 0);
				}
				case "FindTopSurfaceFunction$Sampler":
					if (!allowTop) throw new Unsupported(n);
					hasTop = true;
					return node(OP_FIND_TOP, w(s, "density"), w(s, "upperBound"), -1, in(s, "lowerBound"), in(s, "cellHeight"), 0, 0);
				case "SliceFunction$XSampler":
					return node(OP_SLICE_X, w(s, "input"), -1, -1, in(s, "x"), 0, 0, 0);
				case "SliceFunction$YSampler":
					return node(OP_SLICE_Y, w(s, "input"), -1, -1, in(s, "y"), 0, 0, 0);
				case "SliceFunction$ZSampler":
					return node(OP_SLICE_Z, w(s, "input"), -1, -1, in(s, "z"), 0, 0, 0);
				case "SliceFunction$XzSampler":
					return node(OP_SLICE_XZ, w(s, "input"), -1, -1, in(s, "x"), in(s, "z"), 0, 0);
				case "CachingDensitySampler":
					return node(OP_CACHE, w(s, "input"), -1, -1, in(s, "id"), 0, 0, 0);
				case "InterpolatedFunction$Sampler":
					return node(OP_INTERP, w(s, "input"), -1, -1, in(s, "cellSizeXz"), in(s, "cellSizeY"), f(fl(s, "cellSizeXzInv")),
						f(fl(s, "cellSizeYInv")));
				case "BlendDensityFunction$Sampler":
					hasBlend = true;
					return node(BLEND ? OP_BLEND_DENSITY : OP_PASS, w(s, "input"), -1, -1, 0, 0, 0, 0);
				case "ContextBoundSampler": {
					ContextBoundSampler c = (ContextBoundSampler) s;
					int fb = walk(c.fallbackSampler());
					slots.add(c);
					return node(OP_CTX, fb, -1, -1, slots.size() - 1, 0, 0, 0);
				}
				case "SplineFunction$Sampler":
					return spline(s);
				default:
					throw new Unsupported(n);
			}
		}

		/** CubicSpline.asSampler result: anonymous wrapper of a Multipoint, or BoundedFloatFunction.constant. */
		private int spline(Object s) {
			Object fn = fieldOfType(s, net.minecraft.util.BoundedFloatFunction.class);
			if (fn == null) {
				throw new Unsupported("spline sampler");
			}
			Map<Object, Integer> coordIndex = new IdentityHashMap<>();
			List<Integer> coordNodes = new ArrayList<>();
			int root;
			CubicSpline.Multipoint<?> mp = fieldOfType(fn, CubicSpline.Multipoint.class);
			if (mp != null) {
				root = splineNode(mp, coordIndex, coordNodes);
			} else {
				Float v = floatField(fn);
				if (v == null) {
					throw new Unsupported("spline constant");
				}
				root = ints.size();
				ints.add(0);
				ints.add(f(v));
			}
			int list = ints.size();
			ints.addAll(coordNodes);
			return node(OP_SPLINE, -1, -1, -1, root, coordNodes.size(), list, 0);
		}

		private int splineNode(CubicSpline<?> sp, Map<Object, Integer> coordIndex, List<Integer> coordNodes) {
			if (sp instanceof CubicSpline.Constant<?> c) {
				int at = ints.size();
				ints.add(0);
				ints.add(f(c.value()));
				return at;
			}
			CubicSpline.Multipoint<?> m = (CubicSpline.Multipoint<?>) sp;
			Object coord = m.coordinate();
			// SamplerCoordinate(sampler, index, range): index is the BufferSplineInput slot, i.e. the shared coordinate
			int ci = (int) comp(coord, "index");
			DensitySampler cs = (DensitySampler) comp(coord, "sampler");
			while (coordNodes.size() <= ci) {
				coordNodes.add(-1);
			}
			if (coordNodes.get(ci) == -1) {
				coordNodes.set(ci, walk(cs));
			}
			float[] loc = m.locations();
			float[] der = m.derivatives();
			List<? extends CubicSpline<?>> vals = m.values();
			int[] children = new int[vals.size()];
			for (int k = 0; k < children.length; k++) {
				children[k] = splineNode(vals.get(k), coordIndex, coordNodes);
			}
			int at = ints.size();
			ints.add(1);
			ints.add(ci);
			ints.add(loc.length);
			for (int k = 0; k < loc.length; k++) {
				ints.add(f(loc[k]));
				ints.add(f(der[k]));
				ints.add(children[k]);
			}
			return at;
		}
	}

	/** Translates {@code roots} into one program (shared nodes and caches); UNSUPPORTED if any node is unknown. */
	static Prog translate(DensitySampler[] roots) {
		return translate(roots, false, false);
	}

	private static Prog translate(DensitySampler[] roots, boolean preliminary, boolean scalar) {
		Builder b = new Builder();
		b.allowTop = preliminary;
		b.scalarBounds = scalar;
		Map<DensitySampler, Integer> rootIds = new IdentityHashMap<>();
		try {
			for (DensitySampler r : roots) {
				rootIds.put(r, b.walk(r));
			}
			if (preliminary && !b.hasTop) return UNSUPPORTED;
			if (preliminary && NativeAquiferRawTop.TRACE) {
				int[] ops = b.nodes.stream().mapToInt(v -> v[0]).distinct().sorted().toArray();
				Rustgen.LOGGER.info("[rustgen] aquifer FindTop bound opcodes {}", java.util.Arrays.toString(ops));
			}
		} catch (Unsupported e) {
			if (WARNED.add(e.getMessage())) {
				Rustgen.LOGGER.warn("[rustgen] router: unsupported node {}, using Java", e.getMessage());
			}
			return UNSUPPORTED;
		}
		try (Arena arena = Arena.ofConfined()) {
			int nn = b.nodes.size();
			MemorySegment nodes = arena.allocate(ValueLayout.JAVA_INT, 8L * nn);
			for (int i = 0; i < nn; i++) {
				int[] node = b.nodes.get(i);
				if (node[0] == OP_BLEND_DENSITY) node[4] = b.slots.size();
				MemorySegment.copy(node, 0, nodes, ValueLayout.JAVA_INT, 32L * i, 8);
			}
			MemorySegment f32 = arena.allocate(ValueLayout.JAVA_FLOAT, Math.max(1, b.f32.size()));
			for (int i = 0; i < b.f32.size(); i++) {
				f32.setAtIndex(ValueLayout.JAVA_FLOAT, i, b.f32.get(i));
			}
			MemorySegment f64 = arena.allocate(ValueLayout.JAVA_DOUBLE, Math.max(1, b.f64.size()));
			for (int i = 0; i < b.f64.size(); i++) {
				f64.setAtIndex(ValueLayout.JAVA_DOUBLE, i, b.f64.get(i));
			}
			MemorySegment st = arena.allocate(ValueLayout.JAVA_LONG, Math.max(1, b.stacks.size()));
			for (int i = 0; i < b.stacks.size(); i++) {
				st.setAtIndex(ValueLayout.JAVA_LONG, i, b.stacks.get(i));
			}
			MemorySegment ints = arena.allocate(ValueLayout.JAVA_INT, Math.max(1, b.ints.size()));
			for (int i = 0; i < b.ints.size(); i++) {
				ints.setAtIndex(ValueLayout.JAVA_INT, i, b.ints.get(i));
			}
			MemorySegment h = (MemorySegment) Native.ROUTER_NEW.invokeExact(nodes, nn, f32, b.f32.size(), f64, b.f64.size(), st, b.stacks.size(), ints,
				b.ints.size(), 0);
			if (h.address() == 0) {
				Rustgen.LOGGER.warn("[rustgen] router: native program rejected");
				return UNSUPPORTED;
			}
			Rustgen.LOGGER.info("[rustgen] router program: {} roots, {} nodes, {} noise stacks, {} context slots, {} spline ints", roots.length, nn,
				b.stacks.size(), b.slots.size(), b.ints.size());
			return new Prog(h, rootIds, b.slots.toArray(ContextBoundSampler[]::new), b.hasBlend);
		} catch (Throwable t) {
			Rustgen.LOGGER.error("[rustgen] router: program creation failed", t);
			return UNSUPPORTED;
		}
	}

	// ---- evaluation -----------------------------------------------------------------------------------------------

	private static final class Scratch {
		MemorySegment roots = MemorySegment.NULL, mode = MemorySegment.NULL, vals = MemorySegment.NULL, outs = MemorySegment.NULL,
			data = MemorySegment.NULL;

		MemorySegment data(long floats) {
			if (data.byteSize() < floats * 4) {
				data = Arena.global().allocate(Math.max(floats * 4, data.byteSize() * 2), 32);
			}
			return data;
		}

		static MemorySegment grow(MemorySegment s, long bytes) {
			return s.byteSize() >= bytes ? s : Arena.global().allocate(Math.max(bytes, s.byteSize() * 2), 16);
		}
	}

	private static final ThreadLocal<Scratch> SCRATCH = ThreadLocal.withInitial(Scratch::new);

	static boolean usable(Prog p) {
		return p != UNSUPPORTED && p != null;
	}

	/**
	 * Samples each of {@code samplers} (roots of {@code prog}) over {@code volume} into {@code out[k]} (native slices
	 * valid until the next sample on this thread). Returns false when Java must sample the volume instead; output slices must
	 * not be consumed in that case. No Java sampler or cache was touched.
	 */
	static boolean sample(Prog prog, DensitySampler[] samplers, SamplerContext context, DensityVolume volume, MemorySegment[] out) throws Throwable {
		Scratch sc = SCRATCH.get();
		int nSlots = prog.slots.length;
		Blender blender = prog.hasBlend || (BLEND && nSlots != 0) ? context.getField(Blender.CONTEXT_KEY) : null;
		boolean activeBlend = blender != null && !blender.isEmpty();
		if (prog.hasBlend && activeBlend && !BLEND) return fallback(false);
		sc.mode = Scratch.grow(sc.mode, 4L * Math.max(1, nSlots));
		sc.vals = Scratch.grow(sc.vals, 4L * Math.max(1, nSlots));
		RouterBlendContext inputs = null;
		DensitySampler[] grids = null;
		try {
			for (int i = 0; i < nSlots; i++) {
				ContextBoundSampler c = prog.slots[i];
				@SuppressWarnings("unchecked")
				DensitySampler resolved = context.getFieldOrDefault((ContextKey<DensitySampler>) c.key(), c.fallbackSampler());
				if (resolved == c.fallbackSampler()) {
					sc.mode.setAtIndex(ValueLayout.JAVA_INT, i, 0);
				} else if (resolved.getClass().getName().endsWith("ConstantFunction$Sampler")) {
					sc.mode.setAtIndex(ValueLayout.JAVA_INT, i, 1);
					sc.vals.setAtIndex(ValueLayout.JAVA_FLOAT, i, (float) comp(resolved, "value"));
				} else if (BLEND && activeBlend && (c.key() == Blender.ALPHA_KEY || c.key() == Blender.OFFSET_KEY)) {
					// The ordinary slot prefix must be fully initialized before we append variable-size data.
					if (grids == null) grids = new DensitySampler[nSlots];
					grids[i] = resolved;
					sc.mode.setAtIndex(ValueLayout.JAVA_INT, i, 0);
				} else {
					return fallback(false);
				}
			}
			if ((prog.hasBlend && activeBlend) || grids != null) {
				inputs = new RouterBlendContext(sc.mode, nSlots);
				if (prog.hasBlend && activeBlend) inputs.addDensity(blender);
				if (grids != null) {
					for (int i = 0; i < nSlots; i++) {
						if (grids[i] != null) inputs.addGrid(i, grids[i], prog.slots[i].key() == Blender.ALPHA_KEY, blender);
					}
				}
				sc.mode = Scratch.grow(sc.mode, 4L * inputs.words());
				MemorySegment vals = Scratch.grow(sc.vals, 4L * inputs.words());
				if (vals != sc.vals && nSlots != 0) MemorySegment.copy(sc.vals, 0, vals, 0, 4L * nSlots);
				sc.vals = vals;
				inputs.copyTo(sc.mode);
			}
		} catch (Unsupported e) {
			if (WARNED.add(e.getMessage())) Rustgen.LOGGER.warn("[rustgen] router: unsupported {}, using Java", e.getMessage());
			return fallback(true);
		}
		int nContext = inputs == null ? nSlots : inputs.words();
		int n = samplers.length;
		int size = volume.size();
		long stride = (size + 7) & ~7L;
		MemorySegment data = sc.data(stride * n);
		sc.roots = Scratch.grow(sc.roots, 4L * n);
		sc.outs = Scratch.grow(sc.outs, 8L * n);
		for (int k = 0; k < n; k++) {
			sc.roots.setAtIndex(ValueLayout.JAVA_INT, k, prog.roots.get(samplers[k]));
			out[k] = data.asSlice(stride * 4 * k, (long) size * 4);
			sc.outs.setAtIndex(ValueLayout.ADDRESS, k, out[k]);
		}
		long t0 = VERIFY ? System.nanoTime() : 0;
		int rc = (int) Native.ROUTER_EVAL.invokeExact(prog.handle, sc.roots, n, sc.mode, sc.vals, nContext, volume.sizeX(), volume.sizeY(), volume.sizeZ(),
			volume.minBlockX(), volume.minBlockY(), volume.minBlockZ(), volume.stepBlockX(), volume.stepBlockY(), volume.stepBlockZ(), sc.outs);
		if (rc == ERR_CONTEXT_MISS) return fallback(true);
		if (rc != 0) {
			throw new IllegalStateException("wg_router_eval failed: " + rc);
		}
		if (VERIFY) {
			NATIVE_NS.addAndGet(System.nanoTime() - t0);
		}
		if (inputs != null) {
			if (inputs.density()) BLEND_DENSITY.incrementAndGet();
			if (inputs.hasGrids()) BLEND_GRID.incrementAndGet();
		}
		CALLS.incrementAndGet();
		POINTS.addAndGet((long) size * n);
		return true;
	}

	private static boolean fallback(boolean blend) {
		FALLBACK.incrementAndGet();
		if (blend) BLEND_FALLBACK.incrementAndGet();
		return false;
	}

	/** Verify mode: compares {@code mine} with Java's {@code java} bitwise. */
	static void compare(MemorySegment mine, float[] java, DensityVolume v, String what) {
		VERIFIED.incrementAndGet();
		for (int i = 0; i < v.size(); i++) {
			if (Float.floatToRawIntBits(mine.getAtIndex(ValueLayout.JAVA_FLOAT, i)) != Float.floatToRawIntBits(java[i])) {
				if (MISMATCHED.incrementAndGet() <= 10) {
					Rustgen.LOGGER.warn("[rustgen] router MISMATCH {} at {} of {}: native {} java {}", what, i, v, mine.getAtIndex(ValueLayout.JAVA_FLOAT, i), java[i]);
				}
				return;
			}
		}
	}

	private record Preliminary(Prog prog, DensitySampler[] roots) {}
	private static final Map<DensitySampler, Preliminary> PRELIMINARY = new IdentityHashMap<>();
	static final AtomicLong PRELIM_NATIVE = new AtomicLong(), PRELIM_POINTS = new AtomicLong(), PRELIM_SKIP = new AtomicLong();
	static final AtomicLong PRELIM_OK = new AtomicLong(), PRELIM_DIFF = new AtomicLong();

	private static synchronized Preliminary preliminaryPlan(DensitySampler sampler) {
		Preliminary cached = PRELIMINARY.get(sampler);
		if (cached != null) return cached;
		// Native programs live for the JVM lifetime. Never accumulate one per
		// chunk if a custom world happens to build fresh samplers every time.
		if (PRELIMINARY.size() >= 16) return null;
		DensitySampler[] roots = {sampler};
		Preliminary result = new Preliminary(translate(roots, true, true), roots);
		PRELIMINARY.put(sampler, result);
		return result;
	}

	/** Compact binding for the stock aquifer's exact point sampler; no mode may require a world lookup. */
	record ScalarPreliminary(MemorySegment program, int root, int secondRoot, int[] modes, float[] values) {}

	static ScalarPreliminary bindScalarPreliminary(DensitySampler.Bound bound) {
		if (!scalarContext(bound)) return null;
		Preliminary plan = preliminaryPlan(bound.sampler());
		return plan == null ? null : scalarBinding(bound, plan.prog(), bound.sampler(), null);
	}

	private static final Map<DensitySampler, Prog> EXCLUSION = new IdentityHashMap<>();

	private static synchronized Prog exclusionPlan(DensitySampler sampler, DensitySampler erosion, DensitySampler depth) {
		Prog cached = EXCLUSION.get(sampler);
		if (cached != null) return cached;
		if (EXCLUSION.size() >= 16) return UNSUPPORTED;
		Prog result = translate(new DensitySampler[] { erosion, depth }, false, true);
		EXCLUSION.put(sampler, result);
		return result;
	}

	static ScalarPreliminary bindScalarExclusion(DensitySampler.Bound bound, DensitySampler erosion, DensitySampler depth) {
		if (!scalarContext(bound)) return null;
		return scalarBinding(bound, exclusionPlan(bound.sampler(), erosion, depth), erosion, depth);
	}

	private static boolean scalarContext(DensitySampler.Bound bound) {
		if (!ENABLED || bound.context().getClass() != SamplerContext.class || !StockFeatureScope.verified()) return false;
		var blender = bound.context().getField(Blender.CONTEXT_KEY);
		return blender == null || blender.isEmpty();
	}

	private static ScalarPreliminary scalarBinding(DensitySampler.Bound bound, Prog prog, DensitySampler first, DensitySampler second) {
		if (!usable(prog)) return null;
		if (prog.slots.length > 16) return null;
		int[] mode = new int[prog.slots.length];
		float[] values = new float[mode.length];
		for (int i = 0; i < mode.length; ++i) {
			var slot = prog.slots[i];
			@SuppressWarnings("unchecked")
			DensitySampler resolved = bound.context().getFieldOrDefault((ContextKey<DensitySampler>) slot.key(), slot.fallbackSampler());
			if (resolved == slot.fallbackSampler()) continue;
			if (resolved instanceof net.minecraft.world.level.levelgen.densityfunction.generator.ConstantFunction.Sampler c) {
				mode[i] = 1;
				values[i] = c.value();
			} else {
				return null;
			}
		}
		return new ScalarPreliminary(prog.handle, prog.roots.get(first), second == null ? -1 : prog.roots.get(second), mode, values);
	}

	/** Uses the existing FindTop router plan. Output is borrowed until the next router sample on this thread. */
	static MemorySegment samplePreliminary(DensitySampler.Bound bound, DensityVolume volume) throws Throwable {
		if (!ENABLED || volume.sizeY() != 1 || volume.minBlockY() != 0) return MemorySegment.NULL;
		var blender = bound.context().getField(Blender.CONTEXT_KEY);
		// Retrogen keeps the old Java path until its independent preliminary oracle is proven.
		if (blender != null && !blender.isEmpty()) return MemorySegment.NULL;
		Preliminary plan = preliminaryPlan(bound.sampler());
		if (plan == null || !usable(plan.prog())) return MemorySegment.NULL;
		MemorySegment[] out = new MemorySegment[1];
		return sample(plan.prog(), plan.roots(), bound.context(), volume, out) ? out[0] : MemorySegment.NULL;
	}

	/** Compare only; Verify always uses the Java buffer. */
	static boolean verifyPreliminary(float[] mine, DensityBuffer reference, DensityVolume volume) {
		for (int i = 0; i < volume.size(); i++) {
			int actual = Float.floatToRawIntBits(mine[i]);
			int expected = Float.floatToRawIntBits(reference.get(i));
			if (actual != expected) {
				if (PRELIM_DIFF.incrementAndGet() <= 10) {
					Rustgen.LOGGER.warn("[rustgen] preliminary MISMATCH at {} of {}: native bits {} java bits {}", i, volume,
						Integer.toHexString(actual), Integer.toHexString(expected));
				}
				return false;
			}
		}
		PRELIM_OK.incrementAndGet();
		return true;
	}

	static String report() {
		String s = String.format("router: %d native calls, %d points, %d Java fallbacks", CALLS.get(), POINTS.get(), FALLBACK.get());
		if (BLEND) {
			s += String.format(" | blend: %d density calls, %d grid calls, %d Java fallbacks",
				BLEND_DENSITY.get(), BLEND_GRID.get(), BLEND_FALLBACK.get());
		}
		if (USE_PRELIMINARY) {
			s += String.format(" | preliminary: %d native, %d points, %d exact, %d mismatched, %d skipped",
				PRELIM_NATIVE.get(), PRELIM_POINTS.get(), PRELIM_OK.get(), PRELIM_DIFF.get(), PRELIM_SKIP.get());
		}
		if (VERIFY) {
			s += String.format(" | verify %d, %d mismatched | native %.0f us/call vs java %.0f us/call", VERIFIED.get(), MISMATCHED.get(),
				NATIVE_NS.get() / 1e3 / Math.max(1, CALLS.get()), JAVA_NS.get() / 1e3 / Math.max(1, CALLS.get()));
		}
		return s;
	}
}
