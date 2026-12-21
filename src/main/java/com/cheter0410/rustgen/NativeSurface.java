package com.cheter0410.rustgen;

import com.cheter0410.rustgen.mixin.DensityBufferAccess;
import com.cheter0410.rustgen.mixin.MaterialSystemAccess;
import com.cheter0410.rustgen.mixin.LegacyFactoryAccess;
import com.cheter0410.rustgen.mixin.XoroshiroFactoryAccess;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.lang.reflect.Field;
import java.lang.reflect.RecordComponent;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.util.BitStorage;
import net.minecraft.util.Mth;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeManager;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.GlobalPalette;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.Palette;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.NoiseChunk;
import net.minecraft.world.level.levelgen.PositionalRandomFactory;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.WorldGenerationContext;
import net.minecraft.world.level.levelgen.XoroshiroRandomSource;
import net.minecraft.world.level.levelgen.densityfunction.DensityBuffer;
import net.minecraft.world.level.levelgen.densityfunction.DensitySampler;
import net.minecraft.world.level.levelgen.densityfunction.DensitySamplerSet;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.material.MaterialSystem;
import net.minecraft.world.level.levelgen.material.rule.MaterialRule;
import net.minecraft.world.level.levelgen.synth.Noise;
import org.jspecify.annotations.Nullable;

import static com.cheter0410.rustgen.SurfaceInput.*;

/** Runs {@code MaterialSystem.buildSurface} in native code (or verifies native against Java). */
public final class NativeSurface {
	public enum Mode {
		OFF, NATIVE, VERIFY
	}

	public static final Mode MODE = Mode.valueOf(System.getProperty("rustgen.mode", "native").toUpperCase());

	// callback ops, keep in sync with surface.rs
	private static final int OP_NOISE_2D = 1, OP_NOISE_3D = 2, OP_DENSITY = 3, OP_COLD_ENOUGH_TO_SNOW = 4, OP_MIN_SURFACE_LEVEL = 5,
		OP_SURFACE_SECONDARY = 6, OP_BAND_OFFSET = 7, OP_BADLANDS_START = 8, OP_ICEBERG = 9, OP_NOISE_BIOME = 10, OP_DENSITY_SLAB = 11;

	// statistics
	static final AtomicLong NATIVE_CHUNKS = new AtomicLong();
	static final AtomicLong FALLBACK_CHUNKS = new AtomicLong();
	static final AtomicLong VERIFIED_CHUNKS = new AtomicLong();
	static final AtomicLong MISMATCHED_CHUNKS = new AtomicLong();
	static final AtomicLong NATIVE_NANOS = new AtomicLong();
	static final AtomicLong JAVA_NANOS = new AtomicLong();
	static final AtomicLong CHANGES = new AtomicLong();
	static final AtomicLong NESTED = new AtomicLong();
	static final AtomicLong NATIVE_SLABS = new AtomicLong();
	static final AtomicLong SLABS_SKIPPED = new AtomicLong();
	static final AtomicLong SLABS_SAMPLED = new AtomicLong();
	private static final AtomicLong CHECKED_BANDS = new AtomicLong();
	private static final AtomicLong CHECKED_PILLARS = new AtomicLong();
	private static final AtomicLong CHECKED_ICEBERGS = new AtomicLong();
	/** -Drustgen.timing=true: per-phase / per-callback-op nanos and counts (slot 0..15 = ops, 16.. = phases) */
	static final boolean TIMING = Boolean.getBoolean("rustgen.timing");
	static final java.util.concurrent.atomic.AtomicLongArray T_NANOS = new java.util.concurrent.atomic.AtomicLongArray(32);
	static final java.util.concurrent.atomic.AtomicLongArray T_COUNT = new java.util.concurrent.atomic.AtomicLongArray(32);
	static final String[] T_NAMES = {"?", "noise2d", "noise3d", "density", "snow", "minSurface", "secondary", "bandOffset", "badlands", "iceberg",
		"noiseBiome", "densSlab", "", "", "", "", "prep", "export", "depth+hm", "nativeCall", "apply"};
	private static void t(int slot, long t0) {
		T_NANOS.addAndGet(slot, System.nanoTime() - t0);
		T_COUNT.incrementAndGet(slot);
	}

	public static final VarHandle CONTAINER_DATA;
	static final VarHandle CONTAINER_STRATEGY;
	static final MethodHandle DATA_STORAGE;
	static final MethodHandle DATA_PALETTE;
	static final MethodHandle DATA_CONFIGURATION;
	static final MethodHandle DATA_NEW;
	static final java.lang.reflect.Method GET_CONFIGURATION_FOR_BIT_COUNT;
	/** Write sections directly instead of replaying every change through setBlockState. */
	static final boolean DIRECT = Boolean.parseBoolean(System.getProperty("rustgen.direct", "true"));
	private static final Heightmap.Types[] HEIGHTMAP_TYPES = Heightmap.Types.values();

	static {
		try {
			Field f = PalettedContainer.class.getDeclaredField("data");
			CONTAINER_DATA = MethodHandles.privateLookupIn(PalettedContainer.class, MethodHandles.lookup()).unreflectVarHandle(f);
			Class<?> dataClass = f.getType();
			MethodHandles.Lookup dataLookup = MethodHandles.privateLookupIn(dataClass, MethodHandles.lookup());
			MethodHandle storage = null, palette = null, configuration = null;
			for (RecordComponent rc : dataClass.getRecordComponents()) {
				if (rc.getName().equals("storage")) {
					storage = dataLookup.unreflect(rc.getAccessor());
				} else if (rc.getName().equals("palette")) {
					palette = dataLookup.unreflect(rc.getAccessor());
				} else if (rc.getName().equals("configuration")) {
					configuration = dataLookup.unreflect(rc.getAccessor());
				}
			}
			DATA_CONFIGURATION = configuration.asType(java.lang.invoke.MethodType.methodType(Object.class, Object.class));
			DATA_NEW = dataLookup.findConstructor(dataClass,
					java.lang.invoke.MethodType.methodType(void.class, net.minecraft.world.level.chunk.Configuration.class, BitStorage.class, Palette.class))
				.asType(java.lang.invoke.MethodType.methodType(Object.class, Object.class, Object.class, Object.class));
			CONTAINER_STRATEGY = MethodHandles.privateLookupIn(PalettedContainer.class, MethodHandles.lookup())
				.unreflectVarHandle(PalettedContainer.class.getDeclaredField("strategy"));
			GET_CONFIGURATION_FOR_BIT_COUNT = net.minecraft.world.level.chunk.Strategy.class.getDeclaredMethod("getConfigurationForBitCount", int.class);
			GET_CONFIGURATION_FOR_BIT_COUNT.setAccessible(true);
			DATA_STORAGE = storage.asType(java.lang.invoke.MethodType.methodType(Object.class, Object.class));
			DATA_PALETTE = palette.asType(java.lang.invoke.MethodType.methodType(Object.class, Object.class));
		} catch (ReflectiveOperationException e) {
			throw new ExceptionInInitializerError(e);
		}
	}

	private static volatile boolean blocksReady;
	// ProgramKey already compares rule identity. The key itself is new for each chunk.
	private static final Map<ProgramKey, Object> PROGRAMS = new HashMap<>();
	private static final Object UNSUPPORTED = new Object();
	private static final ThreadLocal<Worker> WORKER = ThreadLocal.withInitial(Worker::new);

	private NativeSurface() {
	}

	// ---------------------------------------------------------------------------------------------------------------
	// entry points from MaterialSystemMixin
	// ---------------------------------------------------------------------------------------------------------------

	/** @return true if the surface was built natively and the Java implementation must be skipped. */
	public static boolean head(
		MaterialSystem system, RandomState randomState, BiomeManager biomeManager, WorldGenerationContext generationContext, ChunkAccess chunk,
		NoiseChunk noiseChunk, MaterialRule rule, @Nullable Set<Holder<Biome>> possibleBiomes
	) {
		if (MODE == Mode.OFF || !Native.AVAILABLE) {
			return false;
		}
		Worker w = WORKER.get();
		if (w.busy || w.verifyPending) {
			// re-entered on the same thread (e.g. a chunk task run while this thread waits inside a callback or inside the
			// Java surface pass of a chunk being verified): leave this chunk to Java and keep the outer state intact
			NESTED.incrementAndGet();
			Rustgen.warnOnce("re-entrant buildSurface on " + Thread.currentThread().getName() + " (outer " + w.currentChunk + ", inner " + chunk.getPos() + ")");
			return false;
		}
		w.currentChunk = chunk.getPos();
		long t0 = System.nanoTime();
		int result;
		w.busy = true;
		try {
			result = w.run(system, randomState, biomeManager, generationContext, chunk, noiseChunk, rule, possibleBiomes, MODE == Mode.VERIFY);
		} catch (Throwable t) {
			Rustgen.warnOnce("native surface failed, using Java: " + t);
			result = -100;
		} finally {
			w.busy = false;
		}
		long t1 = System.nanoTime();
		if (result < 0) {
			FALLBACK_CHUNKS.incrementAndGet();
			if (result != ProgramResult.UNSUPPORTED) {
				Rustgen.warnOnce("native surface returned error " + result + " for " + chunk.getPos() + ", using Java");
			}
			return false;
		}
		NATIVE_NANOS.addAndGet(t1 - t0);
		CHANGES.addAndGet(result);
		if (MODE == Mode.VERIFY) {
			w.verifyPending = true;
			w.javaStart = System.nanoTime();
			return false;
		}
		NATIVE_CHUNKS.incrementAndGet();
		Rustgen.maybeReport();
		return true;
	}

