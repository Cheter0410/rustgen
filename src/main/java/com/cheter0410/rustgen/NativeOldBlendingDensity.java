package com.cheter0410.rustgen;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Predicate;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ImposterProtoChunk;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.ProtoChunk;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_FLOAT;
import static java.lang.foreign.ValueLayout.JAVA_INT;

public final class NativeOldBlendingDensity {
    private static final boolean ENABLED = Boolean.getBoolean("rustgen.oldBlendingDensity");
    private static final ThreadLocal<Frame> ACTIVE = new ThreadLocal<>();
    private static final LongAdder COLUMNS = new LongAdder(), READS = new LongAdder(), FALLBACKS = new LongAdder(),
        FAULTS = new LongAdder();

    private record Bound(MethodHandle run, MemorySegment read) {
        static Bound bind() {
            try {
                var lib = Native.optionalSymbols();
                if (lib == null) return null;
                var symbol = lib.find("wg_old_blending_density_v1");
                if (symbol.isEmpty()) return null;
                var linker = Linker.nativeLinker();
                var step = MethodHandles.lookup().findStatic(NativeOldBlendingDensity.class, "readGround",
                    MethodType.methodType(int.class));
                return new Bound(linker.downcallHandle(symbol.get(),
                        FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, ADDRESS, ADDRESS)),
                    linker.upcallStub(step, FunctionDescriptor.of(JAVA_INT), Arena.global()));
            } catch (Exception | LinkageError unavailable) {
                return null;
            }
        }
    }

    private static final class Binding {
        static final Bound NATIVE = Bound.bind();
    }

    private static final class Frame {
        final BlockPos.MutableBlockPos pos;
        final Predicate<BlockPos> original;
        long reads;
        Throwable failure;

        Frame(int x, int top, int z, Predicate<BlockPos> original) {
            pos = new BlockPos.MutableBlockPos(x, top + 1, z);
            this.original = original;
        }
    }

    private NativeOldBlendingDensity() { }

    private static int readGround() {
        var frame = ACTIVE.get();
        if (frame == null || frame.failure != null) return -1;
        ++frame.reads;
        try {
            // Use the same live mutable cursor and unmodified isGround,
            // including both block tags and later collision shape queries.
            return frame.original.test(frame.pos.move(Direction.DOWN)) ? 1 : 0;
        } catch (Throwable failure) {
            frame.failure = failure;
            return -1;
        }
    }

    public static float[] sample(ChunkAccess chunk, LevelHeightAccessor legacy,
                                 int x, int z, int surface, Predicate<BlockPos> ground) {
        if (!ENABLED) return null;
        if (!StockFeatureScope.verified() || !stockChunk(chunk) || Binding.NATIVE == null ||
                legacy == null || ground == null || ACTIVE.get() != null ||
                x < 0 || x > 15 || z < 0 || z > 15 || surface < -1_048_576 || surface > 1_048_576) return fallback();
        long cells = (long) legacy.getSectionsCount() * 2;
        if (cells < 2 || cells > 512) return fallback();
        int top = legacy.getMaxY(), minY = legacy.getMinY();
        if (top < minY || top > 1_048_576 || minY < -1_048_576) return fallback();
        int minCell = legacy.getMinSectionY() * 2 + 1;

        var frame = new Frame(x, top, z, ground);
        try (var arena = Arena.ofConfined()) {
            var result = arena.allocate(JAVA_FLOAT, cells);
            int disposition;
            ACTIVE.set(frame);
            try {
                var binding = Binding.NATIVE;
                disposition = (int) binding.run().invokeExact((int) cells, minCell, surface, result, binding.read());
            } catch (Throwable thrown) {
                if (frame.reads == 0 && !(thrown instanceof Error)) return fallback();
                FAULTS.increment();
                throw original(frame.failure == null ? thrown : frame.failure);
            } finally {
                ACTIVE.remove();
                READS.add(frame.reads);
            }
            if (frame.failure != null) {
                FAULTS.increment();
                throw original(frame.failure);
            }
            if (disposition != 0 || frame.reads != cells * 8 - 1) {
                if (frame.reads == 0) return fallback();
                FAULTS.increment();
                throw new IllegalStateException("Original old-density column stopped after a live read: " + disposition);
            }
            COLUMNS.increment();
            return result.toArray(JAVA_FLOAT);
        }
    }

    private static boolean stockChunk(ChunkAccess chunk) {
        if (chunk == null) return false;
        var type = chunk.getClass();
        return type == ProtoChunk.class || type == LevelChunk.class || type == ImposterProtoChunk.class;
    }

    static long[] counters() { return new long[] {COLUMNS.sum(), READS.sum(), FALLBACKS.sum(), FAULTS.sum()}; }

    private static float[] fallback() { FALLBACKS.increment(); return null; }

    @SuppressWarnings("unchecked")
    private static <E extends Throwable> RuntimeException original(Throwable failure) throws E {
        throw (E) failure;
    }
}
