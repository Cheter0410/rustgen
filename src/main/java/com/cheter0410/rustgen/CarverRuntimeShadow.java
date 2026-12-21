package com.cheter0410.rustgen;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.invoke.MethodHandles;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.stream.Collectors;

import net.fabricmc.loader.api.FabricLoader;

import net.minecraft.util.Mth;
import net.minecraft.util.RandomSource;
import net.minecraft.util.valueproviders.ConstantFloat;
import net.minecraft.util.valueproviders.UniformFloat;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.CarverOutput;
import net.minecraft.world.level.chunk.CarvingMask;
import net.minecraft.world.level.levelgen.WorldGenerationContext;
import net.minecraft.world.level.levelgen.WorldgenRandom;
import net.minecraft.world.level.levelgen.carver.CanyonWorldCarver;
import net.minecraft.world.level.levelgen.carver.CaveWorldCarver;

import static java.lang.foreign.ValueLayout.JAVA_FLOAT;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;

/** Default Java path, optional shadow, or guarded Rust tunnel dispatch in the verified loader scope. */
public final class CarverRuntimeShadow {
    private static final boolean VERIFY = Boolean.getBoolean("rustgen.carverShadow");
    private static final boolean DISPATCH = !VERIFY && StockFeatureScope.enabled("rustgen.carverNative");
    public static final boolean ENABLED = VERIFY || DISPATCH;
    private static final boolean CANYON_VERIFY = Boolean.getBoolean("rustgen.canyonShadow");
    private static final boolean CANYON_DISPATCH = !CANYON_VERIFY && StockFeatureScope.enabled("rustgen.canyonNative");
    public static final boolean CANYON_ENABLED = CANYON_VERIFY || CANYON_DISPATCH;
    public static final boolean CANYON_RECIPE_ENABLED = !CANYON_VERIFY && Boolean.getBoolean("rustgen.canyonRecipe");
    private static final boolean ROOM_VERIFY = Boolean.getBoolean("rustgen.caveRoomVerify");
    private static final boolean ROOM_DISPATCH = !VERIFY && !ROOM_VERIFY && StockFeatureScope.enabled("rustgen.caveRoom");
    public static final boolean ROOM_ENABLED = ROOM_VERIFY || ROOM_DISPATCH;
    public static final boolean RECIPE_ENABLED = !VERIFY && !ROOM_VERIFY && StockFeatureScope.enabled("rustgen.caveRecipe");
    private static final int RUNS = 32_768;
    private static final Stats CAVE = new Stats();
    private static final Stats CANYON = new Stats();
    private static final Stats ROOM = new Stats();
    private static final Stats RECIPE = new Stats();
    private static final Stats CANYON_RECIPE = new Stats();

    private CarverRuntimeShadow() { }
    public static long[] counters() { return CAVE.read(); }
    public static long[] canyonCounters() { return CANYON.read(); }
    public static long[] roomCounters() { return ROOM.read(); }
    public static long[] recipeCounters() { return RECIPE.read(); }
    public static long[] canyonRecipeCounters() { return CANYON_RECIPE.read(); }

    private static final class Stats {
        final AtomicLong match = new AtomicLong();
        final AtomicLong mismatch = new AtomicLong();
        final AtomicLong unsupportedOutput = new AtomicLong();
        final AtomicLong fallback = new AtomicLong();
        final AtomicLong empty = new AtomicLong();
        final AtomicLong applied = new AtomicLong();

        long[] read() {
            return new long[] {match.get(), mismatch.get(), unsupportedOutput.get(), fallback.get(), empty.get(), applied.get()};
        }
    }

    private record Bindings(NativeCarver plan, MemorySegment sine) {
        static Bindings load() {
            try {
                var plan = Native.carverSymbols();
                if (plan == null || (!plan.hasCaveTunnel() && !plan.hasCanyonTunnel())) return null;
                var getter = MethodHandles.privateLookupIn(Mth.class, MethodHandles.lookup())
                    .findStaticGetter(Mth.class, "SIN", float[].class);
                float[] sine = (float[]) getter.invokeExact();
                if (sine.length != 65_536) return null;
                return new Bindings(plan, Arena.global().allocateFrom(JAVA_FLOAT, sine).asReadOnly());
            } catch (Throwable unavailable) {
                if (unavailable instanceof VirtualMachineError vm) throw vm;
                if (unavailable instanceof ThreadDeath death) throw death;
                return null;
            }
        }
    }