	public static void tail(ChunkAccess chunk) {
		if (MODE != Mode.VERIFY) {
			return;
		}
		Worker w = WORKER.get();
		if (!w.verifyPending || !chunk.getPos().equals(w.currentChunk)) {
			return;
		}
		w.verifyPending = false;
		JAVA_NANOS.addAndGet(System.nanoTime() - w.javaStart);
		try {
			w.verify(chunk);
		} catch (Throwable t) {
			Rustgen.warnOnce("verify failed: " + t);
		}
		Rustgen.maybeReport();
	}

	private static final int OP_MIN_SURFACE_BATCH = 31, OP_MIN_SURFACE_PLANE = 32; // Surface, not NativeFill
	private static final boolean PRELIMINARY_PLANE = Boolean.getBoolean("rustgen.surfacePreliminaryPlane")
		&& System.getenv("RUSTGEN_RECORD") == null;
	private static final boolean PRELIMINARY_BATCH = Boolean.getBoolean("rustgen.surfacePreliminaryBatch")
		&& System.getenv("RUSTGEN_RECORD") == null;
	private static final boolean PRELIMINARY_BATCH_WITNESS = Boolean.getBoolean("rustgen.surfacePreliminaryBatchWitness");
	private static final java.util.concurrent.atomic.LongAdder PRELIMINARY_BATCHES = new java.util.concurrent.atomic.LongAdder();
	private static final java.util.concurrent.atomic.LongAdder PRELIMINARY_PLANES = new java.util.concurrent.atomic.LongAdder();

	private static final class PreliminaryBatchBinding {
		static final @Nullable MethodHandle HANDLE = find();
		private static @Nullable MethodHandle find() {
			try {
				var symbols = Native.optionalSymbols();
				if (symbols == null) return null;
				var function = symbols.find("wg_build_surface_v6");
				if (function.isEmpty()) return null;
				return Linker.nativeLinker().downcallHandle(function.get(), FunctionDescriptor.of(
					ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS,
					ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.ADDRESS));
			} catch (Exception failure) {
				return null;
			}
		}
	}

	private static final class PreliminaryPlaneBinding {
		static final @Nullable MethodHandle HANDLE = find();
		private static @Nullable MethodHandle find() {
			try {
				var symbols = Native.optionalSymbols();
				if (symbols == null) return null;
				var function = symbols.find("wg_build_surface_v7");
				if (function.isEmpty()) return null;
				return Linker.nativeLinker().downcallHandle(function.get(), FunctionDescriptor.of(
					ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS,
					ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS));
			} catch (Exception failure) {
				return null;
			}
		}
	}

	/** Upcall target, see {@link Native#CALLBACK}. Must never throw. */
	static double callback(int op, int a, int b, int c, int d) {
		if (op >= NativeFill.FIRST_OP && op != OP_MIN_SURFACE_BATCH && op != OP_MIN_SURFACE_PLANE) {
			return NativeFill.callback(op, a, b, c, d);
		}
		Worker w = WORKER.get();
		try {
			return w.callback(op, a, b, c, d);
		} catch (Throwable t) {
			w.callbackError = t;
			return op == OP_MIN_SURFACE_BATCH || op == OP_MIN_SURFACE_PLANE ? -1.0 : 0.0;
		}
	}

	private static final class ProgramResult {
		static final int UNSUPPORTED = -1000;
	}

	private record ProgramKey(Object rule, int minGenY, int genDepth) {
		@Override
		public boolean equals(Object o) {
			return o instanceof ProgramKey k && k.rule == this.rule && k.minGenY == this.minGenY && k.genDepth == this.genDepth;
		}

		@Override
		public int hashCode() {
			return System.identityHashCode(this.rule) * 31 + this.minGenY * 7 + this.genDepth;
		}
	}

	private static ProgramWriter.@Nullable Compiled program(MaterialRule rule, WorldGenerationContext context) {
		Object root = rule;
		while (root instanceof MaterialRule.HolderHolder(Holder<MaterialRule> holder)) {
			root = holder.value();
		}
		ProgramKey key = new ProgramKey(root, context.getMinGenY(), context.getGenDepth());
		synchronized (PROGRAMS) {
			Object p = PROGRAMS.get(key);
			if (p == null) {
				try {
					p = ProgramWriter.compile(rule, context);
					Rustgen.LOGGER.info("[rustgen] compiled material rule program for minY={} depth={}", key.minGenY, key.genDepth);
				} catch (ProgramWriter.Unsupported e) {
					Rustgen.LOGGER.warn("[rustgen] material rules not supported natively, using Java: {}", e.getMessage());
					p = UNSUPPORTED;
				}
				PROGRAMS.put(key, p);
			}
			return p == UNSUPPORTED ? null : (ProgramWriter.Compiled) p;
		}
	}

	static void ensureBlocks() {
		if (blocksReady) {
			return;
		}
		synchronized (NativeSurface.class) {
			if (blocksReady) {
				return;
			}
			int n = Block.BLOCK_STATE_REGISTRY.size();
			try (Arena arena = Arena.ofConfined()) {
				MemorySegment flags = arena.allocate(n);
				MemorySegment owners = arena.allocate(ValueLayout.JAVA_INT, n);
				MemorySegment hmFlags = arena.allocate(n);
				for (int id = 0; id < n; id++) {
					BlockState s = Block.BLOCK_STATE_REGISTRY.byId(id);
					int f = 0;
					if (s.isAir()) {
						f |= 1;
					}
					if (!s.getFluidState().isEmpty()) {
						f |= 2;
					}
					if (s.is(Blocks.WATER)) {
						f |= 4;
					}
					if (s.is(Blocks.AIR)) {
						f |= 8;
					}
					if (s.isRandomlyTicking()) f |= 16;
					if (s.getFluidState().isRandomlyTicking()) f |= 32;
					flags.set(ValueLayout.JAVA_BYTE, id, (byte) f);
					owners.setAtIndex(ValueLayout.JAVA_INT, id, BuiltInRegistries.BLOCK.getId(s.getBlock()));
					int hf = 0;
					for (Heightmap.Types type : HEIGHTMAP_TYPES) {
						if (type.isOpaque().test(s)) {
							hf |= 1 << type.ordinal();
						}
					}
					hmFlags.set(ValueLayout.JAVA_BYTE, id, (byte) hf);
				}
				int r = (int) Native.INIT_BLOCKS.invokeExact(flags, owners, hmFlags, n);
				if (r != 0) {
					throw new IllegalStateException("block table already initialised with a different size");
				}
			} catch (RuntimeException e) {
				throw e;
			} catch (Throwable t) {
				throw new RuntimeException(t);
			}
			blocksReady = true;
		}
	}

	// ---------------------------------------------------------------------------------------------------------------
	// per-thread state
	// ---------------------------------------------------------------------------------------------------------------

	private static final class Worker {
		private final Arena arena = Arena.ofConfined();
		private final MemorySegment input = this.arena.allocate(SurfaceInput.SIZE, 8);
		private final MemorySegment heightmap = this.arena.allocate(ValueLayout.JAVA_INT, 256);
		private static final boolean NATIVE_NOISE = Boolean.parseBoolean(System.getProperty("rustgen.surfaceNoise", "true"));

		private static MemorySegment stack(Noise noise) {
			return NATIVE_NOISE && noise instanceof net.minecraft.world.level.levelgen.synth.NoiseStack s
				? NativeNoise.handle(s) : MemorySegment.NULL;
		}

