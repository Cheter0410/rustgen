package com.cheter0410.rustgen;

import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.invoke.MethodHandle;
import java.util.concurrent.atomic.LongAdder;
import net.minecraft.core.Holder;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.ChunkGeneratorStructureState;
import net.minecraft.world.level.levelgen.structure.placement.AbstractSpreadingStructurePlacement.ExclusionZone;
import net.minecraft.world.level.levelgen.structure.placement.RandomSpreadStructurePlacement;
import net.minecraft.world.level.levelgen.structure.placement.AbstractSpreadingStructurePlacement.FrequencyReductionMethod;
import net.minecraft.world.level.levelgen.structure.placement.RandomSpreadType;
import org.jspecify.annotations.Nullable;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_FLOAT;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;

/** Opt-in stock structure placement predicates. No structure state is retained or changed. */
public final class NativeStructurePlacement {
	private static final boolean ENABLED = StockFeatureScope.enabled("rustgen.structureSpread");
	private static final boolean WITNESS = Boolean.getBoolean("rustgen.structureSpreadWitness");
	static final LongAdder NATIVE_RESULTS = new LongAdder();
	static final LongAdder NATIVE_FREQUENCIES = new LongAdder();
	static final LongAdder NATIVE_EXCLUSIONS = new LongAdder();
	static final LongAdder MISMATCHES = new LongAdder();

	private NativeStructurePlacement() { }

	private record Result(long[] value, MemorySegment segment) {
		static Result create() {
			long[] value = new long[1];
			return new Result(value, MemorySegment.ofArray(value));
		}
	}

	private static final class Binding {
		private static final @Nullable SymbolLookup LIBRARY = open();
		static final @Nullable MethodHandle SPREAD = bind("wg_structure_spread_v1",
			FunctionDescriptor.of(JAVA_INT, JAVA_LONG, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, ADDRESS), true);
		static final @Nullable MethodHandle FREQUENCY = bind("wg_structure_frequency_v1",
			FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_LONG, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_FLOAT), false);
		static final @Nullable MethodHandle EXCLUSION = bind("wg_structure_exclusion_v1",
			FunctionDescriptor.of(JAVA_INT, JAVA_LONG, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT,
				JAVA_INT, JAVA_INT, JAVA_INT, JAVA_FLOAT), false);
		static final ThreadLocal<Result> RESULTS = ThreadLocal.withInitial(Result::create);

		private static @Nullable SymbolLookup open() {
			try {
				return Native.optionalSymbols();
			} catch (Exception | LinkageError failure) {
				Rustgen.warnOnce("native structure placement unavailable: " + failure);
				return null;
			}
		}

