package com.cheter0410.rustgen;

import com.google.common.collect.ImmutableMap;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.invoke.MethodHandle;
import java.util.Map;
import java.util.concurrent.atomic.LongAdder;
import net.minecraft.core.CompositeDirection.Direction8;
import net.minecraft.world.level.levelgen.blending.Blender.DistanceGetter;
import net.minecraft.world.level.levelgen.blending.BlendingData;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_DOUBLE;
import static java.lang.foreign.ValueLayout.JAVA_INT;

/** Pure old-generation box distance, after the original Blender has read the neighbors. */
public final class NativeOldChunkDistance {
    private static final boolean ENABLED = Boolean.getBoolean("rustgen.oldChunkDistance");
    private static final int WORDS = 4;
    private static final LongAdder PLANS = new LongAdder(), QUERIES = new LongAdder(), FALLBACKS = new LongAdder();

    private static final class Binding {
        static final MethodHandle DISTANCE = bind();

        private static MethodHandle bind() {
            try {
                var library = Native.optionalSymbols();
                if (library == null) return null;
                var symbol = library.find("wg_old_chunk_distance_v1");
                if (symbol.isEmpty()) return null;
                return Linker.nativeLinker().downcallHandle(symbol.get(),
                    FunctionDescriptor.of(JAVA_DOUBLE, ADDRESS, JAVA_INT, JAVA_DOUBLE, JAVA_DOUBLE, JAVA_DOUBLE),
                    Linker.Option.critical(true));
            } catch (Exception | LinkageError unavailable) {
                return null;
            }
        }
    }

    private NativeOldChunkDistance() { }

    /** No world reads: the original factory has already resolved these immutable inputs. */
    public static DistanceGetter create(BlendingData center, Map<Direction8, BlendingData> neighbors) {
        if (!ENABLED) return null;
        if (!StockFeatureScope.verified() || Binding.DISTANCE == null || !(neighbors instanceof ImmutableMap) ||
                neighbors.size() > 8) return fallback();
        int count = neighbors.size() + (center == null ? 0 : 1);
        if (count == 0) return fallback();
        var descriptors = new int[count * WORDS];
        int base = 0;
        if (center != null) {
            if (!append(descriptors, base, null, center)) return fallback();
            base += WORDS;
        }
        for (var element : neighbors.entrySet()) {
            if (!append(descriptors, base, element.getKey(), element.getValue())) return fallback();
            base += WORDS;
        }
        var numeric = MemorySegment.ofArray(descriptors);
        PLANS.increment();
        return (x, y, z) -> {
            double result;
            try {
                result = (double) Binding.DISTANCE.invokeExact(numeric, count, x, y, z);
            } catch (Throwable failure) {
                if (failure instanceof Error error) throw error;
                throw new IllegalStateException("Native old-chunk distance failed", failure);
            }
            if (!(result >= 0.0)) throw new IllegalStateException("Invalid native old-chunk distance");
            QUERIES.increment();
            return result;
        };
    }

    private static boolean append(int[] output, int offset, Direction8 direction, BlendingData data) {
        if (data == null || data.getClass() != BlendingData.class) return false;
        var area = data.getAreaWithOldGeneration();
        int height = area.getHeight();
        if (height < 0) return false;
        int minY = area.getMinY();
        int sx = 0, sz = 0;
        if (direction != null) {
            for (var step : direction.getDirections()) {
                sx += step.getStepX();
                sz += step.getStepZ();
            }
        }
        output[offset] = sx;
        output[offset + 1] = minY;
        output[offset + 2] = sz;
        output[offset + 3] = height;
        return true;
    }

    static long[] counters() {
        return new long[] {PLANS.sum(), QUERIES.sum(), FALLBACKS.sum()};
    }

    private static DistanceGetter fallback() { FALLBACKS.increment(); return null; }
}
