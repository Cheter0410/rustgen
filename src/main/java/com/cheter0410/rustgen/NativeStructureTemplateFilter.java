package com.cheter0410.rustgen;

import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.invoke.MethodHandle;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.LongAdder;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Mirror;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructurePlaceSettings;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate.StructureBlockInfo;
import org.jspecify.annotations.Nullable;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_INT;

/** Stock template positions only; Java still owns RNG, clip, State/NBT, processors and outputs. */
public final class NativeStructureTemplateFilter {
	private static final boolean ENABLED = Boolean.getBoolean("rustgen.structureTemplateFilter");
	private static final boolean PROCESS = Boolean.getBoolean("rustgen.structureTemplateProcess");
	private static final boolean WITNESS = Boolean.getBoolean("rustgen.structureTemplateFilterWitness")
		|| Boolean.getBoolean("rustgen.structureTemplateProcessWitness");
	private static final int HEADER = 4;
	private static final int BATCH = 256;
	private static final int MAX_POSITIONS = 4096;
	static final LongAdder NATIVE_BATCHES = new LongAdder();
	static final LongAdder NATIVE_POSITIONS = new LongAdder();
	static final LongAdder CHECKED_POSITIONS = new LongAdder();
	static final LongAdder MISMATCHES = new LongAdder();

	private NativeStructureTemplateFilter() { }

	private static final class Binding {
		static final @Nullable MethodHandle TRANSFORM = bind();
		private static @Nullable MethodHandle bind() {
			try {
				var lib = Native.optionalSymbols();
				if (lib == null) return null;
				return lib.find("wg_structure_template_filter_v1").map(symbol -> Linker.nativeLinker().downcallHandle(
					symbol, FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT), Linker.Option.critical(true))).orElse(null);
			} catch (Exception | LinkageError failure) {
				Rustgen.warnOnce("native stock template position batch unavailable: " + failure);
				return null;
			}
		}
	}

	public static boolean direct() {
		return ENABLED && NativeSurface.MODE == NativeSurface.Mode.NATIVE && Binding.TRANSFORM != null;
	}

	public static boolean verify() {
		return ENABLED && NativeSurface.MODE == NativeSurface.Mode.VERIFY && Binding.TRANSFORM != null;
	}

	public static boolean processDirect() {
		return PROCESS && NativeSurface.MODE == NativeSurface.Mode.NATIVE && Binding.TRANSFORM != null;
	}

	public static boolean processVerify() {
		return PROCESS && NativeSurface.MODE == NativeSurface.Mode.VERIFY && Binding.TRANSFORM != null;
	}

	private static boolean exact(@Nullable BlockPos pos) {
		return pos != null && pos.getClass() == BlockPos.class;
	}

	private static int mirrorId(Mirror mirror) {
		return switch (mirror) { case NONE -> 0; case LEFT_RIGHT -> 1; case FRONT_BACK -> 2; };
	}

	private static int rotationId(Rotation rotation) {
		return switch (rotation) {
			case NONE -> 0; case COUNTERCLOCKWISE_90 -> 1; case CLOCKWISE_90 -> 2; case CLOCKWISE_180 -> 3;
		};
	}

	public static @Nullable Plan processPlan(List<StructureBlockInfo> selected, BlockPos origin, BlockPos processorAnchor,
			StructurePlaceSettings settings, @Nullable BoundingBox clip) {
		return exact(processorAnchor) ? plan(selected, origin, settings, clip) : null;
	}

	public static @Nullable Plan plan(List<StructureBlockInfo> selected, BlockPos origin,
			StructurePlaceSettings settings, @Nullable BoundingBox clip) {
		if (!exact(origin) || settings == null || settings.getClass() != StructurePlaceSettings.class
				|| (clip != null && clip.getClass() != BoundingBox.class) || selected == null
				|| selected.getClass() != ArrayList.class || selected.size() < 2 || selected.size() > MAX_POSITIONS
				|| Binding.TRANSFORM == null) return null;
		Mirror mirror = settings.getMirror();
		Rotation rotation = settings.getRotation();
		BlockPos pivot = settings.getRotationPivot();
		if (mirror == null || rotation == null || !exact(pivot)) return null;
		var sources = new BlockPos[selected.size()];
		// Check every final record and exact immutable coordinate type before
		// reading any XYZ. No eager calls on mutable/foreign position objects.
		for (int i = 0; i < sources.length; i++) {
			Object raw = ((List<?>) selected).get(i);
			if (!(raw instanceof StructureBlockInfo info) || !exact(info.pos())) return null;
			sources[i] = info.pos();
		}
		var results = new int[sources.length * 3];
		var scratch = new int[HEADER + BATCH * 3];
		scratch[0] = mirrorId(mirror);
		scratch[1] = rotationId(rotation);
		scratch[2] = pivot.getX();
		scratch[3] = pivot.getZ();
		MemorySegment segment = MemorySegment.ofArray(scratch);
		try {
			int batches = 0;
			for (int from = 0; from < sources.length;) {
				int remaining = sources.length - from;
				int count = Math.min(BATCH, remaining);
				if (remaining - count == 1) count--; // never cross the boundary for one point
				for (int i = 0; i < count; i++) {
					BlockPos pos = sources[from+i];
					int at = HEADER + i * 3;
					scratch[at] = pos.getX();
					scratch[at+1] = pos.getY();
					scratch[at+2] = pos.getZ();
				}
				if ((int) Binding.TRANSFORM.invokeExact(segment, count) != count) return null;
				System.arraycopy(scratch, HEADER, results, from * 3, count * 3);
				batches++;
				from += count;
			}
			if (WITNESS) {
				NATIVE_BATCHES.add(batches);
				NATIVE_POSITIONS.add(sources.length);
			}
			return new Plan(settings, mirror, rotation, pivot, sources, results);
		} catch (Throwable failure) {
			Rustgen.warnOnce("native stock template position batch failed: " + failure);
			return null;
		}
	}

	public static final class Plan {
		private final StructurePlaceSettings initial;
		private final Mirror mirror;
		private final Rotation rotation;
		private final BlockPos pivot;
		private final BlockPos[] sources;
		private final int[] results;
		private int index;
		private boolean valid = true;

		private Plan(StructurePlaceSettings initial, Mirror mirror, Rotation rotation, BlockPos pivot, BlockPos[] sources, int[] results) {
			this.initial = initial;
			this.mirror = mirror;
			this.rotation = rotation;
			this.pivot = pivot;
			this.sources = sources;
			this.results = results;
		}

		public @Nullable BlockPos next(StructurePlaceSettings settings, BlockPos source) {
			if (!valid) return null;
			int i = index++;
			if (i >= sources.length || source != sources[i] || settings != initial || settings.getMirror() != mirror
					|| settings.getRotation() != rotation || settings.getRotationPivot() != pivot) {
				// A changed caller or selected sequence goes back to the original
				// Java operation at this point, with no palette replay.
				valid = false;
				return null;
			}
			if (mirror == Mirror.NONE && rotation == Rotation.NONE) return source;
			int at = i * 3;
			return new BlockPos(results[at], results[at+1], results[at+2]);
		}

		public void check(StructurePlaceSettings settings, BlockPos source, BlockPos original) {
			BlockPos position = next(settings, source);
			if (position == null) return;
			if (WITNESS) CHECKED_POSITIONS.increment();
			if (!position.equals(original) || (position == source) != (original == source)) {
				MISMATCHES.increment();
				Rustgen.warnOnce("structure template position batch MISMATCH: verified Java position retained");
			}
		}
	}
}
