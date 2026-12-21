package com.cheter0410.rustgen;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Holder;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.CarvingMask;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.levelgen.Aquifer;
import net.minecraft.world.level.levelgen.NoiseChunk;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.WorldGenerationContext;
import net.minecraft.world.level.levelgen.blending.Blender;
import net.minecraft.world.level.levelgen.material.rule.MaterialRule;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_INT;

/** One synchronous Rust state machine; all Minecraft object interactions stay live in Java. */
public final class NativeCarverMaterial {
	private static final boolean ENABLED = Boolean.getBoolean("rustgen.carverMaterials");
	private static final boolean FILTERED = Boolean.getBoolean("rustgen.carverOldChunkMaterials");
	private static final int READ = 0, APPLY = 1, SCHEDULE = 2, FLUID = 3, MARK = 4;
	private static final int DIRT_BELOW = 5, REPAIR = 6, REPAIR_FLUID = 7, MARK_BELOW = 8, FILTER = 9;
	private static final AtomicLong CALLS = new AtomicLong(), CELLS = new AtomicLong(), FALLBACKS = new AtomicLong(),
		CALLBACK_FAILURES = new AtomicLong();
	private static final AtomicLong FILTERED_SPANS = new AtomicLong(), CHECKED = new AtomicLong(), DENIED = new AtomicLong(),
		FILTERED_FALLBACKS = new AtomicLong(), FILTERED_FAILURES = new AtomicLong();
	private static final ThreadLocal<Frame> ACTIVE = new ThreadLocal<>();

