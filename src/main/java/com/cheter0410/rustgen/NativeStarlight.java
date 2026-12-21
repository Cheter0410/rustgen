package com.cheter0410.rustgen;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.invoke.VarHandle;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.concurrent.atomic.LongAdder;
import net.minecraft.core.Direction;
import net.minecraft.util.BitStorage;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.GlobalPalette;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.LightChunkGetter;
import net.minecraft.world.level.chunk.Palette;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_BYTE;
import static java.lang.foreign.ValueLayout.JAVA_CHAR;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;

/**
 * Initial lighting of a new chunk for ScalableLux/Starlight ({@code StarLightEngine.light}), with the propagation in
 * native/src/starlight.rs. The engine's own cache setup, empty-section handling, visibility updates and everything
 * after initial lighting stay in ScalableLux; native code only replaces {@code lightChunk(.., true)} and writes its
 * result back into the engine's nibble objects. Without ScalableLux nothing here is ever loaded.
 */
public final class NativeStarlight {
	static final String PROPERTY = "rustgen.starlight";
	// On by default; -Drustgen.starlight=false restores ScalableLux's own initial lighting.
	public static final boolean ON = Boolean.parseBoolean(System.getProperty(PROPERTY, "true")) || Boolean.getBoolean("rustgen.starlightVerify");
	static final boolean VERIFY = Boolean.getBoolean("rustgen.starlightVerify");
	public static final LongAdder APPLIED = new LongAdder(), VERIFIED = new LongAdder(), MISMATCHED = new LongAdder(),
		FALLBACK = new LongAdder();
	private static final ThreadLocal<Worker> WORKER = ThreadLocal.withInitial(Worker::new);
	private static volatile boolean broken;

	private static final int N_DIRTY = 1 << 8, N_DATA = 1 << 9, N_TOUCHED = 1 << 10, N_CREATED = 1 << 11;

	private NativeStarlight() {}

	public static String report() {
		return "starlight: " + APPLIED.sum() + " native, " + FALLBACK.sum() + " fallback"
			+ (VERIFY ? ", " + VERIFIED.sum() + " verified, " + MISMATCHED.sum() + " mismatched" : "");
	}

	/** Reflective view of the ScalableLux classes (no compile-time dependency). */
	private static final class Starlight {
		final Class<?> engine, sky, nibble;
		final VarHandle sectionCache, nibbleCache, chunkCache, emptinessMapCache;
		final VarHandle minSection, maxSection, minLightSection, maxLightSection;
		final VarHandle stateUpdating, storageUpdating, updatingDirty;
		final MethodHandle setupCaches, setChunkInCache, setBlocksForChunkInCache, setNibblesForChunkInCache,
			setEmptinessMapCache, getEmptinessMap, handleEmptySectionChanges, setEmptinessMap, lightChunk, setNibbles,
			updateVisible, destroyCaches, rewriteNibbleCacheForSkylight, newNibble, conditionallyFullOpaque;