		private final MemorySegment surfaceDepth = this.arena.allocate(ValueLayout.JAVA_INT, 256);
		private final MemorySegment outHeightmap = this.arena.allocate(ValueLayout.JAVA_INT, 256);
		private final MemorySegment cbOut = this.arena.allocate(ValueLayout.JAVA_DOUBLE, 4);
		private final MemorySegment report = this.arena.allocate(ValueLayout.JAVA_INT, 24);
		private MemorySegment secBits = MemorySegment.NULL, secPalOff, secPalLen, secDataOff;
		private MemorySegment palIds = MemorySegment.NULL;
		private MemorySegment data = MemorySegment.NULL;
		private MemorySegment possible = MemorySegment.NULL;
		private MemorySegment randomSeeds = MemorySegment.NULL;
		private long[] seedScratch = new long[0];
		private MemorySegment densPtrs = MemorySegment.NULL;
		private MemorySegment[] densBufs = new MemorySegment[0];
		private MemorySegment clayBands = MemorySegment.NULL;
		private MemorySegment changes = MemorySegment.NULL;
		private MemorySegment finalBlocks = MemorySegment.NULL;
		private final int[] palScratch = new int[4096];
		private final MemorySegment hmTypes = this.arena.allocate(ValueLayout.JAVA_INT, 8);
		private final MemorySegment hmValues = this.arena.allocate(ValueLayout.JAVA_INT, 8 * 256);
		private MemorySegment outCounts = MemorySegment.NULL;
		private MemorySegment outSecKind = MemorySegment.NULL, outSecPalOff = MemorySegment.NULL, outSecPalLen = MemorySegment.NULL,
			outSecDataOff = MemorySegment.NULL, outPal = MemorySegment.NULL, outData = MemorySegment.NULL, outPp = MemorySegment.NULL;
		private final Heightmap[] heightmaps = new Heightmap[8];
		private int hmCount;
		// verify: state captured before the Java pass
		private Object[] initialConfigs = new Object[0];
		private int[] initialPpSizes = new int[0];
		private boolean verifyDirect;
		private final BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();

		// callback context
		private MaterialSystem system;
		private MaterialSystemAccess sys;
		private BiomeManager biomeManager;
		private DensitySamplerSet samplers;
		private Noise[] noises = new Noise[0];
		private DensitySampler.Bound[] densityBounds = new DensitySampler.Bound[0];
		private DensityVolume preliminaryVolume;
		private final float[] constantColumn = new float[16];
		private @Nullable DensityBuffer preliminaryBuffer;
		private float[] preliminaryNative = new float[0];
		private boolean usePreliminaryNative;
		private boolean preliminaryBatch, preliminaryPlaneEnabled;
		private MemorySegment preliminaryPlane = MemorySegment.NULL;
		private int preliminaryBatchX, preliminaryBatchZ;
		private int seaLevel;
		private DensityVolume narrowed;
		private ProgramWriter.Compiled prog;
		@Nullable Throwable callbackError;

		boolean verifyPending;
		boolean busy;
		net.minecraft.world.level.ChunkPos currentChunk;
		long javaStart;
		private int verifyMinY;
		private int verifyHeight;

		/** Grow {@code seg} to hold {@code count} ints, keeping its contents. */
		private MemorySegment ints(MemorySegment seg, long count) {
			if (seg.byteSize() < count * 4) {
				MemorySegment grown = this.arena.allocate(ValueLayout.JAVA_INT, Math.max(count, seg.byteSize() / 4 * 2));
				MemorySegment.copy(seg, 0, grown, 0, seg.byteSize());
				return grown;
			}
			return seg;
		}

		/** Grow {@code seg} to hold {@code count} longs, keeping its contents. */
		private MemorySegment longs(MemorySegment seg, long count) {
			if (seg.byteSize() < count * 8) {
				MemorySegment grown = this.arena.allocate(ValueLayout.JAVA_LONG, Math.max(count, seg.byteSize() / 8 * 2));
				MemorySegment.copy(seg, 0, grown, 0, seg.byteSize());
				return grown;
			}
			return seg;
		}

		/** Export block sections into the native input. */
		private void exportSections(ChunkAccess chunk) throws Throwable {
			LevelChunkSection[] sections = chunk.getSections();
			int n = sections.length;
			this.secBits = this.ints(this.secBits, n);
			this.secPalOff = this.ints(this.secPalOff == null ? MemorySegment.NULL : this.secPalOff, n);
			this.secPalLen = this.ints(this.secPalLen == null ? MemorySegment.NULL : this.secPalLen, n);
			this.secDataOff = this.ints(this.secDataOff == null ? MemorySegment.NULL : this.secDataOff, n);
			int palTotal = 0;
			int dataTotal = 0;
			for (int s = 0; s < n; s++) {
				Object d = CONTAINER_DATA.getVolatile(sections[s].getStates());
				@SuppressWarnings("unchecked")
				Palette<BlockState> palette = (Palette<BlockState>) (Object) DATA_PALETTE.invokeExact(d);
				BitStorage storage = (BitStorage) (Object) DATA_STORAGE.invokeExact(d);
				int bits = storage.getBits();
				long[] raw = storage.getRaw();
				this.secBits.setAtIndex(ValueLayout.JAVA_INT, s, bits);
				this.secPalOff.setAtIndex(ValueLayout.JAVA_INT, s, palTotal);
				this.secDataOff.setAtIndex(ValueLayout.JAVA_INT, s, dataTotal);
				int palLen;
				if (palette instanceof GlobalPalette<BlockState>) {
					palLen = 0;
					if (bits == 0) {
						throw new IllegalStateException("global palette with zero bits");
					}
				} else {
					palLen = palette.getSize();
					for (int i = 0; i < palLen; i++) {
						this.palScratch[i] = Block.BLOCK_STATE_REGISTRY.getId(palette.valueFor(i));
					}
					this.palIds = this.ints(this.palIds, palTotal + palLen);
					MemorySegment.copy(this.palScratch, 0, this.palIds, ValueLayout.JAVA_INT, (long) palTotal * 4, palLen);
				}
				this.secPalLen.setAtIndex(ValueLayout.JAVA_INT, s, palLen);
				palTotal += palLen;
				if (raw.length > 0) {
					this.data = this.longs(this.data, dataTotal + raw.length);
					MemorySegment.copy(raw, 0, this.data, ValueLayout.JAVA_LONG, (long) dataTotal * 8, raw.length);
					dataTotal += raw.length;
				}
			}
			this.palIds = this.ints(this.palIds, Math.max(palTotal, 1));
			this.data = this.longs(this.data, Math.max(dataTotal, 1));
			p(this.input, SEC_BITS, this.secBits);
			p(this.input, SEC_PAL_OFF, this.secPalOff);
			p(this.input, SEC_PAL_LEN, this.secPalLen);
			p(this.input, SEC_DATA_OFF, this.secDataOff);
			p(this.input, PAL_IDS, this.palIds);
			p(this.input, DATA, this.data);
			i(this.input, SECTION_COUNT, n);
		}

		private long[] seedWords(int slots) {
			int words = Math.addExact(Math.multiplyExact(slots, 2), 2);
			// Do not pin an oversized datapack's temporary seed list to a worker.
			if (slots > 64) return new long[words];
			if (this.seedScratch.length < words) this.seedScratch = new long[words];
			return this.seedScratch;
		}

		private static boolean packSeeds(PositionalRandomFactory factory, long[] words, int offset) {
			if (factory.getClass() == net.minecraft.world.level.levelgen.LegacyRandomSource.LegacyPositionalRandomFactory.class) {
				words[offset] = ((LegacyFactoryAccess) factory).wg$seed();
				words[offset + 1] = 0L;
				return true;
			}
			if (!(factory instanceof XoroshiroRandomSource.XoroshiroPositionalRandomFactory)) return false;
			XoroshiroFactoryAccess a = (XoroshiroFactoryAccess) factory;
			words[offset] = a.wg$seedLo();
			words[offset + 1] = a.wg$seedHi();
			return true;
		}

