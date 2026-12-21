package com.cheter0410.rustgen;

import java.io.InputStream;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_DOUBLE;
import static java.lang.foreign.ValueLayout.JAVA_FLOAT;
import static java.lang.foreign.ValueLayout.JAVA_INT;

/** FFM bindings to librustgen (see ../native). */
public final class Native {
	private static final Linker LINKER = Linker.nativeLinker();

	public static final boolean AVAILABLE;
	public static final String ERROR;

	static final MethodHandle ORE_POSITIONS, PALETTE_RUN, SCULK_PLAN, SCULK_PATCH, SCULK_NEIGHBORHOOD;
	static final MemorySegment SCULK_WORLD;
	static final MethodHandle DEPTH;
	static final MethodHandle BEARD;
	static final MethodHandle CLIMATE_COLUMN;
	static final MethodHandle INIT_BLOCKS;
	static final MethodHandle PROGRAM_NEW;
	static final MethodHandle BUILD_SURFACE;
	static final MethodHandle COMPARE;
	static final MethodHandle INPUT_LAYOUT;
	static final MethodHandle STATS;
	static final MethodHandle FILL;
	static final MethodHandle NOISE_NEW;
	static final MethodHandle BLOCK_DENSITY;
	static final MethodHandle ROUTER_NEW;
	static final MethodHandle ROUTER_EVAL;
	/** Critical (may take heap segments, must not upcall). */
	static final MethodHandle NOISE_ADD_VOLUME;
	/** Upcall stub for {@link NativeSurface#callback(int, int, int, int, int)}. */
	static final MemorySegment CALLBACK;

