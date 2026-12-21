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
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.levelgen.feature.EndIslandFeature;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_INT;

/** Rust owns the End Island geometry; Java still executes the live RNG and writes. */
public final class NativeEndIslandFeature {
    private static final boolean ENABLED = StockFeatureScope.enabled("rustgen.endIslandFeature");
    private static final ThreadLocal<Call> CURRENT = new ThreadLocal<>();
    private static final LongAdder PLACEMENTS = new LongAdder();

    private NativeEndIslandFeature() {}

    private record Hooks(MethodHandle place, MemorySegment draw, MemorySegment write) {
        static final Hooks INSTANCE = bind();

        private static Hooks bind() {
            try {
                var library = Native.optionalSymbols();
                if (library == null) return null;
                var symbol = library.find("wg_end_island_feature_v1");
                if (symbol.isEmpty()) return null;

                var linker = Linker.nativeLinker();
                var lookup = MethodHandles.lookup();
                var place = linker.downcallHandle(symbol.get(), FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS));
                var draw = linker.upcallStub(
                    lookup.findStatic(NativeEndIslandFeature.class, "draw", MethodType.methodType(int.class, int.class)),
                    FunctionDescriptor.of(JAVA_INT, JAVA_INT), Arena.global());
                var write = linker.upcallStub(
                    lookup.findStatic(NativeEndIslandFeature.class, "write", MethodType.methodType(int.class, int.class, MemorySegment.class, int.class)),
                    FunctionDescriptor.of(JAVA_INT, JAVA_INT, ADDRESS, JAVA_INT), Arena.global());
                return new Hooks(place, draw, write);
            } catch (Exception | LinkageError unavailable) {
                Rustgen.warnOnce("native End Island unavailable, using Java: " + unavailable);
                return null;
            }
        }
    }

    /**
     * Return false only on preflight, before any RNG calls or writes, so
     * falling back to vanilla cannot double either side effect.
     */
    public static boolean tryPlace(EndIslandFeature feature, WorldGenLevel level, RandomSource random, BlockPos origin) {
        if (!ENABLED || NativeSurface.MODE == NativeSurface.Mode.OFF || Hooks.INSTANCE == null) return false;
        var hooks = Hooks.INSTANCE;
        var call = new Call(feature, level, random, origin);
        var previous = CURRENT.get();
        CURRENT.set(call);
        try {
            int result = (int) hooks.place.invokeExact(hooks.draw, hooks.write);
            if (call.failure != null) throw unchecked(call.failure);
            if (result != 1) throw new IllegalStateException("native End Island returned " + result);
            PLACEMENTS.increment();
            return true;
        } catch (Throwable failure) {
            throw unchecked(failure);
        } finally {
            if (previous == null) CURRENT.remove();
            else CURRENT.set(previous);
        }
    }

    static long successfulPlacements() {
        return PLACEMENTS.sum();
    }

    private static RuntimeException unchecked(Throwable failure) {
        if (failure instanceof RuntimeException runtime) return runtime;
        if (failure instanceof Error error) throw error;
        return new IllegalStateException("native End Island failed", failure);
    }

    private static int draw(int bound) {
        var call = CURRENT.get();
        if (call == null) return -1;
        try {
            return call.random.nextInt(bound);
        } catch (Throwable failure) {
            call.failure = failure;
            return -1; // Exceptions cannot unwind through a Java FFM upcall.
        }
    }

    private static int write(int y, MemorySegment xz, int count) {
        var call = CURRENT.get();
        if (call == null) return 0;
        try {
            if (count < 1 || count > 169 || xz.address() == 0) throw new IllegalStateException("invalid End Island layer");
            // Rust owns this memory; use it only during this callback.
            var offsets = xz.reinterpret(2L * count * JAVA_INT.byteSize());
            for (int i = 0; i < count; ++i) {
                int x = offsets.getAtIndex(JAVA_INT, 2L * i);
                int z = offsets.getAtIndex(JAVA_INT, 2L * i + 1);
                call.feature.setBlock(call.level, call.origin.offset(x, y, z), Blocks.END_STONE.defaultBlockState());
            }
            return 1;
        } catch (Throwable failure) {
            call.failure = failure;
            return 0;
        }
    }

    private static final class Call {
        final EndIslandFeature feature;
        final WorldGenLevel level;
        final RandomSource random;
        final BlockPos origin;
        Throwable failure;

        Call(EndIslandFeature feature, WorldGenLevel level, RandomSource random, BlockPos origin) {
            this.feature = feature;
            this.level = level;
            this.random = random;
            this.origin = origin;
        }
    }
}
