package com.cheter0410.rustgen;

import com.cheter0410.rustgen.mixin.DensityBufferAccess;
import com.cheter0410.rustgen.mixin.NoiseBasedChunkGeneratorAccess;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.OptionalInt;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.function.Predicate;
import net.minecraft.SharedConstants;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.NoiseColumn;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Aquifer;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseChunk;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.blending.Blender;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.densityfunction.ScopedDensityBuffer;
import org.apache.commons.lang3.mutable.MutableObject;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_BYTE;
import static java.lang.foreign.ValueLayout.JAVA_FLOAT;
import static java.lang.foreign.ValueLayout.JAVA_INT;

/** Rust scans terrain probes used by structure placement without reading ahead of the first match. */
public final class NativeNoiseColumn {
    private static final boolean ENABLED = Boolean.getBoolean("rustgen.noiseColumn");
    private static final int MAX_HEIGHT = 4096;
    private static final int LIVE = 0, FIXED = 1, DIRECT = 2, CALLBACKS = 3, FAULTS = 4, FALLBACKS = 5;
    private static final AtomicLongArray COUNTERS = new AtomicLongArray(6);
    private static final ThreadLocal<Frame> ACTIVE = new ThreadLocal<>();

    private record Bound(MethodHandle scan, MemorySegment step) {
        static Bound bind() {
            try {
                var symbols = Native.optionalSymbols();
                if (symbols == null) return null;
                var symbol = symbols.find("wg_noise_column_scan_v1");
                if (symbol.isEmpty()) return null;
                var linker = Linker.nativeLinker();
                var target = MethodHandles.lookup().findStatic(NativeNoiseColumn.class, "step",
                    MethodType.methodType(int.class, int.class, int.class, int.class));
                var callback = linker.upcallStub(target, FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT),
                    Arena.global());
                return new Bound(linker.downcallHandle(symbol.get(),
                    FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, ADDRESS, ADDRESS, ADDRESS)), callback);
            } catch (Exception | LinkageError unavailable) {
                return null;
            }
        }
    }

    private static final class Binding {
        static final Bound NATIVE = Bound.bind();
    }

    private static final class Frame {
        final int x, z;
        final Aquifer aquifer;
        final ScopedDensityBuffer density;
        final BlockState[] materials, column;
        final Predicate<BlockState> predicate;
        long calls;
        Throwable failure;

        Frame(int x, int z, Aquifer aquifer, ScopedDensityBuffer density, BlockState[] materials,
              BlockState[] column, Predicate<BlockState> predicate) {
            this.x = x;
            this.z = z;
            this.aquifer = aquifer;
            this.density = density;
            this.materials = materials;
            this.column = column;
            this.predicate = predicate;
        }

        int visit(int i, int y, int material) {
            var state = material < 0 ? aquifer.computeSubstance(x, y, z, density.get(i)) : materials[material];
            if (state == null) state = materials[0];
            if (column != null) column[i] = state;
            return predicate != null && predicate.test(state) ? 1 : 0;
        }
    }

    private NativeNoiseColumn() { }

    private static int step(int i, int y, int material) {
        var frame = ACTIVE.get();
        if (frame == null || frame.failure != null) return -1;
        ++frame.calls;
        try {
            return frame.visit(i, y, material);
        } catch (Throwable failure) {
            frame.failure = failure;
            return -1;
        }
    }

    /** Null means unhandled. Once any original sampling can have run, never retry in Java. */
    public static OptionalInt run(NoiseBasedChunkGenerator generator, LevelHeightAccessor height, RandomState state,
            int x, int z, MutableObject<NoiseColumn> output, Predicate<BlockState> predicate) {
        if (!ENABLED) return null;
        if (!StockFeatureScope.verified() || generator.getClass() != NoiseBasedChunkGenerator.class ||
                SharedConstants.DEBUG_AQUIFERS || SharedConstants.DEBUG_DISABLE_FLUID_GENERATION ||
                ACTIVE.get() != null || Binding.NATIVE == null) {
            COUNTERS.incrementAndGet(FALLBACKS);
            return null;
        }
        var settings = generator.generatorSettings().value();
        if (settings.noiseSettings().height() > MAX_HEIGHT) {
            COUNTERS.incrementAndGet(FALLBACKS);
            return null;
        }
        var clipped = settings.noiseSettings().clampToHeightAccessor(height);
        if (clipped.height() <= 0) return OptionalInt.empty();
        var volume = new DensityVolume(1, clipped.height(), 1, x, clipped.minY(), z);
        int size = volume.sizeY();
        var column = output == null ? null : new BlockState[size];
        if (output != null) output.setValue(new NoiseColumn(volume.minBlockY(), column));
        var picker = ((NoiseBasedChunkGeneratorAccess) (Object) generator).wg$globalFluidPicker().get();
        try (var noise = new NoiseChunk(state, null, settings, picker, Blender.empty(), volume)) {
            var aquifer = noise.aquifer();
            var materials = new BlockState[] {settings.defaultBlock(), Blocks.AIR.defaultBlockState(),
                Blocks.LAVA.defaultBlockState(), settings.defaultFluid()};
            var sampler = noise.cachingSamplers().get(settings.noiseRouter().finalDensity());
            try (var density = sampler.sampleVolume(noise.volume())) {
                // The stock generator's picker is the immutable closure from
                // createFluidPicker; the exact disabled aquifer has no world reads.
                boolean fixed = settings.aquifers().isEmpty() &&
                    picker.getClass().isHidden() && picker.getClass().getNestHost() == NoiseBasedChunkGenerator.class &&
                    aquifer.getClass().getName().equals("net.minecraft.world.level.levelgen.Aquifer$1") &&
                    aquifer.getClass().getNestHost() == Aquifer.class;
                boolean direct = fixed && column != null && predicate == null;
                var frame = direct ? null : new Frame(x, z, aquifer, density, materials, column, predicate);
                int result;
                try (var arena = Arena.ofConfined()) {
                    MemorySegment samples = MemorySegment.NULL, tags = MemorySegment.NULL;
                    if (fixed) {
                        samples = arena.allocate(JAVA_FLOAT, size);
                        MemorySegment.copy(((DensityBufferAccess) density).wg$values(), 0, samples, JAVA_FLOAT, 0, size);
                    }
                    if (direct) tags = arena.allocate(JAVA_BYTE, size);
                    var binding = Binding.NATIVE;
                    if (frame != null) ACTIVE.set(frame);
                    try {
                        var callback = direct ? MemorySegment.NULL : binding.step();
                        result = (int) binding.scan().invokeExact(volume.minBlockY(), size, settings.seaLevel(),
                            samples, tags, callback);
                    } catch (Throwable failure) {
                        throw original(frame != null && frame.failure != null ? frame.failure : failure);
                    } finally {
                        if (frame != null) ACTIVE.remove();
                    }
                    if (frame != null) {
                        COUNTERS.addAndGet(CALLBACKS, frame.calls);
                        if (frame.failure != null) {
                            COUNTERS.incrementAndGet(FAULTS);
                            throw original(frame.failure);
                        }
                    }
                    if (result < 0 || result > size || (direct && result != 0)) {
                        throw new IllegalStateException("Native noise column returned an invalid index: " + result);
                    }
                    if (direct) {
                        for (int i = 0; i < size; ++i) column[i] = materials[tags.getAtIndex(JAVA_BYTE, i)];
                        COUNTERS.incrementAndGet(DIRECT);
                    }
                }
                COUNTERS.incrementAndGet(fixed ? FIXED : LIVE);
                return result == 0 ? OptionalInt.empty() : OptionalInt.of(volume.blockY(result - 1) + 1);
            }
        }
    }

    static long[] counters() {
        var counts = new long[COUNTERS.length()];
        for (int i = 0; i < counts.length; ++i) counts[i] = COUNTERS.get(i);
        return counts;
    }

    @SuppressWarnings("unchecked")
    private static <E extends Throwable> RuntimeException original(Throwable failure) throws E {
        throw (E) failure;
    }
}
