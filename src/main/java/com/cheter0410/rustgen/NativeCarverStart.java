package com.cheter0410.rustgen;

import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.invoke.MethodHandle;
import java.util.concurrent.atomic.LongAdder;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.levelgen.WorldgenRandom;
import net.minecraft.world.level.levelgen.carver.CanyonWorldCarver;
import net.minecraft.world.level.levelgen.carver.CaveWorldCarver;
import net.minecraft.world.level.levelgen.carver.WorldCarver;

import static java.lang.foreign.ValueLayout.JAVA_FLOAT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;

/** Stock cave/canyon start decision, before a real carve consumes the same live RNG. */
public final class NativeCarverStart {
    private static final boolean ENABLED = Boolean.getBoolean("rustgen.carverStart");
    private static final long MASK = (1L << 48) - 1;
    private static final LongAdder YES = new LongAdder(), NO = new LongAdder(), FALLBACK = new LongAdder();

    private static final class Binding {
        static final MethodHandle DECIDE = bind();

        private static MethodHandle bind() {
            try {
                var symbols = Native.optionalSymbols();
                if (symbols == null) return null;
                var symbol = symbols.find("wg_carver_start_v1");
                return symbol.isEmpty() ? null : Linker.nativeLinker().downcallHandle(symbol.get(),
                    FunctionDescriptor.of(JAVA_LONG, JAVA_LONG, JAVA_FLOAT));
            } catch (Exception | LinkageError unavailable) {
                return null;
            }
        }
    }

    private NativeCarverStart() { }

    /** -1 means call the original untouched, 0 means reject and 1 means start. */
    public static int decide(WorldCarver carver, RandomSource random) {
        if (!ENABLED) return -1;
        if (!StockFeatureScope.verified() || Binding.DECIDE == null) return fallback();
        final float probability;
        // Both are final records whose only start condition reads this constant.
        if (carver instanceof CaveWorldCarver cave) probability = cave.probability();
        else if (carver instanceof CanyonWorldCarver canyon) probability = canyon.probability();
        else return fallback();

        var raw = NativeCaveRecipe.rawSeed(random);
        if (raw == null) return fallback();
        var rng = (WorldgenRandom) random;
        long before = raw.get();
        int count = rng.getCount();
        long pack;
        try {
            pack = (long) Binding.DECIDE.invokeExact(before, probability);
        } catch (Exception | LinkageError unavailable) {
            return fallback();
        } catch (Throwable unexpected) {
            if (unexpected instanceof Error error) throw error;
            throw new IllegalStateException("Native carver start failed", unexpected);
        }
        long state = pack & MASK;
        if ((pack >>> 48) > 1 || state != NativeCaveRecipe.expectedAfter(before, 1) ||
                raw.get() != before || rng.getCount() != count) return fallback();

        // Keep the original RNG owner, Gaussian cache and one-step accounting.
        // The bit width does not change Legacy's next state; only Rust's
        // correctly rounded 24-bit draw influences the start decision.
        rng.next(1);
        if (raw.get() != state || rng.getCount() != count + 1) {
            throw new IllegalStateException("Carver start's RNG changed during commit");
        }
        int result = (int) (pack >>> 48);
        (result == 0 ? NO : YES).increment();
        return result;
    }

    static long[] counters() { return new long[] {YES.sum(), NO.sum(), FALLBACK.sum()}; }

    private static int fallback() {
        FALLBACK.increment();
        return -1;
    }
}
