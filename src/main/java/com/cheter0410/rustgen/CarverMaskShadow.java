package com.cheter0410.rustgen;

import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.List;

import net.minecraft.world.level.chunk.CarvingMask;

import static java.lang.foreign.ValueLayout.JAVA_INT;

/** Shared validation for shadow comparisons and opt-in vanilla mask writes. */
public final class CarverMaskShadow {
    private static final boolean ENABLED = Boolean.getBoolean("rustgen.carverShadow");
    private static final int INTS_PER_RUN = 4;
    private static final int MAX_RUNS = 256 * 4_096;

    public enum Verdict { DISABLED, FALLBACK, MATCH, MISMATCH }
    private record Span(int x, int z, int bottom, int top) { }

    private CarverMaskShadow() { }

    /**
     * Compare the native plan with the Java contribution for the same operation, not an
     * accumulated mask. No simulation or modification of the caller's mask or RNG.
     */
    public static Verdict verify(CarvingMask javaContribution, MemorySegment plan, int count) {
        if (!ENABLED) return Verdict.DISABLED;
        return compareContribution(javaContribution, plan, count);
    }

    static Verdict compareContribution(CarvingMask javaContribution, MemorySegment plan, int count) {
        if (javaContribution == null || count < 0) return Verdict.FALLBACK;
        var shadow = new CarvingMask(javaContribution.minY(), javaContribution.maxY());
        if (!appendValidated(shadow, plan, count)) return Verdict.FALLBACK;
        return spans(javaContribution).equals(spans(shadow)) ? Verdict.MATCH : Verdict.MISMATCH;
    }

    /**
     * Snapshot and validate all declared tuples before writing any bits to the supplied
     * mask. The caller owns a live, exclusively accessed segment for the duration.
     * With negative status or malformed output, no part of the mask changes.
     */
    public static boolean appendValidated(CarvingMask mask, MemorySegment plan, int count) {
        if (mask == null || plan == null || count < 0 || count > MAX_RUNS ||
                (long) count * NativeCarver.RUN_BYTES > plan.byteSize()) {
            return false;
        }
        if (count == 0) return true;
        final int[] entries;
        try {
            entries = plan.asSlice(0L, (long) count * NativeCarver.RUN_BYTES).toArray(JAVA_INT);
        } catch (IllegalStateException | IllegalArgumentException | IndexOutOfBoundsException e) {
            return false;
        }
        for (int i = 0; i < entries.length; i += INTS_PER_RUN) {
            int x = entries[i], z = entries[i + 1], lo = entries[i + 2], hi = entries[i + 3];
            if (x < 0 || x > 15 || z < 0 || z > 15 || lo > hi || lo < mask.minY() || hi > mask.maxY()) {
                return false;
            }
        }
        for (int i = 0; i < entries.length; i += INTS_PER_RUN) {
            int x = entries[i], z = entries[i + 1], lo = entries[i + 2], hi = entries[i + 3];
            for (int y = hi; ; --y) {
                mask.carve(x, y, z);
                if (y == lo) break;
            }
        }
        return true;
    }

    private static List<Span> spans(CarvingMask mask) {
        var spans = new ArrayList<Span>();
        mask.visit((x, z, bottom, top) -> spans.add(new Span(x, z, bottom, top)));
        return spans;
    }
}