	static {
		MethodHandle depth = null, ore = null, paletteRun = null, sculkPlan = null, sculkPatch = null, neighborhood = null, beard = null, climate = null, init = null, progNew = null, build = null, compare = null, layout = null, stats = null, fill = null, noiseNew = null, noiseAdd = null, blockDensity = null, routerNew = null, routerEval = null;
		MemorySegment callback = MemorySegment.NULL, sculkWorld = MemorySegment.NULL;
		String error = null;
		try {
			SymbolLookup lib = library();
			depth = LINKER.downcallHandle(lib.findOrThrow("wg_surface_depth"),
				FunctionDescriptor.ofVoid(ADDRESS, JAVA_INT, JAVA_INT, ValueLayout.JAVA_LONG, ValueLayout.JAVA_LONG, JAVA_INT, ADDRESS));
			paletteRun = LINKER.downcallHandle(lib.findOrThrow("wg_palette_run"),
				FunctionDescriptor.of(JAVA_INT, ADDRESS, ValueLayout.JAVA_LONG, JAVA_INT, ADDRESS, ValueLayout.JAVA_LONG, ADDRESS),
				Linker.Option.critical(true));
			sculkPlan = LINKER.downcallHandle(lib.findOrThrow("wg_sculk_plan"),
				FunctionDescriptor.of(JAVA_INT, JAVA_INT, ADDRESS), Linker.Option.critical(true));
			neighborhood = LINKER.downcallHandle(lib.findOrThrow("wg_sculk_neighborhood"),
				FunctionDescriptor.of(ValueLayout.JAVA_LONG, ADDRESS, JAVA_INT, JAVA_INT, JAVA_INT, ADDRESS),
				Linker.Option.critical(true));
			sculkPatch = LINKER.downcallHandle(lib.findOrThrow("wg_sculk_patch"),
				FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, ADDRESS));
			MethodHandle world = MethodHandles.lookup().findStatic(SculkSimulation.class, "world",
				MethodType.methodType(int.class, int.class, int.class, int.class, int.class, int.class));
			sculkWorld = LINKER.upcallStub(world, FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT), Arena.global());
			ore = LINKER.downcallHandle(lib.findOrThrow("wg_ore_positions_v2"),
				FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT,
					JAVA_INT, JAVA_INT, JAVA_INT, ADDRESS, JAVA_INT), Linker.Option.critical(true));
			beard = LINKER.downcallHandle(lib.findOrThrow("wg_beard"),
				FunctionDescriptor.of(ValueLayout.JAVA_LONG, ADDRESS, JAVA_INT, ADDRESS, ADDRESS, JAVA_INT));
			climate = LINKER.downcallHandle(lib.findOrThrow("wg_climate_column"),
				FunctionDescriptor.ofVoid(ADDRESS, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, ADDRESS));
			init = LINKER.downcallHandle(lib.findOrThrow("wg_init_blocks"), FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, ADDRESS, JAVA_INT));
			progNew = LINKER.downcallHandle(lib.findOrThrow("wg_program_new"),
				FunctionDescriptor.of(ADDRESS, ADDRESS, JAVA_INT, ADDRESS, JAVA_INT, ADDRESS, JAVA_INT));
			build = LINKER.downcallHandle(lib.findOrThrow("wg_build_surface_v5"), FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, ADDRESS, JAVA_INT, ADDRESS));
			compare = LINKER.downcallHandle(lib.findOrThrow("wg_compare"), FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, ADDRESS));
			layout = LINKER.downcallHandle(lib.findOrThrow("wg_input_layout"), FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT));
			stats = LINKER.downcallHandle(lib.findOrThrow("wg_stats"), FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT));
			fill = LINKER.downcallHandle(lib.findOrThrow("wg_fill_v2"), FunctionDescriptor.of(JAVA_INT, ADDRESS));
			noiseNew = LINKER.downcallHandle(lib.findOrThrow("wg_noise_new"), FunctionDescriptor.of(ADDRESS, JAVA_INT, ADDRESS, ADDRESS, ADDRESS, ADDRESS));
			noiseAdd = LINKER.downcallHandle(lib.findOrThrow("wg_noise_add_volume"),
				FunctionDescriptor.ofVoid(ADDRESS, ADDRESS, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT,
					JAVA_DOUBLE, JAVA_DOUBLE, JAVA_FLOAT),
				Linker.Option.critical(true));
			blockDensity = LINKER.downcallHandle(lib.findOrThrow("wg_block_density"),
				FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT, ADDRESS, JAVA_INT, ADDRESS, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, ADDRESS));
			routerNew = LINKER.downcallHandle(lib.findOrThrow("wg_router_new"), FunctionDescriptor.of(ADDRESS, ADDRESS, JAVA_INT, ADDRESS, JAVA_INT,
				ADDRESS, JAVA_INT, ADDRESS, JAVA_INT, ADDRESS, JAVA_INT, JAVA_INT));
			routerEval = LINKER.downcallHandle(lib.findOrThrow("wg_router_eval"), FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, JAVA_INT, ADDRESS,
				ADDRESS, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, ADDRESS));
			checkLayout(LINKER.downcallHandle(lib.findOrThrow("wg_fill_layout"), FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT)),
				FillInput.offsets(), FillInput.SIZE, "FillInput");
			MethodHandle target = MethodHandles.lookup().findStatic(NativeSurface.class, "callback",
				MethodType.methodType(double.class, int.class, int.class, int.class, int.class, int.class));
			callback = LINKER.upcallStub(target, FunctionDescriptor.of(JAVA_DOUBLE, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT), Arena.global());
			checkLayout(layout);
		} catch (Throwable t) {
			error = t.toString();
		}
		ORE_POSITIONS = ore;
		PALETTE_RUN = paletteRun;
		SCULK_PLAN = sculkPlan;
		SCULK_PATCH = sculkPatch;
		SCULK_NEIGHBORHOOD = neighborhood;
		SCULK_WORLD = sculkWorld;
		DEPTH = depth;
		BEARD = beard;
		CLIMATE_COLUMN = climate;
		INIT_BLOCKS = init;
		PROGRAM_NEW = progNew;
		BUILD_SURFACE = build;
		COMPARE = compare;
		INPUT_LAYOUT = layout;
		STATS = stats;
		FILL = fill;
		NOISE_NEW = noiseNew;
		BLOCK_DENSITY = blockDensity;
		ROUTER_NEW = routerNew;
		ROUTER_EVAL = routerEval;
		NOISE_ADD_VOLUME = noiseAdd;
		CALLBACK = callback;
		ERROR = error;
		AVAILABLE = error == null;
	}

	private Native() {
	}

	static String stats() {
		try (Arena arena = Arena.ofConfined()) {
			MemorySegment out = arena.allocate(1024);
			int n = (int) STATS.invokeExact(out, 1024);
			return out.getString(0);
		} catch (Throwable t) {
			return t.toString();
		}
	}

	static NativeCarver carverSymbols() throws Exception {
		return AVAILABLE ? NativeCarver.bind(library()) : null;
	}

	/** Look up opt-in features without requiring their symbols from older native builds. */
	static SymbolLookup optionalSymbols() throws Exception {
		return AVAILABLE ? library() : null;
	}

	private static volatile Path located;
	private static volatile SymbolLookup lookup;

	/** The loaded library, opened once for the whole process. */
	static SymbolLookup library() throws Exception {
		SymbolLookup lib = lookup;
		if (lib == null) {
			synchronized (Native.class) {
				lib = lookup;
				if (lib == null) {
					lib = open();
					lookup = lib;
				}
			}
		}
		return lib;
	}

	/** Platform directory inside the jar, for example linux-x86_64 or windows-x86_64. */
	static String platform() {
		String os = System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT);
		String arch = System.getProperty("os.arch", "").toLowerCase(java.util.Locale.ROOT);
		String o = os.startsWith("windows") ? "windows" : os.startsWith("linux") ? "linux"
			: (os.startsWith("mac") || os.startsWith("darwin")) ? "macos" : os.replace(' ', '_');
		String a = switch (arch) {
			case "amd64", "x86_64", "x64" -> "x86_64";
			case "aarch64", "arm64" -> "aarch64";
			default -> arch;
		};
		return o + "-" + a;
	}

	private static String fileName(String platform) {
		if (platform.startsWith("windows")) return "rustgen.dll";
		if (platform.startsWith("macos")) return "librustgen.dylib";
		return "librustgen.so";
	}

	static Path locate() throws Exception {
		Path path = located;
		if (path == null) {
			library();
			path = located;
		}
		return path;
	}

	private static SymbolLookup open() throws Exception {
		String override = System.getProperty("rustgen.lib");
		if (override != null) {
			Path path = Path.of(override);
			SymbolLookup lib = SymbolLookup.libraryLookup(path, Arena.global());
			located = path;
			return lib;
		}
		String platform = platform();
		String name = fileName(platform);
		byte[] bytes;
		try (InputStream in = Native.class.getResourceAsStream("/natives/" + platform + "/" + name)) {
			if (in == null) {
				throw new UnsupportedOperationException("no native library for " + platform);
			}
			bytes = in.readAllBytes();
		}
		byte[] hash = java.security.MessageDigest.getInstance("SHA-256").digest(bytes);
		StringBuilder hex = new StringBuilder();
		for (int i = 0; i < 8; i++) {
			hex.append(String.format("%02x", hash[i]));
		}
		int dot = name.lastIndexOf('.');
		String target = name.substring(0, dot) + "-" + hex + name.substring(dot);
		Throwable first = null;
		for (Path dir : extractDirs()) {
			try {
				Path lib = extract(dir, target, bytes, hash);
				SymbolLookup lookup = SymbolLookup.libraryLookup(lib, Arena.global());
				located = lib;
				return lookup;
			} catch (Throwable t) {
				// For example a read-only or noexec temporary directory: try the next one.
				if (first == null) first = t; else first.addSuppressed(t);
			}
		}
		throw new IllegalStateException("cannot extract or load the native library", first);
	}

	/** Content-addressed, so concurrent servers and later profilers share one file. */
	private static List<Path> extractDirs() {
		List<Path> dirs = new ArrayList<>();
		String explicit = System.getProperty("rustgen.extractDir");
		if (explicit != null) dirs.add(Path.of(explicit));
		String tmp = System.getProperty("java.io.tmpdir");
		if (tmp != null) dirs.add(Path.of(tmp));
		try {
			dirs.add(net.fabricmc.loader.api.FabricLoader.getInstance().getGameDir().resolve(".rustgen"));
		} catch (Throwable noLoader) {
			dirs.add(Path.of(".rustgen"));
		}
		return dirs;
	}

	private static Path extract(Path dir, String target, byte[] bytes, byte[] hash) throws Exception {
		Files.createDirectories(dir);
		Path lib = dir.resolve(target);
		if (Files.isRegularFile(lib) && Files.size(lib) == bytes.length
				&& java.security.MessageDigest.isEqual(hash, java.security.MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(lib)))) {
			return lib;
		}
		Path tmp = Files.createTempFile(dir, "rustgen", ".part");
		try {
			Files.write(tmp, bytes);
			try {
				Files.move(tmp, lib, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
			} catch (java.nio.file.FileSystemException inUse) {
				// Windows keeps a loaded DLL locked. Another process wrote the same bytes.
				if (!(Files.isRegularFile(lib) && java.security.MessageDigest.isEqual(hash,
						java.security.MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(lib))))) {
					throw inUse;
				}
			}
		} finally {
			Files.deleteIfExists(tmp);
		}
		return lib;
	}

	private static void checkLayout(MethodHandle layout, int[] offsets, int javaSize, String name) throws Throwable {
		try (Arena arena = Arena.ofConfined()) {
			MemorySegment out = arena.allocate(ValueLayout.JAVA_INT, 256);
			int n = (int) layout.invokeExact(out, 256);
			if (n != offsets.length + 1) {
				throw new IllegalStateException(name + " field count mismatch: native " + (n - 1) + ", java " + offsets.length);
			}
			for (int i = 0; i < offsets.length; i++) {
				if (out.getAtIndex(ValueLayout.JAVA_INT, i) != offsets[i]) {
					throw new IllegalStateException(name + " offset mismatch at field " + i + ": native " + out.getAtIndex(ValueLayout.JAVA_INT, i) + ", java " + offsets[i]);
				}
			}
			if (out.getAtIndex(ValueLayout.JAVA_INT, offsets.length) != javaSize) {
				throw new IllegalStateException(name + " size mismatch");
			}
		}
	}

	private static void checkLayout(MethodHandle layout) throws Throwable {
		try (Arena arena = Arena.ofConfined()) {
			MemorySegment out = arena.allocate(ValueLayout.JAVA_INT, 128);
			int n = (int) layout.invokeExact(out, 128);
			int[] offsets = SurfaceInput.offsets();
			if (n != offsets.length + 1) {
				throw new IllegalStateException("SurfaceInput field count mismatch: native " + (n - 1) + ", java " + offsets.length);
			}
			for (int i = 0; i < offsets.length; i++) {
				int nat = out.getAtIndex(ValueLayout.JAVA_INT, i);
				if (nat != offsets[i]) {
					throw new IllegalStateException("SurfaceInput offset mismatch at field " + SurfaceInput.name(i) + ": native " + nat + ", java " + offsets[i]);
				}
			}
			int size = out.getAtIndex(ValueLayout.JAVA_INT, offsets.length);
			if (size != SurfaceInput.SIZE) {
				throw new IllegalStateException("SurfaceInput size mismatch: native " + size + ", java " + SurfaceInput.SIZE);
			}
		}
	}
}