		int run(
			MaterialSystem system, RandomState randomState, BiomeManager biomeManager, WorldGenerationContext generationContext, ChunkAccess chunk,
			NoiseChunk noiseChunk, MaterialRule rule, @Nullable Set<Holder<Biome>> possibleBiomes, boolean verify
		) throws Throwable {
			if (chunk.getClass() != ProtoChunk.class || chunk.getPersistedStatus().isOrAfter(ChunkStatus.INITIALIZE_LIGHT)) {
				return ProgramResult.UNSUPPORTED;
			}
			LevelHeightAccessor heightAccessor = chunk.getHeightAccessorForGeneration();
			int minY = chunk.getMinY();
			int height = chunk.getHeight();
			if (heightAccessor.getMinY() != minY || heightAccessor.getHeight() != height || chunk.getSections().length * 16 != height) {
				return ProgramResult.UNSUPPORTED;
			}
			long tPrep = TIMING ? System.nanoTime() : 0;
			ensureBlocks();
			ProgramWriter.Compiled prog = program(rule, generationContext);
			if (prog == null) {
				return ProgramResult.UNSUPPORTED;
			}
			MaterialSystemAccess sys = (MaterialSystemAccess) system;
			int randomSlotCount = prog.randoms().size();
			long[] words = this.seedWords(randomSlotCount);
			if (!packSeeds(sys.wg$noiseRandom(), words, 0)) return ProgramResult.UNSUPPORTED;
			boolean legacy = sys.wg$noiseRandom() instanceof LegacyFactoryAccess;
			for (int i = 0; i < randomSlotCount; i++) {
				var factory = randomState.getOrCreateRandomFactory(prog.randoms().get(i));
				if ((factory instanceof LegacyFactoryAccess) != legacy) return ProgramResult.UNSUPPORTED;
				if (!packSeeds(factory, words, 2 * i + 2)) return ProgramResult.UNSUPPORTED;
			}

			int minX = chunk.getPos().getMinBlockX();
			int minZ = chunk.getPos().getMinBlockZ();
			int maxY = minY + height - 1;
			MemorySegment in = this.input;

			// callback context
			this.system = system;
			this.sys = sys;
			this.biomeManager = biomeManager;
			this.samplers = noiseChunk.cachingSamplers();
			this.seaLevel = system.getSeaLevel();
			this.callbackError = null;
			if (this.noises.length < prog.noises().size()) {
				this.noises = new Noise[prog.noises().size()];
			}
			for (int i = 0; i < prog.noises().size(); i++) {
				this.noises[i] = randomState.getOrCreateNoise(prog.noises().get(i));
			}

			// MaterialSystem.buildSurface: narrowed volume up to the highest filled section
			int highestFilledSectionIndex = chunk.getHighestFilledSectionIndex();
			int maxBlockY = chunk.getSectionYFromSectionIndex(highestFilledSectionIndex) * 16 + 15;
			DensityVolume full = noiseChunk.volume();
			DensityVolume narrowed = new DensityVolume(full.sizeX(), Math.max(maxBlockY - full.minBlockY() + 1, 1), full.sizeZ(), full.minBlockX(),
				full.minBlockY(), full.minBlockZ());
			this.preliminaryVolume = new DensityVolume(narrowed.sizeX(), 1, narrowed.sizeZ(), narrowed.minBlockX(), 0, narrowed.minBlockZ());
			this.preliminaryBuffer = null;
			this.usePreliminaryNative = false;
			this.narrowed = narrowed;
			this.prog = prog;

			// density slots (OreVeinRule: density + richness prefilled over the narrowed volume, filler gap sampled lazily)
			int nd = prog.densities().size();
			if (this.densityBounds.length < nd) {
				this.densityBounds = new DensitySampler.Bound[nd];
				this.veinPlans = new VeinPlan[nd];
				this.densBufs = java.util.Arrays.copyOf(this.densBufs, nd);
			}
			if (this.densPtrs.byteSize() < Math.max(nd, 1) * 8L) {
				this.densPtrs = this.arena.allocate(ValueLayout.ADDRESS, Math.max(nd, 1));
			}
			for (int i = 0; i < nd; i++) {
				DensitySampler.Bound bound = this.samplers.get(prog.densities().get(i));
				this.densityBounds[i] = bound;
				if (prog.prefill()[i]) {
					// filled lazily, one 16-high slab at a time (OP_DENSITY_SLAB)
					if (this.densBufs[i] == null || this.densBufs[i].byteSize() < (long) narrowed.size() * 4) {
						this.densBufs[i] = this.arena.allocate(ValueLayout.JAVA_FLOAT, narrowed.size());
					}
					this.densPtrs.setAtIndex(ValueLayout.ADDRESS, i, this.densBufs[i]);
				} else {
					this.densPtrs.setAtIndex(ValueLayout.ADDRESS, i, MemorySegment.NULL);
				}
			}

			if (TIMING) t(16, tPrep);
			long tExp = TIMING ? System.nanoTime() : 0;
			this.exportSections(chunk);
			if (TIMING) t(17, tExp);
			long tDepth = TIMING ? System.nanoTime() : 0;
			MemorySegment depthStack = stack(sys.wg$surfaceNoise());
			boolean nativeDepth = depthStack.address() != 0;
			if (nativeDepth) {
				Native.DEPTH.invokeExact(depthStack, minX, minZ, words[0], words[1], legacy ? 1 : 0, this.surfaceDepth);
			}

			for (int z = 0; z < 16; z++) {
				for (int x = 0; x < 16; x++) {
					int col = x + z * 16;
					this.heightmap.setAtIndex(ValueLayout.JAVA_INT, col, chunk.getHeight(Heightmap.Types.WORLD_SURFACE_WG, x, z) + 1);
					if (!nativeDepth || verify) {
						int depth = sys.wg$getSurfaceDepth(minX + x, minZ + z);
						if (nativeDepth && this.surfaceDepth.getAtIndex(ValueLayout.JAVA_INT, col) != depth) {
							MISMATCHED_CHUNKS.incrementAndGet();
							Rustgen.warnOnce("surface depth MISMATCH");
						}
						this.surfaceDepth.setAtIndex(ValueLayout.JAVA_INT, col, depth);
					}
				}
			}

			if (TIMING) t(18, tDepth);
			int nPossible = -1;
			if (possibleBiomes != null) {
				nPossible = possibleBiomes.size();
				this.possible = this.ints(this.possible, Math.max(nPossible, 1));
				int k = 0;
				for (Holder<Biome> b : possibleBiomes) {
					this.possible.setAtIndex(ValueLayout.JAVA_INT, k++, BiomeIds.id(b));
				}
			}

			this.randomSeeds = this.longs(this.randomSeeds, Math.max(randomSlotCount * 2, 2));
			MemorySegment.copy(words, 2, this.randomSeeds, ValueLayout.JAVA_LONG, 0, randomSlotCount * 2);

			BlockState[] bands = sys.wg$clayBands();
			this.clayBands = this.ints(this.clayBands, bands.length);
			for (int k = 0; k < bands.length; k++) {
				this.clayBands.setAtIndex(ValueLayout.JAVA_INT, k, Block.BLOCK_STATE_REGISTRY.getId(bands[k]));
			}

			int cap = 2 * 3 * 256 * height;
			this.changes = this.ints(this.changes, cap);
			int nSec = chunk.getSections().length;

			// heightmaps maintained by ProtoChunk.setBlockState for this status; the direct path needs all of them primed
			boolean direct = DIRECT;
			this.hmCount = 0;
			if (direct) {
				Map<Heightmap.Types, Heightmap> existing = ((com.cheter0410.rustgen.mixin.ChunkAccessAccess) chunk).wg$heightmaps();
				for (Heightmap.Types type : chunk.getPersistedStatus().heightmapsAfter()) {
					Heightmap hm = existing.get(type);
					if (hm == null || this.hmCount == 8) {
						direct = false;
						break;
					}
					this.heightmaps[this.hmCount] = hm;
					this.hmTypes.setAtIndex(ValueLayout.JAVA_INT, this.hmCount, type.ordinal());
					for (int z = 0; z < 16; z++) {
						for (int x = 0; x < 16; x++) {
							this.hmValues.setAtIndex(ValueLayout.JAVA_INT, this.hmCount * 256L + x + z * 16, hm.getFirstAvailable(x, z));
						}
					}
					this.hmCount++;
				}
			}
			if (!direct) {
				this.hmCount = 0;
			}
			i(in, HM_COUNT, this.hmCount);
			p(in, HM_TYPES, this.hmTypes);
			p(in, HM_VALUES, this.hmValues);
			if (direct) {
				this.outSecKind = this.ints(this.outSecKind, nSec);
				this.outSecPalOff = this.ints(this.outSecPalOff, nSec);
				this.outSecPalLen = this.ints(this.outSecPalLen, nSec);
				this.outSecDataOff = this.ints(this.outSecDataOff, nSec);
				this.outPal = this.ints(this.outPal, 256L * nSec);
				this.outData = this.longs(this.outData, 2048L * nSec);
			}
			this.outPp = this.ints(this.outPp, 3L * 256 * height);
			p(in, OUT_SEC_KIND, direct ? this.outSecKind : MemorySegment.NULL);
			p(in, OUT_SEC_PAL_OFF, this.outSecPalOff);
			p(in, OUT_SEC_PAL_LEN, this.outSecPalLen);
			p(in, OUT_SEC_DATA_OFF, this.outSecDataOff);
			p(in, OUT_PAL, this.outPal);
			i(in, OUT_PAL_CAP, direct ? 256 * nSec : 0);
			p(in, OUT_DATA, this.outData);
			i(in, OUT_DATA_CAP, direct ? 2048 * nSec : 0);
			p(in, OUT_PP, this.outPp);
			i(in, OUT_PP_CAP, 3 * 256 * height);
			this.outCounts = this.ints(this.outCounts, 4L + 4L * nSec);
			p(in, OUT_COUNTS, this.outCounts);
			if (verify) {
				this.verifyDirect = direct;
				if (this.initialConfigs.length < nSec) {
					this.initialConfigs = new Object[nSec];
					this.initialPpSizes = new int[nSec];
				}
				it.unimi.dsi.fastutil.shorts.ShortList[] ppLists = chunk.getPostProcessing();
				for (int k = 0; k < nSec; k++) {
					this.initialConfigs[k] = DATA_CONFIGURATION.invokeExact(CONTAINER_DATA.getVolatile(chunk.getSections()[k].getStates()));
					this.initialPpSizes[k] = ppLists[k] == null ? 0 : ppLists[k].size();
				}
			}
			if (verify) {
				this.finalBlocks = this.ints(this.finalBlocks, 256L * height);
			}

			int bqX0 = (minX - 2) >> 2, bqZ0 = (minZ - 2) >> 2, bqY0 = (minY - 2) >> 2;
			int bqX1 = ((minX + 13) >> 2) + 1, bqZ1 = ((minZ + 13) >> 2) + 1, bqY1 = ((maxY + 1 - 2) >> 2) + 1;

			i(in, MIN_Y, minY);
			i(in, HEIGHT, height);
			i(in, CHUNK_MIN_X, minX);
			i(in, CHUNK_MIN_Z, minZ);
			i(in, SEA_LEVEL, this.seaLevel);
			i(in, DEFAULT_BLOCK, Block.BLOCK_STATE_REGISTRY.getId(sys.wg$defaultBlock()));
			i(in, SNOW_BLOCK, Block.BLOCK_STATE_REGISTRY.getId(Blocks.SNOW_BLOCK.defaultBlockState()));
			i(in, PACKED_ICE, Block.BLOCK_STATE_REGISTRY.getId(Blocks.PACKED_ICE.defaultBlockState()));
			i(in, UPDATE_HEIGHTMAP, chunk.getPersistedStatus().heightmapsAfter().contains(Heightmap.Types.WORLD_SURFACE_WG) ? 1 : 0);
			i(in, WAY_BELOW_MIN_Y, DimensionType.WAY_BELOW_MIN_Y);
			p(in, HEIGHTMAP, this.heightmap);
			p(in, SURFACE_DEPTH, this.surfaceDepth);
			l(in, BIOME_ZOOM_SEED, ((com.cheter0410.rustgen.mixin.BiomeManagerAccess) biomeManager).wg$seed());
			i(in, BQ_X0, bqX0);
			i(in, BQ_Y0, bqY0);
			i(in, BQ_Z0, bqZ0);
			i(in, BQ_NX, bqX1 - bqX0 + 1);
			i(in, BQ_NY, bqY1 - bqY0 + 1);
			i(in, BQ_NZ, bqZ1 - bqZ0 + 1);
			p(in, POSSIBLE_BIOMES, nPossible < 0 ? MemorySegment.NULL : this.possible);
			i(in, POSSIBLE_BIOMES_LEN, nPossible);
			p(in, RANDOM_SEEDS, this.randomSeeds);
			i(in, RANDOM_SLOT_COUNT, randomSlotCount);
			l(in, NOISE_RANDOM_LO, words[0]);
			l(in, NOISE_RANDOM_HI, words[1]);
			i(in, DENS_SIZE_X, narrowed.sizeX());
			i(in, DENS_SIZE_Y, narrowed.sizeY());
			i(in, DENS_SIZE_Z, narrowed.sizeZ());
			i(in, DENS_MIN_X, narrowed.minBlockX());
			i(in, DENS_MIN_Y, narrowed.minBlockY());
			i(in, DENS_MIN_Z, narrowed.minBlockZ());
			p(in, DENS_PTRS, this.densPtrs);
			i(in, DENS_SLOT_COUNT, nd);
			p(in, CLAY_BANDS, this.clayBands);
			i(in, CLAY_BANDS_LEN, bands.length);
			p(in, OUT_CHANGES, this.changes);
			i(in, OUT_CHANGES_CAP, cap);
			p(in, OUT_FINAL, verify ? this.finalBlocks : MemorySegment.NULL);
			p(in, OUT_HEIGHTMAP, verify ? this.outHeightmap : MemorySegment.NULL);
			p(in, CALLBACK, Native.CALLBACK);
			p(in, CB_OUT, this.cbOut);

			long tCall = TIMING ? System.nanoTime() : 0;
			this.cbNanos = 0;
			int noiseSlots = prog.noises().size();
			long icebergBase = 1L + noiseSlots + (prog.badlands() ? 4 : 0);
			long entries = icebergBase + (prog.iceberg() ? 3 : 0);
			if (noiseTable.byteSize() < entries * ValueLayout.ADDRESS.byteSize()) {
				noiseTable = arena.allocate(ValueLayout.ADDRESS, entries);
			}
			noiseTable.setAtIndex(ValueLayout.ADDRESS, 0, stack(sys.wg$surfaceSecondaryNoise()));
			for (int k = 0; k < noiseSlots; k++) {
				noiseTable.setAtIndex(ValueLayout.ADDRESS, 1 + k, stack(this.noises[k]));
			}
			if (prog.badlands()) {
				// BAD1, in the order expected by surface/badlands.rs. Use the actual MaterialSystem
				// noises, not a second registry lookup. Missing handles fall back per operation.
				noiseTable.setAtIndex(ValueLayout.ADDRESS, noiseSlots + 1L, stack(sys.wg$clayBandsOffsetNoise()));
				noiseTable.setAtIndex(ValueLayout.ADDRESS, noiseSlots + 2L, stack(sys.wg$badlandsSurfaceNoise()));
				noiseTable.setAtIndex(ValueLayout.ADDRESS, noiseSlots + 3L, stack(sys.wg$badlandsPillarNoise()));
				noiseTable.setAtIndex(ValueLayout.ADDRESS, noiseSlots + 4L, stack(sys.wg$badlandsPillarRoofNoise()));
			}
			if (prog.iceberg()) {
				noiseTable.setAtIndex(ValueLayout.ADDRESS, icebergBase, stack(sys.wg$icebergSurfaceNoise()));
				noiseTable.setAtIndex(ValueLayout.ADDRESS, icebergBase + 1, stack(sys.wg$icebergPillarNoise()));
				noiseTable.setAtIndex(ValueLayout.ADDRESS, icebergBase + 2, stack(sys.wg$icebergPillarRoofNoise()));
			}
			MemorySegment veins = prepareVeins(nd, verify || NativeRouter.VERIFY);
			boolean allowPreliminary = !verify && !NativeRouter.VERIFY && !NativeRouter.VERIFY_PRELIMINARY;
			MethodHandle plane = PRELIMINARY_PLANE && allowPreliminary && coversPreliminaryPlane(minX, minZ)
				? PreliminaryPlaneBinding.HANDLE : null;
			MethodHandle batch = plane == null && PRELIMINARY_BATCH && allowPreliminary && coversPreliminaryChunk(minX, minZ)
				? PreliminaryBatchBinding.HANDLE : null;
			this.preliminaryBatch = batch != null;
			this.preliminaryPlaneEnabled = plane != null;
			this.preliminaryBatchX = minX;
			this.preliminaryBatchZ = minZ;
			int n;
			if (plane != null) {
				if (this.preliminaryPlane.address() == 0) this.preliminaryPlane = arena.allocate(ValueLayout.JAVA_FLOAT, 256);
				n = (int) plane.invokeExact(prog.handle(), in, veins, legacy ? 1 : 0, noiseTable, this.preliminaryPlane);
			} else {
				MethodHandle build = this.preliminaryBatch ? batch : Native.BUILD_SURFACE;
				n = (int) build.invokeExact(prog.handle(), in, veins, legacy ? 1 : 0, noiseTable);
			}
			if (n >= 0) {
				if (outCounts.getAtIndex(ValueLayout.JAVA_INT, 1) != 0) {
					MISMATCHED_CHUNKS.incrementAndGet();
					Rustgen.warnOnce("surface MISMATCH (1 = ore, 2 = noise): " + outCounts.getAtIndex(ValueLayout.JAVA_INT, 1));
				}
				int skipped = outCounts.getAtIndex(ValueLayout.JAVA_INT, 2);
				int sampled = outCounts.getAtIndex(ValueLayout.JAVA_INT, 3);
				NATIVE_SLABS.addAndGet(skipped + sampled);
				if (!verify && !NativeRouter.VERIFY) {
					SLABS_SKIPPED.addAndGet(skipped);
					SLABS_SAMPLED.addAndGet(sampled);
				}
			}
			if (TIMING) {
				T_NANOS.addAndGet(19, System.nanoTime() - tCall - this.cbNanos);
				T_COUNT.incrementAndGet(19);
			}
			if (this.callbackError != null) {
				Rustgen.warnOnce("callback threw: " + this.callbackError);
				return -50;
			}
			if (n < 0) {
				return n;
			}
			if (verify) {
				this.verifyMinY = minY;
				this.verifyHeight = height;
				return n;
			}

			if (direct) {
				try {
					long tA = TIMING ? System.nanoTime() : 0;
					this.applyDirect(chunk, minX, minY, minZ);
					if (TIMING) t(20, tA);
					return n;
				} catch (IllegalStateException e) {
					Rustgen.warnOnce("direct section output not usable, applying changes one by one: " + e.getMessage());
				}
			}

			// apply the changes in order, exactly like the BlockColumn in MaterialSystem.buildSurface
			BlockPos.MutableBlockPos p = this.pos;
			for (int k = 0; k < n; k++) {
				int packed = this.changes.getAtIndex(ValueLayout.JAVA_INT, 2L * k);
				BlockState state = Block.BLOCK_STATE_REGISTRY.byId(this.changes.getAtIndex(ValueLayout.JAVA_INT, 2L * k + 1));
				int col = packed & 255;
				p.set(minX + (col & 15), (packed >> 8) + minY, minZ + (col >> 4));
				chunk.setBlockState(p, state);
				if (!state.getFluidState().isEmpty()) {
					chunk.markPosForPostProcessing(p);
				}
			}
			return n;
		}

