package com.cheter0410.rustgen;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.invoke.MethodHandle;
import java.util.concurrent.atomic.LongAdder;

import net.minecraft.world.level.levelgen.WorldgenRandom;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;

/** Native carver source factors; Java still owns the live RNG and all its callbacks. */
public final class NativeCarverSeed {
    private static final boolean ENABLED = StockFeatureScope.enabled("rustgen.carverSourceSeed");
    private static final boolean COMPACT_COMMIT = Boolean.getBoolean("rustgen.carverSourceSeedCommit");
    private static final int CACHE_SIZE = 16;
    private static final ThreadLocal<SeedFactors> CACHE = ThreadLocal.withInitial(SeedFactors::new);
    private static final LongAdder CALLS = new LongAdder(), DOWNCALLS = new LongAdder(), COMPACTED = new LongAdder();

    private NativeCarverSeed() { }

    private static final class Binding {
        static final MethodHandle SCALAR = bind("wg_carver_source_seed_v1",
            FunctionDescriptor.of(JAVA_LONG, JAVA_LONG, JAVA_INT, JAVA_INT));
        static final MethodHandle FACTORS = Boolean.parseBoolean(System.getProperty("rustgen.carverSourceSeedCache", "true"))
            ? bind("wg_carver_seed_factors_v1", FunctionDescriptor.of(JAVA_INT, JAVA_LONG, ADDRESS),
                Linker.Option.critical(false))
            : null;

        private static MethodHandle bind(String name, FunctionDescriptor descriptor, Linker.Option... options) {
            try {
                var lib = Native.optionalSymbols();
                if (lib == null) return null;
                var symbol = lib.find(name);
                return symbol.isPresent() ? Linker.nativeLinker().downcallHandle(symbol.get(), descriptor, options) : null;
            } catch (Exception | LinkageError unavailable) {
                return null;
            }
        }
    }

    // A stock neighbour scan repeatedly uses worldSeed+ordinal for the small
    // list of carvers, independent of (x,z). C2ME keeps control of the call order.
    // Bound the cost per worker; a collision simply recomputes the same factors.
    private static final class SeedFactors {
        private final long[] seeds = new long[CACHE_SIZE];
        private final long[] first = new long[CACHE_SIZE], second = new long[CACHE_SIZE];
        private int present;

        long mix(long seed, int x, int z) throws Throwable {
            int slot = (int) seed & (CACHE_SIZE - 1), bit = 1 << slot;
            if ((present & bit) == 0 || seeds[slot] != seed) {
                try (var arena = Arena.ofConfined()) {
                    MemorySegment out = arena.allocate(JAVA_LONG, 2);
                    DOWNCALLS.increment();
                    int status = (int) Binding.FACTORS.invokeExact(seed, out);
                    if (status != 0) throw new IllegalStateException("Rust seed factors returned " + status);
                    first[slot] = out.getAtIndex(JAVA_LONG, 0);
                    second[slot] = out.getAtIndex(JAVA_LONG, 1);
                    seeds[slot] = seed;
                    present |= bit;
                }
            }
            // Same signed-long multiplication, wrapping, and XOR as the stock method.
            return first[slot] * x ^ second[slot] * z ^ seed;
        }
    }

    /** General seed adapter; a caller without an owned generator RNG keeps every live draw. */
    public static boolean trySeed(WorldgenRandom rng, long world, int x, int z) {
        return trySeed(rng, world, x, z, false);
    }

    /** Only the fresh local original generateCarvers RNG may use the optional compact commit. */
    public static boolean tryOwnedSeed(WorldgenRandom rng, long world, int x, int z) {
        return trySeed(rng, world, x, z, true);
    }

    /** Return false only before mutating the original RNG. */
    private static boolean trySeed(WorldgenRandom rng, long world, int x, int z, boolean owned) {
        if (!ENABLED || NativeSurface.MODE == NativeSurface.Mode.OFF || rng.getClass() != WorldgenRandom.class
                || (Binding.FACTORS == null && Binding.SCALAR == null)) return false;
        final long seed;
        try {
            seed = mix(world, x, z);
        } catch (Exception | LinkageError unavailable) {
            return false;
        } catch (Throwable failure) {
            if (failure instanceof Error error) throw error;
            throw new IllegalStateException("Native carver source seed failure", failure);
        }
        if (COMPACT_COMMIT && owned && OwnedCarverSeedCommit.apply(rng, seed)) {
            COMPACTED.increment();
        } else {
            rng.setSeed(world);
            for (int i = 0; i < 4; i++) rng.next(32);
            rng.setSeed(seed);
        }
        CALLS.increment();
        return true;
    }

    private static long mix(long seed, int x, int z) throws Throwable {
        if (Binding.FACTORS != null) {
            try {
                return CACHE.get().mix(seed, x, z);
            } catch (Exception | LinkageError unavailable) {
                if (Binding.SCALAR == null) throw unavailable;
            }
        }
        DOWNCALLS.increment();
        return (long) Binding.SCALAR.invokeExact(seed, x, z);
    }

    static long calls() { return CALLS.sum(); }

    static long downcalls() { return DOWNCALLS.sum(); }

    static long compacted() { return COMPACTED.sum(); }
}
