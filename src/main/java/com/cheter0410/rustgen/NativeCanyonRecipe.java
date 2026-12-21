package com.cheter0410.rustgen;

import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.invoke.MethodHandle;
import net.minecraft.util.valueproviders.ConstantFloat;
import net.minecraft.util.valueproviders.FloatProvider;
import net.minecraft.util.valueproviders.UniformFloat;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.levelgen.WorldGenerationContext;
import net.minecraft.world.level.levelgen.carver.CanyonWorldCarver;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;

/** Supplies original canyon provider metadata; Rust draws and plans the complete recipe. */
final class NativeCanyonRecipe {
	private static final int CONFIG_WORDS = 28;
	private static final int SINE_ENTRIES = 65536;
	private static final FunctionDescriptor RECIPE = FunctionDescriptor.of(JAVA_INT,
		JAVA_LONG, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT,
		ADDRESS, JAVA_INT, ADDRESS, JAVA_INT, ADDRESS, JAVA_INT, ADDRESS);

	private final MethodHandle plan;

	private NativeCanyonRecipe(MethodHandle plan) {
		this.plan = plan;
	}

	static NativeCanyonRecipe bind() {
		try {
			var lib = Native.optionalSymbols();
			return lib == null ? null : lib.find("wg_canyon_recipe_v1")
				.map(symbol -> new NativeCanyonRecipe(Linker.nativeLinker().downcallHandle(symbol, RECIPE))).orElse(null);
		} catch (Exception | LinkageError unavailable) {
			return null;
		}
	}

	static int[] config(CanyonWorldCarver carver, WorldGenerationContext context) {
		int[] values = new int[CONFIG_WORDS];
		if (!NativeCaveRecipe.writeHeight(values, 0, carver.y(), context)) return null;
		var shape = carver.shape();
		if (shape == null || !(shape.horizontalRadiusFactor() instanceof ConstantFloat || shape.horizontalRadiusFactor() instanceof UniformFloat)) {
			return null;
		}
		values[3] = shape.widthSmoothness();
		values[4] = context.getMinGenY();
		values[5] = context.getGenDepth();
		values[6] = Float.floatToRawIntBits(shape.verticalRadiusDefaultFactor());
		values[7] = Float.floatToRawIntBits(shape.verticalRadiusCenterFactor());
		var providers = new FloatProvider[] {carver.verticalRotation(), shape.yScale(), shape.thickness(),
			shape.distanceFactor(), shape.horizontalRadiusFactor()};
		for (int i = 0; i < providers.length; i++) {
			if (!NativeCaveRecipe.writeFloat(values, 8 + 4 * i, providers[i])) return null;
		}
		return values;
	}

	int plan(long state, NativeCarver.Bounds b, ChunkPos source, int distance, MemorySegment config, MemorySegment sine,
			 MemorySegment out, MemorySegment receipt) {
		if (!NativeCaveRecipe.validOutput(out) || config.byteSize() != CONFIG_WORDS * (long) Integer.BYTES
				|| sine.byteSize() != SINE_ENTRIES * (long) Float.BYTES || receipt.byteSize() != 2L * Long.BYTES) return -1;
		try {
			return (int) plan.invokeExact(state, b.minX(), b.minZ(), b.middleX(), b.middleZ(), b.minY(), b.maxY(),
				source.getMinBlockX(), source.getMinBlockZ(), distance, config, CONFIG_WORDS, sine, SINE_ENTRIES,
				out, (int) (out.byteSize() / Integer.BYTES), receipt);
		} catch (Throwable failure) {
			if (failure instanceof Error error) throw error;
			return -1;
		}
	}
}
