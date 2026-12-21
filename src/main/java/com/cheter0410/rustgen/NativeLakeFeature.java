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
import net.minecraft.tags.FluidTags;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.feature.LakeFeature;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_DOUBLE;
import static java.lang.foreign.ValueLayout.JAVA_INT;

public final class NativeLakeFeature {
    private static final boolean ENABLED = Boolean.getBoolean("rustgen.lakeFeature");
    private static final ThreadLocal<Call> CURRENT = new ThreadLocal<>();
    private static final LongAdder COMPLETED = new LongAdder();

    private NativeLakeFeature() { }

    private record Hooks(MethodHandle place, MemorySegment callback) {
        static final Hooks INSTANCE = bind();

        private static Hooks bind() {
            try {
                var library = Native.optionalSymbols();
                if (library == null) return null;
                var symbol = library.find("wg_lake_feature_v1");
                if (symbol.isEmpty()) return null;
                var linker = Linker.nativeLinker();
                return new Hooks(linker.downcallHandle(symbol.get(), FunctionDescriptor.of(JAVA_INT,
                    JAVA_INT, JAVA_INT, JAVA_INT, ADDRESS, JAVA_INT, ADDRESS)),
                    linker.upcallStub(MethodHandles.lookup().findStatic(NativeLakeFeature.class, "io",
                        MethodType.methodType(int.class, int.class, int.class, int.class, int.class)),
                        FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT), Arena.global()));
            } catch (Exception | LinkageError unavailable) {
                Rustgen.warnOnce("native LakeFeature unavailable, using Java: " + unavailable);
                return null;
            }
        }
    }

    public static Boolean tryPlace(LakeFeature feature, WorldGenLevel level, RandomSource random, BlockPos origin) {
        if (!ENABLED || NativeSurface.MODE != NativeSurface.Mode.NATIVE || !StockFeatureScope.verified()
                || origin == null || level == null || random == null) return null;
        var hooks = Hooks.INSTANCE;
        if (hooks == null) return null;
        if (origin.getY() <= level.getMinY() + 4) return false;
        var base = origin.offset(-8, -4, -8);
        var call = new Call(feature, level, random, base.getY());
        var previous = CURRENT.get();
        CURRENT.set(call);
        try (var arena = Arena.ofConfined()) {
            // All six doubles per ellipsoid precede every provider/read/write in
            // the original. Send this independent phase as one packed array.
            int count = random.nextInt(4) + 4;
            if (count < 4 || count > 7) throw new IllegalStateException("invalid LakeFeature RNG bound");
            var samples = arena.allocate(JAVA_DOUBLE, 6L * count);
            for (int i = 0; i < 6 * count; ++i) samples.setAtIndex(JAVA_DOUBLE, i, random.nextDouble());
            int result = (int) hooks.place.invokeExact(base.getX(), base.getY(), base.getZ(), samples, count, hooks.callback);
            if (call.failure != null) throw unchecked(call.failure);
            if (result < 0 || result > 1) throw new IllegalStateException("native LakeFeature returned " + result);
            COMPLETED.increment();
            return result == 1;
        } catch (Throwable failure) {
            throw unchecked(failure);
        } finally {
            if (previous == null) CURRENT.remove();
            else CURRENT.set(previous);
        }
    }

    static long completed() { return COMPLETED.sum(); }

    private static int io(int op, int x, int y, int z) {
        var call = CURRENT.get();
        if (call == null) return -1;
        try {
            var pos = new BlockPos(x, y, z);
            var f = call.feature;
            var level = call.level;
            return switch (op) {
                case 0 -> { call.fluid = f.fluid().value().getState(level, call.random, pos); yield 0; }
                case 1 -> {
                    var state = level.getBlockState(pos);
                    yield y - call.baseY >= 4 ? (state.liquid() ? 1 : 0)
                        : (state.isSolid() ? 2 : (state == call.fluid ? 4 : 0));
                }
                case 2 -> f.canPlaceFeature().test(level, pos) ? 1 : 0;
                case 3 -> f.canReplaceWithAirOrFluid().test(level, pos) ? 1 : 0;
                case 4 -> {
                    var air = Blocks.CAVE_AIR.defaultBlockState();
                    level.setBlock(pos, air, 2);
                    level.scheduleTick(pos, air.getBlock(), 0);
                    f.markAboveForPostProcessing(level, pos);
                    yield 0;
                }
                case 5 -> { level.setBlock(pos, call.fluid, 2); yield 0; }
                case 6 -> {
                    call.barrier = f.barrier().value().getState(level, call.random, pos);
                    yield call.barrier.isAir() ? 0 : 1;
                }
                case 7 -> call.random.nextInt(2);
                case 8 -> level.getBlockState(pos).isSolid() ? 1 : 0;
                case 9 -> f.canReplaceWithBarrier().test(level, pos) ? 1 : 0;
                case 10 -> {
                    level.setBlock(pos, call.barrier, 2);
                    f.markAboveForPostProcessing(level, pos);
                    yield 0;
                }
                case 11 -> call.fluid.getFluidState().is(FluidTags.WATER) ? 1 : 0;
                case 12 -> level.getBiome(pos).value().shouldFreeze(level, pos, false) ? 1 : 0;
                case 13 -> { level.setBlock(pos, Blocks.ICE.defaultBlockState(), 2); yield 0; }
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
        return new IllegalStateException("native LakeFeature failed", failure);
    }

    private static final class Call {
        final LakeFeature feature;
        final WorldGenLevel level;
        final RandomSource random;
        final int baseY;
        BlockState fluid, barrier;
        Throwable failure;
        Call(LakeFeature feature, WorldGenLevel level, RandomSource random, int baseY) {
            this.feature = feature;
            this.level = level;
            this.random = random;
            this.baseY = baseY;
        }
    }
}
