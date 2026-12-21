package com.cheter0410.rustgen;

import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.invoke.MethodHandle;
import java.util.Arrays;
import java.util.concurrent.atomic.LongAdder;
import com.cheter0410.rustgen.mixin.StructureStartReferenceAccess;
import net.minecraft.CrashReport;
import net.minecraft.ReportedException;
import net.minecraft.core.SectionPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import org.jspecify.annotations.Nullable;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_INT;

/** Native decisions only. Java retains all world/registry operations and reference writes. */
public final class NativeStructureReferences {
	private static final boolean ENABLED = StockFeatureScope.enabled("rustgen.structureReferences");
	private static final boolean WITNESS = Boolean.getBoolean("rustgen.structureReferencesWitness");
	private static final int NEIGHBORS = 17 * 17;
	private static final int BATCH = 32;
	private static final int STRIDE = 5;
	static final LongAdder NATIVE_PLANS = new LongAdder();
	static final LongAdder NATIVE_BOXES = new LongAdder();
	static final LongAdder NATIVE_BATCHES = new LongAdder();
	static final LongAdder VERIFIED_VISITS = new LongAdder();
	static final LongAdder MISMATCHES = new LongAdder();

	private NativeStructureReferences() { }

	private static final class Binding {
		private static final @Nullable SymbolLookup LIBRARY = open();
		private static final @Nullable MethodHandle PLAN = bind("wg_structure_reference_plan_v1",
			FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_INT, ADDRESS, JAVA_INT), true);
		private static final @Nullable MethodHandle BOUNDS = bind("wg_structure_reference_bounds_v1",
			FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT), true);

		private static @Nullable SymbolLookup open() {
			try {
				return Native.optionalSymbols();
			} catch (Exception | LinkageError failure) {
				Rustgen.warnOnce("native structure references unavailable: " + failure);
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
				Rustgen.warnOnce("native structure references symbol unavailable: " + name + " " + failure);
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

	public static boolean eligible(Object generator, WorldGenLevel level, StructureManager manager, ChunkAccess chunk) {
		return generator.getClass() == NoiseBasedChunkGenerator.class
			&& level != null && level.getClass() == WorldGenRegion.class
			&& manager != null && chunk != null && chunk.getClass() == ProtoChunk.class;
	}

	/** Also used as a per-invocation cursor for the Java-only verify pass. */
	public static final class Plan {
		private final ChunkPos origin;
		private final long[] neighbors = new long[NEIGHBORS];
		private final BoundsBatch bounds = new BoundsBatch();
		private int seen;
		private Plan(ChunkPos origin) {
			this.origin = origin;
		}
	}

	public static @Nullable Plan plan(ChunkAccess chunk) {
		if (Binding.PLAN == null || Binding.BOUNDS == null) return null;
		ChunkPos origin = chunk.getPos();
		try {
			var plan = new Plan(origin);
			int count = (int) Binding.PLAN.invokeExact(origin.x(), origin.z(), MemorySegment.ofArray(plan.neighbors), NEIGHBORS);
			if (count != NEIGHBORS) return null;
			if (WITNESS) NATIVE_PLANS.increment();
			return plan;
		} catch (Throwable failure) {
			Rustgen.warnOnce("native structure reference plan failed: " + failure);
			return null;
		}
	}

	private static final class BoundsBatch {
		private final int[] records = new int[BATCH * STRIDE];
		private final MemorySegment segment = MemorySegment.ofArray(records);
		private final boolean[] expected = new boolean[BATCH];
		private final StructureStart[] starts = new StructureStart[BATCH];
		private int size;

		private void add(BoundingBox box, @Nullable StructureStart start, boolean result) {
			int i = size * STRIDE;
			records[i] = box.minX();
			records[i+1] = box.minZ();
			records[i+2] = box.maxX();
			records[i+3] = box.maxZ();
			starts[size] = start;
			expected[size++] = result;
		}

		private boolean invoke(int minX, int minZ, int maxX, int maxZ) {
			if (size < 2 || Binding.BOUNDS == null) return false;
			try {
				if ((int) Binding.BOUNDS.invokeExact(segment, size, minX, minZ, maxX, maxZ) != size) return false;
				if (WITNESS) {
					NATIVE_BATCHES.increment();
					NATIVE_BOXES.add(size);
				}
				return true;
			} catch (Throwable failure) {
				Rustgen.warnOnce("native structure reference bounds failed: " + failure);
				return false;
			}
		}

		private void verify(int minX, int minZ, int maxX, int maxZ) {
			if (invoke(minX, minZ, maxX, maxZ)) {
				for (int box = 0; box < size; box++) {
					if (expected[box] != (records[box * STRIDE + 4] != 0)) mismatch("intersection");
				}
			}
			size = 0;
		}

		private void write(WorldGenLevel level, StructureManager manager, ChunkAccess center,
				long neighbor, int minX, int minZ, int maxX, int maxZ) {
			boolean hasResults = invoke(minX, minZ, maxX, maxZ);
			for (int index = 0; index < size; index++) {
				var start = starts[index];
				try {
					if (!start.isValid()) continue;
					BoundingBox box = start.getBoundingBox();
					int i = index * STRIDE;
					boolean unchanged = hasResults && box.getClass() == BoundingBox.class
						&& box.minX() == records[i] && box.minZ() == records[i+1]
						&& box.maxX() == records[i+2] && box.maxZ() == records[i+3];
					if (unchanged ? records[i+4] != 0 : box.intersects(minX, minZ, maxX, maxZ)) {
						manager.addReferenceForStructure(start.getStructure(), neighbor, center);
					}
				} catch (Exception failure) {
					throw referenceFailure(failure, level, start);
				}
			}
			Arrays.fill(starts, 0, size, null);
			size = 0;
		}
	}

	/** Plan validity is decided before this method. Never replay the stage after a write. */
	public static void apply(Plan plan, WorldGenLevel level, StructureManager manager, ChunkAccess chunk) {
		int minX = plan.origin.getMinBlockX();
		int minZ = plan.origin.getMinBlockZ();
		// Original 26.3 evaluates this before the first region lookup.
		SectionPos.bottomOf(chunk);
		int maxX = minX + 15;
		int maxZ = minZ + 15;
		BoundsBatch batch = plan.bounds;
		for (long neighbor : plan.neighbors) {
			ChunkAccess source = level.getChunk((int) neighbor, (int) (neighbor >>> 32));
			boolean batchable = source.getClass() == ProtoChunk.class && manager.getClass() == StructureManager.class;
			for (StructureStart start : source.getAllStarts().values()) {
				// Do not eagerly compute cold/custom boxes or reorder a modded
				// manager's calls. Only snapshot already cached stock coordinates.
				BoundingBox cached = batchable && start != null
					? ((StructureStartReferenceAccess) (Object) start).rustgen$cachedReferenceBox() : null;
				if (cached != null && cached.getClass() == BoundingBox.class) {
					batch.add(cached, start, false);
					if (batch.size == BATCH) batch.write(level, manager, chunk, neighbor, minX, minZ, maxX, maxZ);
				} else {
					if (batch.size != 0) batch.write(level, manager, chunk, neighbor, minX, minZ, maxX, maxZ);
					try {
						if (start.isValid() && start.getBoundingBox().intersects(minX, minZ, maxX, maxZ)) {
							manager.addReferenceForStructure(start.getStructure(), neighbor, chunk);
						}
					} catch (Exception failure) {
						throw referenceFailure(failure, level, start);
					}
				}
			}
			if (batch.size != 0) batch.write(level, manager, chunk, neighbor, minX, minZ, maxX, maxZ);
		}
	}

	private static ReportedException referenceFailure(Exception failure, WorldGenLevel level, StructureStart start) {
		var crash = CrashReport.forThrowable(failure, "Generating structure reference");
		var category = crash.addCategory("Structure");
		var registry = level.registryAccess().lookup(Registries.STRUCTURE);
		category.setDetail("Id", () -> registry.map(r -> r.getKey(start.getStructure()).toString()).orElse("UNKNOWN"));
		category.setDetail("Name", () -> BuiltInRegistries.STRUCTURE_TYPE.getKey(start.getStructure().type()).toString());
		category.setDetail("Class", () -> start.getStructure().getClass().getCanonicalName());
		return new ReportedException(crash);
	}

	public static void checkVisit(Plan plan, int x, int z) {
		int index = plan.seen++;
		if (index >= NEIGHBORS || plan.neighbors[index] != ChunkPos.pack(x, z)) {
			mismatch("visit order");
		}
		if (WITNESS) VERIFIED_VISITS.increment();
	}

	public static void checkComplete(Plan plan) {
		if (plan.seen != NEIGHBORS) mismatch("visit count");
		int x = plan.origin.getMinBlockX(), z = plan.origin.getMinBlockZ();
		plan.bounds.verify(x, z, x + 15, z + 15);
	}

	public static void checkBounds(Plan plan, boolean original, BoundingBox box, int minX, int minZ, int maxX, int maxZ) {
		if (box.getClass() != BoundingBox.class) return;
		plan.bounds.add(box, null, original);
		if (plan.bounds.size == BATCH) plan.bounds.verify(minX, minZ, maxX, maxZ);
	}

	private static void mismatch(String field) {
		MISMATCHES.increment();
		Rustgen.warnOnce("structure references MISMATCH (" + field + "): verified Java stage retained");
	}
}
