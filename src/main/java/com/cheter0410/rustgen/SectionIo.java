package com.cheter0410.rustgen;

import com.cheter0410.rustgen.mixin.SectionCountAccess;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.VarHandle;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.util.BitStorage;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.Configuration;
import net.minecraft.world.level.chunk.GlobalPalette;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.Palette;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.Strategy;
import org.jspecify.annotations.Nullable;

/**
 * Per-thread buffers for exporting a chunk's block sections to native code and for turning the containers native
 * built (see native/src/palette.rs) back into {@code PalettedContainer.Data}.
 */
final class SectionIo {
	private final Arena arena;
	MemorySegment secBits = MemorySegment.NULL, secPalOff = MemorySegment.NULL, secPalLen = MemorySegment.NULL, secDataOff = MemorySegment.NULL;
	MemorySegment palIds = MemorySegment.NULL, data = MemorySegment.NULL;
	MemorySegment outKind = MemorySegment.NULL, outPalOff = MemorySegment.NULL, outPalLen = MemorySegment.NULL, outDataOff = MemorySegment.NULL;
	MemorySegment outPal = MemorySegment.NULL, outData = MemorySegment.NULL;
	int outPalCap, outDataCap;
	private final int[] palScratch = new int[4096];
	int sectionCount, inputPaletteEntries, inputPackedWords;

	SectionIo(Arena arena) {
		this.arena = arena;
	}

	MemorySegment ints(MemorySegment seg, long count) {
		if (seg.byteSize() < count * 4) {
			MemorySegment grown = this.arena.allocate(ValueLayout.JAVA_INT, Math.max(count, seg.byteSize() / 4 * 2));
			MemorySegment.copy(seg, 0, grown, 0, seg.byteSize());
			return grown;
		}
		return seg;
	}

	MemorySegment longs(MemorySegment seg, long count) {
		if (seg.byteSize() < count * 8) {
			MemorySegment grown = this.arena.allocate(ValueLayout.JAVA_LONG, Math.max(count, seg.byteSize() / 8 * 2));
			MemorySegment.copy(seg, 0, grown, 0, seg.byteSize());
			return grown;
		}
		return seg;
	}

	/** Export every block section of {@code chunk} (palette ids + raw packed storage) and size the output buffers. */
	void export(ChunkAccess chunk) throws Throwable {
		exportInput(chunk);
		int n = this.sectionCount;
		this.outKind = this.ints(this.outKind, n);
		this.outPalOff = this.ints(this.outPalOff, n);
		this.outPalLen = this.ints(this.outPalLen, n);
		this.outDataOff = this.ints(this.outDataOff, n);
		this.outPalCap = 256 * n;
		this.outDataCap = 2048 * n;
		this.outPal = this.ints(this.outPal, this.outPalCap);
		this.outData = this.longs(this.outData, this.outDataCap);
	}

	/** Read-only snapshot for consumers that never build or install palettes. */
	void exportInput(ChunkAccess chunk) throws Throwable {
		LevelChunkSection[] sections = chunk.getSections();
		int n = sections.length;
		this.sectionCount = n;
		this.secBits = this.ints(this.secBits, n);
		this.secPalOff = this.ints(this.secPalOff, n);
		this.secPalLen = this.ints(this.secPalLen, n);
		this.secDataOff = this.ints(this.secDataOff, n);
		int palTotal = 0;
		int dataTotal = 0;
		for (int s = 0; s < n; s++) {
			Object d = NativeSurface.CONTAINER_DATA.getVolatile(sections[s].getStates());
			@SuppressWarnings("unchecked")
			Palette<BlockState> palette = (Palette<BlockState>) (Object) NativeSurface.DATA_PALETTE.invokeExact(d);
			BitStorage storage = (BitStorage) (Object) NativeSurface.DATA_STORAGE.invokeExact(d);
			int bits = storage.getBits();
			long[] raw = storage.getRaw();
			this.secBits.setAtIndex(ValueLayout.JAVA_INT, s, bits);
			this.secPalOff.setAtIndex(ValueLayout.JAVA_INT, s, palTotal);
			this.secDataOff.setAtIndex(ValueLayout.JAVA_INT, s, dataTotal);
			int palLen;
			if (palette instanceof GlobalPalette<BlockState>) {
				palLen = 0;
				if (bits == 0) {
					throw new IllegalStateException("global palette with zero bits");
				}
			} else {
				palLen = palette.getSize();
				for (int i = 0; i < palLen; i++) {
					this.palScratch[i] = Block.BLOCK_STATE_REGISTRY.getId(palette.valueFor(i));
				}
				this.palIds = this.ints(this.palIds, palTotal + palLen);
				MemorySegment.copy(this.palScratch, 0, this.palIds, ValueLayout.JAVA_INT, (long) palTotal * 4, palLen);
			}
			this.secPalLen.setAtIndex(ValueLayout.JAVA_INT, s, palLen);
			palTotal += palLen;
			if (raw.length > 0) {
				this.data = this.longs(this.data, dataTotal + raw.length);
				MemorySegment.copy(raw, 0, this.data, ValueLayout.JAVA_LONG, (long) dataTotal * 8, raw.length);
				dataTotal += raw.length;
			}
		}
		this.palIds = this.ints(this.palIds, Math.max(palTotal, 1));
		this.data = this.longs(this.data, Math.max(dataTotal, 1));
		this.inputPaletteEntries = palTotal;
		this.inputPackedWords = dataTotal;
	}

