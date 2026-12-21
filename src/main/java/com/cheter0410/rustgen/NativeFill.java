package com.cheter0410.rustgen;

import static com.cheter0410.rustgen.FillInput.*;

import com.cheter0410.rustgen.mixin.DensityBufferAccess;
import com.cheter0410.rustgen.mixin.NoiseBasedAquiferAccess;
import com.cheter0410.rustgen.mixin.NoiseBasedChunkGeneratorAccess;
import com.cheter0410.rustgen.mixin.XoroshiroFactoryAccess;
import it.unimi.dsi.fastutil.shorts.ShortList;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.levelgen.Aquifer;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseChunk;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.PositionalRandomFactory;
import net.minecraft.world.level.levelgen.XoroshiroRandomSource;
import net.minecraft.world.level.levelgen.densityfunction.DensitySampler;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.densityfunction.ScopedDensityBuffer;
import org.jspecify.annotations.Nullable;

/** Runs {@code NoiseBasedChunkGenerator.doFill} (terrain fill + aquifers) in native code, see native/src/fill.rs. */
public final class NativeFill {
	/** Callback ops handled here (keep in sync with fill.rs). */
	static final int FIRST_OP = 12;
	private static final int OP_AQ_STATUS = 12, OP_AQ_BARRIER = 13;
	private static final int OP_AQ_CELL = 14, OP_AQ_SURFACE = 15, OP_AQ_PICK = 16, OP_AQ_EXCLUSION = 17;
	private static final int OP_AQ_FLOODEDNESS = 18, OP_AQ_SPREAD = 19, OP_AQ_LAVA = 20;
	private static final int OP_AQ_REFERENCE = 21, OP_AQ_QUART_DATA = 22, OP_AQ_QUART_BATCH = 23, OP_AQ_SCALAR_REFERENCE = 24, ERR_AQ_MISMATCH = -41;
	private static final int JAVA_CELL_STATUS = 1, RUST_CELL_STATUS = 2, RUST_QUART_SURFACE = 3, RUST_QUART_BATCH = 4;
	private static final boolean HAS_QUART_BATCH = hasQuartBatch();
	private static final boolean NATIVE_QUART_SURFACE = Boolean.parseBoolean(System.getProperty("rustgen.aquiferSurface",
		Boolean.toString(StockFeatureScope.defaultsActive() && HAS_QUART_BATCH
			&& !"false".equalsIgnoreCase(System.getProperty("rustgen.aquiferStatus")))));
	private static final boolean NATIVE_CELL_STATUS = NATIVE_QUART_SURFACE || Boolean.getBoolean("rustgen.aquiferStatus");
	static final boolean QUART_BATCH = NATIVE_QUART_SURFACE
		&& Boolean.parseBoolean(System.getProperty("rustgen.aquiferSurfaceBatch", "true")) && HAS_QUART_BATCH;
	private static final boolean TRACE_QUARTS = Boolean.getBoolean("rustgen.aquiferQuartTrace");
	private static final int UNSUPPORTED = -1000;

	static final boolean ENABLED = Boolean.parseBoolean(System.getProperty("rustgen.fill", "true"));
	static final boolean DUMP_DENSITY = Boolean.getBoolean("rustgen.dumpDensity");
	static volatile boolean dumped;

	static final AtomicLong NATIVE_CHUNKS = new AtomicLong();
	static final AtomicLong FALLBACK_CHUNKS = new AtomicLong();
	static final AtomicLong VERIFIED_CHUNKS = new AtomicLong();
	static final AtomicLong MISMATCHED_CHUNKS = new AtomicLong();
	static final AtomicLong NATIVE_NANOS = new AtomicLong();
	static final AtomicLong JAVA_NANOS = new AtomicLong();
	static final AtomicLong NESTED = new AtomicLong();
	static final String[] PHASES = {"export", "density", "hm+setup", "native", "callbacks", "apply"};
	static final java.util.concurrent.atomic.AtomicLongArray PHASE_NANOS = new java.util.concurrent.atomic.AtomicLongArray(PHASES.length);
	static final AtomicLong CELL_CALLS = new AtomicLong(), CELL_CHECKS = new AtomicLong();
	static final AtomicLong STATUS_CALLS = new AtomicLong(), BARRIER_CALLS = new AtomicLong();
	static final AtomicLong QUART_CACHE_HITS = new AtomicLong(), QUART_SAMPLES = new AtomicLong(), QUART_CHECKS = new AtomicLong();
	static final AtomicLong QUART_BATCH_CALLS = new AtomicLong(), QUART_BATCH_READS = new AtomicLong();