	private record Bound(MethodHandle run, MethodHandle filtered, MemorySegment step) {
		static Bound bind() {
			try {
				var lib = Native.optionalSymbols();
				if (lib == null) return null;
				var symbol = lib.find("wg_carver_material_span_v1");
				if (symbol.isEmpty()) return null;
				var linker = Linker.nativeLinker();
				var target = MethodHandles.lookup().findStatic(NativeCarverMaterial.class, "step",
					MethodType.methodType(int.class, int.class, int.class));
				var callback = linker.upcallStub(target, FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_INT), Arena.global());
				var signature = FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_INT, ADDRESS);
				var filtered = lib.find("wg_carver_material_filtered_span_v1")
					.map(entry -> linker.downcallHandle(entry, signature)).orElse(null);
				return new Bound(linker.downcallHandle(symbol.get(), signature), filtered, callback);
			} catch (Exception | LinkageError unavailable) {
				return null;
			}
		}
	}

	private static final class Binding {
		static final Bound NATIVE = Bound.bind();
	}

	private static final class Frame {
		final int x, z, localX, localZ;
		final CarvingMask.Filter filter;
		final BlockPos.MutableBlockPos blockPos, belowPos;
		final ChunkAccess chunk;
		final Aquifer aquifer;
		final RandomState state;
		final MaterialRule rule;
		final WorldGenerationContext context;
		final Function<BlockPos, Holder<Biome>> biomes;
		final NoiseChunk noise;
		BlockState carved, repaired;
		boolean entered;
		long checked, denied;
		Throwable failure;

		Frame(int x, int z, int localX, int localZ, CarvingMask.Filter filter, BlockPos.MutableBlockPos blockPos,
				ChunkAccess chunk, Aquifer aquifer,
				BlockPos.MutableBlockPos belowPos, RandomState state, MaterialRule rule, WorldGenerationContext context,
				Function<BlockPos, Holder<Biome>> biomes, NoiseChunk noise) {
			this.x = x;
			this.z = z;
			this.localX = localX;
			this.localZ = localZ;
			this.filter = filter;
			this.blockPos = blockPos;
			this.belowPos = belowPos;
			this.chunk = chunk;
			this.aquifer = aquifer;
			this.state = state;
			this.rule = rule;
			this.context = context;
			this.biomes = biomes;
			this.noise = noise;
		}

		int step(int operation, int y) {
			return switch (operation) {
				case FILTER -> {
					++checked;
					if (filter.test(localX, y, localZ)) yield 1;
					++denied;
					yield 0;
				}
				case READ -> {
					blockPos.set(x, y, z);
					var old = chunk.getBlockState(blockPos);
					if (old.is(BlockTags.UNCARVABLE)) yield 1;
					yield old.is(Blocks.GRASS_BLOCK) || old.is(Blocks.MYCELIUM) ? 2 : 0;
				}
				case APPLY -> {
					carved = aquifer.computeSubstance(x, y, z, 0.0);
					if (carved == null) yield 0;
					chunk.setBlockState(blockPos, carved);
					yield 1;
				}
				case SCHEDULE -> aquifer.shouldScheduleFluidUpdate() ? 1 : 0;
				case FLUID -> carved.getFluidState().isEmpty() ? 0 : 1;
				case MARK -> {
					chunk.markPosForPostProcessing(blockPos);
					yield 0;
				}
				case DIRT_BELOW -> {
					belowPos.setWithOffset(blockPos, Direction.DOWN);
					yield chunk.getBlockState(belowPos).is(Blocks.DIRT) ? 1 : 0;
				}
				case REPAIR -> {
					repaired = state.surfaceSystem().topMaterial(rule, state, context, biomes, chunk,
						noise.cachingSamplers(), belowPos, !carved.getFluidState().isEmpty()).orElse(null);
					if (repaired == null) yield 0;
					chunk.setBlockState(belowPos, repaired);
					yield 1;
				}
				case REPAIR_FLUID -> repaired.getFluidState().isEmpty() ? 0 : 1;
				case MARK_BELOW -> {
					chunk.markPosForPostProcessing(belowPos);
					yield 0;
				}
				default -> -1;
			};
		}
	}

	private NativeCarverMaterial() { }

	private static int step(int operation, int y) {
		var frame = ACTIVE.get();
		if (frame == null || frame.failure != null) return -1;
		frame.entered = true;
		try {
			return frame.step(operation, y);
		} catch (Throwable failure) {
			// Exceptions cannot cross a native upcall. The original Throwable
			// is thrown by the downcall's owner, after Rust stops the span.
			frame.failure = failure;
			return -1;
		}
	}

	/** Return false only before the first Java/game callback. */
	public static boolean apply(ChunkPos pos, CarvingMask.Filter filter, BlockPos.MutableBlockPos blockPos, ChunkAccess chunk,
			Aquifer aquifer, BlockPos.MutableBlockPos belowPos, RandomState state, MaterialRule rule, WorldGenerationContext context,
			Function<BlockPos, Holder<Biome>> biomes, NoiseChunk noise, int localX, int localZ, int low, int high) {
		boolean hasFilter = filter != null;
		if (!ENABLED && !(hasFilter && FILTERED)) return false;
		boolean wantsFiltered = hasFilter && FILTERED;
		long height = (long) high - low + 1;
		if (low == Integer.MIN_VALUE || height < 1 || height > 4096 || localX < 0 || localX > 15 || localZ < 0 || localZ > 15
				|| !CarverRuntimeShadow.stockLoader() || ACTIVE.get() != null || Binding.NATIVE == null) return fallback(wantsFiltered);
		var b = Binding.NATIVE;
		if (hasFilter && (!FILTERED || !stockOldChunkFilter(filter) || b.filtered() == null)) return fallback(wantsFiltered);
		var call = hasFilter ? b.filtered() : b.run();
		var frame = new Frame(pos.getBlockX(localX), pos.getBlockZ(localZ), localX, localZ, filter, blockPos,
			chunk, aquifer, belowPos, state, rule, context, biomes, noise);
		int result;
		ACTIVE.set(frame);
		try {
			result = (int) call.invokeExact(low, high, b.step());
		} catch (Throwable failure) {
			if (frame.failure == null && !frame.entered && !(failure instanceof Error)) return fallback(wantsFiltered);
			throw original(frame.failure == null ? failure : frame.failure);
		} finally {
			ACTIVE.remove();
			if (hasFilter) {
				CHECKED.addAndGet(frame.checked);
				DENIED.addAndGet(frame.denied);
			}
		}
		if (frame.failure != null) {
			(hasFilter ? FILTERED_FAILURES : CALLBACK_FAILURES).incrementAndGet();
			throw original(frame.failure);
		}
		if (result != 0) {
			if (!frame.entered) return fallback(wantsFiltered);
			throw new IllegalStateException("Carving material span stopped after entering the Java visitor: " + result);
		}
		if (hasFilter) FILTERED_SPANS.incrementAndGet();
		else {
			CALLS.incrementAndGet();
			CELLS.addAndGet(height);
		}
		return true;
	}

	static long[] counters() { return new long[] {CALLS.get(), CELLS.get(), FALLBACKS.get(), CALLBACK_FAILURES.get()}; }

	static long[] filteredCounters() {
		return new long[] {FILTERED_SPANS.get(), CHECKED.get(), DENIED.get(), FILTERED_FALLBACKS.get(),
			FILTERED_FAILURES.get()};
	}

	private static boolean stockOldChunkFilter(CarvingMask.Filter filter) {
		// The pinned Blender defines exactly one hidden CarvingMask.Filter
		// closure. A foreign filter may have a different world/ordering contract.
		var type = filter.getClass();
		return type.isHidden() && type.getNestHost() == Blender.class;
	}

	private static boolean fallback(boolean filtered) {
		(filtered ? FILTERED_FALLBACKS : FALLBACKS).incrementAndGet();
		return false;
	}

	@SuppressWarnings("unchecked")
	private static <E extends Throwable> RuntimeException original(Throwable failure) throws E {
		throw (E) failure;
	}
}
