package com.cheter0410.rustgen;

import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.Arrays;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Consumer;
import net.minecraft.core.BlockPos;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.levelgen.VerticalAnchor;
import net.minecraft.world.level.levelgen.heightproviders.ConstantHeight;
import net.minecraft.world.level.levelgen.heightproviders.HeightProvider;
import net.minecraft.world.level.levelgen.heightproviders.TrapezoidHeight;
import net.minecraft.world.level.levelgen.heightproviders.UniformHeight;
import net.minecraft.world.level.levelgen.heightproviders.VeryBiasedToBottomHeight;
import net.minecraft.world.level.levelgen.placement.PlacementContext;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_INT;

/** Stock HeightRangePlacement plans in Rust; the live RandomSource is never replaced or replayed. */
public final class NativeHeightRange {
	private static final boolean ENABLED = Boolean.getBoolean("rustgen.heightRange");
	private static final boolean WITNESS = Boolean.getBoolean("rustgen.heightRangeWitness");
	private static final int CONSTANT = 1, UNIFORM = 2, TRAPEZOID = 3, VERY_BIASED = 4;
	private static final int ABSOLUTE = 1, ABOVE_BOTTOM = 2, BELOW_TOP = 3, RELATIVE_SEA = 4;
	static final LongAdder PLANS = new LongAdder(), FINISHED = new LongAdder(),
		PLANS_VERIFIED = new LongAdder(), FINISHES_VERIFIED = new LongAdder(), MISMATCHES = new LongAdder();
	static final LongAdder BIASED_STEPS = new LongAdder(), BIASED_VERIFIED = new LongAdder();

	private NativeHeightRange() { }

	private record Handles(MethodHandle plan, MethodHandle finish, MethodHandle biased) { }
	private static final class Binding {
		static final Handles SYMBOLS = bind();