		/** Install the containers, heightmaps and post-processing marks native computed. */
		private void applyDirect(ChunkAccess chunk, int minX, int minY, int minZ) throws Throwable {
			LevelChunkSection[] sections = chunk.getSections();
			Object[] built = new Object[sections.length];
			for (int s = 0; s < sections.length; s++) {
				int kind = this.outSecKind.getAtIndex(ValueLayout.JAVA_INT, s);
				if (kind != -1) {
					built[s] = this.buildData(sections[s].getStates(), s, kind);
				}
			}
			for (int s = 0; s < sections.length; s++) {
				if (built[s] != null) {
					CONTAINER_DATA.setVolatile(sections[s].getStates(), built[s]);
					SectionIo.addAntiXrayPresets(sections[s].getStates());
					SectionIo.installCounts(sections[s], this.outCounts, s);
				}
			}
			for (int k = 0; k < this.hmCount; k++) {
				Heightmap hm = this.heightmaps[k];
				HeightmapAccessBridge.set(hm, this.hmValues, k);
			}
			int nPp = this.outCounts.getAtIndex(ValueLayout.JAVA_INT, 0);
			BlockPos.MutableBlockPos p = this.pos;
			for (int k = 0; k < nPp; k++) {
				int packed = this.outPp.getAtIndex(ValueLayout.JAVA_INT, k);
				int col = packed & 255;
				p.set(minX + (col & 15), (packed >> 8) + minY, minZ + (col >> 4));
				chunk.markPosForPostProcessing(p);
			}
		}