		Starlight(Class<?> engine) throws ReflectiveOperationException {
			ClassLoader cl = engine.getClassLoader();
			this.engine = engine;
			this.sky = Class.forName("ca.spottedleaf.starlight.common.light.SkyStarLightEngine", false, cl);
			this.nibble = Class.forName("ca.spottedleaf.starlight.common.light.SWMRNibbleArray", false, cl);
			Class<?> nibbles = this.nibble.arrayType();
			var l = MethodHandles.privateLookupIn(engine, MethodHandles.lookup());
			sectionCache = l.findVarHandle(engine, "sectionCache", LevelChunkSection[].class);
			nibbleCache = l.findVarHandle(engine, "nibbleCache", nibbles);
			chunkCache = l.findVarHandle(engine, "chunkCache", ChunkAccess[].class);
			emptinessMapCache = l.findVarHandle(engine, "emptinessMapCache", boolean[][].class);
			minSection = l.findVarHandle(engine, "minSection", int.class);
			maxSection = l.findVarHandle(engine, "maxSection", int.class);
			minLightSection = l.findVarHandle(engine, "minLightSection", int.class);
			maxLightSection = l.findVarHandle(engine, "maxLightSection", int.class);
			var v = void.class;
			setupCaches = l.findVirtual(engine, "setupCaches", MethodType.methodType(v, LightChunkGetter.class, int.class, int.class, int.class, boolean.class, boolean.class));
			setChunkInCache = l.findVirtual(engine, "setChunkInCache", MethodType.methodType(v, int.class, int.class, ChunkAccess.class));
			setBlocksForChunkInCache = l.findVirtual(engine, "setBlocksForChunkInCache", MethodType.methodType(v, int.class, int.class, LevelChunkSection[].class));
			setNibblesForChunkInCache = l.findVirtual(engine, "setNibblesForChunkInCache", MethodType.methodType(v, int.class, int.class, nibbles));
			setEmptinessMapCache = l.findVirtual(engine, "setEmptinessMapCache", MethodType.methodType(v, int.class, int.class, boolean[].class));
			getEmptinessMap = l.findVirtual(engine, "getEmptinessMap", MethodType.methodType(boolean[].class, ChunkAccess.class));
			handleEmptySectionChanges = l.findVirtual(engine, "handleEmptySectionChanges", MethodType.methodType(boolean[].class, LightChunkGetter.class, ChunkAccess.class, Boolean[].class, boolean.class));
			setEmptinessMap = l.findVirtual(engine, "setEmptinessMap", MethodType.methodType(v, ChunkAccess.class, boolean[].class));
			lightChunk = l.findVirtual(engine, "lightChunk", MethodType.methodType(v, LightChunkGetter.class, ChunkAccess.class, boolean.class));
			setNibbles = l.findVirtual(engine, "setNibbles", MethodType.methodType(v, ChunkAccess.class, nibbles));
			updateVisible = l.findVirtual(engine, "updateVisible", MethodType.methodType(v, LightChunkGetter.class));
			destroyCaches = l.findVirtual(engine, "destroyCaches", MethodType.methodType(v));
			var ls = MethodHandles.privateLookupIn(sky, MethodHandles.lookup());
			rewriteNibbleCacheForSkylight = ls.findVirtual(sky, "rewriteNibbleCacheForSkylight", MethodType.methodType(v, ChunkAccess.class));
			var ln = MethodHandles.privateLookupIn(nibble, MethodHandles.lookup());
			stateUpdating = ln.findVarHandle(nibble, "stateUpdating", int.class);
			storageUpdating = ln.findVarHandle(nibble, "storageUpdating", byte[].class);
			updatingDirty = ln.findVarHandle(nibble, "updatingDirty", boolean.class);
			newNibble = ln.findConstructor(nibble, MethodType.methodType(v, byte[].class, boolean.class));
			Class<?> ext = Class.forName("ca.spottedleaf.starlight.common.blockstate.ExtendedAbstractBlockState", false, cl);
			conditionallyFullOpaque = MethodHandles.publicLookup().findVirtual(ext, "scalablelux$isConditionallyFullOpaque", MethodType.methodType(boolean.class));
		}
	}

	private static volatile Starlight STARLIGHT;

	private static Starlight starlight(Object engine) {
		Starlight s = STARLIGHT;
		if (s != null) return s;
		synchronized (NativeStarlight.class) {
			if (STARLIGHT != null) return STARLIGHT;
			try {
				Class<?> c = engine.getClass();
				while (c != null && !c.getName().equals("ca.spottedleaf.starlight.common.light.StarLightEngine")) c = c.getSuperclass();
				if (c == null) throw new ClassNotFoundException("StarLightEngine");
				STARLIGHT = new Starlight(c);
			} catch (ReflectiveOperationException | RuntimeException e) {
				Rustgen.LOGGER.warn("[rustgen] native starlight unavailable: {}", e.toString());
				broken = true;
				return null;
			}
			return STARLIGHT;
		}
	}

	/** Per-state light tables, built once (block states are fixed after bootstrap). */
	private static final class Tables {
		static VoxelShape[] shapes;
		static boolean ready;