    private static final class Lazy {
        static final Bindings BINDINGS = Bindings.load();
    }

    private static final class VanillaScope {
        private static final boolean KNOWN_LOADER = matches();
        private static boolean matches() {
            try {
                var loader = FabricLoader.getInstance();
                var ids = loader.getAllMods().stream()
                    .map(mod -> mod.getMetadata().getId()).collect(Collectors.toSet());
                return ids.equals(Set.of("fabricloader", "java", "minecraft", "rustgen", "mixinextras")) &&
                    version(loader, "minecraft", "26.3") && version(loader, "fabricloader", "0.20.1") &&
                    version(loader, "mixinextras", "0.5.5");
            } catch (RuntimeException | LinkageError unverified) {
                return false;
            }
        }
        private static boolean version(FabricLoader loader, String id, String expected) {
            return loader.getModContainer(id).map(mod -> expected.equals(
                mod.getMetadata().getVersion().getFriendlyString())).orElse(false);
        }
    }

    static boolean stockLoader() { return VanillaScope.KNOWN_LOADER; }

    private static NativeCarver.Bounds bounds(CarverOutput layout, ChunkPos chunk) {
        return new NativeCarver.Bounds(chunk.getMinBlockX(), chunk.getMinBlockZ(),
            chunk.getMiddleBlockX(), chunk.getMiddleBlockZ(), layout.minY(), layout.maxY());
    }

    private static boolean validHeight(CarverOutput dst) {
        long height = (long) dst.maxY() - dst.minY() + 1L;
        return height >= 1 && height <= 4096;
    }

    @FunctionalInterface
    private interface Plan {
        int into(MemorySegment runs);
    }

    private record Tee(CarverOutput original, CarvingMask contribution) implements CarverOutput {
        @Override public int minY() { return original.minY(); }
        @Override public int maxY() { return original.maxY(); }
        @Override public void carve(int x, int y, int z) {
            original.carve(x, y, z);
            contribution.carve(x, y, z);
        }
    }

    public static void cave(CarverOutput dst, ChunkPos chunk, long seed, double x, double y, double z,
                            double hr, double vr, float thickness, float yaw, float pitch,
                            int start, int distance, double scale, double floor, Consumer<CarverOutput> original) {
        if (!ENABLED) {
            original.accept(dst);
            return;
        }
        if (dst == null || dst.getClass() != CarvingMask.class) {
            CAVE.unsupportedOutput.incrementAndGet();
            original.accept(dst);
            return;
        }
        var active = Lazy.BINDINGS;
        if (active == null || !active.plan.hasCaveTunnel() || !validHeight(dst) || !Double.isFinite(floor) ||
                (DISPATCH && !VanillaScope.KNOWN_LOADER)) {
            CAVE.fallback.incrementAndGet();
            original.accept(dst);
            return;
        }
        var layout = bounds(dst, chunk);
        run((CarvingMask) dst, DISPATCH, CAVE, original, runs -> active.plan.caveTunnel(
            seed, layout, x, y, z, hr, vr, thickness, yaw, pitch, start, distance, scale, floor, active.sine, runs));
    }

    private static final class RoomBinding {
        static final NativeCaveRecipe NATIVE = NativeCaveRecipe.bind();
    }

    public static void room(CarverOutput dst, ChunkPos chunk, double x, double y, double z, float thickness,
                            double vertical, double floor, Consumer<CarverOutput> original) {
        if (!ROOM_ENABLED) {
            original.accept(dst);
            return;
        }
        if (dst == null || dst.getClass() != CarvingMask.class) {
            ROOM.unsupportedOutput.incrementAndGet();
            original.accept(dst);
            return;
        }
        if (!VanillaScope.KNOWN_LOADER || !validHeight(dst) || !Double.isFinite(floor) || RoomBinding.NATIVE == null || !RoomBinding.NATIVE.hasRoom()) {
            ROOM.fallback.incrementAndGet();
            original.accept(dst);
            return;
        }
        var layout = bounds(dst, chunk);
        run((CarvingMask) dst, ROOM_DISPATCH, ROOM, original, runs ->
            RoomBinding.NATIVE.room(layout, x, y, z, thickness, vertical, floor, runs));
    }