	int kind(int s) {
		return this.outKind.getAtIndex(ValueLayout.JAVA_INT, s);
	}

	/** {@code PalettedContainer.Data} for section {@code s} from the native output ({@code kind} = out_sec_kind). */
	Object buildData(PalettedContainer<BlockState> container, int s, int kind) throws Throwable {
		@SuppressWarnings("unchecked")
		Strategy<BlockState> strategy = (Strategy<BlockState>) NativeSurface.CONTAINER_STRATEGY.get(container);
		int lookup = kind & 0xFFFF;
		int packedBits = kind >>> 16;
		Configuration configuration = lookup == 1000
			? (Configuration) (Object) NativeSurface.DATA_CONFIGURATION.invokeExact(NativeSurface.CONTAINER_DATA.getVolatile(container))
			: (Configuration) NativeSurface.GET_CONFIGURATION_FOR_BIT_COUNT.invoke(strategy, lookup);
		if (configuration.bitsInMemory() != packedBits) {
			throw new IllegalStateException("configuration " + configuration + " for bits " + lookup + " does not use " + packedBits + " bits");
		}
		int palOff = this.outPalOff.getAtIndex(ValueLayout.JAVA_INT, s);
		int palLen = this.outPalLen.getAtIndex(ValueLayout.JAVA_INT, s);
		List<BlockState> entries = new ArrayList<>(palLen);
		for (int k = 0; k < palLen; k++) {
			entries.add(Block.BLOCK_STATE_REGISTRY.byId(this.outPal.getAtIndex(ValueLayout.JAVA_INT, palOff + k)));
		}
		Palette<BlockState> palette = configuration.createPalette(strategy, entries);
		int bits = configuration.bitsInMemory();
		BitStorage storage;
		if (bits == 0) {
			storage = new net.minecraft.util.ZeroBitStorage(4096);
		} else {
			int perLong = 64 / bits;
			long[] raw = new long[(4096 + perLong - 1) / perLong];
			MemorySegment.copy(this.outData, ValueLayout.JAVA_LONG, (long) this.outDataOff.getAtIndex(ValueLayout.JAVA_INT, s) * 8, raw, 0, raw.length);
			storage = new net.minecraft.util.SimpleBitStorage(bits, 4096, raw);
		}
		return NativeSurface.DATA_NEW.invokeExact((Object) configuration, (Object) storage, (Object) palette);
	}

	static void installCounts(LevelChunkSection section, MemorySegment counts, int s) {
		long base = 4L + 4L * s;
		if (counts.getAtIndex(ValueLayout.JAVA_INT, base) < 0) {
			section.recalcBlockCounts();
			return;
		}
		var access = (SectionCountAccess) section;
		access.wg$nonEmptyBlockCount((short) counts.getAtIndex(ValueLayout.JAVA_INT, base + 0));
		access.wg$fluidCount((short) counts.getAtIndex(ValueLayout.JAVA_INT, base + 1));
		access.wg$tickingBlockCount((short) counts.getAtIndex(ValueLayout.JAVA_INT, base + 2));
		access.wg$tickingFluidCount((short) counts.getAtIndex(ValueLayout.JAVA_INT, base + 3));
	}

	static String verifyCounts(LevelChunkSection section, MemorySegment counts, int s) {
		long base = 4L + 4L * s;
		if (counts.getAtIndex(ValueLayout.JAVA_INT, base) < 0) return null;
		LevelChunkSection copy = section.copy();
		copy.recalcBlockCounts();
		var access = (SectionCountAccess) copy;
		if (access.wg$nonEmptyBlockCount() != counts.getAtIndex(ValueLayout.JAVA_INT, base + 0)) return "nonEmptyBlockCount differs";
		if (access.wg$fluidCount() != counts.getAtIndex(ValueLayout.JAVA_INT, base + 1)) return "fluidCount differs";
		if (access.wg$tickingBlockCount() != counts.getAtIndex(ValueLayout.JAVA_INT, base + 2)) return "tickingBlockCount differs";
		if (access.wg$tickingFluidCount() != counts.getAtIndex(ValueLayout.JAVA_INT, base + 3)) return "tickingFluidCount differs";
		return null;
	}