		static synchronized boolean ensure(Starlight s, MethodHandle install) throws Throwable {
			if (ready) return true;
			int n = Block.BLOCK_STATE_REGISTRY.size();
			// AxisDirection order: +X -X +Z -Z +Y -Y
			Direction[] axis = {Direction.EAST, Direction.WEST, Direction.SOUTH, Direction.NORTH, Direction.UP, Direction.DOWN};
			IdentityHashMap<VoxelShape, Integer> ids = new IdentityHashMap<>();
			List<VoxelShape> list = new ArrayList<>();
			ids.put(Shapes.empty(), 0);
			list.add(Shapes.empty());
			try (Arena a = Arena.ofConfined()) {
				MemorySegment props = a.allocate(JAVA_CHAR, n);
				MemorySegment faces = a.allocate(JAVA_CHAR, 6L * n);
				for (int i = 0; i < n; i++) {
					BlockState st = Block.BLOCK_STATE_REGISTRY.byId(i);
					if (st == null) return false;
					int damp = st.getLightDampening(), emit = st.getLightEmission();
					if (damp < 0 || damp > 15 || emit < 0 || emit > 15) return false;
					boolean cfo = (boolean) s.conditionallyFullOpaque.invoke(st);
					props.setAtIndex(JAVA_CHAR, i, (char) (damp | emit << 4 | (cfo ? 1 << 8 : 0)));
					for (int d = 0; d < 6; d++) {
						int id = 0;
						if (cfo) {
							VoxelShape shape = st.getFaceOcclusionShape(axis[d]);
							Integer known = ids.get(shape);
							if (known == null) {
								known = list.size();
								ids.put(shape, known);
								list.add(shape);
							}
							id = known;
						}
						faces.setAtIndex(JAVA_CHAR, 6L * i + d, (char) id);
					}
				}
				if (list.size() > 1 << 14) return false;
				shapes = list.toArray(new VoxelShape[0]);
				int rc = (int) install.invokeExact(n, props, faces, list.size());
				if (rc != 0) return false;
			}
			ready = true;
			return true;
		}
	}

	private record Binding(MethodHandle tables, MethodHandle light, MemorySegment occludes) {
		static final Binding INSTANCE = bind();