    private static final class CanyonRecipeBinding {
        static final NativeCanyonRecipe NATIVE = NativeCanyonRecipe.bind();
    }

    public static boolean tryRecipe(CaveWorldCarver cave, WorldGenerationContext context, RandomSource random,
                                    ChunkPos target, ChunkPos source, CarverOutput dst) {
        if (!RECIPE_ENABLED || !recipeOutput(dst, RECIPE)) return false;
        if (!VanillaScope.KNOWN_LOADER || !validHeight(dst) || RoomBinding.NATIVE == null || !RoomBinding.NATIVE.hasFull()
                || target == null || source == null || Lazy.BINDINGS == null) return recipeFallback(RECIPE);
        int distance = (cave.getRange() * 2 - 1) * 16;
        var layout = bounds(dst, target);
        return commitRecipe(random, (CarvingMask) dst, NativeCaveRecipe.config(cave, context), RECIPE,
            (before, params, spans, receipt) ->
                RoomBinding.NATIVE.full(before, layout, source, distance, params, Lazy.BINDINGS.sine, spans, receipt));
    }

    public static boolean tryCanyonRecipe(CanyonWorldCarver canyon, WorldGenerationContext context, RandomSource random,
                                          ChunkPos target, ChunkPos source, CarverOutput dst) {
        if (!CANYON_RECIPE_ENABLED || !recipeOutput(dst, CANYON_RECIPE)) return false;
        if (!VanillaScope.KNOWN_LOADER || !validHeight(dst) || CanyonRecipeBinding.NATIVE == null
                || target == null || source == null || Lazy.BINDINGS == null) return recipeFallback(CANYON_RECIPE);
        int distance = (canyon.getRange() * 2 - 1) * 16;
        var layout = bounds(dst, target);
        return commitRecipe(random, (CarvingMask) dst, NativeCanyonRecipe.config(canyon, context), CANYON_RECIPE,
            (before, params, spans, receipt) ->
                CanyonRecipeBinding.NATIVE.plan(before, layout, source, distance, params, Lazy.BINDINGS.sine, spans, receipt));
    }

    @FunctionalInterface
    private interface RecipePlan {
        int into(long before, MemorySegment config, MemorySegment spans, MemorySegment receipt);
    }

    /** False is allowed only before modifying either the game RNG or the real mask. */
    private static boolean commitRecipe(RandomSource random, CarvingMask dst, int[] config, Stats stats, RecipePlan plan) {
        AtomicLong seed = NativeCaveRecipe.rawSeed(random);
        if (seed == null || config == null) return recipeFallback(stats);
        var rng = (WorldgenRandom) random;
        long before = seed.get();
        int countBefore = rng.getCount();
        var staged = new CarvingMask(dst.minY(), dst.maxY());
        int n;
        long after, draws;
        try (var arena = Arena.ofConfined()) {
            var spans = arena.allocate(JAVA_INT, 4L * RUNS);
            var params = arena.allocateFrom(JAVA_INT, config);
            var receipt = arena.allocate(JAVA_LONG, 2);
            n = plan.into(before, params, spans, receipt);
            if (!CarverMaskShadow.appendValidated(staged, spans, n)) return recipeFallback(stats);
            after = receipt.getAtIndex(JAVA_LONG, 0);
            draws = receipt.getAtIndex(JAVA_LONG, 1);
        }
        if (draws < 0 || draws > 65536 || after != NativeCaveRecipe.expectedAfter(before, draws)
                || seed.get() != before || rng.getCount() != countBefore) return recipeFallback(stats);

        // Every next(1) advances the same exact vanilla RNG step and increments
        // its draw count without resetting its gaussian state.
        for (int i = 0; i < draws; i++) rng.next(1);
        if (seed.get() != after || rng.getCount() != countBefore + (int) draws) {
            throw new IllegalStateException("Carver recipe RNG changed during commit");
        }
        staged.visit((x, z, lo, hi) -> {
            for (int y = hi; ; y--) {
                dst.carve(x, y, z);
                if (y == lo) break;
            }
        });
        if (n == 0) stats.empty.incrementAndGet();
        else stats.applied.incrementAndGet();
        return true;
    }