		/** A {@code PalettedContainer.Data} for section {@code s} from the native output. */
		private Object buildData(PalettedContainer<BlockState> container, int s, int kind) throws Throwable {
			@SuppressWarnings("unchecked")
			net.minecraft.world.level.chunk.Strategy<BlockState> strategy = (net.minecraft.world.level.chunk.Strategy<BlockState>) CONTAINER_STRATEGY.get(container);
			int lookup = kind & 0xFFFF;
			int packedBits = kind >>> 16;
			net.minecraft.world.level.chunk.Configuration configuration = lookup == 1000
				? (net.minecraft.world.level.chunk.Configuration) (Object) DATA_CONFIGURATION.invokeExact(CONTAINER_DATA.getVolatile(container))
				: (net.minecraft.world.level.chunk.Configuration) GET_CONFIGURATION_FOR_BIT_COUNT.invoke(strategy, lookup);
			if (configuration.bitsInMemory() != packedBits) {
				throw new IllegalStateException("configuration " + configuration + " for bits " + lookup + " does not use " + packedBits + " bits");
			}
			int palOff = this.outSecPalOff.getAtIndex(ValueLayout.JAVA_INT, s);
			int palLen = this.outSecPalLen.getAtIndex(ValueLayout.JAVA_INT, s);
			java.util.List<BlockState> entries = new java.util.ArrayList<>(palLen);
			for (int k = 0; k < palLen; k++) {
				entries.add(Block.BLOCK_STATE_REGISTRY.byId(this.outPal.getAtIndex(ValueLayout.JAVA_INT, palOff + k)));
			}
			Palette<BlockState> palette = configuration.createPalette(strategy, entries);
			int bits = configuration.bitsInMemory();
			BitStorage storage;
			if (bits == 0) {
				storage = new net.minecraft.util.ZeroBitStorage(4096);
			} else {
				int perLong = 64 / bits;
				long[] raw = new long[(4096 + perLong - 1) / perLong];
				MemorySegment.copy(this.outData, ValueLayout.JAVA_LONG, (long) this.outSecDataOff.getAtIndex(ValueLayout.JAVA_INT, s) * 8, raw, 0, raw.length);
				storage = new net.minecraft.util.SimpleBitStorage(bits, 4096, raw);
			}
			return DATA_NEW.invokeExact((Object) configuration, (Object) storage, (Object) palette);
		}

		void verify(ChunkAccess chunk) throws Throwable {
			this.exportSections(chunk);
			i(this.input, MIN_Y, this.verifyMinY);
			i(this.input, HEIGHT, this.verifyHeight);
			int mismatches = (int) Native.COMPARE.invokeExact(this.input, this.finalBlocks, this.report);
			int hmMismatch = 0;
			for (int z = 0; z < 16; z++) {
				for (int x = 0; x < 16; x++) {
					int expected = this.outHeightmap.getAtIndex(ValueLayout.JAVA_INT, x + z * 16);
					if (chunk.getHeight(Heightmap.Types.WORLD_SURFACE_WG, x, z) + 1 != expected) {
						hmMismatch++;
					}
				}
			}
			// exact container layout (configuration, palette order, packed storage) of every section native changed
			int containerMismatch = 0;
			String firstContainer = "";
			LevelChunkSection[] sections = chunk.getSections();
			if (this.verifyDirect) {
				for (int s = 0; s < sections.length; s++) {
					int kind = this.outSecKind.getAtIndex(ValueLayout.JAVA_INT, s);
					if (kind == -1) {
						continue;
					}
					PalettedContainer<BlockState> container = sections[s].getStates();
					Object javaData = CONTAINER_DATA.getVolatile(container);
					Object nativeData;
					if ((kind & 0xFFFF) == 1000) {
						// keep: compare against the configuration the section had before the Java pass
						Object saved = CONTAINER_DATA.getVolatile(container);
						nativeData = this.buildData(container, s, kind);
						if (DATA_CONFIGURATION.invokeExact(nativeData) != this.initialConfigs[s]) {
							containerMismatch++;
						}
					} else {
						nativeData = this.buildData(container, s, kind);
					}
					String diff = diffData(javaData, nativeData);
					if (diff == null) diff = SectionIo.verifyCounts(sections[s], this.outCounts, s);
					if (diff != null) {
						containerMismatch++;
						if (firstContainer.isEmpty()) {
							firstContainer = " section " + s + ": " + diff;
						}
					}
				}
				// all heightmaps of the status
				for (int k = 0; k < this.hmCount; k++) {
					for (int z = 0; z < 16; z++) {
						for (int x = 0; x < 16; x++) {
							if (this.heightmaps[k].getFirstAvailable(x, z) != this.hmValues.getAtIndex(ValueLayout.JAVA_INT, k * 256L + x + z * 16)) {
								hmMismatch++;
							}
						}
					}
				}
			}
			// post-processing marks appended by the pass, in order
			int ppMismatch = 0;
			it.unimi.dsi.fastutil.shorts.ShortList[] ppLists = chunk.getPostProcessing();
			int nPp = this.outCounts.getAtIndex(ValueLayout.JAVA_INT, 0);
			int[] cursor = this.initialPpSizes.clone();
			for (int k = 0; k < nPp; k++) {
				int packed = this.outPp.getAtIndex(ValueLayout.JAVA_INT, k);
				int col = packed & 255;
				int yRel = packed >> 8;
				int sec = yRel >> 4;
				short expected = ProtoChunk.packOffsetCoordinates(this.pos.set(col & 15, yRel + this.verifyMinY, col >> 4));
				if (ppLists[sec] == null || cursor[sec] >= ppLists[sec].size() || ppLists[sec].getShort(cursor[sec]) != expected) {
					ppMismatch++;
				}
				cursor[sec]++;
			}
			for (int sec = 0; sec < ppLists.length; sec++) {
				if ((ppLists[sec] == null ? 0 : ppLists[sec].size()) != cursor[sec]) {
					ppMismatch++;
				}
			}
			VERIFIED_CHUNKS.incrementAndGet();
			if (containerMismatch != 0 || ppMismatch != 0) {
				MISMATCHED_CHUNKS.incrementAndGet();
				Rustgen.LOGGER.warn("[rustgen] LAYOUT MISMATCH in {}: {} containers, {} heightmap values, {} post-processing{}", chunk.getPos(),
					containerMismatch, hmMismatch, ppMismatch, firstContainer);
			} else if (mismatches != 0 || hmMismatch != 0) {
				MISMATCHED_CHUNKS.incrementAndGet();
				StringBuilder sb = new StringBuilder();
				for (int k = 0; k < Math.min(Math.max(mismatches, 0), 8); k++) {
					int packed = this.report.getAtIndex(ValueLayout.JAVA_INT, 3L * k);
					int col = packed & 255;
					sb.append(String.format(" [%d,%d,%d native=%s java=%s]", (col & 15), (packed >> 8) + this.verifyMinY, (col >> 4),
						Block.BLOCK_STATE_REGISTRY.byId(this.report.getAtIndex(ValueLayout.JAVA_INT, 3L * k + 1)),
						Block.BLOCK_STATE_REGISTRY.byId(this.report.getAtIndex(ValueLayout.JAVA_INT, 3L * k + 2))));
				}
				Rustgen.LOGGER.warn("[rustgen] MISMATCH in {}: {} blocks, {} heightmap columns{}", chunk.getPos(), mismatches, hmMismatch, sb);
			}
		}