		static Binding bind() {
			try {
				var lib = Native.optionalSymbols();
				if (lib == null) return null;
				var t = lib.find("wg_starlight_tables_v1");
				var f = lib.find("wg_starlight_light_v1");
				if (t.isEmpty() || f.isEmpty()) return null;
				var linker = Linker.nativeLinker();
				var tables = linker.downcallHandle(t.get(), FunctionDescriptor.of(JAVA_INT, JAVA_INT, ADDRESS, ADDRESS, JAVA_INT));
				var light = linker.downcallHandle(f.get(), FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT,
					ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS, JAVA_INT, ADDRESS, JAVA_INT,
					ADDRESS, ADDRESS, ADDRESS));
				var cb = MethodHandles.lookup().findStatic(NativeStarlight.class, "occludes", MethodType.methodType(int.class, int.class, int.class));
				var stub = linker.upcallStub(cb, FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_INT), Arena.global());
				return new Binding(tables, light, stub);
			} catch (Exception | LinkageError e) {
				return null;
			}
		}
	}

	private static int occludes(int a, int b) {
		try {
			VoxelShape[] s = Tables.shapes;
			return Shapes.faceShapeOccludes(s[a], s[b]) ? 1 : 0;
		} catch (Throwable t) {
			return -1;
		}
	}

	/**
	 * Replacement for {@code StarLightEngine.light(lightAccess, chunk, emptySections)}.
	 * @return false if the original method must run (nothing was changed)
	 */
	public static boolean light(Object engine, LightChunkGetter lightAccess, ChunkAccess chunk, Boolean[] emptySections) {
		if (!ON || broken || Binding.INSTANCE == null) return false;
		Starlight s = starlight(engine);
		if (s == null) return false;
		try {
			if (!Tables.ensure(s, Binding.INSTANCE.tables)) {
				broken = true;
				Rustgen.LOGGER.warn("[rustgen] native starlight: block state tables unavailable");
				return false;
			}
		} catch (Throwable t) {
			broken = true;
			Rustgen.LOGGER.warn("[rustgen] native starlight: table setup failed: {}", t.toString());
			return false;
		}
		try {
			run(s, engine, lightAccess, chunk, emptySections);
		} catch (RuntimeException | Error e) {
			throw e;
		} catch (Throwable t) {
			throw new RuntimeException(t);
		}
		return true;
	}

	private static void run(Starlight s, Object engine, LightChunkGetter lightAccess, ChunkAccess chunk, Boolean[] emptySections) throws Throwable {
		int chunkX = chunk.getPos().x();
		int chunkZ = chunk.getPos().z();
		int minLight = (int) s.minLightSection.get(engine), maxLight = (int) s.maxLightSection.get(engine);
		boolean sky = s.sky.isInstance(engine);
		s.setupCaches.invoke(engine, lightAccess, chunkX * 16 + 7, 128, chunkZ * 16 + 7, true, true);
		try {
			Object nibbles = java.lang.reflect.Array.newInstance(s.nibble, maxLight - minLight + 1);
			for (int i = 0, n = maxLight - minLight + 1; i < n; i++) {
				java.lang.reflect.Array.set(nibbles, i, s.newNibble.invoke((byte[]) null, true));
			}
			s.setChunkInCache.invoke(engine, chunkX, chunkZ, chunk);
			s.setBlocksForChunkInCache.invoke(engine, chunkX, chunkZ, chunk.getSections());
			s.setNibblesForChunkInCache.invoke(engine, chunkX, chunkZ, nibbles);
			s.setEmptinessMapCache.invoke(engine, chunkX, chunkZ, (boolean[]) s.getEmptinessMap.invoke(engine, chunk));
			boolean[] ret = (boolean[]) s.handleEmptySectionChanges.invoke(engine, lightAccess, chunk, emptySections, true);
			if (ret != null) {
				s.setEmptinessMap.invoke(engine, chunk, ret);
			}
			lightChunk(s, engine, lightAccess, chunk, sky);
			s.setNibbles.invoke(engine, chunk, nibbles);
			s.updateVisible.invoke(engine, lightAccess);
		} finally {
			s.destroyCaches.invoke(engine);
		}
	}

	private static void lightChunk(Starlight s, Object engine, LightChunkGetter lightAccess, ChunkAccess chunk, boolean sky) throws Throwable {
		if (sky) {
			s.rewriteNibbleCacheForSkylight.invoke(engine, chunk);
		}
		Worker w = WORKER.get();
		int rc;
		try {
			rc = w.compute(s, engine, sky);
		} catch (Throwable t) {
			rc = -100;
			Rustgen.warnOnce("native starlight export failed: " + t);
		}
		if (rc != 0) {
			FALLBACK.increment();
			s.lightChunk.invoke(engine, lightAccess, chunk, true);
			return;
		}
		if (VERIFY) {
			s.lightChunk.invoke(engine, lightAccess, chunk, true);
			String diff = w.diff(s, engine);
			if (diff == null) {
				VERIFIED.increment();
			} else {
				MISMATCHED.increment();
				Rustgen.warnOnce("native starlight MISMATCH (" + (sky ? "sky" : "block") + ") at chunk " + chunk.getPos() + ": " + diff);
			}
			return;
		}
		w.apply(s, engine);
		APPLIED.increment();
	}

	private static final class Worker {
		final Arena arena = Arena.ofAuto();
		int slots = -1, sections;
		MemorySegment chunkPresent, emptPresent, empt, secBits, secPalOff, secPalLen, secDataOff, nib, nibData;
		MemorySegment pal = MemorySegment.NULL, data = MemorySegment.NULL;
		final int[] palScratch = new int[4096];
		int[] nibIn = new int[0];

		void size(int slots, int sections) {
			if (this.slots == slots && this.sections == sections) return;
			this.slots = slots;
			this.sections = sections;
			chunkPresent = arena.allocate(25);
			emptPresent = arena.allocate(25);
			empt = arena.allocate(25L * sections);
			secBits = arena.allocate(JAVA_INT, slots);
			secPalOff = arena.allocate(JAVA_INT, slots);
			secPalLen = arena.allocate(JAVA_INT, slots);
			secDataOff = arena.allocate(JAVA_INT, slots);
			nib = arena.allocate(JAVA_INT, slots);
			nibData = arena.allocate(2048L * slots, 8);
			nibIn = new int[slots];
		}

		MemorySegment ints(MemorySegment seg, long count) {
			if (seg.byteSize() >= count * 4) return seg;
			MemorySegment grown = arena.allocate(JAVA_INT, Math.max(count, seg.byteSize() / 4 * 2));
			MemorySegment.copy(seg, 0, grown, 0, seg.byteSize());
			return grown;
		}

		MemorySegment longs(MemorySegment seg, long count) {
			if (seg.byteSize() >= count * 8) return seg;
			MemorySegment grown = arena.allocate(JAVA_LONG, Math.max(count, seg.byteSize() / 8 * 2));
			MemorySegment.copy(seg, 0, grown, 0, seg.byteSize());
			return grown;
		}

		int compute(Starlight s, Object engine, boolean sky) throws Throwable {
			int minSection = (int) s.minSection.get(engine), maxSection = (int) s.maxSection.get(engine);
			int sectionsN = maxSection - minSection + 1;
			int slots = 25 * (sectionsN + 4);
			LevelChunkSection[] secCache = (LevelChunkSection[]) s.sectionCache.get(engine);
			Object[] nibCache = (Object[]) s.nibbleCache.get(engine);
			ChunkAccess[] chunks = (ChunkAccess[]) s.chunkCache.get(engine);
			boolean[][] maps = (boolean[][]) s.emptinessMapCache.get(engine);
			if (secCache.length != slots || nibCache.length != slots || chunks.length != 25 || maps.length != 25) return -10;
			size(slots, sectionsN);
			for (int c = 0; c < 25; c++) {
				chunkPresent.set(JAVA_BYTE, c, (byte) (chunks[c] != null ? 1 : 0));
				boolean[] map = maps[c];
				if (map == null) {
					emptPresent.set(JAVA_BYTE, c, (byte) 0);
				} else {
					if (map.length != sectionsN) return -11;
					emptPresent.set(JAVA_BYTE, c, (byte) 1);
					for (int k = 0; k < sectionsN; k++) empt.set(JAVA_BYTE, (long) c * sectionsN + k, (byte) (map[k] ? 1 : 0));
				}
			}
			int palTotal = 0, dataTotal = 0;
			for (int i = 0; i < slots; i++) {
				LevelChunkSection sec = secCache[i];
				if (sec == null || sec.hasOnlyAir()) {
					secBits.setAtIndex(JAVA_INT, i, -1);
					continue;
				}
				Object d = NativeSurface.CONTAINER_DATA.getVolatile(sec.getStates());
				@SuppressWarnings("unchecked")
				Palette<BlockState> palette = (Palette<BlockState>) (Object) NativeSurface.DATA_PALETTE.invokeExact(d);
				BitStorage storage = (BitStorage) (Object) NativeSurface.DATA_STORAGE.invokeExact(d);
				int bits = storage.getBits();
				long[] raw = storage.getRaw();
				int palLen;
				if (palette instanceof GlobalPalette<BlockState>) {
					if (bits == 0) return -12;
					palLen = 0;
				} else {
					palLen = palette.getSize();
					if (palLen <= 0 || palLen > 4096) return -13;
					for (int k = 0; k < palLen; k++) palScratch[k] = Block.BLOCK_STATE_REGISTRY.getId(palette.valueFor(k));
					pal = ints(pal, palTotal + palLen);
					MemorySegment.copy(palScratch, 0, pal, JAVA_INT, (long) palTotal * 4, palLen);
				}
				if (bits == 0 && palLen != 1) return -14;
				secBits.setAtIndex(JAVA_INT, i, bits);
				secPalOff.setAtIndex(JAVA_INT, i, palTotal);
				secPalLen.setAtIndex(JAVA_INT, i, palLen);
				secDataOff.setAtIndex(JAVA_INT, i, dataTotal);
				palTotal += palLen;
				if (raw.length > 0) {
					data = longs(data, dataTotal + raw.length);
					MemorySegment.copy(raw, 0, data, JAVA_LONG, (long) dataTotal * 8, raw.length);
					dataTotal += raw.length;
				}
			}
			pal = ints(pal, Math.max(palTotal, 1));
			data = longs(data, Math.max(dataTotal, 1));
			for (int i = 0; i < slots; i++) {
				Object n = nibCache[i];
				int word = 0;
				if (n != null) {
					word = ((int) s.stateUpdating.get(n) + 1) & 0xFF;
					if ((boolean) s.updatingDirty.get(n)) word |= N_DIRTY;
					byte[] bytes = (byte[]) s.storageUpdating.get(n);
					if (bytes != null) {
						word |= N_DATA;
						MemorySegment.copy(bytes, 0, nibData, JAVA_BYTE, 2048L * i, 2048);
					}
				}
				nibIn[i] = word;
				nib.setAtIndex(JAVA_INT, i, word);
			}
			int air = Block.BLOCK_STATE_REGISTRY.getId(Blocks.AIR.defaultBlockState());
			var b = Binding.INSTANCE;
			return (int) b.light.invokeExact(sky ? 1 : 0, sectionsN, air, chunkPresent, emptPresent, empt,
				secBits, secPalOff, secPalLen, secDataOff, pal, palTotal, data, dataTotal, nib, nibData, b.occludes);
		}

		void apply(Starlight s, Object engine) throws Throwable {
			Object[] nibCache = (Object[]) s.nibbleCache.get(engine);
			for (int i = 0; i < slots; i++) {
				int w = nib.getAtIndex(JAVA_INT, i);
				if ((w & N_TOUCHED) == 0) continue;
				Object n;
				if ((w & N_CREATED) != 0) {
					n = s.newNibble.invoke((byte[]) null, true);
					nibCache[i] = n;
				} else {
					n = nibCache[i];
				}
				boolean dirty = (w & N_DIRTY) != 0;
				if ((w & N_DATA) == 0) {
					s.storageUpdating.set(n, (byte[]) null);
				} else if (dirty) {
					byte[] into = (byte[]) s.storageUpdating.get(n);
					if ((w & N_CREATED) != 0 || (nibIn[i] & N_DIRTY) == 0 || into == null) into = new byte[2048];
					MemorySegment.copy(nibData, JAVA_BYTE, 2048L * i, into, 0, 2048);
					s.storageUpdating.set(n, into);
				}
				s.stateUpdating.set(n, (w & 0xFF) - 1);
				s.updatingDirty.set(n, dirty);
			}
		}

		/** Compare the native result with what the Java lightChunk just left in the cache. */
		String diff(Starlight s, Object engine) throws Throwable {
			Object[] nibCache = (Object[]) s.nibbleCache.get(engine);
			byte[] mine = new byte[2048];
			for (int i = 0; i < slots; i++) {
				int w = nib.getAtIndex(JAVA_INT, i);
				Object n = nibCache[i];
				int st = n == null ? -1 : (int) s.stateUpdating.get(n);
				if ((w & 0xFF) - 1 != st) return "slot " + i + " state java=" + st + " native=" + ((w & 0xFF) - 1);
				if (n == null) continue;
				boolean dirty = (boolean) s.updatingDirty.get(n);
				if (dirty != ((w & N_DIRTY) != 0)) return "slot " + i + " dirty java=" + dirty;
				byte[] bytes = (byte[]) s.storageUpdating.get(n);
				if ((bytes != null) != ((w & N_DATA) != 0)) return "slot " + i + " data presence java=" + (bytes != null);
				if (bytes != null) {
					MemorySegment.copy(nibData, JAVA_BYTE, 2048L * i, mine, 0, 2048);
					if (!Arrays.equals(bytes, mine)) {
						int k = Arrays.mismatch(bytes, mine);
						return "slot " + i + " light differs at byte " + k + " java=" + (bytes[k] & 0xFF) + " native=" + (mine[k] & 0xFF);
					}
				}
			}
			return null;
		}
	}
}
