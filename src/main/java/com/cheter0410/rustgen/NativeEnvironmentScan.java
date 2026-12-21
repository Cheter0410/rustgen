package com.cheter0410.rustgen;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Consumer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.levelgen.placement.EnvironmentScanPlacement;
import net.minecraft.world.level.levelgen.placement.PlacementContext;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_INT;

public final class NativeEnvironmentScan {
    private static final boolean ENABLED = StockFeatureScope.enabled("rustgen.environmentScan");
    private static final ThreadLocal<Call> CURRENT = new ThreadLocal<>();
    private static final LongAdder SCANS = new LongAdder();

    private NativeEnvironmentScan() { }

    private record Hooks(MethodHandle scan, MemorySegment callback) {
        static final Hooks INSTANCE = bind();

        private static Hooks bind() {
            try {
                var library = Native.optionalSymbols();
                if (library == null) return null;
                var symbol = library.find("wg_environment_scan_v1");
                if (symbol.isEmpty()) return null;
                var linker = Linker.nativeLinker();
                return new Hooks(linker.downcallHandle(symbol.get(), FunctionDescriptor.of(JAVA_INT,
                    JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, ADDRESS)),
                    linker.upcallStub(MethodHandles.lookup().findStatic(NativeEnvironmentScan.class, "io",
                        MethodType.methodType(int.class, int.class, int.class, int.class, int.class)),
                        FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT), Arena.global()));
            } catch (Exception | LinkageError unavailable) {
                Rustgen.warnOnce("native EnvironmentScan unavailable, using Java: " + unavailable);
                return null;
            }
        }
    }

    /** True means the scan is consumed, whether or not it yielded a position. */
    public static boolean tryScan(EnvironmentScanPlacement placement, PlacementContext context, BlockPos origin,
                                  Consumer<BlockPos> consumer) {
        if (!ENABLED || NativeSurface.MODE != NativeSurface.Mode.NATIVE || !StockFeatureScope.verified()
                || origin == null || placement.directionOfSearch() == null
                || placement.maxSteps() < 0 || placement.maxSteps() > 64
                || placement.targetCondition() == null || placement.allowedSearchCondition() == null) return false;
        var hooks = Hooks.INSTANCE;
        if (hooks == null) return false;
        var d = placement.directionOfSearch();
        var call = new Call(placement, context.getLevel(), origin.mutable());
        var previous = CURRENT.get();
        int result;
        CURRENT.set(call);
        try {
            result = (int) hooks.scan.invokeExact(origin.getX(), origin.getY(), origin.getZ(), d.getStepX(), d.getStepY(),
                d.getStepZ(), placement.maxSteps(), hooks.callback);
            if (call.failure != null) throw unchecked(call.failure);
            if (result < 0 || result > 1) throw new IllegalStateException("native EnvironmentScan returned " + result);
        } catch (Throwable failure) {
            throw unchecked(failure);
        } finally {
            if (previous == null) CURRENT.remove();
            else CURRENT.set(previous);
        }
        // Like the original, pass exactly the cursor the target predicate saw.
        // Any consumer failure escapes normally; the Java method must not retry.
        if (result == 1) consumer.accept(call.cursor);
        SCANS.increment();
        return true;
    }

    static long scans() { return SCANS.sum(); }

    private static int io(int op, int x, int y, int z) {
        var call = CURRENT.get();
        if (call == null) return -1;
        try {
            var pos = call.cursor.set(x, y, z);
            return switch (op) {
                case 0 -> call.placement.allowedSearchCondition().test(call.level, pos) ? 1 : 0;
                case 1 -> call.placement.targetCondition().test(call.level, pos) ? 1 : 0;
                case 2 -> call.level.isOutsideBuildHeight(y) ? 1 : 0;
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
        return new IllegalStateException("native EnvironmentScan failed", failure);
    }

    private static final class Call {
        final EnvironmentScanPlacement placement;
        final WorldGenLevel level;
        final BlockPos.MutableBlockPos cursor;
        Throwable failure;
        Call(EnvironmentScanPlacement placement, WorldGenLevel level, BlockPos.MutableBlockPos cursor) {
            this.placement = placement;
            this.level = level;
            this.cursor = cursor;
        }
    }
}