	/** Build every changed section first, then install them all (nothing is modified if building fails). */
	void install(ChunkAccess chunk, MemorySegment counts) throws Throwable {
		LevelChunkSection[] sections = chunk.getSections();
		Object[] built = new Object[sections.length];
		for (int s = 0; s < sections.length; s++) {
			int kind = this.kind(s);
			if (kind != -1) {
				built[s] = this.buildData(sections[s].getStates(), s, kind);
			}
		}
		for (int s = 0; s < sections.length; s++) {
			if (built[s] != null) {
				NativeSurface.CONTAINER_DATA.setVolatile(sections[s].getStates(), built[s]);
				addAntiXrayPresets(sections[s].getStates());
				installCounts(sections[s], counts, s);
			}
		}
	}

	/** null if equal, else a description of the first difference */
	static @Nullable String diffData(Object javaData, Object nativeData) throws Throwable {
		Object jc = NativeSurface.DATA_CONFIGURATION.invokeExact(javaData);
		Object nc = NativeSurface.DATA_CONFIGURATION.invokeExact(nativeData);
		if (!jc.equals(nc)) {
			return "configuration java=" + jc + " native=" + nc;
		}
		@SuppressWarnings("unchecked")
		Palette<BlockState> jp = (Palette<BlockState>) (Object) NativeSurface.DATA_PALETTE.invokeExact(javaData);
		@SuppressWarnings("unchecked")
		Palette<BlockState> np = (Palette<BlockState>) (Object) NativeSurface.DATA_PALETTE.invokeExact(nativeData);
		if (!(jp instanceof GlobalPalette<BlockState>)) {
			if (jp.getSize() != np.getSize()) {
				return "palette size java=" + jp.getSize() + " native=" + np.getSize();
			}
			for (int k = 0; k < jp.getSize(); k++) {
				if (jp.valueFor(k) != np.valueFor(k)) {
					return "palette[" + k + "] java=" + jp.valueFor(k) + " native=" + np.valueFor(k);
				}
			}
		}
		long[] jr = ((BitStorage) (Object) NativeSurface.DATA_STORAGE.invokeExact(javaData)).getRaw();
		long[] nr = ((BitStorage) (Object) NativeSurface.DATA_STORAGE.invokeExact(nativeData)).getRaw();
		if (!java.util.Arrays.equals(jr, nr)) {
			int i = 0;
			while (i < Math.min(jr.length, nr.length) && jr[i] == nr[i]) {
				i++;
			}
			return "storage differs (first long " + i + " of " + jr.length + "/" + nr.length + ")";
		}
		return null;
	}

	// Anti-Xray keeps its fake ore states ("preset values") in every block palette and sizes resizes on that
	// assumption. A natively built palette lacks them, so add them as Anti-Xray's own constructor does.
	private static final java.lang.invoke.@Nullable VarHandle ANTI_XRAY_PRESETS = antiXrayPresets();

	private static java.lang.invoke.@Nullable VarHandle antiXrayPresets() {
		try {
			java.lang.reflect.Field f = PalettedContainer.class.getDeclaredField("antiXray$presetValues");
			return java.lang.invoke.MethodHandles.privateLookupIn(PalettedContainer.class, java.lang.invoke.MethodHandles.lookup())
				.unreflectVarHandle(f);
		} catch (NoSuchFieldException e) {
			return null;
		} catch (ReflectiveOperationException | RuntimeException e) {
			Rustgen.LOGGER.warn("rustgen: cannot read Anti-Xray preset values", e);
			return null;
		}
	}

	@SuppressWarnings("unchecked")
	static void addAntiXrayPresets(PalettedContainer<BlockState> container) throws Throwable {
		VarHandle h = ANTI_XRAY_PRESETS;
		if (h == null) {
			return;
		}
		Object[] presets = (Object[]) h.get(container);
		if (presets == null || presets.length == 0) {
			return;
		}
		Object data = NativeSurface.CONTAINER_DATA.getVolatile(container);
		Configuration config = (Configuration) (Object) NativeSurface.DATA_CONFIGURATION.invokeExact(data);
		if (config instanceof Configuration.Global) {
			return;
		}
		Palette<BlockState> palette = (Palette<BlockState>) (Object) NativeSurface.DATA_PALETTE.invokeExact(data);
		if (config.bitsInMemory() == 0 && palette.valueFor(0) == net.minecraft.world.level.block.Blocks.AIR.defaultBlockState()) {
			return; // Anti-Xray adds them when the section leaves the single-value state
		}
		int maxSize = 1 << config.bitsInMemory();
		for (Object preset : presets) {
			if (palette.getSize() >= maxSize) {
				java.util.HashSet<Object> all = new java.util.HashSet<>();
				for (int k = 0; k < palette.getSize(); k++) {
					all.add(palette.valueFor(k));
				}
				java.util.Collections.addAll(all, presets);
				int newBits = net.minecraft.util.Mth.ceillog2(all.size());
				if (newBits > config.bitsInMemory()) {
					container.onResize(newBits, null); // Anti-Xray's resize hook adds every preset
					return;
				}
			}
			palette.idFor((BlockState) preset, container);
		}
	}
}
