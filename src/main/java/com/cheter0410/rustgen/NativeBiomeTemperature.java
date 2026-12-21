package com.cheter0410.rustgen;

import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.concurrent.atomic.LongAdder;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.biome.Biome;

import static java.lang.foreign.ValueLayout.JAVA_FLOAT;
import static java.lang.foreign.ValueLayout.JAVA_INT;

/** Opt-in 26.3 biome temperature arithmetic ({@code rustgen.surfaceTemperature}); the original Biome cache remains authoritative. */
public final class NativeBiomeTemperature {
	private static final boolean ENABLED = StockFeatureScope.enabled("rustgen.surfaceTemperature");
	private static final ThreadLocal<Boolean> SURFACE = new ThreadLocal<>();
	private static final LongAdder NATIVE = new LongAdder(), VERIFIED = new LongAdder(), MISMATCHED = new LongAdder();
	private static final String ABI = "wg_biome_temperature_v1";

	private NativeBiomeTemperature() {}

	private record Hooks(MethodHandle calculate, MethodHandle modifier) {
		static final Hooks INSTANCE = bind();

		private static Hooks bind() {
			try {
				if (!SharedConstants.getCurrentVersion().id().equals("26.3")) return null;
				var library = Native.optionalSymbols();
				if (library == null) return null;
				var symbol = library.find(ABI);
				if (symbol.isEmpty()) return null;
				var calculate = Linker.nativeLinker().downcallHandle(symbol.get(),
					FunctionDescriptor.of(JAVA_FLOAT, JAVA_FLOAT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT));
				// ClimateSettings is package-private. Restrict these getters to the exact pinned layout.
				var field = Biome.class.getDeclaredField("climateSettings");
				var climate = field.getType();
				var lookup = MethodHandles.lookup();
				var climateOf = MethodHandles.privateLookupIn(Biome.class, lookup).unreflectGetter(field);
				var modifierOf = MethodHandles.privateLookupIn(climate, lookup).findVirtual(climate, "temperatureModifier",
					MethodType.methodType(Biome.TemperatureModifier.class));
				return new Hooks(calculate, MethodHandles.filterReturnValue(climateOf, modifierOf));
			} catch (Exception | LinkageError unavailable) {
				Rustgen.warnOnce("native surface temperature unavailable, using Java: " + unavailable);
				return null;
			}
		}
	}

	static boolean coldEnoughToSnow(Biome biome, BlockPos pos, int seaLevel) {
		return surfaceCall(biome, pos, seaLevel, false);
	}

	static boolean meltsIceberg(Biome biome, BlockPos pos, int seaLevel) {
		return surfaceCall(biome, pos, seaLevel, true);
	}

	private static boolean surfaceCall(Biome biome, BlockPos pos, int seaLevel, boolean iceberg) {
		if (!ENABLED) return iceberg ? biome.shouldMeltFrozenOceanIcebergSlightly(pos, seaLevel) : biome.coldEnoughToSnow(pos, seaLevel);
		var previous = SURFACE.get();
		SURFACE.set(Boolean.TRUE);
		try {
			return iceberg ? biome.shouldMeltFrozenOceanIcebergSlightly(pos, seaLevel) : biome.coldEnoughToSnow(pos, seaLevel);
		} finally {
			if (previous == null) SURFACE.remove();
			else SURFACE.set(previous);
		}
	}

	/** The mixin calls this only after Biome checked its own cache. NaN requests original Java. */
	public static float onCacheMiss(Biome biome, BlockPos pos, int seaLevel) {
		if (!ENABLED || SURFACE.get() != Boolean.TRUE || NativeSurface.MODE == NativeSurface.Mode.OFF) return Float.NaN;
		var hooks = Hooks.INSTANCE;
		if (hooks == null) return Float.NaN;
		try {
			var modifier = (Biome.TemperatureModifier) hooks.modifier.invokeExact(biome);
			int id = modifier == Biome.TemperatureModifier.NONE ? 0 : modifier == Biome.TemperatureModifier.FROZEN ? 1 : -1;
			return calculate(biome.getBaseTemperature(), id, pos, seaLevel);
		} catch (Throwable unavailable) {
			Rustgen.warnOnce("native surface temperature call failed, using Java: " + unavailable);
			return Float.NaN;
		}
	}

	static float calculate(float base, int modifier, BlockPos pos, int seaLevel) throws Throwable {
		return (float) Hooks.INSTANCE.calculate.invokeExact(base, modifier, pos.getX(), pos.getY(), pos.getZ(), seaLevel);
	}

	public static boolean verifyMode() {
		return NativeSurface.MODE == NativeSurface.Mode.VERIFY;
	}

	public static void consumed() {
		NATIVE.increment();
	}

	public static void verify(float candidate, float reference) {
		VERIFIED.increment();
		if (Float.floatToRawIntBits(candidate) != Float.floatToRawIntBits(reference)) {
			MISMATCHED.increment();
			Rustgen.warnOnce("surface temperature MISMATCH: native=" + candidate + ", Java=" + reference);
		}
	}

	static long nativeMisses() { return NATIVE.sum(); }
	static long verifiedMisses() { return VERIFIED.sum(); }
	static long mismatches() { return MISMATCHED.sum(); }
}