	/** Ordered evidence for original scalar sampling and consumed Java reference values; off in normal runs. */
	record QuartTrace(String source, int x, int z, int value) {}
	static final java.util.concurrent.ConcurrentLinkedQueue<QuartTrace> QUART_TRACE =
		TRACE_QUARTS ? new java.util.concurrent.ConcurrentLinkedQueue<>() : null;

	private static boolean hasQuartBatch() {
		try {
			var symbols = Native.optionalSymbols();
			return symbols != null && symbols.find("wg_fill_quart_batch_v1").isPresent();
		} catch (Exception | LinkageError unavailable) {
			return false;
		}
	}
	static final AtomicLong PICKER_CALLS = new AtomicLong(), PICKER_CHECKS = new AtomicLong();

	private static void phase(int k, long t0) {
		PHASE_NANOS.addAndGet(k, System.nanoTime() - t0);
	}

	static String phaseReport(long chunks) {
		StringBuilder sb = new StringBuilder();
		for (int k = 0; k < PHASES.length; k++) {
			sb.append(String.format(" %s=%.0fus", PHASES[k], PHASE_NANOS.get(k) / 1000.0 / Math.max(1, chunks)));
		}
		sb.append(String.format(" status=%.1f barrier=%.1f calls/chunk", STATUS_CALLS.get() / (double) Math.max(1, chunks), BARRIER_CALLS.get() / (double) Math.max(1, chunks)));
		if (NATIVE_CELL_STATUS) sb.append(" nativeAquiferCells=").append(CELL_CALLS.get());
		if (NATIVE_QUART_SURFACE) {
			sb.append(" aquiferQuartCacheHits=").append(QUART_CACHE_HITS.get()).append(" aquiferQuartSamples=").append(QUART_SAMPLES.get());
			if (QUART_BATCH) sb.append(" aquiferQuartBatchCalls=").append(QUART_BATCH_CALLS.get()).append(" aquiferQuartBatchReads=").append(QUART_BATCH_READS.get());
		}
		return sb.toString();
	}

	/** Fluid pickers checked against the vanilla {@code createFluidPicker} semantics (identity keys). */
	private static final Map<Object, Boolean> PICKER_OK = new ConcurrentHashMap<>();

	private static final ThreadLocal<Worker> WORKER = ThreadLocal.withInitial(Worker::new);

	private NativeFill() {
	}

	/** @return true if the chunk was filled natively and the Java implementation must be skipped. */
	public static boolean head(NoiseBasedChunkGenerator generator, NoiseChunk noiseChunk, ChunkAccess chunk) {
		if (NativeSurface.MODE == NativeSurface.Mode.OFF || !Native.AVAILABLE || !ENABLED) {
			return false;
		}
		Worker w = WORKER.get();
		if (w.busy || w.verifyPending) {
			NESTED.incrementAndGet();
			return false;
		}
		boolean verify = NativeSurface.MODE == NativeSurface.Mode.VERIFY;
		long t0 = System.nanoTime();
		int result;
		w.busy = true;
		try {
			result = w.run(generator, noiseChunk, chunk, verify);
		} catch (Throwable t) {
			Rustgen.warnOnce("native fill failed, using Java: " + t);
			result = -100;
		} finally {
			w.busy = false;
			w.aquifer = null;
			w.exclusionOracle.clear();
		}
		if (result < 0) {
			if (result == ERR_AQ_MISMATCH) MISMATCHED_CHUNKS.incrementAndGet();
			FALLBACK_CHUNKS.incrementAndGet();
			if (result != UNSUPPORTED) {
				Rustgen.warnOnce("native fill returned error " + result + " for " + chunk.getPos() + ", using Java");
			}
			return false;
		}
		NATIVE_NANOS.addAndGet(System.nanoTime() - t0);
		if (verify) {
			w.verifyPending = true;
			w.currentChunk = chunk.getPos();
			w.javaStart = System.nanoTime();
			return false;
		}
		NATIVE_CHUNKS.incrementAndGet();
		Rustgen.maybeReport();
		return true;
	}