		/** null if equal, else a description of the first difference */
		private static @Nullable String diffData(Object javaData, Object nativeData) throws Throwable {
			Object jc = DATA_CONFIGURATION.invokeExact(javaData);
			Object nc = DATA_CONFIGURATION.invokeExact(nativeData);
			if (!jc.equals(nc)) {
				return "configuration java=" + jc + " native=" + nc;
			}
			@SuppressWarnings("unchecked")
			Palette<BlockState> jp = (Palette<BlockState>) (Object) DATA_PALETTE.invokeExact(javaData);
			@SuppressWarnings("unchecked")
			Palette<BlockState> np = (Palette<BlockState>) (Object) DATA_PALETTE.invokeExact(nativeData);
			if (!(jp instanceof GlobalPalette<BlockState>)) {
				if (jp.getSize() != np.getSize()) {
					return "palette size java=" + jp.getSize() + " native=" + np.getSize();
				}
				for (int k = 0; k < jp.getSize(); k++) {
					if (jp.valueFor(k) != np.valueFor(k)) {
						return "palette[" + k + "] java=" + jp.valueFor(k) + " native=" + np.valueFor(k);
					}
				}
			}
			long[] jr = ((BitStorage) (Object) DATA_STORAGE.invokeExact(javaData)).getRaw();
			long[] nr = ((BitStorage) (Object) DATA_STORAGE.invokeExact(nativeData)).getRaw();
			if (!java.util.Arrays.equals(jr, nr)) {
				return "storage differs";
			}
			return null;
		}

		private long cbNanos;

		double callback(int op, int a, int b, int c, int d) {
			if (!TIMING) {
				return this.callback0(op, a, b, c, d);
			}
			long t0 = System.nanoTime();
			double r = this.callback0(op, a, b, c, d);
			long dt = System.nanoTime() - t0;
			this.cbNanos += dt;
			T_NANOS.addAndGet(op, dt);
			T_COUNT.incrementAndGet(op);
			return r;
		}

		private double callback0(int op, int a, int b, int c, int d) {
			switch (op) {
				case OP_NOISE_2D:
					return this.noises[a].get(b, 0.0, c);
				case OP_NOISE_3D:
					return this.noises[a].get(b, c, d);
				case OP_DENSITY:
					return this.densityBounds[a].sampleValue(b, c, d);
				case OP_COLD_ENOUGH_TO_SNOW:
					return NativeBiomeTemperature.coldEnoughToSnow(BiomeIds.holder(a).value(), this.pos.set(b, c, d), this.seaLevel) ? 1.0 : 0.0;
				case OP_MIN_SURFACE_LEVEL:
					return this.minSurfaceLevel(a, b, c);
				case OP_MIN_SURFACE_BATCH:
					return this.minSurfaceBatch(a, b, c, d);
				case OP_MIN_SURFACE_PLANE:
					return this.minSurfacePlane(a, b, c, d);
				case OP_SURFACE_SECONDARY:
					return this.sys.wg$getSurfaceSecondary(a, b);
				case OP_BAND_OFFSET:
					// c == 1 only when Rust has a native sample and asks for its verify reference.
					if (c == 1 && CHECKED_BANDS.getAndIncrement() == 0) {
						Rustgen.LOGGER.info("[rustgen] BAD1 verify reached native clay-band offset");
					}
					return Math.round(this.sys.wg$clayBandsOffsetNoise().get(a, 0.0, b) * 4.0F);
				case OP_BADLANDS_START:
					if (c == 1 && CHECKED_PILLARS.getAndIncrement() == 0) {
						Rustgen.LOGGER.info("[rustgen] BAD1 verify reached native eroded-badlands start");
					}
					return this.badlandsStart(a, b);
				case OP_ICEBERG:
					Biome biome = BiomeIds.holder(a).value();
					if (d == 1) {
						return NativeBiomeTemperature.meltsIceberg(biome, this.pos.set(b, this.seaLevel, c), this.seaLevel) ? 1.0 : 0.0;
					}
					if (d == 2) {
						this.cbOut.setAtIndex(ValueLayout.JAVA_DOUBLE, 2, -1.0); // no temperature query
						if (CHECKED_ICEBERGS.getAndIncrement() == 0) {
							Rustgen.LOGGER.info("[rustgen] ICE1 verify reached native iceberg geometry");
						}
					}
					return this.iceberg(biome, b, c, d == 2);
				case OP_NOISE_BIOME:
					return BiomeIds.encoded(this.biomeManager.getNoiseBiomeAtQuart(a, b, c));
				case OP_DENSITY_SLAB:
					this.fillDensitySlab(a, b);
					return 0.0;
				default:
					throw new IllegalArgumentException("unknown callback op " + op);
			}
		}

		// Samplers are shared across chunks, contexts are bound per chunk. Only
		// keep the former in the program cache. Native handles live for the JVM.
		private static final Map<DensitySampler, VeinPlan> VEINS = new java.util.IdentityHashMap<>();
		private record VeinPlan(NativeRouter.Prog prog, DensitySampler[] roots) {
		}

		private static synchronized VeinPlan plan(DensitySampler sampler) {
			VeinPlan found = VEINS.get(sampler);
			if (found != null || VEINS.size() >= 64) return found;
			DensitySampler[] roots = {sampler};
			var result = new VeinPlan(NativeRouter.translate(roots), roots);
			VEINS.put(sampler, result);
			return result;
		}

		private VeinPlan[] veinPlans = new VeinPlan[0];
		private MemorySegment noiseTable = MemorySegment.NULL;
		private MemorySegment veinTable = MemorySegment.NULL;

		private MemorySegment prepareVeins(int count, boolean verify) {
			if (!NativeRouter.ENABLED || count == 0) return MemorySegment.NULL;
			if (veinTable.byteSize() < count * 16L) {
				veinTable = arena.allocate(16L * count, 8);
			}
			for (int i = 0; i < count; i++) {
				long base = i * 16L;
				veinTable.set(ValueLayout.ADDRESS, base, MemorySegment.NULL);
				if (!prog.prefill()[i]) continue;
				DensitySampler sampler = densityBounds[i].sampler();
				VeinPlan cached = veinPlans[i];
				if (cached == null || cached.roots[0] != sampler) {
					cached = veinPlans[i] = plan(sampler);
				}
				if (cached == null || !NativeRouter.usable(cached.prog)
						|| cached.prog.hasBlend() || cached.prog.slots().length != 0) continue;
				veinTable.set(ValueLayout.ADDRESS, base, cached.prog.handle());
				veinTable.set(ValueLayout.JAVA_INT, base + 8, cached.prog.roots().get(sampler));
				veinTable.set(ValueLayout.JAVA_INT, base + 12, verify ? 1 : 0);
			}
			return veinTable;
		}

		/**
		 * Fill slab {@code slab} (16 blocks high) of the prefilled density buffer of {@code slot}. Equivalent to the
		 * whole-volume prefill in {@code MaterialRuleContext.getDensitiesInChunk}: interpolation cells are anchored to the
		 * absolute block grid, so a sub-volume aligned to 16 blocks yields the same values.
		 */
		private void fillDensitySlab(int slot, int slab) {
			DensityVolume nv = this.narrowed;
			int y0 = slab * 16;
			int sy = Math.min(16, nv.sizeY() - y0);
			int sx = nv.sizeX();
			int sz = nv.sizeZ();
			DensityVolume v = new DensityVolume(sx, sy, sz, nv.minBlockX(), nv.minBlockY() + y0, nv.minBlockZ());
			MemorySegment dst = this.densBufs[slot];
			ProgramWriter.RangeSkip skip = this.prog.skips()[slot];
			if (skip != null) {
				// For a Y gradient every column is identical. The bound sampler
				// still performs the original float arithmetic and tiling.
				DensityVolume probe = skip.vertical()
					? new DensityVolume(1, sy, 1, v.minBlockX(), v.minBlockY(), v.minBlockZ()) : v;
				boolean anyInRange = false;
				try (var in = this.samplers.get(skip.input()).sampleVolume(probe)) {
					for (int k = 0; k < probe.size(); k++) {
						float value = in.get(k);
						if (value >= skip.minInclusive() && value < skip.maxExclusive()) {
							anyInRange = true;
							break;
						}
					}
				}
				if (!anyInRange) {
					java.util.Arrays.fill(this.constantColumn, skip.outOfRange());
					for (int col = 0; col < sx * sz; col++) {
						MemorySegment.copy(this.constantColumn, 0, dst, ValueLayout.JAVA_FLOAT, ((long) col * nv.sizeY() + y0) * 4, sy);
					}
					SLABS_SKIPPED.incrementAndGet();
					return;
				}
			}
			try (var buffer = this.densityBounds[slot].sampleVolume(v)) {
				float[] values = ((DensityBufferAccess) buffer).wg$values();
				// Both layouts are y-fastest: index = y + (x + z * sizeX) * sizeY.
				for (int col = 0; col < sx * sz; col++) {
					MemorySegment.copy(values, col * sy, dst, ValueLayout.JAVA_FLOAT, ((long) col * nv.sizeY() + y0) * 4, sy);
				}
			}
			SLABS_SAMPLED.incrementAndGet();
		}

