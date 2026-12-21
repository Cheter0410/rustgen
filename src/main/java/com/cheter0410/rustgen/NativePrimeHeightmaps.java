package com.cheter0410.rustgen;

import com.google.common.collect.ImmutableSet;
import com.cheter0410.rustgen.mixin.ChunkAccessAccess;
import com.cheter0410.rustgen.mixin.HeightmapAccess;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.invoke.MethodHandle;
import java.util.EnumSet;
import java.util.Set;
import java.util.concurrent.atomic.LongAdder;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.levelgen.Heightmap;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_BYTE;
import static java.lang.foreign.ValueLayout.JAVA_INT;

/** Stock ProtoChunk heightmap selection from read-only packed local palettes. */
public final class NativePrimeHeightmaps {
    private static final boolean ENABLED = Boolean.getBoolean("rustgen.primeHeightmaps");
    private static final boolean WITNESS = Boolean.getBoolean("rustgen.primeHeightmapsWitness");
    private static final Heightmap.Types[] TYPES = Heightmap.Types.values();
    static final LongAdder NATIVE = new LongAdder(), VERIFIED = new LongAdder(),
        DIFFERENT = new LongAdder(), UNSUPPORTED = new LongAdder();
    private static final ThreadLocal<Worker> WORKER = ThreadLocal.withInitial(Worker::new);

    private NativePrimeHeightmaps() {}

    private static final class Binding {
        static final MethodHandle HANDLE = bind();
        private static MethodHandle bind() {
            try {
                var lib = Native.optionalSymbols();
                if (lib == null) return null;
                return lib.find("wg_prime_heightmaps_v1").map(symbol -> Linker.nativeLinker().downcallHandle(symbol,
                    FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT,
                        ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS, JAVA_INT, ADDRESS, JAVA_INT, ADDRESS))).orElse(null);
            } catch (Exception | LinkageError unavailable) {
                return null;
            }
        }
    }

    public static boolean prime(ChunkAccess chunk, Set<Heightmap.Types> types) {
        if (!ENABLED || !StockFeatureScope.verified() || NativeSurface.MODE == NativeSurface.Mode.OFF
            || TYPES.length != 6 || !ProtoChunk.class.equals(chunk.getClass()) || Binding.HANDLE == null
            || !(types instanceof EnumSet<?> || types instanceof ImmutableSet<?>) || types.isEmpty()) return false;
        var worker = WORKER.get();
        worker.pending = null;
        int mask = 0;
        for (var type : types) mask |= 1 << type.ordinal();
        if (mask == 0) return false;
        int minY = chunk.getMinY(), height = chunk.getHeight();
        long top = (long) chunk.getHighestSectionPosition() + 16 - minY;
        if ((minY & 15) != 0 || minY < -4096 || minY > 4096 || height < 16 || height > 1024
            || top < 0 || top > height || chunk.getSections().length * 16 != height) return false;
        for (var section : chunk.getSections()) {
            if (section == null || !LevelChunkSection.class.equals(section.getClass())
                || !PalettedContainer.class.equals(section.getStates().getClass())) return false;
        }
        int status;
        try {
            status = worker.prepare(chunk, minY, (int) top, mask);
        } catch (VirtualMachineError | ThreadDeath fatal) {
            throw fatal;
        } catch (Throwable unavailable) {
            Rustgen.warnOnce("native heightmap preparation unavailable; retaining Java");
            status = -1;
        }
        if (status != 0) {
            if (WITNESS) UNSUPPORTED.increment();
            return false;
        }
        if (NativeSurface.MODE == NativeSurface.Mode.VERIFY) {
            worker.verifyBefore(chunk, mask, minY);
            return false;
        }
        for (var type : types) {
            var hm = (HeightmapAccess) chunk.getOrCreateHeightmapUnprimed(type);
            long first = 256L * type.ordinal();
            for (int x = 0; x < 16; x++) for (int z = 0; z < 16; z++) {
                int selected = worker.result.getAtIndex(JAVA_INT, first + x + 16 * z);
                if (selected != Integer.MIN_VALUE) hm.wg$setHeight(x, z, selected);
            }
        }
        if (WITNESS) NATIVE.increment();
        return true;
    }

    public static void verifyAfter(ChunkAccess chunk) {
        if (!ENABLED || NativeSurface.MODE != NativeSurface.Mode.VERIFY) return;
        var worker = WORKER.get();
        if (worker.pending != chunk) return;
        worker.pending = null;
        var maps = ((ChunkAccessAccess) chunk).wg$heightmaps();
        for (var type : TYPES) {
            int k = type.ordinal();
            if ((worker.pendingMask & (1 << k)) == 0) continue;
            var hm = maps.get(type);
            for (int col = 0; col < 256; col++) {
                if (hm == null || hm.getFirstAvailable(col & 15, col >> 4) != worker.expected[k * 256 + col]) {
                    DIFFERENT.increment();
                    Rustgen.warnOnce("native primed heightmap MISMATCH at " + chunk.getPos() + " " + type);
                    return;
                }
            }
        }
        VERIFIED.increment();
    }

    private static final class Worker {
        final Arena arena = Arena.ofAuto();
        final SectionIo io = new SectionIo(arena);
        final MemorySegment result = arena.allocate(JAVA_INT, 6 * 256L);
        final int[] expected = new int[6 * 256];
        MemorySegment masks = MemorySegment.NULL;
        ChunkAccess pending;
        int pendingMask;

        int prepare(ChunkAccess chunk, int minY, int top, int mask) throws Throwable {
            io.exportInput(chunk);
            for (int i = 0; i < io.sectionCount; i++) {
                // Global palettes need a different safe bitmask handoff.
                if (io.secPalLen.getAtIndex(JAVA_INT, i) == 0) return -1;
            }
            if (masks.byteSize() < io.inputPaletteEntries) {
                masks = arena.allocate(JAVA_BYTE, Math.max(io.inputPaletteEntries, 2 * masks.byteSize()));
            }
            // Re-evaluate pure predicates from what the engine currently has in
            // this palette; tags can change, so never reuse a global mask table.
            for (int entry = 0; entry < io.inputPaletteEntries; entry++) {
                var state = Block.BLOCK_STATE_REGISTRY.byId(io.palIds.getAtIndex(JAVA_INT, entry));
                if (state == null) return -1;
                int flags = 0;
                if (!state.is(Blocks.AIR)) for (var type : TYPES) {
                    if ((mask & (1 << type.ordinal())) != 0 && type.isOpaque().test(state)) flags |= 1 << type.ordinal();
                }
                masks.setAtIndex(JAVA_BYTE, entry, (byte) flags);
            }
            return (int) Binding.HANDLE.invokeExact(io.sectionCount, minY, top, mask, io.secBits,
                io.secPalOff, io.secPalLen, io.secDataOff, masks, io.inputPaletteEntries, io.data, io.inputPackedWords, result);
        }

        void verifyBefore(ChunkAccess chunk, int mask, int minY) {
            this.pending = chunk;
            this.pendingMask = mask;
            var maps = ((ChunkAccessAccess) chunk).wg$heightmaps();
            for (var type : TYPES) {
                int k = type.ordinal();
                if ((mask & (1 << k)) == 0) continue;
                var hm = maps.get(type);
                for (int col = 0; col < 256; col++) {
                    int v = result.getAtIndex(JAVA_INT, 256L * k + col);
                    expected[256 * k + col] = v == Integer.MIN_VALUE
                        ? hm == null ? minY : hm.getFirstAvailable(col & 15, col >> 4) : v;
                }
            }
        }
    }
}
