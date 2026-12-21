package com.cheter0410.rustgen;

import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.invoke.MethodHandle;
import java.lang.reflect.Field;
import java.util.concurrent.atomic.AtomicLong;
import net.minecraft.util.RandomSource;
import net.minecraft.util.valueproviders.BiasedToBottomInt;
import net.minecraft.util.valueproviders.ConstantFloat;
import net.minecraft.util.valueproviders.ConstantInt;
import net.minecraft.util.valueproviders.FloatProvider;
import net.minecraft.util.valueproviders.IntProvider;
import net.minecraft.util.valueproviders.TrapezoidFloat;
import net.minecraft.util.valueproviders.UniformFloat;
import net.minecraft.util.valueproviders.UniformInt;
import net.minecraft.util.valueproviders.VeryBiasedToBottomInt;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.levelgen.LegacyRandomSource;
import net.minecraft.world.level.levelgen.VerticalAnchor;
import net.minecraft.world.level.levelgen.WorldGenerationContext;
import net.minecraft.world.level.levelgen.WorldgenRandom;
import net.minecraft.world.level.levelgen.carver.CaveWorldCarver;
import net.minecraft.world.level.levelgen.heightproviders.ConstantHeight;
import net.minecraft.world.level.levelgen.heightproviders.HeightProvider;
import net.minecraft.world.level.levelgen.heightproviders.UniformHeight;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_DOUBLE;
import static java.lang.foreign.ValueLayout.JAVA_FLOAT;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;

/** Optional native recipe bindings and a read-only wrapper around vanilla inputs. */
final class NativeCaveRecipe {
	static final long RNG_MASK = (1L << 48) - 1;
	private static final long RNG_MULTIPLIER = 25214903917L;
	private static final long RNG_INCREMENT = 11L;
	private static final int SINE_ENTRIES = 65536;
	private static final int CONFIG_WORDS = 31;
	private static final FunctionDescriptor ROOM = FunctionDescriptor.of(JAVA_INT,
		JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT,
		JAVA_DOUBLE, JAVA_DOUBLE, JAVA_DOUBLE, JAVA_FLOAT, JAVA_DOUBLE, JAVA_DOUBLE, ADDRESS, JAVA_INT);
	private static final FunctionDescriptor FULL = FunctionDescriptor.of(JAVA_INT,
		JAVA_LONG, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT,
		ADDRESS, JAVA_INT, ADDRESS, JAVA_INT, ADDRESS, JAVA_INT, ADDRESS);

	private final MethodHandle room;
	private final MethodHandle full;

	private NativeCaveRecipe(MethodHandle room, MethodHandle full) {
		this.room = room;
		this.full = full;
	}

	private static MethodHandle optional(SymbolLookup lib, String symbol, FunctionDescriptor desc) {
		return lib.find(symbol).map(pointer -> Linker.nativeLinker().downcallHandle(pointer, desc)).orElse(null);
	}

	static NativeCaveRecipe bind() {
		try {
			var lib = Native.optionalSymbols();
			if (lib == null) return null;
			var room = optional(lib, "wg_cave_room_v1", ROOM);
			var full = optional(lib, "wg_cave_recipe_v1", FULL);
			return room == null && full == null ? null : new NativeCaveRecipe(room, full);
		} catch (Exception | LinkageError unavailable) {
			return null;
		}
	}

	boolean hasRoom() { return room != null; }
	boolean hasFull() { return full != null; }

	static boolean validOutput(MemorySegment dst) {
		return dst.isNative() && !dst.isReadOnly() && dst.byteSize() % NativeCarver.RUN_BYTES == 0
			&& dst.byteSize() <= 256L * 4096L * NativeCarver.RUN_BYTES && (dst.address() & 3) == 0;
	}

	int room(NativeCarver.Bounds b, double x, double y, double z, float thickness, double vertical, double floor, MemorySegment dst) {
		if (room == null || !validOutput(dst)) return -1;
		try {
			return (int) room.invokeExact(b.minX(), b.minZ(), b.middleX(), b.middleZ(), b.minY(), b.maxY(),
				x, y, z, thickness, vertical, floor, dst, (int) (dst.byteSize() / Integer.BYTES));
		} catch (Throwable failure) {
			if (failure instanceof Error error) throw error;
			return -1;
		}
	}

	int full(long before, NativeCarver.Bounds b, ChunkPos source, int distance, MemorySegment parameters, MemorySegment sine,
			 MemorySegment dst, MemorySegment rngReceipt) {
		if (full == null || !validOutput(dst) || sine.byteSize() != SINE_ENTRIES * (long) Float.BYTES
				|| parameters.byteSize() != CONFIG_WORDS * (long) Integer.BYTES || rngReceipt.byteSize() != 2L * Long.BYTES) return -1;
		try {
			return (int) full.invokeExact(before, b.minX(), b.minZ(), b.middleX(), b.middleZ(), b.minY(), b.maxY(),
				source.getMinBlockX(), source.getMinBlockZ(), distance, parameters, CONFIG_WORDS, sine, SINE_ENTRIES,
				dst, (int) (dst.byteSize() / Integer.BYTES), rngReceipt);
		} catch (Throwable failure) {
			if (failure instanceof Error error) throw error;
			return -1;
		}
	}