    private static boolean recipeOutput(CarverOutput dst, Stats stats) {
        if (dst != null && dst.getClass() == CarvingMask.class) return true;
        stats.unsupportedOutput.incrementAndGet();
        return false;
    }

    private static boolean recipeFallback(Stats stats) {
        stats.fallback.incrementAndGet();
        return false;
    }

    public static void canyon(CarverOutput dst, ChunkPos chunk, WorldGenerationContext context,
                              CanyonWorldCarver.Shape shape, long seed, double x, double y, double z,
                              float thickness, float yaw, float pitch, int start, int distance, double scale,
                              Consumer<CarverOutput> original) {
        if (!CANYON_ENABLED) {
            original.accept(dst);
            return;
        }
        if (dst == null || dst.getClass() != CarvingMask.class) {
            CANYON.unsupportedOutput.incrementAndGet();
            original.accept(dst);
            return;
        }
        if (!VanillaScope.KNOWN_LOADER || context == null || context.getClass() != WorldGenerationContext.class ||
                shape == null || !validHeight(dst)) {
            CANYON.fallback.incrementAndGet();
            original.accept(dst);
            return;
        }
        // Only these final providers are equivalent to the tunnel-local RNG in Rust.
        // Never sample a provider, especially an unknown one, before deferring to Java.
        final int provider;
        final float min, max;
        switch (shape.horizontalRadiusFactor()) {
            case ConstantFloat constant -> {
                provider = 0;
                min = max = constant.value();
            }
            case UniformFloat uniform -> {
                provider = 1;
                min = uniform.min();
                max = uniform.max();
            }
            case null, default -> {
                CANYON.fallback.incrementAndGet();
                original.accept(dst);
                return;
            }
        }
        int minGenY = context.getMinGenY();
        int depth = context.getGenDepth();
        var active = Lazy.BINDINGS;
        if (active == null || !active.plan.hasCanyonTunnel() || depth < 1 || depth > 4096 ||
                dst.minY() <= minGenY || (long) dst.maxY() >= (long) minGenY + depth ||
                shape.widthSmoothness() < 1 || !(min > 0) || !Float.isFinite(min) ||
                (provider == 1 && (!(max > min) || !Float.isFinite(max)))) {
            CANYON.fallback.incrementAndGet();
            original.accept(dst);
            return;
        }
        var layout = bounds(dst, chunk);
        run((CarvingMask) dst, CANYON_DISPATCH, CANYON, original, runs -> active.plan.canyonTunnel(
            seed, layout, x, y, z, thickness, yaw, pitch, start, distance, scale, minGenY, depth,
            shape.widthSmoothness(), provider, min, max, shape.verticalRadiusDefaultFactor(),
            shape.verticalRadiusCenterFactor(), active.sine, runs));
    }

    private static void run(CarvingMask dst, boolean dispatch, Stats counters, Consumer<CarverOutput> original, Plan plan) {
        if (dispatch) {
            try (var scratch = Arena.ofConfined()) {
                var runs = scratch.allocate(JAVA_INT, 4L * RUNS);
                int n = plan.into(runs);
                // Reject the entire plan before the first mask write; exact vanilla sink only.
                if (CarverMaskShadow.appendValidated(dst, runs, n)) {
                    if (n == 0) counters.empty.incrementAndGet();
                    else counters.applied.incrementAndGet();
                    return;
                }
            }
            counters.fallback.incrementAndGet();
            original.accept(dst);
            return;
        }
        var isolated = new CarvingMask(dst.minY(), dst.maxY());
        // Do not catch/retry the Java invocation: it owns the world writes.
        original.accept(new Tee(dst, isolated));
        try (var scratch = Arena.ofConfined()) {
            var runs = scratch.allocate(JAVA_INT, 4L * RUNS);
            int n = plan.into(runs);
            switch (CarverMaskShadow.compareContribution(isolated, runs, n)) {
                case MATCH -> {
                    if (isolated.isEmpty()) counters.empty.incrementAndGet();
                    else counters.match.incrementAndGet();
                }
                case MISMATCH -> counters.mismatch.incrementAndGet();
                default -> counters.fallback.incrementAndGet();
            }
        } catch (RuntimeException | LinkageError unavailable) {
            counters.fallback.incrementAndGet();
        }
    }
}
