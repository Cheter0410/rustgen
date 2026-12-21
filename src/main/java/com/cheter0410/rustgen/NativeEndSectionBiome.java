package com.cheter0410.rustgen;

import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.lang.reflect.Method;
import java.util.List;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.concurrent.atomic.LongAdder;
import net.minecraft.core.Holder;
import net.minecraft.core.QuartPos;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeResolver;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.levelgen.densityfunction.DensitySampler;

/** Batch the immutable, strictly Y-independent stock End resolver across each section. */
public final class NativeEndSectionBiome {
    private static final boolean ENABLED = Boolean.getBoolean("rustgen.endSectionBiome");
    private static final boolean WITNESS = Boolean.getBoolean("rustgen.endSectionBiomeWitness");
    private static final Map<DensitySampler, Plan> PLANS = new IdentityHashMap<>();
    private record Plan(MemorySegment program, int root) {}
    private static final Plan UNSUPPORTED = new Plan(MemorySegment.NULL, -1);
    static final LongAdder SECTIONS = new LongAdder(), QUARTS = new LongAdder(),
        CHECKS = new LongAdder(), DIFFERENT = new LongAdder();

    private NativeEndSectionBiome() {}

    public static boolean enabled() {
        return ENABLED && NativeSurface.MODE != NativeSurface.Mode.OFF && StockFeatureScope.verified();
    }

    private static synchronized Plan plan(DensitySampler sampler) {
        var existing = PLANS.get(sampler);
        if (existing != null) return existing;
        // Same lifetime rule as the other router-program users, bounded even
        // if callers load thousands of custom worlds in the same JVM.
        if (PLANS.size() >= 16) return UNSUPPORTED;
        var program = NativeRouter.translate(new DensitySampler[] {sampler});
        var result = NativeRouter.usable(program) && !program.hasBlend() && program.slots().length == 0
            ? new Plan(program.handle(), program.roots().get(sampler)) : UNSUPPORTED;
        PLANS.put(sampler, result);
        return result;
    }

    private record Hooks(MethodHandle sample, Class<?> slicedSampler, Method y) {
        static final Hooks INSTANCE = bind();
        private static Hooks bind() {
            try {
                var lib = Native.optionalSymbols();
                if (lib == null) return null;
                var symbol = lib.find("wg_end_section_biome_v1");
                if (symbol.isEmpty()) return null;
                var clazz = Class.forName("net.minecraft.world.level.levelgen.densityfunction.op.SliceFunction$YSampler",
                    false, DensitySampler.class.getClassLoader());
                var y = clazz.getDeclaredMethod("y");
                y.setAccessible(true);
                return new Hooks(Linker.nativeLinker().downcallHandle(symbol.get(), FunctionDescriptor.of(
                    ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT)),
                    clazz, y);
            } catch (Exception | LinkageError unavailable) {
                return null;
            }
        }
    }

    public static BiomeResolver wrap(BiomeResolver original, Climate.Sampler climate, List<Holder<Biome>> biomes) {
        if (!enabled() || climate == null || climate.erosion() == null || biomes.size() != 5) return original;
        var hooks = Hooks.INSTANCE;
        if (hooks == null) return original;
        var sampler = climate.erosion().sampler();
        if (sampler.getClass() != hooks.slicedSampler()) return original;
        try {
            // The original stock erosion is a Y=0 slice over the full End
            // graph, including the central island and the distant islands.
            // Don't substitute the island node for this entire graph.
            if ((int) hooks.y().invoke(sampler) != 0) return original;
            var plan = plan(sampler);
            if (plan == UNSUPPORTED) return original;
            return new Resolver(original, hooks.sample(), plan, biomes, NativeSurface.MODE == NativeSurface.Mode.VERIFY);
        } catch (ReflectiveOperationException | RuntimeException unavailable) {
            return original;
        }
    }

    private record Section(int x, int z, Holder<Biome> biome) { }

    private static final class Resolver implements BiomeResolver {
        private final BiomeResolver original;
        private final MethodHandle sample;
        private final Plan plan;
        private final List<Holder<Biome>> biomes;
        private final boolean verify;
        private volatile Section last;
        Resolver(BiomeResolver original, MethodHandle sample, Plan plan, List<Holder<Biome>> biomes, boolean verify) {
            this.original = original;
            this.sample = sample;
            this.plan = plan;
            this.biomes = biomes;
            this.verify = verify;
        }

        @Override public Holder<Biome> getNoiseBiome(int x, int y, int z) {
            int sx = SectionPos.blockToSectionCoord(QuartPos.toBlock(x));
            int sz = SectionPos.blockToSectionCoord(QuartPos.toBlock(z));
            var cached = last;
            if (cached == null || cached.x() != sx || cached.z() != sz) {
                final int i;
                try {
                    i = (int) sample.invokeExact(plan.program(), plan.root(), sx, sz);
                } catch (VirtualMachineError | ThreadDeath fatal) {
                    throw fatal;
                } catch (Throwable unavailable) {
                    return original.getNoiseBiome(x, y, z);
                }
                if (i < 0 || i >= biomes.size()) return original.getNoiseBiome(x, y, z);
                cached = new Section(sx, sz, biomes.get(i));
                last = cached;
                if (WITNESS || verify) SECTIONS.increment();
            }
            if (WITNESS || verify) QUARTS.increment();
            if (!verify) return cached.biome();
            var expected = original.getNoiseBiome(x, y, z);
            CHECKS.increment();
            if (expected != cached.biome()) {
                DIFFERENT.increment();
                Rustgen.warnOnce("native End section biome mismatch; verified Java result retained");
            }
            return expected;
        }
    }
}