	public static void tail(ChunkAccess chunk) {
		if (NativeSurface.MODE != NativeSurface.Mode.VERIFY) {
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
			Rustgen.warnOnce("fill verify failed: " + t);
		}
	}

	static double callback(int op, int a, int b, int c, int d) {
		Worker w = WORKER.get();
		try {
			return w.callback(op, a, b, c, d);
		} catch (Throwable t) {
			w.callbackError = t;
			return 0.0;
		}
	}

	private static long @Nullable [] seeds(PositionalRandomFactory factory) {
		if (!(factory instanceof XoroshiroRandomSource.XoroshiroPositionalRandomFactory)) {
			return null;
		}
		XoroshiroFactoryAccess a = (XoroshiroFactoryAccess) factory;
		return new long[]{a.wg$seedLo(), a.wg$seedHi()};
	}

	/** Whether {@code picker} behaves like {@code NoiseBasedChunkGenerator.createFluidPicker} over the chunk's height. */
	private static boolean pickerIsVanilla(Aquifer.FluidPicker picker, NoiseGeneratorSettings settings, int minY, int height) {
		return PICKER_OK.computeIfAbsent(picker, p -> {
			int seaLevel = settings.seaLevel();
			for (int y = minY - 2; y <= minY + height + 1; y++) {
				Aquifer.FluidStatus s = picker.computeFluid(0, y, 0);
				boolean lava = y < Math.min(-54, seaLevel);
				int level = lava ? -54 : seaLevel;
				BlockState type = lava ? Blocks.LAVA.defaultBlockState() : settings.defaultFluid();
				if (s.fluidLevel() != level || s.fluidType() != type) {
					Rustgen.warnOnce("unknown global fluid picker " + p.getClass().getName() + ", noise fill stays in Java");
					return false;
				}
			}
			return true;
		});
	}

	private static final class Worker {
		private final Arena arena = Arena.ofConfined();
		private final MemorySegment input = this.arena.allocate(FillInput.SIZE, 8);
		private final SectionIo io = new SectionIo(this.arena);
		private final MemorySegment cbOut = this.arena.allocate(ValueLayout.JAVA_DOUBLE, 4);
		private final MemorySegment hmTypes = this.arena.allocate(ValueLayout.JAVA_INT, 2);
		private final MemorySegment hmValues = this.arena.allocate(ValueLayout.JAVA_INT, 512);
		private MemorySegment outCounts = MemorySegment.NULL;
		private MemorySegment density = MemorySegment.NULL;
		private MemorySegment outPp = MemorySegment.NULL;
		private final BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
		private final Heightmap[] heightmaps = new Heightmap[2];
		private final NativeAquiferScalar.Worker scalarNoise = new NativeAquiferScalar.Worker();
		private final NativeAquiferExclusion.Witness exclusionOracle = new NativeAquiferExclusion.Witness();

		// callback context
		@Nullable NoiseBasedAquiferAccess aquifer;
		@Nullable Throwable callbackError;
		long cbNanos;
		boolean tryColdCells;

		boolean busy;
		boolean verifyPending;
		@Nullable ChunkPos currentChunk;
		long javaStart;
		private int minY;
		private Object[] initialConfigs = new Object[0];
		private int[] initialPpSizes = new int[0];

		private void i(long off, int v) {
			this.input.set(ValueLayout.JAVA_INT, off, v);
		}

		private void l(long off, long v) {
			this.input.set(ValueLayout.JAVA_LONG, off, v);
		}

		private void p(long off, MemorySegment v) {
			this.input.set(ValueLayout.ADDRESS, off, v);
		}

