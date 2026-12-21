package com.cheter0410.rustgen;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLongArray;

import com.cheter0410.rustgen.mixin.BeardifierAccess;
import com.cheter0410.rustgen.mixin.DensityBufferAccess;
import net.minecraft.util.Mth;
import net.minecraft.util.context.ContextKey;
import net.minecraft.world.level.levelgen.Beardifier;
import net.minecraft.world.level.levelgen.densityfunction.ContextBoundSampler;
import net.minecraft.world.level.levelgen.densityfunction.DensitySampler;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import net.minecraft.world.level.levelgen.densityfunction.ScopedDensityBuffer;

/**
 * Native evaluation of the block-level part of a density sampler tree (see native/src/blockden.rs): the elementwise
 * ops above the {@code InterpolatedFunction} nodes run fused in Rust; the interpolated nodes' cell volumes (and any
 * subtree the translator does not know) are still sampled by Java, in the same sampler context.
 */
final class BlockDensity {
	static final boolean ENABLED = Boolean.parseBoolean(System.getProperty("rustgen.blockDensity", "true"));
	private static final boolean DIRECT_BEARD = Boolean.getBoolean("rustgen.directBeard");
	private static final AtomicLong DIRECT_BEARD_VERIFIED = new AtomicLong();

	static final int OP_LEAF = 1, OP_ADD = 2, OP_MUL = 3, OP_MIN = 4, OP_MAX = 5, OP_CONST_ADD = 6, OP_CONST_MUL = 7, OP_ABS = 8,
		OP_SQUEEZE = 9, OP_RANGE_CHOICE = 10;
	static final int LEAF_CONST = 0, LEAF_INTERP = 1, LEAF_BUF = 2, LEAF_CTX = 3;
	static final int LEAF_BYTES = 64;

	static final AtomicLong CALLS = new AtomicLong(), VERIFIED = new AtomicLong(), MISMATCHED = new AtomicLong();
	static final AtomicLong BUF_LEAVES = new AtomicLong(), CTX_BUF = new AtomicLong();

	/** A leaf of the program. */
	record Leaf(int kind, DensitySampler sampler, int csXz, int csY, float invXz, float invY, float value, ContextKey<?> key) {
	}

	record Plan(int[] code, float[] consts, Leaf[] leaves) {
	}

	private static final Plan UNSUPPORTED = new Plan(null, null, null);
	private static final Map<DensitySampler, Plan> PLANS = new ConcurrentHashMap<>();