		private static @Nullable MethodHandle bind(String name, FunctionDescriptor layout, boolean heap) {
			if (LIBRARY == null) return null;
			try {
				return LIBRARY.find(name)
					.map(symbol -> Linker.nativeLinker().downcallHandle(symbol, layout, Linker.Option.critical(heap)))
					.orElse(null);
			} catch (LinkageError | RuntimeException failure) {
				Rustgen.warnOnce("native structure placement symbol unavailable: " + name + " " + failure);
				return null;
			}
		}
	}

	public static boolean direct() {
		return ENABLED && NativeSurface.MODE == NativeSurface.Mode.NATIVE;
	}

	public static boolean verify() {
		return ENABLED && NativeSurface.MODE == NativeSurface.Mode.VERIFY;
	}

	/** Null means leave the original Java result untouched, including its exceptional behavior. */
	public static @Nullable ChunkPos candidate(long seed, int x, int z, int spacing, int separation, int salt, RandomSpreadType spread) {
		if (spacing < 1 || spacing > 4096 || separation < 0 || separation >= spacing || salt < 0) return null;
		int type = spreadId(spread);
		if (type < 0 || Binding.SPREAD == null) return null;
		try {
			Result out = Binding.RESULTS.get();
			if ((int) Binding.SPREAD.invokeExact(seed, x, z, spacing, separation, salt, type, out.segment()) != 0) {
				return null;
			}
			long packed = out.value()[0];
			if (WITNESS) NATIVE_RESULTS.increment();
			return new ChunkPos((int) packed, (int) (packed >>> 32));
		} catch (Throwable failure) {
			Rustgen.warnOnce("native structure spread failed: " + failure);
			return null;
		}
	}

	public static void check(ChunkPos original, long seed, int x, int z, int spacing, int separation, int salt, RandomSpreadType spread) {
		ChunkPos computed = candidate(seed, x, z, spacing, separation, salt, spread);
		if (computed != null && !original.equals(computed)) {
			MISMATCHES.increment();
			Rustgen.warnOnce("structure spread MISMATCH: verified Java result retained");
		}
	}

	/** 0 or 1 only when an original frequency predicate was replaced, -1 for fallback. */
	public static int frequency(FrequencyReductionMethod reducer, long seed, int x, int z, int salt, float chance) {
		if (!(chance >= 0.0F && chance < 1.0F) || salt < 0) return -1;
		int method = reducerId(reducer);
		if (method < 0 || Binding.FREQUENCY == null) return -1;
		try {
			int nativeResult = (int) Binding.FREQUENCY.invokeExact(method, seed, x, z, salt, chance);
			if (nativeResult != 0 && nativeResult != 1) return -1;
			if (WITNESS) NATIVE_FREQUENCIES.increment();
			return nativeResult;
		} catch (Throwable failure) {
			Rustgen.warnOnce("native structure frequency failed: " + failure);
			return -1;
		}
	}

	public static void checkFrequency(boolean original, FrequencyReductionMethod method, long seed, int x, int z, int salt, float chance) {
		int nativeResult = frequency(method, seed, x, z, salt, chance);
		if (nativeResult >= 0 && original != (nativeResult != 0)) {
			MISMATCHES.increment();
			Rustgen.warnOnce("structure frequency MISMATCH: verified Java result retained");
		}
	}

	/** Implemented on the transformed placement so its actual final descriptor is available. */
	public interface ExclusionTarget {
		int rustgen$exclusionTarget(long seed, int x, int z, int radius);
	}

	/** 0/1 means no/yes neighboring placement prevented this chunk, -1 means use Java. */
	public static int exclusion(ChunkGeneratorStructureState state, ExclusionZone zone, int x, int z) {
		if (state == null || state.getClass() != ChunkGeneratorStructureState.class || Binding.EXCLUSION == null) return -1;
		var holder = zone.otherSet();
		// Vanilla resolves this once before probing. Only inspect known, bound
		// holders so modded behavior and unbound-holder exceptions stay in Java.
		if (holder == null || (holder.getClass() != Holder.Reference.class && holder.getClass() != Holder.Direct.class)
				|| !holder.isBound()) return -1;
		var set = holder.value();
		if (set == null) return -1;
		var target = set.placement();
		if (target == null || target.getClass() != RandomSpreadStructurePlacement.class
				|| !(target instanceof ExclusionTarget nativeTarget)) return -1;
		return nativeTarget.rustgen$exclusionTarget(state.getLevelSeed(), x, z, zone.chunkCount());
	}

	public static int exclusionTarget(long seed, int x, int z, int radius, int spacing, int separation,
			int salt, RandomSpreadType spread, FrequencyReductionMethod reducer, float chance) {
		int type = spreadId(spread);
		int method = reducerId(reducer);
		if (type < 0 || method < 0 || Binding.EXCLUSION == null) return -1;
		try {
			int result = (int) Binding.EXCLUSION.invokeExact(seed, x, z, radius, spacing, separation,
				salt, type, method, chance);
			if (result != 0 && result != 1) return -1;
			if (WITNESS) NATIVE_EXCLUSIONS.increment();
			return result;
		} catch (Throwable failure) {
			Rustgen.warnOnce("native structure exclusion failed: " + failure);
			return -1;
		}
	}

	public static void checkExclusion(boolean allowed, ChunkGeneratorStructureState state, ExclusionZone zone, int x, int z) {
		int forbidden = exclusion(state, zone, x, z);
		if (forbidden >= 0 && allowed != (forbidden == 0)) {
			MISMATCHES.increment();
			Rustgen.warnOnce("structure exclusion MISMATCH: verified Java result retained");
		}
	}

	private static int spreadId(RandomSpreadType spread) {
		return spread == RandomSpreadType.LINEAR ? 0 : spread == RandomSpreadType.TRIANGULAR ? 1 : -1;
	}

	private static int reducerId(FrequencyReductionMethod reducer) {
		return reducer == FrequencyReductionMethod.DEFAULT ? 0
			: reducer == FrequencyReductionMethod.LEGACY_TYPE_1 ? 1
			: reducer == FrequencyReductionMethod.LEGACY_TYPE_2 ? 2
			: reducer == FrequencyReductionMethod.LEGACY_TYPE_3 ? 3 : -1;
	}
}