		int run(NoiseBasedChunkGenerator generator, NoiseChunk noiseChunk, ChunkAccess chunk, boolean verify) throws Throwable {
			if (chunk.getClass() != ProtoChunk.class || SharedConstants.DEBUG_AQUIFERS || SharedConstants.DEBUG_DISABLE_FLUID_GENERATION) {
				return UNSUPPORTED;
			}
			NoiseGeneratorSettings settings = generator.generatorSettings().value();
			DensityVolume volume = noiseChunk.volume();
			int minY = chunk.getMinY();
			int height = chunk.getHeight();
			if (volume.sizeX() != 16 || volume.sizeZ() != 16 || volume.stepBlockX() != 1 || volume.stepBlockY() != 1 || volume.stepBlockZ() != 1
				|| volume.minBlockX() != chunk.getPos().getMinBlockX() || volume.minBlockZ() != chunk.getPos().getMinBlockZ()
				|| volume.minBlockY() < minY || volume.maxBlockY() >= minY + height || chunk.getSections().length * 16 != height) {
				return UNSUPPORTED;
			}
			Aquifer aquifer = noiseChunk.aquifer();
			NoiseBasedAquiferAccess acc = null;
			Aquifer.FluidPicker picker;
			if (settings.aquifers().isPresent()) {
				if (!(aquifer instanceof NoiseBasedAquiferAccess a)) {
					return UNSUPPORTED;
				}
				acc = a;
				picker = a.wg$globalFluidPicker();
				// A custom picker may pass the old origin-only probe yet disagree away from (0,y,0).
				// Do not expand dispatch to unknown picker implementations.
				if (NATIVE_CELL_STATUS && (aquifer.getClass() != Aquifer.NoiseBasedAquifer.class
					|| picker != ((NoiseBasedChunkGeneratorAccess) (Object) generator).wg$globalFluidPicker().get()
					|| !picker.getClass().isHidden() || picker.getClass().getNestHost() != NoiseBasedChunkGenerator.class)) {
					return UNSUPPORTED;
				}
			} else {
				picker = ((NoiseBasedChunkGeneratorAccess) (Object) generator).wg$globalFluidPicker().get();
			}
			if (!pickerIsVanilla(picker, settings, minY, height)) {
				return UNSUPPORTED;
			}
			NativeSurface.ensureBlocks();

			MemorySegment in = this.input;
			i(MIN_Y, minY);
			i(HEIGHT, height);
			i(CHUNK_MIN_X, volume.minBlockX());
			i(CHUNK_MIN_Z, volume.minBlockZ());

			long tp = System.nanoTime();
			SectionIo io = this.io;
			io.export(chunk);
			phase(0, tp);
			tp = System.nanoTime();
			i(SECTION_COUNT, io.sectionCount);
			p(SEC_BITS, io.secBits);
			p(SEC_PAL_OFF, io.secPalOff);
			p(SEC_PAL_LEN, io.secPalLen);
			p(SEC_DATA_OFF, io.secDataOff);
			p(PAL_IDS, io.palIds);
			p(DATA, io.data);
			p(OUT_SEC_KIND, io.outKind);
			p(OUT_SEC_PAL_OFF, io.outPalOff);
			p(OUT_SEC_PAL_LEN, io.outPalLen);
			p(OUT_SEC_DATA_OFF, io.outDataOff);
			p(OUT_PAL, io.outPal);
			i(OUT_PAL_CAP, io.outPalCap);
			p(OUT_DATA, io.outData);
			i(OUT_DATA_CAP, io.outDataCap);

			// final density over the whole volume, exactly as doFill samples it
			int size = volume.size();
			this.density = io.ints(this.density, size);
			DensitySampler.Bound finalDensity = noiseChunk.cachingSamplers().get(settings.noiseRouter().finalDensity());
			if (DUMP_DENSITY && !dumped) {
				dumped = true;
				Rustgen.LOGGER.info("[rustgen] finalDensity sampler tree:\n{}", DensityDump.dump(finalDensity.sampler()));
			}
			boolean nativeDensity = BlockDensity.sample(finalDensity.sampler(), finalDensity.context(), volume, this.density);
			if (!nativeDensity || verify) {
				try (ScopedDensityBuffer buffer = finalDensity.sampleVolume(volume)) {
					float[] java = ((DensityBufferAccess) buffer).wg$values();
					if (nativeDensity) {
						BlockDensity.VERIFIED.incrementAndGet();
						for (int k = 0; k < size; k++) {
							float mine = this.density.getAtIndex(ValueLayout.JAVA_FLOAT, k);
							if (Float.floatToRawIntBits(mine) != Float.floatToRawIntBits(java[k])) {
								if (BlockDensity.MISMATCHED.incrementAndGet() <= 5) {
									Rustgen.LOGGER.warn("[rustgen] block density MISMATCH chunk {} index {} (y {}): native {} java {}", chunk.getPos(), k,
										volume.minBlockY() + k % volume.sizeY(), mine, java[k]);
								}
								break;
							}
						}
					}
					MemorySegment.copy(java, 0, this.density, ValueLayout.JAVA_FLOAT, 0, size);
				}
			}
			phase(1, tp);
			tp = System.nanoTime();
			i(VOL_MIN_Y, volume.minBlockY());
			i(VOL_SIZE_Y, volume.sizeY());
			p(DENSITY, this.density);

			i(DEFAULT_BLOCK, Block.BLOCK_STATE_REGISTRY.getId(settings.defaultBlock()));
			i(AIR, Block.BLOCK_STATE_REGISTRY.getId(Blocks.AIR.defaultBlockState()));
			i(WATER_BLOCK, net.minecraft.core.registries.BuiltInRegistries.BLOCK.getId(Blocks.WATER));
			i(LAVA_BLOCK, net.minecraft.core.registries.BuiltInRegistries.BLOCK.getId(Blocks.LAVA));
			i(LAVA_STATE, Block.BLOCK_STATE_REGISTRY.getId(Blocks.LAVA.defaultBlockState()));
			i(SEA_LEVEL, settings.seaLevel());
			i(DEFAULT_FLUID, Block.BLOCK_STATE_REGISTRY.getId(settings.defaultFluid()));

			if (acc != null) {
				long[] seeds = seeds(acc.wg$positionalRandomFactory());
				if (seeds == null) {
					return UNSUPPORTED;
				}
				int sx = acc.wg$gridSizeX();
				int sz = acc.wg$gridSizeZ();
				int len = acc.wg$aquiferLocationCache().length;
				if (sx <= 0 || sz <= 0 || len % (sx * sz) != 0) {
					return UNSUPPORTED;
				}
				i(AQUIFER, QUART_BATCH ? RUST_QUART_BATCH : NATIVE_QUART_SURFACE ? RUST_QUART_SURFACE
					: NATIVE_CELL_STATUS ? RUST_CELL_STATUS : JAVA_CELL_STATUS);
				i(MIN_GRID_X, acc.wg$minGridX());
				i(MIN_GRID_Y, acc.wg$minGridY());
				i(MIN_GRID_Z, acc.wg$minGridZ());
				i(GRID_SIZE_X, sx);
				i(GRID_SIZE_Y, len / (sx * sz));
				i(GRID_SIZE_Z, sz);
				i(SKIP_SAMPLING_ABOVE_Y, acc.wg$skipSamplingAboveY());
				l(AQ_SEED_LO, seeds[0]);
				l(AQ_SEED_HI, seeds[1]);
			} else {
				i(AQUIFER, 0);
			}
			this.aquifer = acc;

			// heightmaps doFill maintains
			this.heightmaps[0] = chunk.getOrCreateHeightmapUnprimed(Heightmap.Types.OCEAN_FLOOR_WG);
			this.heightmaps[1] = chunk.getOrCreateHeightmapUnprimed(Heightmap.Types.WORLD_SURFACE_WG);
			this.hmTypes.setAtIndex(ValueLayout.JAVA_INT, 0, Heightmap.Types.OCEAN_FLOOR_WG.ordinal());
			this.hmTypes.setAtIndex(ValueLayout.JAVA_INT, 1, Heightmap.Types.WORLD_SURFACE_WG.ordinal());
			for (int k = 0; k < 2; k++) {
				for (int z = 0; z < 16; z++) {
					for (int x = 0; x < 16; x++) {
						this.hmValues.setAtIndex(ValueLayout.JAVA_INT, k * 256L + x + z * 16, this.heightmaps[k].getFirstAvailable(x, z));
					}
				}
			}
			p(HM_TYPES, this.hmTypes);
			p(HM_VALUES, this.hmValues);

			int ppCap = size;
			this.outPp = io.ints(this.outPp, ppCap);
			p(OUT_PP, this.outPp);
			i(OUT_PP_CAP, ppCap);
			this.outCounts = io.ints(this.outCounts, 4L + 4L * io.sectionCount);
			p(OUT_COUNTS, this.outCounts);
			p(CALLBACK, Native.CALLBACK);
			p(CB_OUT, this.cbOut);

			if (verify) {
				this.minY = minY;
				LevelChunkSection[] sections = chunk.getSections();
				if (this.initialConfigs.length < sections.length) {
					this.initialConfigs = new Object[sections.length];
					this.initialPpSizes = new int[sections.length];
				}
				ShortList[] pp = chunk.getPostProcessing();
				for (int s = 0; s < sections.length; s++) {
					this.initialConfigs[s] = NativeSurface.DATA_CONFIGURATION.invokeExact(NativeSurface.CONTAINER_DATA.getVolatile(sections[s].getStates()));
					this.initialPpSizes[s] = pp[s] == null ? 0 : pp[s].size();
				}
			}

			phase(2, tp);
			this.callbackError = null;
			this.cbNanos = 0;
			this.tryColdCells = NATIVE_QUART_SURFACE && acc != null && NativeAquiferColdCells.candidate(noiseChunk, acc);
			tp = System.nanoTime();
			int n = NATIVE_QUART_SURFACE ? this.scalarNoise.fill(this.arena, in, noiseChunk, acc, verify) : (int) Native.FILL.invokeExact(in);
			phase(3, tp);
			PHASE_NANOS.addAndGet(4, this.cbNanos);
			tp = System.nanoTime();
			if (this.callbackError != null) {
				Rustgen.warnOnce("fill callback threw: " + this.callbackError);
				return -50;
			}
			if (n < 0 || verify) {
				return n;
			}

			io.install(chunk, this.outCounts);
			for (int k = 0; k < 2; k++) {
				HeightmapAccessBridge.set(this.heightmaps[k], this.hmValues, k);
			}
			int nPp = this.outCounts.getAtIndex(ValueLayout.JAVA_INT, 0);
			BlockPos.MutableBlockPos p = this.pos;
			for (int k = 0; k < nPp; k++) {
				int packed = this.outPp.getAtIndex(ValueLayout.JAVA_INT, k);
				int col = packed & 255;
				p.set(volume.minBlockX() + (col & 15), (packed >> 8) + minY, volume.minBlockZ() + (col >> 4));
				chunk.markPosForPostProcessing(p);
			}
			phase(5, tp);
			return n;
		}