	private BlockDensity() {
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
				throw new IllegalStateException(e);
			}
		});
		try {
			return m.invoke(rec);
		} catch (ReflectiveOperationException e) {
			throw new IllegalStateException(e);
		}
	}

	private static final class Builder {
		final List<Integer> code = new ArrayList<>();
		final List<Float> consts = new ArrayList<>();
		final List<Leaf> leaves = new ArrayList<>();
		int interps;

		int cnst(float v) {
			consts.add(v);
			return consts.size() - 1;
		}

		void leaf(Leaf l) {
			leaves.add(l);
			code.add(OP_LEAF);
			code.add(leaves.size() - 1);
		}

		void walk(DensitySampler s) {
			String n = s.getClass().getName();
			n = n.substring(n.lastIndexOf('.') + 1);
			switch (n) {
				case "BinaryFunction$AddSampler", "BinaryFunction$MinSampler", "BinaryFunction$MaxSampler" -> {
					walk((DensitySampler) comp(s, "left"));
					walk((DensitySampler) comp(s, "right"));
					code.add(n.endsWith("AddSampler") ? OP_ADD : n.endsWith("MinSampler") ? OP_MIN : OP_MAX);
				}
				case "BinaryFunction$ConstAddSampler", "BinaryFunction$ConstMulSampler" -> {
					walk((DensitySampler) comp(s, "left"));
					code.add(n.endsWith("ConstAddSampler") ? OP_CONST_ADD : OP_CONST_MUL);
					code.add(cnst((float) comp(s, "right")));
				}
				case "UnaryFunction$AbsSampler", "UnaryFunction$SqueezeSampler" -> {
					walk((DensitySampler) comp(s, "input"));
					code.add(n.endsWith("AbsSampler") ? OP_ABS : OP_SQUEEZE);
				}
				case "RangeChoiceFunction$Sampler" -> {
					walk((DensitySampler) comp(s, "whenInRange"));
					walk((DensitySampler) comp(s, "input"));
					walk((DensitySampler) comp(s, "whenOutOfRange"));
					rangeChoice(s);
				}
				case "RangeChoiceFunction$ConstSampler" -> {
					leaf(new Leaf(LEAF_CONST, null, 0, 0, 0, 0, (float) comp(s, "whenInRange"), null));
					walk((DensitySampler) comp(s, "input"));
					leaf(new Leaf(LEAF_CONST, null, 0, 0, 0, 0, (float) comp(s, "whenOutOfRange"), null));
					rangeChoice(s);
				}
				case "ConstantFunction$Sampler" -> leaf(new Leaf(LEAF_CONST, null, 0, 0, 0, 0, (float) comp(s, "value"), null));
				case "InterpolatedFunction$Sampler" -> {
					interps++;
					leaf(new Leaf(LEAF_INTERP, (DensitySampler) comp(s, "input"), (int) comp(s, "cellSizeXz"), (int) comp(s, "cellSizeY"),
						(float) comp(s, "cellSizeXzInv"), (float) comp(s, "cellSizeYInv"), 0, null));
				}
				case "ContextBoundSampler" -> {
					ContextBoundSampler c = (ContextBoundSampler) s;
					leaf(new Leaf(LEAF_CTX, c.fallbackSampler(), 0, 0, 0, 0, 0, c.key()));
				}
				default -> leaf(new Leaf(LEAF_BUF, s, 0, 0, 0, 0, 0, null));
			}
		}

		private void rangeChoice(DensitySampler s) {
			code.add(OP_RANGE_CHOICE);
			code.add(cnst((float) comp(s, "minInclusive")));
			code.add(cnst((float) comp(s, "maxExclusive")));
		}
	}

	static Plan plan(DensitySampler root) {
		Plan p = PLANS.computeIfAbsent(root, r -> {
			try {
				Builder b = new Builder();
				b.walk(r);
				if (b.interps == 0) {
					return UNSUPPORTED;
				}
				float[] consts = new float[b.consts.size()];
				for (int i = 0; i < consts.length; i++) {
					consts[i] = b.consts.get(i);
				}
				Rustgen.LOGGER.info("[rustgen] block density plan: {} ops, {} leaves ({} interpolated)", b.code.size(), b.leaves.size(), b.interps);
				return new Plan(b.code.stream().mapToInt(Integer::intValue).toArray(), consts, b.leaves.toArray(Leaf[]::new));
			} catch (RuntimeException e) {
				Rustgen.LOGGER.warn("[rustgen] block density translation failed", e);
				return UNSUPPORTED;
			}
		});
		return p == UNSUPPORTED ? null : p;
	}

	// ---- evaluation -----------------------------------------------------------------------------------------------

	private static final int MAX_RETAINED_LEAVES = 64;
	private static final boolean ROUTE_TRACE = Boolean.getBoolean("rustgen.blockDensityRouteTrace");
	// Attempts, retained leases, reused index arrays, reused paired arrays, reused
	// cell geometry, successes, nested temporary leases, and over-cap routes.
	static final AtomicLongArray ROUTE_WITNESS = ROUTE_TRACE ? new AtomicLongArray(8) : null;

	private static void routeCount(int lane) {
		if (ROUTE_TRACE) ROUTE_WITNESS.incrementAndGet(lane);
	}

	static final class RouteWorkspace implements AutoCloseable {
		private static final int[] NO_INDICES = new int[0];
		private static final DensitySampler[] NO_SAMPLERS = new DensitySampler[0];
		private static final MemorySegment[] NO_OUTPUTS = new MemorySegment[0];
		int[] indices = NO_INDICES;
		DensitySampler[] samplers = NO_SAMPLERS;
		MemorySegment[] outputs = NO_OUTPUTS;
		private boolean busy;

		RouteWorkspace take(int leaves) {
			boolean reusable = !this.busy && leaves <= MAX_RETAINED_LEAVES;
			RouteWorkspace lease = reusable ? this : new RouteWorkspace();
			if (lease.indices.length < leaves) lease.indices = new int[leaves];
			else routeCount(2);
			lease.busy = true;
			routeCount(0);
			if (reusable) routeCount(1);
			else if (leaves > MAX_RETAINED_LEAVES) routeCount(7);
			else routeCount(6);
			return lease;
		}

		void prepare(int count) {
			// NativeRouter consumes exact-length arrays in their original leaf order.
			if (this.samplers.length == count && this.outputs.length == count) {
				routeCount(3);
				return;
			}
			this.samplers = new DensitySampler[count];
			this.outputs = new MemorySegment[count];
		}

		@Override
		public void close() {
			// No world sampler or borrowed FFM address is retained across calls.
			Arrays.fill(this.samplers, null);
			Arrays.fill(this.outputs, null);
			this.busy = false;
		}
	}

	// Takes, takes reusing all four arrays, returns, nested, oversize, routed geometry reuse, and Java geometry builds.
	static final AtomicLongArray LEAF_WITNESS = ROUTE_TRACE ? new AtomicLongArray(7) : null;

	private static void leafCount(int lane) {
		if (ROUTE_TRACE) LEAF_WITNESS.incrementAndGet(lane);
	}

	/** Java-only metadata. Never stores a native address or extends native scratch lifetimes. */
	static final class LeafWorkspace implements AutoCloseable {
		DensitySampler[] pending;
		DensityVolume[] cellVolumes;
		int[] kinds;
		float[] values;
		private int used;
		private boolean busy;

		LeafWorkspace take(int count) {
			boolean reusable = !this.busy && count <= MAX_RETAINED_LEAVES;
			LeafWorkspace lease = reusable ? this : new LeafWorkspace();
			if (lease.pending == null || lease.pending.length < count) {
				// Publish the new capacity as a unit, even if allocating one array fails.
				DensitySampler[] pending = new DensitySampler[count];
				DensityVolume[] volumes = new DensityVolume[count];
				int[] kinds = new int[count];
				float[] values = new float[count];
				lease.pending = pending;
				lease.cellVolumes = volumes;
				lease.kinds = kinds;
				lease.values = values;
			} else {
				// Non-constant leaves used fresh +0.0F bits in the FFM record.
				Arrays.fill(lease.values, 0, count, 0.0F);
				leafCount(1);
			}
			lease.used = count;
			lease.busy = true;
			leafCount(0);
			if (!reusable) leafCount(count > MAX_RETAINED_LEAVES ? 4 : 3);
			return lease;
		}

		@Override
		public void close() {
			// Both reference arrays are scratch; never retain a sampler Context or geometry.
			Arrays.fill(this.pending, 0, this.used, null);
			Arrays.fill(this.cellVolumes, 0, this.used, null);
			this.used = 0;
			this.busy = false;
			leafCount(2);
		}
	}

	/** Per-thread native scratch. */
	static final class Scratch {
		MemorySegment code = MemorySegment.NULL, consts = MemorySegment.NULL, leaves = MemorySegment.NULL, floats = MemorySegment.NULL;
		Plan uploaded;
		final RouteWorkspace routeWorkspace = new RouteWorkspace();
		final LeafWorkspace leafWorkspace = new LeafWorkspace();

		MemorySegment floats(long n) {
			if (floats.byteSize() < n * 4) {
				floats = Arena.global().allocate(Math.max(n * 4, floats.byteSize() * 2), 16);
			}
			return floats;
		}
	}

	private static final ThreadLocal<Scratch> SCRATCH = ThreadLocal.withInitial(Scratch::new);

	/**
	 * Samples {@code root} over {@code volume} (step 1) into {@code dst} (float layout of DensityVolume). Returns
	 * false if not supported (nothing written, no sampling side effects).
	 */
	static boolean sample(DensitySampler root, SamplerContext context, DensityVolume volume, MemorySegment dst) throws Throwable {
		if (!ENABLED || volume.stepBlockX() != 1 || volume.stepBlockY() != 1 || volume.stepBlockZ() != 1) {
			return false;
		}
		Plan plan = plan(root);
		if (plan == null) {
			return false;
		}
		Scratch sc = SCRATCH.get();
		if (sc.uploaded != plan) {
			sc.code = Arena.global().allocate(ValueLayout.JAVA_INT, plan.code.length);
			MemorySegment.copy(plan.code, 0, sc.code, ValueLayout.JAVA_INT, 0, plan.code.length);
			sc.consts = Arena.global().allocate(ValueLayout.JAVA_FLOAT, Math.max(1, plan.consts.length));
			MemorySegment.copy(plan.consts, 0, sc.consts, ValueLayout.JAVA_FLOAT, 0, plan.consts.length);
			sc.leaves = Arena.global().allocate((long) LEAF_BYTES * plan.leaves.length, 16);
			sc.uploaded = plan;
		}
		try (LeafWorkspace work = sc.leafWorkspace.take(plan.leaves.length)) {
			return sampleLeaves(context, volume, dst, plan, sc, work);
		}
	}

	private static boolean sampleLeaves(SamplerContext context, DensityVolume volume, MemorySegment dst,
			Plan plan, Scratch sc, LeafWorkspace work) throws Throwable {
		// Native router buffers can be consumed in place. Only Java leaves
		// need space in sc.floats. Determine that size before taking slices.
		Leaf[] leaves = plan.leaves;
		DensitySampler[] pending = work.pending;
		DensityVolume[] cellVolumes = work.cellVolumes;
		int[] kinds = work.kinds; // All active kinds are written before any are read.
		float[] values = work.values;
		long total = 0;
		MemorySegment[] routed = NativeRouter.ENABLED ? route(plan, context, volume, sc.routeWorkspace, cellVolumes) : null;
		for (int i = 0; i < leaves.length; i++) {
			Leaf l = leaves[i];
			int kind = l.kind;
			DensitySampler sampler = l.sampler;
			if (kind == LEAF_CTX) {
				@SuppressWarnings("unchecked")
				DensitySampler resolved = context.getFieldOrDefault((ContextKey<DensitySampler>) l.key, l.sampler);
				if (resolved.getClass().getName().endsWith("ConstantFunction$Sampler")) {
					kind = LEAF_CONST;
					values[i] = (float) comp(resolved, "value");
				} else if (resolved instanceof Beardifier b && (((BeardifierAccess) b).wg$affectedBox() == null
					|| !volume.intersects(((BeardifierAccess) b).wg$affectedBox()))) {
					// Beardifier.sampleVolume fills 0 outside its affected box
					kind = LEAF_CONST;
					values[i] = 0.0F;
				} else {
					kind = LEAF_BUF;
					sampler = resolved;
					CTX_BUF.incrementAndGet();
				}
			} else if (kind == LEAF_CONST) {
				values[i] = l.value;
			}
			DensityVolume cv = kind == LEAF_INTERP ? cellVolumes[i] : null; // Populated only for a positively routed, non-passthrough leaf.
			if (kind == LEAF_INTERP && cv == null && interpPassesThrough(volume, l.csXz, l.csY)) {
				// InterpolatedFunction.Sampler would hand the volume straight to its input
				kind = LEAF_BUF;
			}
			kinds[i] = kind;
			if (kind == LEAF_INTERP) {
				if (cv == null) {
					cv = cellVolume(volume, l.csXz, l.csY);
					cellVolumes[i] = cv;
					leafCount(6);
				} else {
					leafCount(5);
				}
				if (routed == null || routed[i] == null) {
					pending[i] = sampler;
					total += (cv.size() + 3L) & ~3L;
				}
			} else if (kind == LEAF_BUF) {
				BUF_LEAVES.incrementAndGet();
				pending[i] = sampler;
				total += (volume.size() + 3L) & ~3L;
			}
		}
		long offset = 0;
		MemorySegment floats = sc.floats(Math.max(1, total));
		MemorySegment ls = sc.leaves;
		for (int i = 0; i < leaves.length; i++) {
			long o = (long) i * LEAF_BYTES;
			ls.set(ValueLayout.JAVA_INT, o, kinds[i]);
			ls.set(ValueLayout.JAVA_FLOAT, o + 56, values[i]);
			DensityVolume cv = cellVolumes[i];
			MemorySegment ptr = MemorySegment.NULL;
			if (pending[i] != null) {
				DensityVolume sampleVolume = cv == null ? volume : cv;
				int size = sampleVolume.size();
				ptr = floats.asSlice(offset * 4, size * 4L);
				// Give the native structure pass this leaf's own slice, not a shared
				// output buffer: all leaf pointers must stay valid until BLOCK_DENSITY.
				boolean direct = DIRECT_BEARD && cv == null && pending[i].getClass() == Beardifier.class
					&& pending[i] instanceof NativeBeard.Direct beard && beard.wg$beardDirect(volume, ptr);
				if (direct) {
					if (BeardStats.VERIFY) DIRECT_BEARD_VERIFIED.incrementAndGet();
				} else {
					try (ScopedDensityBuffer buf = context.acquireBuffer(sampleVolume)) {
						pending[i].sampleVolume(context, buf, sampleVolume);
						MemorySegment.copy(((DensityBufferAccess) buf).wg$values(), 0, ptr, ValueLayout.JAVA_FLOAT, 0, size);
					}
				}
				offset += (size + 3L) & ~3L;
			} else if (cv != null) {
				ptr = routed[i];
			}
			ls.set(ValueLayout.ADDRESS, o + 8, ptr);
			if (cv != null) {
				ls.set(ValueLayout.JAVA_INT, o + 16, cv.sizeX());
				ls.set(ValueLayout.JAVA_INT, o + 20, cv.sizeY());
				ls.set(ValueLayout.JAVA_INT, o + 24, cv.sizeZ());
				ls.set(ValueLayout.JAVA_INT, o + 28, cv.minBlockX());
				ls.set(ValueLayout.JAVA_INT, o + 32, cv.minBlockY());
				ls.set(ValueLayout.JAVA_INT, o + 36, cv.minBlockZ());
				ls.set(ValueLayout.JAVA_INT, o + 40, leaves[i].csXz);
				ls.set(ValueLayout.JAVA_INT, o + 44, leaves[i].csY);
				ls.set(ValueLayout.JAVA_FLOAT, o + 48, leaves[i].invXz);
				ls.set(ValueLayout.JAVA_FLOAT, o + 52, leaves[i].invY);
			}
		}
		int rc = (int) Native.BLOCK_DENSITY.invokeExact(sc.code, plan.code.length, sc.consts, plan.consts.length, ls, leaves.length,
			volume.sizeX(), volume.sizeY(), volume.sizeZ(), volume.minBlockX(), volume.minBlockY(), volume.minBlockZ(), dst);
		if (rc != 0) {
			throw new IllegalStateException("wg_block_density failed: " + rc);
		}
		CALLS.incrementAndGet();
		return true;
	}

	private static final Map<Plan, NativeRouter.Prog> ROUTERS = new ConcurrentHashMap<>();

	/**
	 * The cell volumes of the plan's interpolated leaves, sampled by the native router in one call (shared caches);
	 * null where Java has to sample. Verify mode: also samples with Java, compares and returns Java's values.
	 */
	private static MemorySegment[] route(Plan plan, SamplerContext context, DensityVolume volume, RouteWorkspace preferred,
			DensityVolume[] cellVolumes) throws Throwable {
		Leaf[] leaves = plan.leaves;
		try (RouteWorkspace route = preferred.take(leaves.length)) {
			DensityVolume cv = null;
			int firstCsXz = 0, firstCsY = 0, count = 0;
			for (int i = 0; i < leaves.length; i++) {
				Leaf l = leaves[i];
				if (l.kind != LEAF_INTERP || interpPassesThrough(volume, l.csXz, l.csY)) {
					continue;
				}
				if (cv == null) {
					cv = cellVolume(volume, l.csXz, l.csY);
					firstCsXz = l.csXz;
					firstCsY = l.csY;
				} else if (l.csXz == firstCsXz && l.csY == firstCsY) {
					routeCount(4); // Same inputs to the pure cellVolume calculation.
				} else if (!cv.equals(cellVolume(volume, l.csXz, l.csY))) {
					return null;
				}
				route.indices[count++] = i;
			}
			if (count == 0) {
				return null;
			}
			route.prepare(count);
			DensitySampler[] samplers = route.samplers;
			MemorySegment[] out = route.outputs;
			for (int k = 0; k < count; k++) {
				samplers[k] = leaves[route.indices[k]].sampler;
			}
			NativeRouter.Prog prog = ROUTERS.computeIfAbsent(plan, p -> NativeRouter.translate(samplers));
			if (!NativeRouter.usable(prog) || !NativeRouter.sample(prog, samplers, context, cv, out)) {
				return null;
			}
			if (NativeRouter.VERIFY) {
				long t0 = System.nanoTime();
				for (int k = 0; k < count; k++) {
					try (ScopedDensityBuffer buf = context.acquireBuffer(cv)) {
						samplers[k].sampleVolume(context, buf, cv);
						float[] jv = ((DensityBufferAccess) buf).wg$values();
						NativeRouter.compare(out[k], jv, cv, "leaf " + route.indices[k]);
						MemorySegment.copy(jv, 0, out[k], ValueLayout.JAVA_FLOAT, 0, cv.size());
					}
				}
				NativeRouter.JAVA_NS.addAndGet(System.nanoTime() - t0);
			}
			// Publish an already-validated volume only alongside this leaf's actual
			// native slice, never on a mixed-geometry, disabled, or failed route.
			MemorySegment[] byLeaf = new MemorySegment[leaves.length];
			for (int k = 0; k < count; k++) {
				int leaf = route.indices[k];
				byLeaf[leaf] = out[k];
				if (out[k] != null) cellVolumes[leaf] = cv;
			}
			routeCount(5);
			return byLeaf;
		}
	}

	/** The first branch of {@code InterpolatedFunction.Sampler.sampleVolume}. */
	private static boolean interpPassesThrough(DensityVolume v, int csXz, int csY) {
		return (v.stepBlockX() == csXz || v.sizeX() == 1) && (v.stepBlockY() == csY || v.sizeY() == 1) && (v.stepBlockZ() == csXz || v.sizeZ() == 1)
			&& Math.floorMod(v.minBlockX(), csXz) == 0 && Math.floorMod(v.minBlockY(), csY) == 0 && Math.floorMod(v.minBlockZ(), csXz) == 0;
	}

	/** The cell volume {@code InterpolatedFunction.Sampler.sampleWithBlockStep} samples its input on. */
	static DensityVolume cellVolume(DensityVolume volume, int csXz, int csY) {
		int minCellX = Mth.floorDiv(volume.minBlockX(), csXz);
		int minCellY = Mth.floorDiv(volume.minBlockY(), csY);
		int minCellZ = Mth.floorDiv(volume.minBlockZ(), csXz);
		int maxCellX = Mth.floorDiv(volume.maxBlockX(), csXz);
		int maxCellY = Mth.floorDiv(volume.maxBlockY(), csY);
		int maxCellZ = Mth.floorDiv(volume.maxBlockZ(), csXz);
		int cellCountX = maxCellX - minCellX + 1;
		int cellCountY = maxCellY - minCellY + 1;
		int cellCountZ = maxCellZ - minCellZ + 1;
		return new DensityVolume(
			Math.floorMod(volume.maxBlockX(), csXz) == 0 ? cellCountX : cellCountX + 1,
			Math.floorMod(volume.maxBlockY(), csY) == 0 ? cellCountY : cellCountY + 1,
			Math.floorMod(volume.maxBlockZ(), csXz) == 0 ? cellCountZ : cellCountZ + 1,
			minCellX * csXz, minCellY * csY, minCellZ * csXz, csXz, csY, csXz);
	}

	static String report() {
		return String.format("block density: %d native, %d buffer leaves (%d from context), verify %d, %d mismatched", CALLS.get(), BUF_LEAVES.get(),
			CTX_BUF.get(), VERIFIED.get(), MISMATCHED.get())
			+ (DIRECT_BEARD && BeardStats.VERIFY ? ", direct beard checked " + DIRECT_BEARD_VERIFIED.get() : "");
	}
}
