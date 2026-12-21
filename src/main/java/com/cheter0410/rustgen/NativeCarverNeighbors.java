package com.cheter0410.rustgen;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.Iterator;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Function;
import net.minecraft.core.Holder;
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.BiomeGenerationSettings;
import net.minecraft.world.level.chunk.CarverOutput;
import net.minecraft.world.level.chunk.CarvingMask;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.WorldGenerationContext;
import net.minecraft.world.level.levelgen.WorldgenRandom;
import net.minecraft.world.level.levelgen.carver.WorldCarver;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_INT;

/** Rust owns the neighbor and candidate counters; all region and registry access remains live. */
public final class NativeCarverNeighbors {
    private static final boolean ENABLED = Boolean.getBoolean("rustgen.carverNeighbors");
    private static final int SOURCE = 0, CANDIDATE = 1;
    private static final LongAdder SCANS = new LongAdder(), SOURCES = new LongAdder(), CANDIDATES = new LongAdder(),
        FALLBACKS = new LongAdder(), FAILURES = new LongAdder();
    private static final ThreadLocal<Frame> ACTIVE = new ThreadLocal<>();

    private record Bound(MethodHandle visit, MemorySegment step) {
        static Bound bind() {
            try {
                var symbols = Native.optionalSymbols();
                if (symbols == null) return null;
                var symbol = symbols.find("wg_carver_neighbors_v1");
                if (symbol.isEmpty()) return null;
                var linker = Linker.nativeLinker();
                var target = MethodHandles.lookup().findStatic(NativeCarverNeighbors.class, "step",
                    MethodType.methodType(int.class, int.class, int.class, int.class, int.class));
                var callback = linker.upcallStub(target,
                    FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT), Arena.global());
                return new Bound(linker.downcallHandle(symbol.get(), FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_INT, ADDRESS)),
                    callback);
            } catch (Exception | LinkageError unavailable) {
                return null;
            }
        }
    }

    private static final class Binding {
        static final Bound NATIVE = Bound.bind();
    }

    private static final class Frame {
        final ChunkAccess chunk;
        final RandomState state;
        final WorldGenRegion region;
        final WorldgenRandom random;
        final WorldGenerationContext context;
        final CarvingMask mask;
        final Function<ChunkPos, BiomeGenerationSettings> load;
        ChunkPos source;
        Iterator<Holder<WorldCarver>> carvers;
        long sources, candidates;
        boolean entered;
        Throwable failure;

        Frame(ChunkAccess chunk, RandomState state, WorldGenRegion region, WorldgenRandom random,
              WorldGenerationContext context, CarvingMask mask, Function<ChunkPos, BiomeGenerationSettings> load) {
            this.chunk = chunk;
            this.state = state;
            this.region = region;
            this.random = random;
            this.context = context;
            this.mask = mask;
            this.load = load;
        }

        int step(int op, int x, int z, int index) {
            if (op == SOURCE) {
                ++sources;
                var current = new ChunkPos(x, z);
                source = current;
                var settings = region == null ? load.apply(current) :
                    region.getChunk(current.x(), current.z()).carverBiome(() -> load.apply(current));
                carvers = settings.getCarvers().iterator();
                return 0;
            }
            if (op != CANDIDATE || source == null || source.x() != x || source.z() != z) return -1;
            if (!carvers.hasNext()) return 0;
            var carver = carvers.next().value();
            long seed = state.seed() + index;
            if (!NativeCarverSeed.tryOwnedSeed(random, seed, source.x(), source.z())) random.setLargeFeatureSeed(seed, source.x(), source.z());
            int start = NativeCarverStart.decide(carver, random);
            if (start < 0 ? carver.isStartChunk(random) : start != 0) {
                runCarve(carver, context, random, chunk.getPos(), source, mask);
            }
            ++candidates;
            return 1;
        }
    }

    static void runCarve(WorldCarver recipe, WorldGenerationContext context, RandomSource random, ChunkPos target,
                         ChunkPos source, CarverOutput output) {
        recipe.carve(context, random, target, source, output);
    }

    private NativeCarverNeighbors() { }

    private static int step(int op, int x, int z, int index) {
        var frame = ACTIVE.get();
        if (frame == null || frame.failure != null) return -1;
        frame.entered = true;
        try {
            return frame.step(op, x, z, index);
        } catch (Throwable failure) {
            frame.failure = failure;
            return -1;
        }
    }

    /** True only after the entire traversal; random is the original generator-local RNG. */
    public static boolean scan(ChunkAccess chunk, RandomState state, WorldGenRegion region, WorldgenRandom random,
            ChunkPos target, WorldGenerationContext context, CarvingMask mask,
            Function<ChunkPos, BiomeGenerationSettings> load) {
        if (!ENABLED) return false;
        if (!StockFeatureScope.verified() || (region != null && region.getClass() != WorldGenRegion.class) ||
                ACTIVE.get() != null || Binding.NATIVE == null) return fallback();
        var frame = new Frame(chunk, state, region, random, context, mask, load);
        int result;
        ACTIVE.set(frame);
        try {
            var binding = Binding.NATIVE;
            result = (int) binding.visit().invokeExact(target.x(), target.z(), binding.step());
        } catch (Throwable failure) {
            if (!frame.entered && !(failure instanceof Error)) return fallback();
            FAILURES.increment();
            throw original(frame.failure == null ? failure : frame.failure);
        } finally {
            ACTIVE.remove();
            SOURCES.add(frame.sources);
            CANDIDATES.add(frame.candidates);
        }
        if (frame.failure != null) {
            FAILURES.increment();
            throw original(frame.failure);
        }
        if (result != 0 || frame.sources != 289) {
            if (!frame.entered) return fallback();
            FAILURES.increment();
            throw new IllegalStateException("Original carver traversal ended early after " + frame.sources + " sources: " + result);
        }
        SCANS.increment();
        return true;
    }

    static long[] counters() {
        return new long[] {SCANS.sum(), SOURCES.sum(), CANDIDATES.sum(), FALLBACKS.sum(), FAILURES.sum()};
    }

    private static boolean fallback() { FALLBACKS.increment(); return false; }

    @SuppressWarnings("unchecked")
    private static <E extends Throwable> RuntimeException original(Throwable failure) throws E {
        throw (E) failure;
    }
}