		double callback(int op, int a, int b, int c, int d) {
			long t0 = System.nanoTime();
			try {
				return this.callback0(op, a, b, c, d);
			} finally {
				this.cbNanos += System.nanoTime() - t0;
			}
		}

		private void writeStatus(Aquifer.FluidStatus status) {
			this.cbOut.setAtIndex(ValueLayout.JAVA_DOUBLE, 0, status.fluidLevel());
			this.cbOut.setAtIndex(ValueLayout.JAVA_DOUBLE, 1, Block.BLOCK_STATE_REGISTRY.getId(status.fluidType()));
		}

		private double callback0(int op, int a, int b, int c, int d) {
			if (this.callbackError != null) return Double.NaN;
			NoiseBasedAquiferAccess acc = this.aquifer;
			switch (op) {
				case OP_AQ_STATUS -> {
					if (NATIVE_QUART_SURFACE) throw new IllegalStateException("native library did not dispatch aquifer quart mode");
					STATUS_CALLS.incrementAndGet();
					// make sure Java's location cache agrees with the location native computed (vanilla fills it lazily)
					acc.wg$aquiferLocationCache()[a] = BlockPos.asLong(b, c, d);
					writeStatus(acc.wg$getAquiferStatus(a));
					return 0.0;
				}
				case OP_AQ_BARRIER -> {
					BARRIER_CALLS.incrementAndGet();
					return NativeAquiferScalar.original(acc, NativeAquiferScalar.BARRIER, a, b, c, false);
				}
				case OP_AQ_CELL -> {
					if (NativeAquiferColdCells.TRACE) NativeAquiferColdCells.REQUESTS.incrementAndGet();
					// Read existing status if one exists. Fresh results stay in Rust for this fill;
					// the subsequent Java verifier must not inherit Rust's answers.
					long location = acc.wg$aquiferLocationCache()[a];
					if (location != Long.MAX_VALUE && location != BlockPos.asLong(b, c, d)) return -1.0;
					Aquifer.FluidStatus cached = acc.wg$aquiferCache()[a];
					boolean cold = false;
					if (this.tryColdCells) {
						this.tryColdCells = false;
						cold = cached == null && location == Long.MAX_VALUE && NativeAquiferColdCells.pristine(acc);
						(cold ? NativeAquiferColdCells.COLD : NativeAquiferColdCells.WARM).incrementAndGet();
					}
					if (cached != null) {
						writeStatus(cached);
						return 1.0;
					}
					CELL_CALLS.incrementAndGet();
					if (!NATIVE_QUART_SURFACE) {
						PICKER_CALLS.incrementAndGet();
						writeStatus(acc.wg$globalFluidPicker().computeFluid(b, c, d));
					}
					this.cbOut.setAtIndex(ValueLayout.JAVA_DOUBLE, 2, DimensionType.WAY_BELOW_MIN_Y);
					boolean verify = NativeSurface.MODE == NativeSurface.Mode.VERIFY;
					return cold ? (verify ? 4.0 : 3.0) : (verify ? 2.0 : 0.0);
				}
				case OP_AQ_SURFACE -> {
					if (c != 0) QUART_CHECKS.incrementAndGet();
					int level = acc.wg$surfaceLevel(a, b);
					if (TRACE_QUARTS && c != 0) QUART_TRACE.add(new QuartTrace("oracle", a, b, level));
					return level;
				}
				case OP_AQ_QUART_DATA -> {
					if (NativeAquiferQuartSnapshot.TRACE) NativeAquiferQuartSnapshot.JAVA_HOPS.incrementAndGet();
					if (((a | b) & 3) != 0 || c < 0 || c > 1) throw new IllegalArgumentException("invalid aquifer surface lookup");
					if (c == 1 && NativeAquiferRawTop.TRACE) NativeAquiferRawTop.PEEKS.incrementAndGet();
					// A constructor-prefilled value came from the original bulk sampler. Preserve
					// it, rather than assuming a newly sampled scalar must be identical. No writes.
					long key = ChunkPos.pack(a, b);
					var cache = acc.wg$surfaceLevelCache();
					int level = cache.get(key);
					if (level != cache.defaultReturnValue() || cache.containsKey(key)) {
						QUART_CACHE_HITS.incrementAndGet();
						this.cbOut.setAtIndex(ValueLayout.JAVA_DOUBLE, 0, level);
						return 1.0;
					}
					if (c == 1) return 2.0; // Peek must never sample a raw miss.
					QUART_SAMPLES.incrementAndGet();
					int bits = Float.floatToRawIntBits(acc.wg$surfaceLevelSampler().sampleValue(a, 0, b));
					if (TRACE_QUARTS) QUART_TRACE.add(new QuartTrace("raw", a, b, bits));
					this.cbOut.setAtIndex(ValueLayout.JAVA_DOUBLE, 0, bits);
					return 0.0;
				}
				case OP_AQ_QUART_BATCH -> {
					if (NativeAquiferQuartSnapshot.TRACE) NativeAquiferQuartSnapshot.JAVA_HOPS.incrementAndGet();
					if (!QUART_BATCH || (a & 15) != 0 || (b & 3) != 0 || c < 3 || c > 4) {
						throw new IllegalArgumentException("invalid aquifer quart cache band");
					}
					var cache = acc.wg$surfaceLevelCache();
					int present = 0;
					for (int k = 0; k < c; k++) {
						long key = ChunkPos.pack(a + 4 * k, b);
						int level = cache.get(key);
						if (level != cache.defaultReturnValue() || cache.containsKey(key)) {
							this.cbOut.setAtIndex(ValueLayout.JAVA_DOUBLE, k, level);
							present |= 1 << k;
						}
					}
					QUART_BATCH_CALLS.incrementAndGet();
					QUART_BATCH_READS.addAndGet(Integer.bitCount(present));
					return present;
				}
				case OP_AQ_PICK -> {
					if (d == 1 && NativeSurface.MODE == NativeSurface.Mode.VERIFY && NATIVE_QUART_SURFACE) {
						PICKER_CHECKS.incrementAndGet();
					} else if (!NATIVE_QUART_SURFACE && d == 0) {
						PICKER_CALLS.incrementAndGet();
					} else {
						throw new IllegalStateException("unexpected aquifer picker fallback in Rust quart mode");
					}
					writeStatus(acc.wg$globalFluidPicker().computeFluid(a, b, c));
					return 0.0;
				}
				case OP_AQ_EXCLUSION -> {
					if (d != 0 && (d != 1 || NativeSurface.MODE != NativeSurface.Mode.VERIFY)) {
						throw new IllegalArgumentException("unexpected aquifer exclusion reference");
					}
					return this.exclusionOracle.sample(acc.wg$exclusion(), a, b, c, d == 1, this.cbOut);
				}
				case OP_AQ_FLOODEDNESS -> { return NativeAquiferScalar.original(acc, NativeAquiferScalar.FLOODEDNESS, a, b, c, false); }
				case OP_AQ_SPREAD -> { return NativeAquiferScalar.original(acc, NativeAquiferScalar.SPREAD, a, b, c, false); }
				case OP_AQ_LAVA -> { return NativeAquiferScalar.original(acc, NativeAquiferScalar.LAVA, a, b, c, false); }
				case OP_AQ_SCALAR_REFERENCE -> {
					if (NativeSurface.MODE != NativeSurface.Mode.VERIFY) throw new IllegalStateException("Unexpected scalar reference request");
					return NativeAquiferScalar.original(acc, a, b, c, d, true);
				}
				case OP_AQ_REFERENCE -> {
					writeStatus(acc.wg$computeFluid(a, b, c));
					CELL_CHECKS.incrementAndGet();
					if (NativeAquiferColdCells.TRACE) {
						NativeAquiferColdCells.SAMPLES.add(new NativeAquiferColdCells.Sample(a, b, c,
							(int) this.cbOut.getAtIndex(ValueLayout.JAVA_DOUBLE, 0),
							(int) this.cbOut.getAtIndex(ValueLayout.JAVA_DOUBLE, 1)));
					}
					return 0.0;
				}
				default -> throw new IllegalArgumentException("unknown fill callback op " + op);
			}
		}

