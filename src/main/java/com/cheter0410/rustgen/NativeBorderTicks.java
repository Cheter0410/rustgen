package com.cheter0410.rustgen;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.concurrent.atomic.LongAdder;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.blending.BlendingData;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;

/** Ordered Blender border marking; Java still owns all world state and post-processing lists. */
public final class NativeBorderTicks {
    private static final boolean ENABLED = Boolean.getBoolean("rustgen.borderTicks");
    private static final int NEIGHBOR = 0, HEIGHT = 1, LEAVES = 2, FLUID = 3, MARK = 4;
    private static final long ERROR = Long.MIN_VALUE;
    private static final LongAdder SCANS = new LongAdder(), FALLBACKS = new LongAdder(), FAULTS = new LongAdder();
    private static final ThreadLocal<Frame> ACTIVE = new ThreadLocal<>();

    private record Bound(MethodHandle run, MemorySegment step) {
        static Bound bind() {
            try {
                var lib = Native.optionalSymbols();
                if (lib == null) return null;
                var symbol = lib.find("wg_blend_border_ticks_v1");
                if (symbol.isEmpty()) return null;
                var linker = Linker.nativeLinker();
                var target = MethodHandles.lookup().findStatic(NativeBorderTicks.class, "step",
                    MethodType.methodType(long.class, int.class, int.class, int.class, int.class));
                var step = linker.upcallStub(target,
                    FunctionDescriptor.of(JAVA_LONG, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT), Arena.global());
                return new Bound(linker.downcallHandle(symbol.get(),
                    FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, ADDRESS)), step);
            } catch (Exception | LinkageError unavailable) {
                return null;
            }
        }
    }

    private static final class Binding {
        static final Bound NATIVE = Bound.bind();
    }

    private static final class Frame {
        final WorldGenRegion world;
        final ChunkAccess chunk;
        final ChunkPos pos;
        final BlockPos.MutableBlockPos sample;
        final BlockPos origin;
        boolean entered;
        Throwable failure;

        Frame(WorldGenRegion world, ChunkAccess chunk, ChunkPos pos, BlockPos.MutableBlockPos sample, BlockPos origin) {
            this.world = world;
            this.chunk = chunk;
            this.pos = pos;
            this.sample = sample;
            this.origin = origin;
        }

        long step(int op, int x, int y, int z) {
            return switch (op) {
                case NEIGHBOR -> world.getChunk(pos.x() + x, pos.z() + z).isOldNoiseGeneration() ? 1 : 0;
                case HEIGHT -> chunk.getHeight(Heightmap.Types.MOTION_BLOCKING, x, z);
                case LEAVES -> {
                    sample.setWithOffset(origin, x, y, z);
                    yield chunk.getBlockState(sample).is(BlockTags.LEAVES) ? 1 : 0;
                }
                case FLUID -> chunk.getFluidState(sample).isEmpty() ? 0 : 1;
                case MARK -> {
                    chunk.markPosForPostProcessing(sample);
                    yield 0;
                }
                default -> ERROR;
            };
        }
    }

    private NativeBorderTicks() { }

    private static long step(int op, int x, int y, int z) {
        var frame = ACTIVE.get();
        if (frame == null || frame.failure != null) return ERROR;
        frame.entered = true;
        try {
            return frame.step(op, x, y, z);
        } catch (Throwable failure) {
            frame.failure = failure;
            return ERROR;
        }
    }

    /** True after completing the original scan; false only before any world callback. */
    public static boolean scan(WorldGenRegion world, ChunkAccess chunk, ChunkPos pos,
            BlockPos.MutableBlockPos sample, BlockPos origin, BlendingData data) {
        if (!ENABLED) return false;
        if (!StockFeatureScope.verified() || world == null || world.getClass() != WorldGenRegion.class ||
                chunk.getClass() != ProtoChunk.class || data == null || data.getClass() != BlendingData.class ||
                Binding.NATIVE == null || ACTIVE.get() != null) return fallback();
        int low = data.getAreaWithOldGeneration().getMinY();
        int high = data.getAreaWithOldGeneration().getMaxY();
        long size = (long) high - low + 1;
        if (size < 1 || size > 4096) return fallback();
        var frame = new Frame(world, chunk, pos, sample, origin);
        int result;
        ACTIVE.set(frame);
        try {
            var binding = Binding.NATIVE;
            // For an exact stock ProtoChunk, isOldNoiseGeneration reads
            // the same final blendingData field the original just returned.
            result = (int) binding.run().invokeExact(low, high, 1, binding.step());
        } catch (Throwable failure) {
            if (!frame.entered && !(failure instanceof Error)) return fallback();
            FAULTS.increment();
            throw original(frame.failure == null ? failure : frame.failure);
        } finally {
            ACTIVE.remove();
        }
        if (frame.failure != null) {
            FAULTS.increment();
            throw original(frame.failure);
        }
        if (result != 0) {
            if (!frame.entered) return fallback();
            FAULTS.increment();
            throw new IllegalStateException("Original Blender border visit failed after world access: " + result);
        }
        SCANS.increment();
        return true;
    }

    static long[] counters() { return new long[] {SCANS.sum(), FALLBACKS.sum(), FAULTS.sum()}; }

    private static boolean fallback() { FALLBACKS.increment(); return false; }

    @SuppressWarnings("unchecked")
    private static <E extends Throwable> RuntimeException original(Throwable failure) throws E {
        throw (E) failure;
    }
}
