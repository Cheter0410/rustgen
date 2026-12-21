package com.cheter0410.rustgen;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.List;
import java.util.concurrent.atomic.LongAdder;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.feature.DeltaFeature;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_INT;

/** Opt-in stock Nether Delta dispatch. Rust requests operations in their original Java order. */
public final class NativeDeltaFeature {
    private static final boolean ENABLED = StockFeatureScope.enabled("rustgen.deltaFeature");
    private static final ThreadLocal<Call> CURRENT = new ThreadLocal<>();
    private static final LongAdder PLACEMENTS = new LongAdder();

    private NativeDeltaFeature() {}

    private record Hooks(MethodHandle place, MemorySegment callback) {
        static final Hooks INSTANCE = bind();

        private static Hooks bind() {
            try {
                var library = Native.optionalSymbols();
                if (library == null) return null;
                var symbol = library.find("wg_delta_feature_v1");
                if (symbol.isEmpty()) return null;
                var linker = Linker.nativeLinker();
                var place = linker.downcallHandle(symbol.get(),
                    FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, ADDRESS));
                var callback = linker.upcallStub(
                    MethodHandles.lookup().findStatic(NativeDeltaFeature.class, "io",
                        MethodType.methodType(int.class, int.class, int.class, int.class, int.class)),
                    FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT), Arena.global());
                return new Hooks(place, callback);
            } catch (Exception | LinkageError unavailable) {
                Rustgen.warnOnce("native Nether Delta unavailable, using Java: " + unavailable);
                return null;
            }
        }
    }

    /** null is an unsupported preflight, false is a completed placement with no write attempts. */
    public static Boolean tryPlace(DeltaFeature feature, WorldGenLevel level, ChunkGenerator generator,
                                   RandomSource random, BlockPos origin, List<Block> cannotReplace) {
        if (!ENABLED || NativeSurface.MODE != NativeSurface.Mode.NATIVE
                || !(level instanceof WorldGenRegion region) || region.getClass() != WorldGenRegion.class
                || origin == null || random == null
                || !DeltaShadow.supported(feature, region, generator, origin)) return null;
        var hooks = Hooks.INSTANCE;
        if (hooks == null) return null;

        var call = new Call(feature, region, cannotReplace);
        var previous = CURRENT.get();
        CURRENT.set(call);
        try {
            // These are the original Java providers. The first draw, and every
            // operation after it, are terminal: never call vanilla again.
            boolean sampledRim = random.nextDouble() < 0.9;
            int dx = sampledRim ? feature.rimSize().sample(random) : 0;
            int dz = sampledRim ? feature.rimSize().sample(random) : 0;
            int rx = feature.size().sample(random);
            int rz = feature.size().sample(random);
            int result = (int) hooks.place.invokeExact(
                origin.getX(), origin.getY(), origin.getZ(), rx, rz, dx, dz, sampledRim ? 1 : 0, hooks.callback);
            if (call.failure != null) throw unchecked(call.failure);
            if (result < 0 || result > 1) throw new IllegalStateException("native Nether Delta returned " + result);
            PLACEMENTS.increment();
            return result == 1;
        } catch (Throwable failure) {
            throw unchecked(failure);
        } finally {
            if (previous == null) CURRENT.remove();
            else CURRENT.set(previous);
        }
    }

    static long completedPlacements() {
        return PLACEMENTS.sum();
    }

    private static int io(int op, int x, int y, int z) {
        var call = CURRENT.get();
        if (call == null) return -1;
        try {
            return switch (op) {
                case 0 -> {
                    var block = call.level.getBlockState(call.cursor.set(x, y, z)).getBlock();
                    yield block == call.feature.contents().getBlock() || call.cannotReplace.contains(block) ? 1 : 0;
                }
                case 1 -> call.level.getBlockState(call.cursor.set(x, y, z)).isAir() ? 1 : 0;
                // Java owns write acceptance and side effects; this is exactly the original
                // Feature.setBlock, including its ignored return value and original flags.
                case 2, 3 -> {
                    call.feature.setBlock(call.level, new BlockPos(x, y, z),
                        op == 2 ? call.feature.rim() : call.feature.contents());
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
        return new IllegalStateException("native Nether Delta failed", failure);
    }

    private static final class Call {
        final DeltaFeature feature;
        final WorldGenRegion level;
        final List<Block> cannotReplace;
        final BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
        Throwable failure;

        Call(DeltaFeature feature, WorldGenRegion level, List<Block> cannotReplace) {
            this.feature = feature;
            this.level = level;
            this.cannotReplace = cannotReplace;
        }
    }
}
