package com.cheter0410.rustgen;

import com.cheter0410.rustgen.mixin.BlendingBiomeRowsAccess;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongObjectBiConsumer;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.invoke.MethodHandle;
import java.util.ArrayList;
import java.util.concurrent.atomic.LongAdder;
import net.minecraft.core.Holder;
import net.minecraft.core.QuartPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.levelgen.blending.BlendingData;
import net.minecraft.world.level.levelgen.synth.Noise;
import net.minecraft.world.level.levelgen.synth.NoiseStack;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_FLOAT;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;

/** Select old cached, registered biome holders in the stock Blender iteration order. */
public final class NativeOldBiome {
    private static final boolean ENABLED = Boolean.getBoolean("rustgen.oldBiome");
    private static final int ROWS = 16, RANGE = 27, MAX_CHUNKS = 225;
    private static final LongAdder LOOKUPS = new LongAdder(), POINTS = new LongAdder(), SHIFT = new LongAdder(),
        OLD = new LongAdder(), NEW = new LongAdder(), FALLBACKS = new LongAdder();
    private static final ThreadLocal<Scratch> SCRATCH = ThreadLocal.withInitial(Scratch::new);

    /** Null result carrier means untouched Java; a null biome means the original fresh resolver. */
    public record Result(Holder<Biome> biome) { }
    private static final Result FRESH = new Result(null);

    private record Bound(MethodHandle pick, MethodHandle accept) {
        static Bound bind() {
            try {
                var lib = Native.optionalSymbols();
                if (lib == null) return null;
                var pick = lib.find("wg_old_biome_pick_v1");
                var accept = lib.find("wg_old_biome_accept_v1");
                if (pick.isEmpty() || accept.isEmpty()) return null;
                var linker = Linker.nativeLinker();
                return new Bound(linker.downcallHandle(pick.get(),
                        FunctionDescriptor.of(JAVA_LONG, ADDRESS, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT),
                        Linker.Option.critical(true)),
                    linker.downcallHandle(accept.get(),
                        FunctionDescriptor.of(JAVA_INT, JAVA_FLOAT, JAVA_FLOAT, JAVA_INT), Linker.Option.critical(false)));
            } catch (Exception | LinkageError unavailable) {
                return null;
            }
        }
    }

    private static final class Binding {
        static final Bound NATIVE = Bound.bind();
    }

    private static final class Scratch implements LongObjectBiConsumer<BlendingData> {
        final ArrayList<Holder<Biome>> biomes = new ArrayList<>();
        int[] points = new int[0];
        boolean busy, unsupported;
        int y;

        @Override public void accept(long key, BlendingData data) {
            if (unsupported) return;
            if (data == null || data.getClass() != BlendingData.class) {
                unsupported = true;
                return;
            }
            int lower = QuartPos.fromBlock(data.getAreaWithOldGeneration().getMinY());
            int upper = QuartPos.fromBlock(data.getAreaWithOldGeneration().getMaxY());
            if (y < lower || y > upper) return;
            var rows = ((BlendingBiomeRowsAccess) (Object) data).wg$biomeRows();
            if (rows.size() != ROWS) {
                unsupported = true;
                return;
            }
            int index = y - lower;
            int cx = ChunkPos.getX(key), cz = ChunkPos.getZ(key);
            // Copy only the original non-null holders for this Y, in the
            // original row order. Rust computes their quart offsets and rank.
            for (int r = 0; r < ROWS; ++r) {
                var row = rows.get(r);
                if (row == null) continue;
                if (index < 0 || index >= row.size()) {
                    unsupported = true;
                    return;
                }
                var biome = row.get(index);
                if (biome == null) continue;
                int p = biomes.size() * 3;
                if (p >= points.length) {
                    unsupported = true;
                    return;
                }
                points[p] = cx;
                points[p + 1] = cz;
                points[p + 2] = r;
                biomes.add(biome);
            }
        }
    }

    private NativeOldBiome() { }

    public static Result select(Long2ObjectOpenHashMap<BlendingData> data, Noise shift, int range, int x, int y, int z) {
        if (!ENABLED) return null;
        if (!StockFeatureScope.verified() || range != RANGE || !stockShift(shift) ||
                data.getClass() != Long2ObjectOpenHashMap.class || data.size() > MAX_CHUNKS ||
                Binding.NATIVE == null) return fallback();
        var scratch = SCRATCH.get();
        if (scratch.busy) return fallback();
        scratch.busy = true;
        try {
            int needed = 3 * ROWS * data.size();
            if (scratch.points.length < needed) scratch.points = new int[needed];
            scratch.y = y;
            scratch.unsupported = false;
            data.forEach(scratch);
            if (scratch.unsupported) return fallback();
            int size = scratch.biomes.size();
            LOOKUPS.increment();
            if (size == 0) return fresh();
            POINTS.add(size);
            var b = Binding.NATIVE;
            final long winner;
            try {
                winner = (long) b.pick().invokeExact(MemorySegment.ofArray(scratch.points), size, x, z, range);
            } catch (Throwable failure) {
                if (failure instanceof Error fatal) throw fatal;
                return fallback();
            }
            if (winner == 0) return fresh();
            if (winner < 0) return fallback();
            int chosen = (int) (winner >>> 32) - 1;
            float distance = Float.intBitsToFloat((int) winner);
            if (chosen < 0 || chosen >= size || !(distance >= 0 && distance <= range)) return fallback();
            // Vanilla does not read SHIFT_NOISE unless a biome actually made
            // the distance cut. Preserve this one call and its exact arguments.
            float noise = shift.get(x, 0.0, z);
            SHIFT.increment();
            int keep;
            try {
                keep = (int) b.accept().invokeExact(distance, noise, range);
            } catch (Throwable failure) {
                if (failure instanceof Error fatal) throw fatal;
                throw new IllegalStateException("Old biome cutoff failed after the stock noise sample", failure);
            }
            if (keep == 0) return fresh();
            if (keep != 1) throw new IllegalStateException("Invalid old biome cutoff after stock noise");
            OLD.increment();
            return new Result(scratch.biomes.get(chosen));
        } finally {
            scratch.biomes.clear();
            scratch.busy = false;
        }
    }

    static long[] counters() {
        return new long[] {LOOKUPS.sum(), POINTS.sum(), SHIFT.sum(), OLD.sum(), NEW.sum(), FALLBACKS.sum()};
    }

    private static boolean stockShift(Noise shift) {
        if (!(shift instanceof NoiseStack)) return false;
        var type = shift.getClass();
        return type.getNestHost() == NoiseStack.class &&
            type.getName().equals("net.minecraft.world.level.levelgen.synth.NoiseStack$Perlin");
    }

    private static Result fallback() { FALLBACKS.increment(); return null; }

    private static Result fresh() { NEW.increment(); return FRESH; }
}
