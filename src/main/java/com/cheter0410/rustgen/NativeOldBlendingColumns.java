package com.cheter0410.rustgen;

import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.invoke.MethodHandle;
import java.util.EnumSet;
import java.util.Set;
import java.util.concurrent.atomic.LongAdder;
import net.minecraft.core.CompositeDirection.Direction8;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ImposterProtoChunk;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.ProtoChunk;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_INT;

/** Native plans immutable geometry only; callers still fetch and store each original column live. */
public final class NativeOldBlendingColumns {
    private static final boolean ENABLED = Boolean.getBoolean("rustgen.oldBlendingColumns");
    private static final Class<?> STOCK_DIRECTIONS = EnumSet.noneOf(Direction8.class).getClass();
    private static final int STRIDE = 3, CAP = 16;
    private static final LongAdder PLANS = new LongAdder(), COLUMNS = new LongAdder(), FALLBACKS = new LongAdder();

    public record Plan(int[] words, int size) {
        public int slot(int i) { return words[STRIDE * i]; }
        public int x(int i) { return words[STRIDE * i + 1]; }
        public int z(int i) { return words[STRIDE * i + 2]; }
    }

    private static final class Binding {
        static final MethodHandle PLAN = bind();

        private static MethodHandle bind() {
            try {
                var lib = Native.optionalSymbols();
                if (lib == null) return null;
                var symbol = lib.find("wg_old_blending_columns_v1");
                return symbol.isEmpty() ? null : Linker.nativeLinker().downcallHandle(symbol.get(),
                    FunctionDescriptor.of(JAVA_INT, JAVA_INT, ADDRESS, JAVA_INT), Linker.Option.critical(true));
            } catch (Exception | LinkageError unavailable) {
                return null;
            }
        }
    }

    private NativeOldBlendingColumns() { }

    public static Plan plan(ChunkAccess chunk, Set<Direction8> newer) {
        if (!ENABLED) return null;
        if (!StockFeatureScope.verified() || newer == null || newer.getClass() != STOCK_DIRECTIONS ||
                !stockChunk(chunk) || Binding.PLAN == null) return fallback();
        int mask = 0;
        for (Object value : newer) {
            if (!(value instanceof Direction8 direction)) return fallback();
            mask |= 1 << direction.ordinal();
        }
        var words = new int[CAP * STRIDE];
        final int size;
        try {
            size = (int) Binding.PLAN.invokeExact(mask, MemorySegment.ofArray(words), words.length);
        } catch (Throwable failure) {
            if (failure instanceof Error fatal) throw fatal;
            return fallback();
        }
        if (size < 0 || size > CAP) return fallback();
        var plan = new Plan(words, size);
        int seen = 0;
        for (int i = 0; i < size; ++i) {
            int slot = plan.slot(i), x = plan.x(i), z = plan.z(i);
            if (slot < 0 || slot >= CAP || x < 0 || x > 15 || z < 0 || z > 15 || (seen & (1 << slot)) != 0) {
                return fallback();
            }
            seen |= 1 << slot;
        }
        PLANS.increment();
        COLUMNS.add(size);
        return plan;
    }

    private static boolean stockChunk(ChunkAccess chunk) {
        if (chunk == null) return false;
        var type = chunk.getClass();
        return type == ProtoChunk.class || type == ImposterProtoChunk.class || type == LevelChunk.class;
    }

    static long[] counters() { return new long[] {PLANS.sum(), COLUMNS.sum(), FALLBACKS.sum()}; }

    private static Plan fallback() { FALLBACKS.increment(); return null; }
}