		void verify(ChunkAccess chunk) throws Throwable {
			LevelChunkSection[] sections = chunk.getSections();
			int containerMismatch = 0;
			String first = "";
			for (int s = 0; s < sections.length; s++) {
				int kind = this.io.kind(s);
				PalettedContainer<BlockState> container = sections[s].getStates();
				Object javaData = NativeSurface.CONTAINER_DATA.getVolatile(container);
				if (kind == -1) {
					// native left the section alone: Java must not have changed it either
					if (NativeSurface.DATA_CONFIGURATION.invokeExact(javaData) != this.initialConfigs[s]) {
						containerMismatch++;
						if (first.isEmpty()) {
							first = " section " + s + ": changed by Java only";
						}
					}
					continue;
				}
				Object nativeData = this.io.buildData(container, s, kind);
				String diff = SectionIo.diffData(javaData, nativeData);
				if (diff == null) diff = SectionIo.verifyCounts(sections[s], this.outCounts, s);
				if (diff != null) {
					containerMismatch++;
					if (first.isEmpty()) {
						first = " section " + s + ": " + diff;
					}
				}
			}
			int hmMismatch = 0;
			for (int k = 0; k < 2; k++) {
				for (int z = 0; z < 16; z++) {
					for (int x = 0; x < 16; x++) {
						if (this.heightmaps[k].getFirstAvailable(x, z) != this.hmValues.getAtIndex(ValueLayout.JAVA_INT, k * 256L + x + z * 16)) {
							hmMismatch++;
						}
					}
				}
			}
			int ppMismatch = 0;
			ShortList[] pp = chunk.getPostProcessing();
			int nPp = this.outCounts.getAtIndex(ValueLayout.JAVA_INT, 0);
			int[] cursor = this.initialPpSizes.clone();
			for (int k = 0; k < nPp; k++) {
				int packed = this.outPp.getAtIndex(ValueLayout.JAVA_INT, k);
				int col = packed & 255;
				int yRel = packed >> 8;
				int sec = yRel >> 4;
				short expected = ProtoChunk.packOffsetCoordinates(this.pos.set(col & 15, yRel + this.minY, col >> 4));
				if (pp[sec] == null || cursor[sec] >= pp[sec].size() || pp[sec].getShort(cursor[sec]) != expected) {
					ppMismatch++;
				}
				cursor[sec]++;
			}
			for (int sec = 0; sec < pp.length; sec++) {
				if ((pp[sec] == null ? 0 : pp[sec].size()) != cursor[sec]) {
					ppMismatch++;
				}
			}
			VERIFIED_CHUNKS.incrementAndGet();
			Rustgen.maybeReport();
			if (containerMismatch != 0 || hmMismatch != 0 || ppMismatch != 0) {
				MISMATCHED_CHUNKS.incrementAndGet();
				Rustgen.LOGGER.warn("[rustgen] FILL MISMATCH in {}: {} containers, {} heightmap values, {} post-processing{}", chunk.getPos(),
					containerMismatch, hmMismatch, ppMismatch, first);
			}
		}
	}
}
