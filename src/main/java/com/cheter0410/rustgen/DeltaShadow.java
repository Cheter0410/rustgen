package com.cheter0410.rustgen;

import java.io.IOException;
import java.io.PrintWriter;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.worldgen.features.NetherFeatures;
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.util.RandomSource;
import net.minecraft.util.valueproviders.UniformInt;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.dimension.BuiltinDimensionTypes;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.feature.DeltaFeature;

/** Opt-in read-only observation of the original stock 26.3 Delta placement. */
public final class DeltaShadow {
	private static final Output OUT = open();
	private static final int EVENT_LIMIT = 4096;

	@FunctionalInterface
	public interface VanillaPlacement {
		boolean place(WorldGenLevel level, RandomSource random);
	}

	private DeltaShadow() {}

	public static boolean enabled() {
		return OUT != null;
	}

	static boolean supported(DeltaFeature feature, WorldGenLevel level, ChunkGenerator generator, BlockPos origin) {
		if (!StockFeatureScope.verified() || !(generator instanceof NoiseBasedChunkGenerator noise)
				|| !noise.stable(NoiseGeneratorSettings.NETHER)
				|| feature.contents() != Blocks.LAVA.defaultBlockState() || feature.rim() != Blocks.MAGMA_BLOCK.defaultBlockState()
				|| !(feature.size() instanceof UniformInt size) || size.minInclusive() != 3 || size.maxInclusive() != 7
				|| !(feature.rimSize() instanceof UniformInt rim) || rim.minInclusive() != 0 || rim.maxInclusive() != 2) {
			return false;
		}
		try {
			// Require the actual stock feature and dimension-type objects, not a structurally
			// similar feature from a datapack or a different noise preset.
			return !(level instanceof WorldGenRegion region && !Level.NETHER.equals(region.getLevel().dimension()))
				&& origin.getY() > level.getMinY() && origin.getY() < level.getMaxY()
				&& level.dimensionType() == level.holderLookup(Registries.DIMENSION_TYPE).getOrThrow(BuiltinDimensionTypes.NETHER).value()
				&& level.holderLookup(Registries.FEATURE).getOrThrow(NetherFeatures.DELTA).value() == feature;
		} catch (RuntimeException | LinkageError unsupported) {
			return false;
		}
	}

	/** The original is the only code allowed to write the world or advance its RNG. */
	public static boolean place(DeltaFeature feature, WorldGenLevel level, ChunkGenerator generator,
			RandomSource random, BlockPos origin, VanillaPlacement vanilla) {
		Output output = OUT;
		if (output == null || origin == null || !output.includes(origin) || !supported(feature, level, generator, origin) || !output.reserve()) {
			return vanilla.place(level, random);
		}

		Trace trace;
		WorldGenLevel observedLevel;
		RandomSource observedRandom;
		try {
			// Use the original WorldGenRegion center, not the feature origin chunk:
			// those are distinct inputs even when they happen to have equal coordinates.
			trace = new Trace(level instanceof WorldGenRegion region ? region : null, origin);
			observedLevel = (WorldGenLevel) Proxy.newProxyInstance(WorldGenLevel.class.getClassLoader(),
				new Class<?>[] {WorldGenLevel.class},
				(proxy, method, args) -> trace.world(level, method, args));
			observedRandom = (RandomSource) Proxy.newProxyInstance(RandomSource.class.getClassLoader(),
				new Class<?>[] {RandomSource.class},
				(proxy, method, args) -> trace.random(random, method, args));
		} catch (RuntimeException | LinkageError unsupported) {
			output.lost();
			return vanilla.place(level, random); // No original invocation started yet.
		}

		boolean returned = false;
		try {
			boolean result = vanilla.place(observedLevel, observedRandom);
			returned = true;
			if (trace.valid) {
				try {
					output.finish(feature, trace, result);
				} catch (RuntimeException badTrace) {
					output.lost();
				}
			} else output.lost();
			return result;
		} finally {
			if (!returned) output.lost(); // Never retry the original on failure.
		}
	}

	private static Object invoke(Object target, Method method, Object[] args) throws Throwable {
		try {
			return method.invoke(target, args);
		} catch (InvocationTargetException e) {
			throw e.getCause();
		}
	}

	private static String position(BlockPos p) {
		return p.getX() + " " + p.getY() + " " + p.getZ();
	}

	private static String chunk(ChunkPos p) {
		return p.x() + " " + p.z();
	}

	private static String material(BlockState state) {
		return Block.getId(state) + " " + BuiltInRegistries.BLOCK.getId(state.getBlock()) + " " + flag(state.isAir());
	}

	private static int flag(boolean b) {
		return b ? 1 : 0;
	}

	private static final class Trace {
		private final StringBuilder data = new StringBuilder();
		private final WorldGenRegion region;
		private final BlockPos origin;
		private final ChunkPos center;
		private int lines;
		private boolean valid = true;

		Trace(WorldGenRegion region, BlockPos origin) {
			this.region = region;
			this.origin = origin.immutable();
			center = region == null ? ChunkPos.containing(this.origin) : region.getCenter();
		}

		String frame() {
			return "C " + (region == null ? "origin " : "region ") + chunk(center);
		}