		private static Handles bind() {
			try {
				var lib = Native.optionalSymbols();
				if (lib == null) return null;
				var plan = lib.find("wg_height_range_plan_v1");
				var finish = lib.find("wg_height_range_finish_v1");
				if (plan.isEmpty() || finish.isEmpty()) return null;
				var linker = Linker.nativeLinker();
				return new Handles(linker.downcallHandle(plan.orElseThrow(),
					FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT,
						JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT), Linker.Option.critical(true)),
					linker.downcallHandle(finish.orElseThrow(),
						FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT), Linker.Option.critical(false)),
					bindBiased(lib, linker));
			} catch (Exception | LinkageError failure) {
				Rustgen.warnOnce("native height range ABI unavailable: " + failure);
				return null;
			}
		}
		private static MethodHandle bindBiased(java.lang.foreign.SymbolLookup lib, Linker linker) {
			try {
				return lib.find("wg_height_range_biased_step_v1").map(symbol -> linker.downcallHandle(symbol,
					FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT), Linker.Option.critical(true))).orElse(null);
			} catch (RuntimeException | LinkageError failure) {
				Rustgen.warnOnce("native biased height step unavailable: " + failure);
				return null;
			}
		}

	}

	private static final class Fields {
		static final VarHandle UNIFORM_MIN = get(UniformHeight.class, "minInclusive", VerticalAnchor.class);
		static final VarHandle UNIFORM_MAX = get(UniformHeight.class, "maxInclusive", VerticalAnchor.class);
		static final VarHandle TRAPEZOID_MIN = get(TrapezoidHeight.class, "minInclusive", VerticalAnchor.class);
		static final VarHandle TRAPEZOID_MAX = get(TrapezoidHeight.class, "maxInclusive", VerticalAnchor.class);
		static final VarHandle PLATEAU = get(TrapezoidHeight.class, "plateau", int.class);

		private static VarHandle get(Class<?> owner, String name, Class<?> type) {
			try {
				return MethodHandles.privateLookupIn(owner, MethodHandles.lookup()).findVarHandle(owner, name, type);
			} catch (ReflectiveOperationException | RuntimeException failure) {
				Rustgen.warnOnce("native height range unsupported: " + owner.getSimpleName() + "." + name);
				return null;
			}
		}
	}

	private static final class BiasedFields {
		static final VarHandle MIN = Fields.get(VeryBiasedToBottomHeight.class, "minInclusive", VerticalAnchor.class);
		static final VarHandle MAX = Fields.get(VeryBiasedToBottomHeight.class, "maxInclusive", VerticalAnchor.class);
		static final VarHandle INNER = Fields.get(VeryBiasedToBottomHeight.class, "inner", int.class);
	}

	private record Anchor(int kind, int value) {
		static Anchor of(VerticalAnchor anchor) {
			if (anchor instanceof VerticalAnchor.Absolute a) return new Anchor(ABSOLUTE, a.y());
			if (anchor instanceof VerticalAnchor.AboveBottom a) return new Anchor(ABOVE_BOTTOM, a.offset());
			if (anchor instanceof VerticalAnchor.BelowTop a) return new Anchor(BELOW_TOP, a.offset());
			if (anchor instanceof VerticalAnchor.RelativeToSeaLevel a) return new Anchor(RELATIVE_SEA, a.offset());
			return null;
		}
	}

	/** False leaves the original method untouched, before any RNG or downstream callback. */
	public static boolean tryModify(HeightProvider provider, PlacementContext context, RandomSource random,
			BlockPos origin, Consumer<BlockPos> downstream) {
		if (!ENABLED || NativeSurface.MODE == NativeSurface.Mode.OFF || Binding.SYMBOLS == null
				|| provider == null || context == null || context.getClass() != PlacementContext.class) return false;
		int kind, plateau = 0;
		VerticalAnchor lower, upper;
		if (provider.getClass() == ConstantHeight.class) {
			kind = CONSTANT;
			upper = lower = ((ConstantHeight) provider).getValue();
		} else if (provider.getClass() == UniformHeight.class && Fields.UNIFORM_MIN != null && Fields.UNIFORM_MAX != null) {
			kind = UNIFORM;
			lower = (VerticalAnchor) Fields.UNIFORM_MIN.get((UniformHeight) provider);
			upper = (VerticalAnchor) Fields.UNIFORM_MAX.get((UniformHeight) provider);
		} else if (provider.getClass() == TrapezoidHeight.class
				&& Fields.TRAPEZOID_MIN != null && Fields.TRAPEZOID_MAX != null && Fields.PLATEAU != null) {
			kind = TRAPEZOID;
			lower = (VerticalAnchor) Fields.TRAPEZOID_MIN.get((TrapezoidHeight) provider);
			upper = (VerticalAnchor) Fields.TRAPEZOID_MAX.get((TrapezoidHeight) provider);
			plateau = (int) Fields.PLATEAU.get((TrapezoidHeight) provider);
		} else if (provider.getClass() == VeryBiasedToBottomHeight.class && Binding.SYMBOLS.biased() != null
				&& BiasedFields.MIN != null && BiasedFields.MAX != null && BiasedFields.INNER != null) {
			kind = VERY_BIASED;
			lower = (VerticalAnchor) BiasedFields.MIN.get((VeryBiasedToBottomHeight) provider);
			upper = (VerticalAnchor) BiasedFields.MAX.get((VeryBiasedToBottomHeight) provider);
			plateau = (int) BiasedFields.INNER.get((VeryBiasedToBottomHeight) provider);
		} else return false;
		var min = Anchor.of(lower);
		var max = Anchor.of(upper);
		if (min == null || max == null) return false;
		// On exact PlacementContext these are immutable constructor snapshots,
		// not live world calls or user-provided anchor implementations.
		boolean minNeedsBottom = min.kind() == ABOVE_BOTTOM || min.kind() == BELOW_TOP;
		boolean maxNeedsBottom = max.kind() == ABOVE_BOTTOM || max.kind() == BELOW_TOP;
		int baseline = minNeedsBottom || maxNeedsBottom ? context.getMinGenY() : 0;
		int depth = min.kind() == BELOW_TOP || max.kind() == BELOW_TOP ? context.getGenDepth() : 0;
		int sea = min.kind() == RELATIVE_SEA || max.kind() == RELATIVE_SEA ? context.seaLevel() : 0;
		int[] plan = new int[3];
		try {
			int status = (int) Binding.SYMBOLS.plan().invokeExact(MemorySegment.ofArray(plan), kind,
				min.kind(), min.value(), max.kind(), max.value(), baseline, depth, sea, plateau);
			if (status != 0) return false;
			if (kind == VERY_BIASED) {
				if (plan[2] < 1 || plan[0] > plan[1]) return false;
			} else if (plan[2] < 0 || (kind == CONSTANT ? plan[1] != 0 : plan[1] <= 0)
					|| (kind != TRAPEZOID && plan[2] != 0)) return false;
		} catch (Throwable failure) {
			Rustgen.warnOnce("native height range plan failed: " + failure);
			return false;
		}
		if (WITNESS) PLANS.increment();
		boolean verify = NativeSurface.MODE == NativeSurface.Mode.VERIFY;
		if (verify) {
			PLANS_VERIFIED.increment();
			if (!Arrays.equals(plan, referencePlan(kind, lower, upper, context, plateau))) {
				MISMATCHES.increment();
				Rustgen.warnOnce("height range plan MISMATCH: original provider retained");
				return false;
			}
		}
		int y = plan[0];
		if (kind == VERY_BIASED) {
			y = NativeBiasedHeightRange.sample(plan, random, Binding.SYMBOLS.biased(), verify, WITNESS);
		} else if (plan[1] != 0) {
			int first = random.nextInt(plan[1]);
			int second = plan[2] == 0 ? 0 : random.nextInt(plan[2]);
			try {
				y = (int) Binding.SYMBOLS.finish().invokeExact(plan[0], first, second);
				if (WITNESS) FINISHED.increment();
				if (verify) {
					FINISHES_VERIFIED.increment();
					int ref = plan[0] + first + second;
					if (y != ref) {
						MISMATCHES.increment();
						Rustgen.warnOnce("height range result MISMATCH: Java addition retained");
					}
					y = ref;
				}
			} catch (Throwable failure) {
				Rustgen.warnOnce("native height range finish failed: " + failure);
				y = plan[0] + first + second; // Do not draw from the live generator again.
			}
		}
		downstream.accept(origin.atY(y));
		return true;
	}

	private static int[] referencePlan(int kind, VerticalAnchor lower, VerticalAnchor upper, PlacementContext context, int plateau) {
		int min = lower.resolveY(context);
		if (kind == CONSTANT) return new int[] {min, 0, 0};
		int max = upper.resolveY(context);
		if (min > max) return null;
		int spread = max - min;
		if (kind == VERY_BIASED) return spread - plateau + 1 > 0 ? new int[] {min, max, plateau} : null;
		if (kind == UNIFORM || plateau >= spread) return new int[] {min, spread + 1, 0};
		int side = (spread - plateau) / 2;
		return new int[] {min, spread - side + 1, side + 1};
	}
}
