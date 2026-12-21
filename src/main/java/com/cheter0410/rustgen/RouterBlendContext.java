package com.cheter0410.rustgen;

import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongObjectBiConsumer;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.reflect.Field;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.levelgen.blending.Blender;
import net.minecraft.world.level.levelgen.blending.BlendingData;
import net.minecraft.world.level.levelgen.densityfunction.DensitySampler;

/** An adapter for unmodified MC 26.3 context data, not a density sampler. */
final class RouterBlendContext {
	private static final int COLUMN_COUNT = 16;
	private static final int MAX_WORDS = 1 << 20;

	private final IntArrayList data;
	private int grids;
	private boolean density;

	RouterBlendContext(MemorySegment modes, int slots) {
		data = new IntArrayList(slots + 1);
		for (int i = 0; i < slots; i++) data.add(modes.getAtIndex(ValueLayout.JAVA_INT, i));
		data.add(0); // Snapshot size. Zero means empty/absent blender.
	}

	private static Object read(Object obj, Class<?> type, String name) {
		try {
			Field f = type.getDeclaredField(name);
			f.setAccessible(true);
			return f.get(obj);
		} catch (ReflectiveOperationException | RuntimeException e) {
			throw new NativeRouter.Unsupported("blending field " + name);
		}
	}

	@SuppressWarnings("unchecked")
	private static Long2ObjectOpenHashMap<BlendingData> map(Blender obj, String name) {
		if (!(read(obj, Blender.class, name) instanceof Long2ObjectOpenHashMap<?> map)) {
			throw new NativeRouter.Unsupported("blending map " + name);
		}
		return (Long2ObjectOpenHashMap<BlendingData>) map;
	}

	void addDensity(Blender blender) {
		if (blender.getClass() != Blender.class) throw new NativeRouter.Unsupported("custom Blender");
		int header = data.size() - 1;
		var direct = map(blender, "heightAndBiomeBlendingData");
		var weighted = map(blender, "densityBlendingData");
		data.add(direct.size());
		data.add(weighted.size());
		// Use precisely the traversal vanilla uses for its floating-point sum.
		direct.forEach((LongObjectBiConsumer<BlendingData>) this::appendChunk);
		weighted.forEach((LongObjectBiConsumer<BlendingData>) this::appendChunk);
		data.set(header, data.size() - header - 1);
		density = true;
	}

	private void appendChunk(long key, BlendingData chunk) {
		if (chunk == null || chunk.getClass() != BlendingData.class
			|| !(read(chunk, BlendingData.class, "densities") instanceof float[][] columns) || columns.length != COLUMN_COUNT) {
			throw new NativeRouter.Unsupported("blending density layout");
		}
		var height = chunk.getAreaWithOldGeneration();
		data.add(ChunkPos.getX(key));
		data.add(ChunkPos.getZ(key));
		data.add(height.getMinSectionY() * 2);
		int cells = height.getSectionsCount() * 2;
		for (float[] column : columns) {
			int length = column == null ? 0 : column.length;
			if ((column != null && length != cells) || length + 1L + data.size() > MAX_WORDS) {
				throw new NativeRouter.Unsupported("blending density column");
			}
			data.add(length);
			if (column != null) {
				for (float value : column) data.add(Float.floatToRawIntBits(value));
			}
		}
	}

	void addGrid(int slot, DensitySampler sampler, boolean alpha, Blender blender) {
		var type = sampler.getClass();
		String name = Blender.OutputBuffer.class.getName() + (alpha ? "$1" : "$2");
		if (blender == null || blender.getClass() != Blender.class || !type.getName().equals(name)
			|| !(read(sampler, type, "this$0") instanceof Blender.OutputBuffer grid) || grid.blender() != blender) {
			throw new NativeRouter.Unsupported("custom blending sampler");
		}
		float[] values = alpha ? grid.alphas() : grid.offsets();
		long n = (long) grid.cellCountX() * grid.cellCountZ();
		if (grid.cellCountX() <= 0 || grid.cellCountZ() <= 0 || n != values.length || n + 4L + data.size() > MAX_WORDS) {
			throw new NativeRouter.Unsupported("blending quart grid");
		}
		data.set(slot, data.size() + 2);
		data.add(grid.minCellX());
		data.add(grid.minCellZ());
		data.add(grid.cellCountX());
		data.add(grid.cellCountZ());
		for (float value : values) data.add(Float.floatToRawIntBits(value));
		grids++;
	}

	boolean density() { return density; }
	boolean hasGrids() { return grids != 0; }
	int words() { return data.size(); }
	void copyTo(MemorySegment modes) {
		MemorySegment.copy(data.elements(), 0, modes, ValueLayout.JAVA_INT, 0, data.size());
	}
}
