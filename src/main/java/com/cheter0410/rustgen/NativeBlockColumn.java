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
import net.minecraft.world.level.levelgen.feature.BlockColumnFeature;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_INT;

/** Opt-in, synchronous Rust planning and original Minecraft operations. */
public final class NativeBlockColumn {
    private static final boolean ENABLED = StockFeatureScope.enabled("rustgen.blockColumn");
    private static final ThreadLocal<Call> CURRENT = new ThreadLocal<>();
    private static final LongAdder CALLS = new LongAdder();

    private NativeBlockColumn() { }

    private record Hooks(MethodHandle place, MemorySegment callback) {
        static final Hooks INSTANCE = bind();

        private static Hooks bind() {
            try {
                var library = Native.optionalSymbols();
                if (library == null) return null;
                var symbol = library.find("wg_block_column_v1");
                if (symbol.isEmpty()) return null;
                var linker = Linker.nativeLinker();
                return new Hooks(linker.downcallHandle(symbol.get(), FunctionDescriptor.of(JAVA_INT,
                    ADDRESS, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, ADDRESS)),
                    linker.upcallStub(MethodHandles.lookup().findStatic(NativeBlockColumn.class, "io",
                        MethodType.methodType(int.class, int.class, int.class, int.class, int.class, int.class)),
                        FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT), Arena.global()));
            } catch (Exception | LinkageError unavailable) {
                Rustgen.warnOnce("native BlockColumn unavailable, using Java: " + unavailable);
                return null;
            }
        }
    }

    /** Null exclusively means preflight chose Vanilla before any sample or world operation. */
    public static Boolean tryPlace(BlockColumnFeature feature, WorldGenLevel level, RandomSource random, BlockPos origin) {
        if (!ENABLED || NativeSurface.MODE != NativeSurface.Mode.NATIVE || !StockFeatureScope.verified()
                || origin == null || feature.direction() == null || feature.allowedPlacement() == null) return null;
        var hooks = Hooks.INSTANCE;
        if (hooks == null || !StockFeatureScope.immutable(feature.layers()) || feature.layers().size() > 64) return null;
        int maxHeight = 0;
        for (var layer : feature.layers()) {
            if (layer == null || layer.height() == null || layer.height().minInclusive() < 0) return null;
            int max = layer.height().maxInclusive();
            if (max < 0 || max > 4096 - maxHeight) return null;
            maxHeight += max;
        }
        var d = feature.direction();
        var call = new Call(feature, level, random);
        var previous = CURRENT.get();
        CURRENT.set(call);
        try (var arena = Arena.ofConfined()) {
            // Independent first phase of original BlockColumnFeature.place. Hand
            // every height off together; remaining world operations interleave live.
            int count = feature.layers().size();
            var heights = count == 0 ? MemorySegment.NULL : arena.allocate(JAVA_INT, count);
            for (int i = 0; i < count; ++i) {
                heights.setAtIndex(JAVA_INT, i, feature.layers().get(i).height().sample(random));
            }
            int placed = (int) hooks.place.invokeExact(heights, count, origin.getX(), origin.getY(), origin.getZ(),
                d.getStepX(), d.getStepY(), d.getStepZ(), feature.prioritizeTip() ? 1 : 0, hooks.callback);
            if (call.failure != null) throw unchecked(call.failure);
            if (placed < 0 || placed > 1) throw new IllegalStateException("native BlockColumn returned " + placed);
            CALLS.increment();
            return placed == 1;
        } catch (Throwable failure) {
            throw unchecked(failure);
        } finally {
            if (previous == null) CURRENT.remove();
            else CURRENT.set(previous);
        }
    }

    static long calls() { return CALLS.sum(); }

    private static int io(int op, int layer, int x, int y, int z) {
        var call = CURRENT.get();
        if (call == null) return -1;
        try {
            return switch (op) {
                case 0 -> call.feature.allowedPlacement().test(call.level, call.check.set(x, y, z)) ? 1 : 0;
                case 1 -> {
                    var pos = call.write.set(x, y, z);
                    var state = call.feature.layers().get(layer).state().value().getState(call.level, call.random, pos);
                    call.level.setBlock(pos, state, 2);
                    yield 0;
                }
                default -> -1;
            };
        } catch (Throwable failure) {
            call.failure = failure;
            return -1;
        }
    }

    private static RuntimeException unchecked(Throwable failure) {
        if (failure instanceof RuntimeException runtime) return runtime;
        if (failure instanceof Error error) throw error;
        return new IllegalStateException("native BlockColumn failed", failure);
    }

    private static final class Call {
        final BlockColumnFeature feature;
        final WorldGenLevel level;
        final RandomSource random;
        final BlockPos.MutableBlockPos check = new BlockPos.MutableBlockPos(), write = new BlockPos.MutableBlockPos();
        Throwable failure;

        Call(BlockColumnFeature feature, WorldGenLevel level, RandomSource random) {
            this.feature = feature;
            this.level = level;
            this.random = random;
        }
    }
}
