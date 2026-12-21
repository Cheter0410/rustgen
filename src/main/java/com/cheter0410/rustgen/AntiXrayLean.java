package com.cheter0410.rustgen;

import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.core.IdMap;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.util.BitStorage;
import net.minecraft.util.SimpleBitStorage;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.Configuration;
import net.minecraft.world.level.chunk.Palette;
import net.minecraft.world.level.chunk.PaletteResize;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.Strategy;
import org.jspecify.annotations.Nullable;

/**
 * Keeps Anti-Xray's preset (fake ore) states out of the server's block palettes.
 *
 * <p>Anti-Xray adds about 30 preset states to every block palette so that its packet obfuscation can write them
 * without re-encoding. That widens most sections from 4 to 6 bits per block for the whole time a chunk is loaded.
 * Here the presets are kept on the side (one array reference per container) and only added to a temporary copy of
 * the section while a chunk packet is sized and written; Anti-Xray then sees exactly the palette, bit width and
 * preset values it expects. The re-encoding of the 4096 indices runs in native code.
 *
 * <p>Active only when Anti-Xray is installed; {@code -Drustgen.antiXrayLean=false} restores Anti-Xray's own way.
 */
public final class AntiXrayLean {
	public static final String PROPERTY = "rustgen.antiXrayLean";
	private static final int SECTION_SIZE = 4096;

	/** Anti-Xray's scoped values, null without Anti-Xray. */
	private static final @Nullable ScopedValue<Object[]> PRESET_VALUES;
	private static final @Nullable ScopedValue<Object> PACKET_INFO;
	private static final @Nullable ScopedValue<Integer> SECTION_INDEX;
	private static final @Nullable MethodHandle SET_PRESETS;
	private static final MethodHandle CONFIG_FOR_SIZE;
	private static final MethodHandle DATA_WRITE;
	private static final MethodHandle DATA_SIZE;
	private static final MethodHandle REPACK;
	public static final boolean ON;
	private static final boolean VERIFY = Boolean.getBoolean("rustgen.antiXrayLeanVerify");
	private static final java.util.concurrent.atomic.AtomicLong EXPANDED = new java.util.concurrent.atomic.AtomicLong();
	private static final java.util.concurrent.atomic.AtomicLong MISMATCHES = new java.util.concurrent.atomic.AtomicLong();

	public static String report() {
		return "anti-xray lean: " + EXPANDED.get() + " sections expanded for packets"
			+ (VERIFY ? ", " + MISMATCHES.get() + " verify mismatches" : "");
	}