	private static final class Fields {
		static final Field SOURCE = find(WorldgenRandom.class, "randomSource");
		static final Field RAW_SEED = find(LegacyRandomSource.class, "seed");
		static final Field HEIGHT_MIN = find(UniformHeight.class, "minInclusive");
		static final Field HEIGHT_MAX = find(UniformHeight.class, "maxInclusive");

		private static Field find(Class<?> owner, String fieldName) {
			try {
				Field f = owner.getDeclaredField(fieldName);
				f.setAccessible(true);
				return f;
			} catch (ReflectiveOperationException | RuntimeException unavailable) {
				return null;
			}
		}
	}

	static AtomicLong rawSeed(RandomSource random) {
		if (random == null || random.getClass() != WorldgenRandom.class || Fields.SOURCE == null || Fields.RAW_SEED == null) return null;
		try {
			Object source = Fields.SOURCE.get(random);
			return source != null && source.getClass() == LegacyRandomSource.class && Fields.RAW_SEED.get(source) instanceof AtomicLong seed ? seed : null;
		} catch (ReflectiveOperationException | RuntimeException unavailable) {
			return null;
		}
	}

	/** Verify the native receipt in O(log draws) before touching the caller's RNG. */
	static long expectedAfter(long state, long draws) {
		long mul = RNG_MULTIPLIER, inc = RNG_INCREMENT;
		while (draws != 0) {
			if ((draws & 1) != 0) state = state * mul + inc;
			inc *= mul + 1;
			mul *= mul;
			draws >>>= 1;
		}
		return state & RNG_MASK;
	}

	static int[] config(CaveWorldCarver cave, WorldGenerationContext context) {
		if (context == null || context.getClass() != WorldGenerationContext.class) return null;
		int[] fields = new int[CONFIG_WORDS];
		IntProvider count = cave.count();
		switch (count) {
			case ConstantInt c -> fillInt(fields, 0, 0, c.value(), c.value());
			case UniformInt u -> fillInt(fields, 0, 1, u.minInclusive(), u.maxInclusive());
			case BiasedToBottomInt b -> fillInt(fields, 0, 2, b.minInclusive(), b.maxInclusive());
			case VeryBiasedToBottomInt v -> fillInt(fields, 0, 3, v.minInclusive(), v.maxInclusive());
			case null, default -> { return null; }
		}
		if (!writeHeight(fields, 3, cave.y(), context)) return null;
		fields[6] = cave.weirdThicknessBias() ? 1 : 0;
		var providers = new FloatProvider[] {cave.thickness(), cave.roomVerticalRadiusMultiplier(),
			cave.horizontalRadiusMultiplier(), cave.verticalRadiusMultiplier(), cave.startVerticalRadiusMultiplier(), cave.floorLevel()};
		for (int i = 0; i < providers.length; i++) {
			if (!writeFloat(fields, 7 + 4 * i, providers[i])) return null;
		}
		return fields;
	}

	static boolean writeHeight(int[] data, int offset, HeightProvider height, WorldGenerationContext context) {
		if (height == null || context == null || context.getClass() != WorldGenerationContext.class) return false;
		try {
			if (height.getClass() == ConstantHeight.class) {
				VerticalAnchor value = ((ConstantHeight) height).getValue();
				if (!knownAnchor(value)) return false;
				int y = value.resolveY(context);
				fillInt(data, offset, 0, y, y);
			} else if (height.getClass() == UniformHeight.class && Fields.HEIGHT_MIN != null && Fields.HEIGHT_MAX != null) {
				VerticalAnchor lo = (VerticalAnchor) Fields.HEIGHT_MIN.get(height), hi = (VerticalAnchor) Fields.HEIGHT_MAX.get(height);
				if (!knownAnchor(lo) || !knownAnchor(hi)) return false;
				int min = lo.resolveY(context), max = hi.resolveY(context);
				if (min > max) return false; // Preserve vanilla's warning and edge behavior.
				fillInt(data, offset, 1, min, max);
			} else {
				return false;
			}
			return true;
		} catch (ReflectiveOperationException | RuntimeException unavailable) {
			return false;
		}
	}

	static boolean writeFloat(int[] data, int offset, FloatProvider provider) {
		switch (provider) {
			case ConstantFloat c -> fillFloat(data, offset, 0, c.value(), 0, 0);
			case UniformFloat u -> fillFloat(data, offset, 1, u.min(), u.max(), 0);
			case TrapezoidFloat t -> fillFloat(data, offset, 2, t.min(), t.max(), t.plateau());
			case null, default -> { return false; }
		}
		return true;
	}

	private static boolean knownAnchor(VerticalAnchor a) {
		// The built-in anchoring arithmetic is an input lookup; don't invoke user-defined implementations.
		return a != null && (a.getClass() == VerticalAnchor.Absolute.class || a.getClass() == VerticalAnchor.AboveBottom.class
			|| a.getClass() == VerticalAnchor.BelowTop.class);
	}

	private static void fillInt(int[] fields, int at, int kind, int low, int high) {
		fields[at] = kind;
		fields[at + 1] = low;
		fields[at + 2] = high;
	}

	private static void fillFloat(int[] fields, int at, int kind, float low, float high, float plateau) {
		fillInt(fields, at, kind, Float.floatToRawIntBits(low), Float.floatToRawIntBits(high));
		fields[at + 3] = Float.floatToRawIntBits(plateau);
	}
}