		void append(String line) {
			if (valid && lines < EVENT_LIMIT) {
				lines++;
				data.append(line).append('\n');
			} else valid = false;
		}

		Object world(WorldGenLevel target, Method method, Object[] args) throws Throwable {
			// Delta's cursor can be mutable; retain the requested position, not any
			// position left behind by the delegate after its one original call.
			BlockPos requested = null;
			if (valid && args != null && args.length != 0 && args[0] instanceof BlockPos pos) {
				try {
					requested = pos.immutable();
				} catch (RuntimeException | LinkageError badTrace) {
					valid = false;
				}
			}
			Object result = invoke(target, method, args);
			if (!valid) return result;
			try {
				if (requested == null) {
					valid = false;
					return result;
				}
				String addressedChunk = chunk(ChunkPos.containing(requested));
				if (method.getName().equals("getBlockState") && method.getParameterCount() == 1
						&& result instanceof BlockState read) {
					append("R " + position(requested) + " " + material(read) + " " + addressedChunk);
				} else if (method.getName().equals("setBlockAndUpdate") && method.getParameterCount() == 2
						&& args[1] instanceof BlockState write && result instanceof Boolean accepted) {
					// isWithinWriteZone is coordinate-only; unlike ensureCanWrite it
					// neither reads a chunk nor emits warnings for rejected writes.
					String zone = region == null ? "-" : Integer.toString(flag(region.isWithinWriteZone(requested)));
					append("W " + position(requested) + " " + material(write) + " " + flag(accepted) + " " + addressedChunk + " " + zone);
				} else valid = false;
			} catch (RuntimeException | LinkageError badTrace) {
				valid = false;
			}
			return result;
		}

		Object random(RandomSource target, Method method, Object[] args) throws Throwable {
			Object result = invoke(target, method, args);
			if (!valid) return result;
			if (method.getName().equals("nextDouble") && method.getParameterCount() == 0 && result instanceof Double d) {
				append("D " + Long.toHexString(Double.doubleToRawLongBits(d)));
			} else if (method.getName().equals("nextInt") && method.getParameterCount() == 1
					&& args[0] instanceof Integer bound && result instanceof Integer value) {
				append("I " + bound + " " + value);
			} else valid = false;
			return result;
		}
	}

	private static Output open() {
		try {
			String path = System.getProperty("rustgen.deltaShadow");
			if (path == null || path.isEmpty()) return null;
			String[] fields = System.getProperty("rustgen.deltaShadowChunks", "").split(",", -1);
			if (fields.length != 4) throw new IllegalArgumentException("expected four chunk bounds");
			int x0 = Integer.parseInt(fields[0]), z0 = Integer.parseInt(fields[1]);
			int x1 = Integer.parseInt(fields[2]), z1 = Integer.parseInt(fields[3]);
			if (x0 > x1 || z0 > z1) throw new IllegalArgumentException("inverted chunk bounds");
			if (!StockFeatureScope.verified()) return null;
			Output output = new Output(new PrintWriter(Files.newBufferedWriter(Path.of(path),
				StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)), x0, z0, x1, z1);
			try {
				Runtime.getRuntime().addShutdownHook(new Thread(output::close, "rustgen-delta-shadow"));
			} catch (RuntimeException noHook) {
				output.close();
				throw noHook;
			}
			return output;
		} catch (IOException | RuntimeException unavailable) {
			Rustgen.warnOnce("Delta shadow unavailable; using unobserved Java placement");
			return null;
		}
	}

	private static final class Output {
		private static final int CASE_LIMIT = 32;
		private final PrintWriter out;
		private final int x0, z0, x1, z1;
		private int started, finished, lost;

		Output(PrintWriter out, int x0, int z0, int x1, int z1) {
			this.out = out;
			this.x0 = x0;
			this.z0 = z0;
			this.x1 = x1;
			this.z1 = z1;
			out.println("rustgen-delta-shadow-v2");
		}

		boolean includes(BlockPos origin) {
			int x = origin.getX() >> 4, z = origin.getZ() >> 4;
			return x >= x0 && x <= x1 && z >= z0 && z <= z1;
		}

		synchronized boolean reserve() {
			if (started == CASE_LIMIT) return false;
			started++;
			return true;
		}

		synchronized void lost() {
			lost++;
		}

		synchronized void finish(DeltaFeature feature, Trace trace, boolean result) {
			if (finished == 0) {
				out.print("BLOCKED");
				for (Block b : new Block[] {Blocks.BEDROCK, Blocks.NETHER_BRICKS, Blocks.NETHER_BRICK_FENCE,
						Blocks.NETHER_BRICK_STAIRS, Blocks.NETHER_WART, Blocks.CHEST, Blocks.SPAWNER}) {
					out.print(" " + BuiltInRegistries.BLOCK.getId(b));
				}
				out.println();
			}
			out.println("B " + position(trace.origin));
			out.println(trace.frame());
			out.println("P " + material(feature.rim()) + " " + material(feature.contents()));
			out.print(trace.data);
			out.println("S " + flag(result));
			finished++;
		}

		synchronized void close() {
			out.println("END " + started + " " + finished + " " + lost);
			if (out.checkError()) System.err.println("[rustgen] failed writing Delta shadow");
			out.close();
		}
	}
}
