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
import java.util.function.IntUnaryOperator;
import net.minecraft.core.BlockPos;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.feature.Feature;
import net.minecraft.world.level.levelgen.feature.RandomBooleanSelectorFeature;
import net.minecraft.world.level.levelgen.feature.RandomSelectorFeature;
import net.minecraft.world.level.levelgen.feature.SimpleRandomSelectorFeature;
import net.minecraft.world.level.levelgen.feature.WeightedPlacedFeature;
import net.minecraft.world.level.levelgen.feature.WeightedRandomSelectorFeature;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;

/** The Rust selector is separate from the Java call to the selected child. */
public final class NativeFeatureSelect {
    private static final boolean ENABLED = StockFeatureScope.enabled("rustgen.featureSelect");
    private static final boolean COUNT_IO = Boolean.getBoolean("rustgen.featureSelectCountIo");
    private static final int MAX_ITEMS = 4096, UNSUPPORTED = -2;
    private static final ThreadLocal<Call> CURRENT = new ThreadLocal<>();
    private static final ThreadLocal<MemorySegment> PACKED = ThreadLocal.withInitial(() -> Arena.ofAuto().allocate(JAVA_INT, MAX_ITEMS));
    private static final LongAdder CALLS = new LongAdder();
    private static final LongAdder BATCHES = new LongAdder(), ITEM_UPCALLS = new LongAdder(), RNG_UPCALLS = new LongAdder();

    private NativeFeatureSelect() {}

    private record Hooks(MethodHandle select, MethodHandle batch, MemorySegment callback) {
        static final Hooks INSTANCE = bind();