		private void loadPreliminaryVolume() {
			var bound = this.samplers.get(this.system.preliminarySurfaceFunction());
			int count = this.preliminaryVolume.size();
			boolean sampledNative = false;
			if (NativeRouter.USE_PRELIMINARY) {
				try {
					MemorySegment result = NativeRouter.samplePreliminary(bound, this.preliminaryVolume);
					if (result.address() != 0) {
						if (this.preliminaryNative.length < count) this.preliminaryNative = new float[count];
						// Router scratch can be overwritten by a later callback on this worker.
						MemorySegment.copy(result, ValueLayout.JAVA_FLOAT, 0, this.preliminaryNative, 0, count);
						NativeRouter.PRELIM_POINTS.addAndGet(count);
						sampledNative = true;
					}
				} catch (Throwable failure) {
					Rustgen.warnOnce("native preliminary surface unavailable, using Java: " + failure);
				}
				if (!sampledNative) NativeRouter.PRELIM_SKIP.incrementAndGet();
			}
			if (sampledNative && MODE != Mode.VERIFY && !NativeRouter.VERIFY_PRELIMINARY && !NativeRouter.VERIFY) {
				this.usePreliminaryNative = true;
				NativeRouter.PRELIM_NATIVE.incrementAndGet();
				return;
			}
			var reference = DensityBuffer.createUnpooled(count);
			bound.sampleVolume(reference, this.preliminaryVolume);
			this.preliminaryBuffer = reference;
			if (sampledNative && !NativeRouter.verifyPreliminary(this.preliminaryNative, reference, this.preliminaryVolume)) {
				MISMATCHED_CHUNKS.incrementAndGet();
			}
		}

		private boolean coversPreliminaryChunk(int x, int z) {
			if (x > Integer.MAX_VALUE - 15 || z > Integer.MAX_VALUE - 15) return false;
			var volume = this.preliminaryVolume;
			long dx = (long)x - volume.minBlockX(), dz = (long)z - volume.minBlockZ();
			return dx >= 0 && dz >= 0 && dx + 15 < volume.sizeX() && dz + 15 < volume.sizeZ()
				&& volume.indexOfBlock(x, 0, z) >= 0 && volume.indexOfBlock(x + 15, 0, z + 15) >= 0;
		}

		private boolean coversPreliminaryPlane(int x, int z) {
			if (x > Integer.MAX_VALUE - 15 || z > Integer.MAX_VALUE - 15) return false;
			var v = this.preliminaryVolume;
			return v.sizeX() == 16 && v.sizeY() == 1 && v.sizeZ() == 16
				&& v.stepBlockX() == 1 && v.stepBlockY() == 1 && v.stepBlockZ() == 1
				&& v.minBlockX() == x && v.minBlockY() == 0 && v.minBlockZ() == z
				&& v.indexOfBlock(x, 0, z) == 0 && v.indexOfBlock(x + 1, 0, z) == 1
				&& v.indexOfBlock(x, 0, z + 1) == 16 && v.indexOfBlock(x + 15, 0, z + 15) == 255;
		}

		private double minSurfacePlane(int x, int z, int c, int d) {
			// Reject before any sampling. Rust calls only at its first original
			// min-surface slot, after original biome and Badlands work.
			if (!this.preliminaryPlaneEnabled || c != 0 || d != 0 || x != this.preliminaryBatchX
				|| z != this.preliminaryBatchZ || !coversPreliminaryPlane(x, z)) return 0.0;
			if (this.preliminaryBuffer == null && !this.usePreliminaryNative) this.loadPreliminaryVolume();
			// DensityBuffer.get(i) reads this exact backing float[]; both original
			// approaches use x + 16*z. The copy preserves every raw float bit.
			float[] src = this.usePreliminaryNative ? this.preliminaryNative
				: ((DensityBufferAccess) this.preliminaryBuffer).wg$values();
			MemorySegment.copy(src, 0, this.preliminaryPlane, ValueLayout.JAVA_FLOAT, 0, 256);
			if (PRELIMINARY_BATCH_WITNESS) PRELIMINARY_PLANES.increment();
			return 1.0;
		}

		private double minSurfaceBatch(int x, int z, int count, int reserved) {
			long rx = (long)x - this.preliminaryBatchX, rz = (long)z - this.preliminaryBatchZ;
			if (!this.preliminaryBatch || reserved != 0 || count < 1 || count > 4
				|| rx < 0 || rx >= 16 || rz < 0 || rz + count > 16) return 0.0;
			int width = this.preliminaryVolume.sizeX();
			int index = this.preliminaryVolume.indexOfBlock(x, 0, z);
			if (index < 0 || this.preliminaryVolume.indexOfBlock(x, 0, z + count - 1) != index + (count - 1) * width)
				return 0.0;
			// Same first-demand initialization as the scalar callback. Only copy
			// already sampled values; never trigger individual out-of-volume reads.
			if (this.preliminaryBuffer == null && !this.usePreliminaryNative) this.loadPreliminaryVolume();
			for (int i = 0; i < count; i++, index += width) {
				float value = this.usePreliminaryNative ? this.preliminaryNative[index] : this.preliminaryBuffer.get(index);
				this.cbOut.setAtIndex(ValueLayout.JAVA_DOUBLE, i, (double)Float.floatToRawIntBits(value));
			}
			if (PRELIMINARY_BATCH_WITNESS) PRELIMINARY_BATCHES.increment();
			return 1.0;
		}

		/** {@code MaterialRuleContext.getMinSurfaceLevel} */
		private int minSurfaceLevel(int blockX, int blockZ, int surfaceDepth) {
			int index = this.preliminaryVolume.indexOfBlock(blockX, 0, blockZ);
			float preliminarySurfaceLevel;
			if (index != -1) {
				if (this.preliminaryBuffer == null && !this.usePreliminaryNative) this.loadPreliminaryVolume();
				preliminarySurfaceLevel = this.usePreliminaryNative ? this.preliminaryNative[index] : this.preliminaryBuffer.get(index);
			} else {
				preliminarySurfaceLevel = this.samplers.sampleValue(this.system.preliminarySurfaceFunction(), blockX, 0, blockZ);
			}
			return Mth.floor(preliminarySurfaceLevel) + surfaceDepth - 8;
		}

		/** The noise part of {@code MaterialSystem.erodedBadlandsExtension}: start Y, or NaN if there is no pillar. */
		private double badlandsStart(int blockX, int blockZ) {
			double pillarBuffer = Math.min(
				Math.abs(this.sys.wg$badlandsSurfaceNoise().get(blockX, 0.0, blockZ) * 8.25),
				this.sys.wg$badlandsPillarNoise().get(blockX * 0.2, 0.0, blockZ * 0.2) * 15.0F
			);
			if (!(pillarBuffer <= 0.0)) {
				double pillarFloor = Math.abs(this.sys.wg$badlandsPillarRoofNoise().get(blockX * 0.75, 0.0, blockZ * 0.75) * 1.5);
				double extensionTop = 64.0 + Math.min(pillarBuffer * pillarBuffer * 2.5, Math.ceil(pillarFloor * 50.0) + 24.0);
				return Mth.floor(extensionTop);
			}
			return Double.NaN;
		}

		/** The noise part of {@code MaterialSystem.frozenOceanExtension}; writes extension top/bottom to cbOut. */
		private double iceberg(Biome surfaceBiome, int blockX, int blockZ, boolean verifyIce) {
			double iceberg = Math.min(
				Math.abs(this.sys.wg$icebergSurfaceNoise().get(blockX, 0.0, blockZ) * 8.25),
				this.sys.wg$icebergPillarNoise().get(blockX * 1.28, 0.0, blockZ * 1.28) * 15.0F
			);
			if (!(iceberg <= 1.8)) {
				double icebergRoof = Math.abs(this.sys.wg$icebergPillarRoofNoise().get(blockX * 1.17, 0.0, blockZ * 1.17) * 1.5);
				double top = Math.min(iceberg * iceberg * 1.2, Math.ceil(icebergRoof * 40.0) + 14.0);
				boolean melts = NativeBiomeTemperature.meltsIceberg(surfaceBiome, this.pos.set(blockX, this.seaLevel, blockZ), this.seaLevel);
				if (verifyIce) this.cbOut.setAtIndex(ValueLayout.JAVA_DOUBLE, 2, melts ? 1.0 : 0.0);
				if (melts) {
					top -= 2.0;
				}
				if (!(top <= 2.0)) {
					double extensionBottom = this.seaLevel - top - 7.0;
					top += this.seaLevel;
					this.cbOut.setAtIndex(ValueLayout.JAVA_DOUBLE, 0, top);
					this.cbOut.setAtIndex(ValueLayout.JAVA_DOUBLE, 1, extensionBottom);
					return 1.0;
				}
			}
			return 0.0;
		}
	}
}