	static {
		ScopedValue<Object[]> presets = null;
		ScopedValue<Object> info = null;
		ScopedValue<Integer> index = null;
		MethodHandle setPresets = null, configForSize = null, dataWrite = null, dataSize = null, repack = null;
		boolean on = false;
		if (FabricLoader.getInstance().isModLoaded("antixray") && Boolean.parseBoolean(System.getProperty(PROPERTY, "true"))) {
			try {
				Class<?> args = Class.forName("me.drex.antixray.common.util.Arguments");
				presets = cast(args.getField("PRESET_VALUES").get(null));
				info = cast(args.getField("PACKET_INFO").get(null));
				index = cast(args.getField("CHUNK_SECTION_INDEX").get(null));
				Class<?> infoClass = Class.forName("me.drex.antixray.common.util.ChunkPacketInfo");
				setPresets = MethodHandles.publicLookup().findVirtual(infoClass, "setPresetValues",
					MethodType.methodType(void.class, int.class, Object[].class)).asType(MethodType.methodType(void.class, Object.class, int.class, Object[].class));
				configForSize = MethodHandles.privateLookupIn(Strategy.class, MethodHandles.lookup())
					.findVirtual(Strategy.class, "getConfigurationForPaletteSize", MethodType.methodType(Configuration.class, int.class));
				Class<?> dataClass = PalettedContainer.class.getDeclaredField("data").getType();
				MethodHandles.Lookup dl = MethodHandles.privateLookupIn(dataClass, MethodHandles.lookup());
				dataWrite = dl.findVirtual(dataClass, "write", MethodType.methodType(void.class, FriendlyByteBuf.class, IdMap.class))
					.asType(MethodType.methodType(void.class, Object.class, FriendlyByteBuf.class, IdMap.class));
				dataSize = dl.findVirtual(dataClass, "getSerializedSize", MethodType.methodType(int.class, IdMap.class))
					.asType(MethodType.methodType(int.class, Object.class, IdMap.class));
				SymbolLookup lib = Native.library();
				repack = Linker.nativeLinker().downcallHandle(lib.findOrThrow("wg_ax_repack_v1"),
					FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
						ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
						ValueLayout.JAVA_INT),
					Linker.Option.critical(true));
				on = true;
			} catch (Throwable t) {
				Rustgen.LOGGER.warn("[rustgen] Anti-Xray lean palettes disabled: {}", t.toString());
				presets = null;
				info = null;
				index = null;
			}
		}
		PRESET_VALUES = presets;
		PACKET_INFO = info;
		SECTION_INDEX = index;
		SET_PRESETS = setPresets;
		CONFIG_FOR_SIZE = configForSize;
		DATA_WRITE = dataWrite;
		DATA_SIZE = dataSize;
		REPACK = repack;
		ON = on;
	}

	@SuppressWarnings("unchecked")
	private static <T> T cast(Object o) {
		return (T) o;
	}

	private AntiXrayLean() {
	}

	/** The presets Anti-Xray has bound for the container being constructed, or null. */
	public static Object @Nullable [] presetsInScope() {
		ScopedValue<Object[]> sv = PRESET_VALUES;
		return sv != null && sv.isBound() ? sv.get() : null;
	}

	/** Run {@code construct} with Anti-Xray's preset binding cleared, so the new container gets no presets. */
	public static <R> R withoutPresets(ScopedValue.CallableOp<R, RuntimeException> construct) {
		return ScopedValue.where(PRESET_VALUES, null).call(construct);
	}

	/** Anti-Xray's packet info if a chunk packet with obfuscation is being built on this thread. */
	private static @Nullable Object packetInfo() {
		ScopedValue<Object> sv = PACKET_INFO;
		return sv != null && sv.isBound() ? sv.get() : null;
	}

	/** Data to size for a packet: the expanded copy, or null to use the container's own data. */
	public static @Nullable Object packetData(PalettedContainer<?> container, Object data, Object @Nullable [] presets,
		Strategy<?> strategy) throws Throwable {
		if (presets == null || packetInfo() == null) {
			return null;
		}
		return expand(data, presets, strategy);
	}

	public static int serializedSize(Object data, Strategy<?> strategy) throws Throwable {
		return (int) DATA_SIZE.invokeExact(data, (IdMap) strategy.globalMap());
	}

	/** Write the expanded data and hand the presets to Anti-Xray; false if this container needs no expansion. */
	public static boolean write(PalettedContainer<?> container, Object data, Object @Nullable [] presets, Strategy<?> strategy,
		FriendlyByteBuf buf) throws Throwable {
		Object info = packetInfo();
		if (presets == null || info == null) {
			return false;
		}
		Object expanded = expand(data, presets, strategy);
		if (expanded != null) {
			long n = EXPANDED.incrementAndGet();
			if (n == 1 || n % 100_000 == 0) {
				Rustgen.LOGGER.info("[rustgen] {}", report());
			}
			if (VERIFY) {
				verify(data, expanded, presets);
			}
		}
		DATA_WRITE.invokeExact(expanded == null ? data : expanded, buf, (IdMap) strategy.globalMap());
		SET_PRESETS.invokeExact(info, (int) SECTION_INDEX.get(), presets);
		return true;
	}

	@SuppressWarnings({"rawtypes"})
	private static void verify(Object data, Object expanded, Object[] presets) throws Throwable {
		Palette a = (Palette) (Object) NativeSurface.DATA_PALETTE.invokeExact(data);
		Palette b = (Palette) (Object) NativeSurface.DATA_PALETTE.invokeExact(expanded);
		BitStorage sa = (BitStorage) (Object) NativeSurface.DATA_STORAGE.invokeExact(data);
		BitStorage sb = (BitStorage) (Object) NativeSurface.DATA_STORAGE.invokeExact(expanded);
		int bad = 0;
		for (int i = 0; i < SECTION_SIZE; i++) {
			if (a.valueFor(sa.get(i)) != b.valueFor(sb.get(i))) {
				bad++;
			}
		}
		for (Object p : presets) {
			if (b.idFor(p, PaletteResize.noResizeExpected()) < 0) {
				bad++;
			}
		}
		if (bad > 0 && MISMATCHES.getAndAdd(bad) == 0) {
			Rustgen.LOGGER.error("[rustgen] anti-xray lean verify: {} mismatches in a section", bad);
		}
	}

	/** The section with every preset added to its palette, or null if nothing needs to change. */
	@SuppressWarnings({"rawtypes", "unchecked"})
	private static @Nullable Object expand(Object data, Object[] presets, Strategy strategy) throws Throwable {
		Configuration config = (Configuration) (Object) NativeSurface.DATA_CONFIGURATION.invokeExact(data);
		if (config instanceof Configuration.Global) {
			return null;
		}
		Palette palette = (Palette) (Object) NativeSurface.DATA_PALETTE.invokeExact(data);
		int size = palette.getSize();
		// Anti-Xray leaves all-air single-value sections alone; they are not obfuscated (0 bits).
		if (config.bitsInMemory() == 0 && palette.valueFor(0) == Blocks.AIR.defaultBlockState()) {
			return null;
		}
		IdentityHashMap<Object, Boolean> seen = new IdentityHashMap<>(size + presets.length);
		List<Object> entries = new ArrayList<>(size + presets.length);
		for (int i = 0; i < size; i++) {
			Object v = palette.valueFor(i);
			entries.add(v);
			seen.put(v, Boolean.TRUE);
		}
		for (Object p : presets) {
			if (seen.put(p, Boolean.TRUE) == null) {
				entries.add(p);
			}
		}
		if (entries.size() == size && config.bitsInMemory() > 0) {
			return null;
		}
		Configuration target = (Configuration) CONFIG_FOR_SIZE.invoke(strategy, entries.size());
		Palette expanded = target.createPalette(strategy, entries);
		int[] remap = new int[size];
		for (int i = 0; i < size; i++) {
			remap[i] = expanded.idFor(entries.get(i), PaletteResize.noResizeExpected());
		}
		BitStorage storage = (BitStorage) (Object) NativeSurface.DATA_STORAGE.invokeExact(data);
		int bits = target.bitsInStorage();
		long[] raw = new long[(SECTION_SIZE + 64 / bits - 1) / (64 / bits)];
		long[] src = storage.getRaw();
		int rc = (int) REPACK.invokeExact(MemorySegment.ofArray(src), src.length, storage.getBits(), MemorySegment.ofArray(remap),
			size, MemorySegment.ofArray(raw), raw.length, bits, SECTION_SIZE);
		if (rc != 0) {
			throw new IllegalStateException("wg_ax_repack_v1 failed: " + rc);
		}
		return NativeSurface.DATA_NEW.invokeExact((Object) target, (Object) new SimpleBitStorage(bits, SECTION_SIZE, raw), (Object) expanded);
	}
}
