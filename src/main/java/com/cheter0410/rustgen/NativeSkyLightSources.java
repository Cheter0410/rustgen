package com.cheter0410.rustgen;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.BiPredicate;
import net.minecraft.util.BitStorage;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.lighting.ChunkSkyLightSources;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_INT;

public final class NativeSkyLightSources {
    static final String PROPERTY = "rustgen.skyLightSources";
    private static final boolean ON = Boolean.getBoolean(PROPERTY);
    private static final boolean WITNESS = Boolean.getBoolean("rustgen.skyLightSourcesWitness");
    static final LongAdder APPLIED = new LongAdder(), VERIFIED = new LongAdder(), DIFFERENT = new LongAdder(),
        TESTED_PAIRS = new LongAdder(), FALLBACK = new LongAdder();
    private static final ThreadLocal<Worker> WORKER = ThreadLocal.withInitial(Worker::new);

    private NativeSkyLightSources() {}

    private record Binding(MethodHandle fill, MemorySegment callback) {
        private static final Binding INSTANCE = bind();
        private static Binding bind() {
            try {
                var lib = Native.optionalSymbols();
                if (lib == null) return null;
                var symbol = lib.find("wg_stock_sky_initial_sources_v1");
                if (symbol.isEmpty()) return null;
                var l = Linker.nativeLinker();
                var cb = MethodHandles.lookup().findStatic(NativeSkyLightSources.class, "edge",
                    MethodType.methodType(int.class, int.class, int.class));
                var fill = l.downcallHandle(symbol.get(), FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT,
                    ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS, JAVA_INT, ADDRESS, JAVA_INT, ADDRESS, ADDRESS));
                return new Binding(fill, l.upcallStub(cb, FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_INT), Arena.global()));
            } catch (Exception | LinkageError unavailable) {
                return null;
            }
        }
    }

    private static int edge(int from, int to) {
        var w = WORKER.get();
        if (w.predicate == null) return -1;
        try {
            var a = Block.BLOCK_STATE_REGISTRY.byId(from);
            var b = Block.BLOCK_STATE_REGISTRY.byId(to);
            if (a == null || b == null) return -1;
            if (WITNESS) TESTED_PAIRS.increment();
            return w.predicate.test(a, b) ? 1 : 0;
        } catch (Throwable failure) {
            w.failure = failure;
            return -1;
        }
    }

    public static boolean fill(ChunkSkyLightSources owner, ChunkAccess chunk, BitStorage storage, int storedMin,
                               BiPredicate<BlockState,BlockState> vanillaEdge) {
        if (!ON || NativeSurface.MODE == NativeSurface.Mode.OFF || !StockFeatureScope.verified()
            || !ChunkSkyLightSources.class.equals(owner.getClass()) || !ProtoChunk.class.equals(chunk.getClass())
            || Binding.INSTANCE == null || storage.getSize() != 256) return false;
        var w = WORKER.get();
        w.pending = null;
        int min = chunk.getMinY(), height=chunk.getHeight();
        if (storedMin != min - 1 || min < -4096 || min > 4096 || (min & 15)!=0
            || height < 16 || height > 1024 || height != 16 * chunk.getSections().length) return false;
        var sections=chunk.getSections();
        for (var sec : sections) {
            if (sec == null || !LevelChunkSection.class.equals(sec.getClass())
                || !PalettedContainer.class.equals(sec.getStates().getClass())) return false;
        }

        w.failure = null;
        int rc;
        try {
            rc = w.prepare(chunk, min, vanillaEdge);
        } catch (VirtualMachineError | ThreadDeath fatal) {
            throw fatal;
        } catch (Throwable unavailable) {
            rc = -1;
        }
        if (w.failure instanceof VirtualMachineError fatal) throw fatal;
        if (w.failure instanceof ThreadDeath fatal) throw fatal;
        if (rc != 0 || w.failure != null) {
            if (WITNESS) FALLBACK.increment();
            return false;
        }
        if (NativeSurface.MODE == NativeSurface.Mode.VERIFY) {
            w.pending=owner;
            return false;
        }
        for (int i=0;i<256;i++) storage.set(i,w.out.getAtIndex(JAVA_INT,i)-storedMin);
        if (WITNESS) APPLIED.increment();
        return true;
    }

    public static void verify(ChunkSkyLightSources owner, BitStorage storage, int storedMin) {
        if (!ON || NativeSurface.MODE != NativeSurface.Mode.VERIFY) return;
        var w=WORKER.get();
        if (w.pending != owner) return;
        w.pending=null;
        for (int i=0;i<256;i++) if (storage.get(i)+storedMin != w.out.getAtIndex(JAVA_INT,i)) {
            DIFFERENT.increment();
            Rustgen.warnOnce("native stock sky source MISMATCH at column " + i);
            return;
        }
        VERIFIED.increment();
    }

    private static final class Worker {
        final Arena arena=Arena.ofAuto();
        final SectionIo io=new SectionIo(arena);
        final MemorySegment out=arena.allocate(JAVA_INT,256);
        MemorySegment empty=MemorySegment.NULL;
        BiPredicate<BlockState,BlockState> predicate;
        Throwable failure;
        ChunkSkyLightSources pending;

        int prepare(ChunkAccess chunk,int min,BiPredicate<BlockState,BlockState> vanilla) throws Throwable {
            io.exportInput(chunk);
            empty=io.ints(empty,io.sectionCount);
            for (int i=0;i<io.sectionCount;i++) {
                if (io.secPalLen.getAtIndex(JAVA_INT,i)==0) return -1;
                empty.setAtIndex(JAVA_INT,i,chunk.getSection(i).hasOnlyAir()?1:0);
            }
            int high=chunk.getHighestFilledSectionIndex();
            int air=Block.BLOCK_STATE_REGISTRY.getId(Blocks.AIR.defaultBlockState());
            predicate=vanilla;
            try {
                var b=Binding.INSTANCE;
                return (int)b.fill.invokeExact(io.sectionCount, high, min, air, io.secBits, io.secPalOff, io.secPalLen,
                    io.secDataOff, empty, io.palIds, io.inputPaletteEntries, io.data, io.inputPackedWords, out, b.callback);
            } finally {
                predicate=null;
            }
        }
    }
}
