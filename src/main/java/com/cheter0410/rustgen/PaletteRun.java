package com.cheter0410.rustgen;

import java.lang.foreign.MemorySegment;
import java.util.concurrent.atomic.LongAdder;
import net.minecraft.util.BitStorage;
import net.minecraft.util.SimpleBitStorage;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.Palette;
import org.jspecify.annotations.Nullable;

/** Ore geometry visits each block once. While the section is acquired, earlier
 * writes only change other positions. Keep the original palette for its ids
 * even if a later ore write causes the live container to resize. */
final class PaletteRun {
	static final boolean ENABLED = Native.AVAILABLE && Boolean.parseBoolean(System.getProperty("rustgen.paletteRun", "true"));
	static final LongAdder CHECKED = new LongAdder();
	private static final boolean POSITION_WITNESS = Boolean.getBoolean("rustgen.paletteRunPositionViewWitness");
	static final LongAdder POSITION_VIEWS_WRAPPED = new LongAdder(), POSITION_VIEWS_BORROWED = new LongAdder();
	static final LongAdder POSITION_VIEW_ERRORS = new LongAdder();
	private static final boolean SINGLE_CROSS = Boolean.getBoolean("rustgen.paletteSinglePrefixCross");
	private static final boolean SINGLE_WITNESS = Boolean.getBoolean("rustgen.paletteSinglePrefixWitness");
	static final LongAdder SINGLE_FFI_RUNS = new LongAdder(), SINGLE_DIRECT = new LongAdder(),
		SINGLE_CONFIRMED = new LongAdder(), SINGLE_ABI_FAILURES = new LongAdder();
	private int certifiedSingleWidths; // -1 after a failed native binding or inconsistent result

	private static final boolean PAIR_CROSS = Boolean.getBoolean("rustgen.palettePairPrefixCross");
	private static final boolean PAIR_WITNESS = Boolean.getBoolean("rustgen.palettePairPrefixWitness");
	static final LongAdder PAIR_FFI_RUNS = new LongAdder(), PAIR_DIRECT = new LongAdder(),
		PAIR_CONFIRMED = new LongAdder(), PAIR_ABI_FAILURES = new LongAdder();
	private byte certifiedPair4; // 0 unproven, 1 exact native pair observed, -1 failed

	private final int[] ids = new int[256];
	// This stays on this scratch object's own output, never on a world array.
	private final MemorySegment outputView = MemorySegment.ofArray(ids);
	Palette<BlockState> palette;
	private int start;
	int end;

	static boolean crossesNextSection(int[] xyz, int offset, int limit) {
		return xyz != null && offset >= 0 && limit >= 6 && limit <= xyz.length && offset <= limit - 6
			&& (((xyz[offset] ^ xyz[offset+3]) | (xyz[offset+1] ^ xyz[offset+4])
				| (xyz[offset+2] ^ xyz[offset+5])) & ~15) != 0;
	}

	static boolean endsAfterTwo(int[] xyz, int offset, int limit) {
		if (xyz == null || offset < 0 || limit < 9 || limit > xyz.length || offset > limit - 9) return false;
		int x = xyz[offset], y = xyz[offset+1], z = xyz[offset+2];
		return (((x ^ xyz[offset+3]) | (y ^ xyz[offset+4]) | (z ^ xyz[offset+5])) & ~15) == 0
			&& (((x ^ xyz[offset+6]) | (y ^ xyz[offset+7]) | (z ^ xyz[offset+8])) & ~15) != 0;
	}

	static int packedPair4(long[] words, int[] xyz, int offset) {
		if (words == null || words.length != 256 || xyz == null || offset < 0 || offset > xyz.length - 6) return -1;
		return nibble(words, xyz[offset], xyz[offset+1], xyz[offset+2])
			| (nibble(words, xyz[offset+3], xyz[offset+4], xyz[offset+5]) << 4);
	}

	private static int nibble(long[] words, int x, int y, int z) {
		int index = (x & 15) | ((z & 15) << 4) | ((y & 15) << 8);
		return (int) (words[index >>> 4] >>> ((index & 15) << 2)) & 15;
	}

	private static boolean ownsCoordinates(MemorySegment input, int[] xyz) {
		return input != null && input.heapBase().orElse(null) == xyz && input.byteSize() == 4L * xyz.length;
	}

	/** Exactly the currently specialized stock widths of the native prefix decoder. */
	static int packedSingleId(long[] words, int bits, int x, int y, int z) {
		int index = (x & 15) | ((z & 15) << 4) | ((y & 15) << 8);
		return switch (bits) {
			case 4 -> decodePackedSingleId(words,index,4,16,256);
			case 5 -> decodePackedSingleId(words,index,5,12,342);
			case 6 -> decodePackedSingleId(words,index,6,10,410);
			case 7 -> decodePackedSingleId(words,index,7,9,456);
			case 8 -> decodePackedSingleId(words,index,8,8,512);
			case 14 -> decodePackedSingleId(words,index,14,4,1024);
			case 15 -> decodePackedSingleId(words,index,15,4,1024);
			case 16 -> decodePackedSingleId(words,index,16,4,1024);
			default -> -1;
		};
	}

	private static int decodePackedSingleId(long[] words, int index, int bits, int perWord, int expected) {
		if (words == null || words.length != expected) return -1;
		int word = index / perWord;
		int shift = (index - word * perWord) * bits;
		return (int) ((words[word] >>> shift) & ((1L << bits) - 1L));
	}