        private static Hooks bind() {
            try {
                var library = Native.optionalSymbols();
                if (library == null) return null;
                var batch = library.find("wg_feature_select_v2");
                var legacy = library.find("wg_feature_select_v1");
                if (batch.isEmpty() && legacy.isEmpty()) return null;
                var linker = Linker.nativeLinker();
                return new Hooks(
                    legacy.map(symbol -> linker.downcallHandle(symbol, FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_INT, ADDRESS))).orElse(null),
                    batch.map(symbol -> linker.downcallHandle(symbol, FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_INT, ADDRESS, ADDRESS))).orElse(null),
                    linker.upcallStub(MethodHandles.lookup().findStatic(NativeFeatureSelect.class, "io",
                        MethodType.methodType(long.class, int.class, int.class)),
                        FunctionDescriptor.of(JAVA_LONG, JAVA_INT, JAVA_INT), Arena.global()));
            } catch (Exception | LinkageError unavailable) {
                Rustgen.warnOnce("native feature selectors unavailable, using Java: " + unavailable);
                return null;
            }
        }
    }

    /** Null exclusively means fallback before consuming RNG or invoking a child. */
    public static Boolean tryPlace(Feature feature, WorldGenLevel level, ChunkGenerator generator,
                                   RandomSource random, BlockPos origin) {
        if (!ENABLED || NativeSurface.MODE != NativeSurface.Mode.NATIVE || !StockFeatureScope.verified()) return null;
        var hooks = Hooks.INSTANCE;
        if (hooks == null) return null;

        // Keep registry holders unresolved until a choice is made. Dynamic or
        // oversized chance lists retain Java's own iterator and error behavior.
        return switch (feature) {
            case RandomSelectorFeature selector -> {
                var entries = selector.features();
                if (!StockFeatureScope.immutable(entries) || entries.size() > MAX_ITEMS) yield null;
                // Stream.toList may use the same ListN class but allow nulls.
                if (hooks.batch == null && !validLegacyChances(entries)) yield null;
                int pick = select(hooks, 0, entries.size(), random,
                    i -> Float.floatToRawIntBits(entries.get(i).chance()));
                if (pick == UNSUPPORTED) yield null;
                yield pick == entries.size()
                    ? selector.defaultFeature().value().place(level, generator, random, origin)
                    : entries.get(pick).place(level, generator, random, origin);
            }
            case WeightedRandomSelectorFeature selector -> {
                // WeightedList is final and unwrap returns its List.copyOf snapshot.
                var entries = selector.features().unwrap();
                if (entries.size() > MAX_ITEMS) yield null;
                int pick = select(hooks, 1, entries.size(), random, i -> entries.get(i).weight());
                if (pick == UNSUPPORTED) yield null;
                yield pick != entries.size() && entries.get(pick).value().value().place(level, generator, random, origin);
            }
            case SimpleRandomSelectorFeature selector -> {
                var entries = selector.features();
                int count = entries.size();
                if (count == 0 || count > MAX_ITEMS) yield null; // keep Java's empty-input exception
                int pick = select(hooks, 2, count, random, null);
                yield entries.get(pick).value().place(level, generator, random, origin);
            }
            case RandomBooleanSelectorFeature selector -> {
                int pick = select(hooks, 3, 2, random, null);
                yield (pick == 0 ? selector.featureTrue() : selector.featureFalse())
                    .value().place(level, generator, random, origin);
            }
            default -> null;
        };
    }

    private static boolean validLegacyChances(List<?> entries) {
        for (Object entry : entries) if (!(entry instanceof WeightedPlacedFeature)) return false;
        return true;
    }

    private static int select(Hooks hooks, int mode, int count, RandomSource random, IntUnaryOperator items) {
        if (hooks.batch == null) return invoke(hooks, mode, count, random, items, MemorySegment.NULL);
        if (items == null || count == 0) return invoke(hooks, mode, count, random, null, MemorySegment.NULL);
        // A custom RandomSource can reenter on an upcall. Nested calls must
        // not overwrite the outer downcall's live per-thread buffer.
        if (CURRENT.get() == null) return packAndSelect(hooks, mode, count, random, items, PACKED.get());
        try (var arena = Arena.ofConfined()) {
            return packAndSelect(hooks, mode, count, random, items, arena.allocate(JAVA_INT, count));
        }
    }

    private static int packAndSelect(Hooks hooks, int mode, int count, RandomSource random,
                                     IntUnaryOperator items, MemorySegment packed) {
        try {
            for (int i = 0; i < count; i++) packed.setAtIndex(JAVA_INT, i, items.applyAsInt(i));
        } catch (NullPointerException | ClassCastException malformedMetadata) {
            return UNSUPPORTED; // no RNG or child invocation has occurred
        }
        return invoke(hooks, mode, count, random, null, packed);
    }

    private static int invoke(Hooks hooks, int mode, int count, RandomSource random,
                              IntUnaryOperator legacyItems, MemorySegment packed) {
        var call = new Call(random, legacyItems);
        var previous = CURRENT.get();
        CURRENT.set(call);
        try {
            boolean batched = hooks.batch != null;
            int pick = batched ? (int) hooks.batch.invokeExact(mode, count, packed, hooks.callback)
                : (int) hooks.select.invokeExact(mode, count, hooks.callback);
            if (call.failure != null) throw unchecked(call.failure);
            if (pick < 0 || pick > count || (mode >= 2 && pick == count)) {
                throw new IllegalStateException("native feature selector returned " + pick);
            }
            CALLS.increment();
            if (COUNT_IO && batched) BATCHES.increment();
            return pick;
        } catch (Throwable failure) {
            throw unchecked(failure);
        } finally {
            if (previous == null) CURRENT.remove();
            else CURRENT.set(previous);
        }
    }

    static long calls() {
        return CALLS.sum();
    }

    static long batches() { return BATCHES.sum(); }
    static long itemUpcalls() { return ITEM_UPCALLS.sum(); }
    static long rngUpcalls() { return RNG_UPCALLS.sum(); }

    private static long io(int op, int arg) {
        var call = CURRENT.get();
        if (call == null) return -1;
        if (COUNT_IO) {
            if (op == 0) ITEM_UPCALLS.increment();
            else if (op >= 1 && op <= 3) RNG_UPCALLS.increment();
        }
        try {
            return switch (op) {
                case 0 -> Integer.toUnsignedLong(call.items.applyAsInt(arg));
                case 1 -> Integer.toUnsignedLong(Float.floatToRawIntBits(call.random.nextFloat()));
                case 2 -> call.random.nextInt(arg);
                case 3 -> call.random.nextBoolean() ? 1L : 0L;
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
        return new IllegalStateException("native feature selection failed", failure);
    }

    private static final class Call {
        final RandomSource random;
        final IntUnaryOperator items;
        Throwable failure;
        Call(RandomSource random, IntUnaryOperator items) { this.random = random; this.items = items; }
    }
}