	void load(LevelChunkSection section, int[] xyz, int offset, int limit) {
		load(section, xyz, offset, limit, null);
	}

	/** positionInput, if supplied, covers exactly the original xyz array.
	 * The caller checks identity against the worker-owned current array. */
	@SuppressWarnings("unchecked")
	void load(LevelChunkSection section, int[] xyz, int offset, int limit, @Nullable MemorySegment positionInput) {
		end = offset;
		try {
			Object data = NativeSurface.CONTAINER_DATA.getVolatile(section.getStates());
			BitStorage storage = (BitStorage) (Object) NativeSurface.DATA_STORAGE.invokeExact(data);
			if (!(storage instanceof SimpleBitStorage)) return;
			long[] words = storage.getRaw();
			palette = (Palette<BlockState>) (Object) NativeSurface.DATA_PALETTE.invokeExact(data);
			// No additional virtual block or palette reads: use this load's exact
			// raw words and the already borrowed coordinates, never retain either.
			boolean singleHead = SINGLE_CROSS && NativeSurface.MODE == NativeSurface.Mode.NATIVE
				&& certifiedSingleWidths >= 0 && positionInput != null && words != null
				&& storage.getClass() == SimpleBitStorage.class && crossesNextSection(xyz,offset,limit)
				&& ownsCoordinates(positionInput,xyz);
			int headBits = singleHead ? storage.getBits() : 0;
			int headId = singleHead ? packedSingleId(words,headBits,xyz[offset],xyz[offset+1],xyz[offset+2]) : -1;
			int headWidth = headId >= 0 ? 1 << headBits : 0;
			if ((certifiedSingleWidths & headWidth) != 0) {
				ids[0] = headId;
				start = offset;
				end = offset + 3;
				if (SINGLE_WITNESS) SINGLE_DIRECT.increment();
				return;
			}
			// Leave the prior single-ID fast return alone. The new probe does not
			// read a third coordinate unless the first two share a signed section.
			boolean pairHead = PAIR_CROSS && !singleHead && NativeSurface.MODE == NativeSurface.Mode.NATIVE
				&& certifiedPair4 >= 0 && positionInput != null && words != null
				&& storage.getClass() == SimpleBitStorage.class && endsAfterTwo(xyz,offset,limit)
				&& ownsCoordinates(positionInput,xyz);
			int pairBits = pairHead ? storage.getBits() : 0;
			int pair = pairBits == 4 ? packedPair4(words,xyz,offset) : -1;
			if (pair >= 0 && certifiedPair4 == 1) {
				ids[0] = pair & 15;
				ids[1] = pair >>> 4;
				start = offset;
				end = offset + 6;
				if (PAIR_WITNESS) PAIR_DIRECT.increment();
				return;
			}
			if (POSITION_WITNESS) {
				if (positionInput == null) {
					POSITION_VIEWS_WRAPPED.increment();
				} else if (ownsCoordinates(positionInput,xyz)) {
					POSITION_VIEWS_BORROWED.increment();
				} else {
					POSITION_VIEW_ERRORS.increment();
					positionInput = null;
				}
			}
			var positionView = positionInput != null ? positionInput : MemorySegment.ofArray(xyz);
			int n = (int) Native.PALETTE_RUN.invokeExact(MemorySegment.ofArray(words), (long) words.length,
				singleHead ? headBits : pairHead ? pairBits : storage.getBits(), positionView.asSlice(4L * offset),
				(long) Math.min(ids.length, (limit - offset) / 3), outputView);
			if (SINGLE_WITNESS) SINGLE_FFI_RUNS.increment();
			if (PAIR_WITNESS) PAIR_FFI_RUNS.increment();
			if (pair >= 0) {
				if (n == 2 && ids[0] == (pair & 15) && ids[1] == (pair >>> 4)) {
					certifiedPair4 = 1;
					if (PAIR_WITNESS) PAIR_CONFIRMED.increment();
				} else {
					certifiedPair4 = -1;
					if (PAIR_WITNESS) PAIR_ABI_FAILURES.increment();
				}
			}
			if (headWidth != 0) {
				if (n == 1 && ids[0] == headId) {
					certifiedSingleWidths |= headWidth;
					if (SINGLE_WITNESS) SINGLE_CONFIRMED.increment();
				} else {
					certifiedSingleWidths = -1;
					if (SINGLE_WITNESS) SINGLE_ABI_FAILURES.increment();
				}
			}
			start = offset;
			end = offset + 3 * n;
		} catch (Throwable failure) {
			if (SINGLE_CROSS) {
				if (certifiedSingleWidths >= 0 && SINGLE_WITNESS) SINGLE_ABI_FAILURES.increment();
				certifiedSingleWidths = -1;
			}
			if (PAIR_CROSS && NativeSurface.MODE == NativeSurface.Mode.NATIVE) {
				if (certifiedPair4 >= 0 && PAIR_WITNESS) PAIR_ABI_FAILURES.increment();
				certifiedPair4 = -1;
			}
			Rustgen.warnOnce("palette run failed: " + failure);
		}
	}

	BlockState read(int offset) {
		return palette.valueFor(ids[(offset - start) / 3]);
	}
}
