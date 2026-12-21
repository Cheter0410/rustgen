package com.cheter0410.rustgen;

import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.invoke.MethodHandle;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_DOUBLE;
import static java.lang.foreign.ValueLayout.JAVA_FLOAT;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;

/** Experimental ordered carver plans; a negative result always means use Java. */
public final class NativeCarver {
	public static final int RUN_BYTES = 4 * Integer.BYTES;
	private static final int FALLBACK = -1;
	private static final FunctionDescriptor ELLIPSOID = FunctionDescriptor.of(JAVA_INT,
		JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT,
		JAVA_DOUBLE, JAVA_DOUBLE, JAVA_DOUBLE, JAVA_DOUBLE, JAVA_DOUBLE, JAVA_DOUBLE,
		JAVA_INT, ADDRESS, JAVA_INT, ADDRESS, JAVA_INT);
	private static final FunctionDescriptor CAVE_TUNNEL = FunctionDescriptor.of(JAVA_INT,
		JAVA_LONG, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT,
		JAVA_DOUBLE, JAVA_DOUBLE, JAVA_DOUBLE, JAVA_DOUBLE, JAVA_DOUBLE,
		JAVA_FLOAT, JAVA_FLOAT, JAVA_FLOAT, JAVA_INT, JAVA_INT, JAVA_DOUBLE, JAVA_DOUBLE,
		ADDRESS, JAVA_INT, ADDRESS, JAVA_INT);
	private static final FunctionDescriptor CANYON_TUNNEL = FunctionDescriptor.of(JAVA_INT,
		JAVA_LONG, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT,
		JAVA_DOUBLE, JAVA_DOUBLE, JAVA_DOUBLE, JAVA_FLOAT, JAVA_FLOAT, JAVA_FLOAT,
		JAVA_INT, JAVA_INT, JAVA_DOUBLE, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT,
		JAVA_FLOAT, JAVA_FLOAT, JAVA_FLOAT, JAVA_FLOAT, ADDRESS, JAVA_INT, ADDRESS, JAVA_INT);
	private static final int SINE_ENTRIES = 65_536;
	public record Bounds(int minX, int minZ, int middleX, int middleZ, int minY, int maxY) { }

	private final MethodHandle plan;
	private final MethodHandle caveTunnel;
	private final MethodHandle canyonTunnel;

	private NativeCarver(MethodHandle plan, MethodHandle caveTunnel, MethodHandle canyonTunnel) {
		this.plan = plan;
		this.caveTunnel = caveTunnel;
		this.canyonTunnel = canyonTunnel;
	}

	/** An older native library may omit this optional symbol. */
	public static NativeCarver bind(SymbolLookup library) {
		MethodHandle plan = optional(library, "wg_carve_ellipsoid_v1", ELLIPSOID);
		return plan == null ? null : new NativeCarver(plan,
			optional(library, "wg_cave_tunnel_v1", CAVE_TUNNEL),
			optional(library, "wg_canyon_tunnel_v1", CANYON_TUNNEL));
	}

	private static MethodHandle optional(SymbolLookup library, String name, FunctionDescriptor layout) {
		return library.find(name).map(address -> Linker.nativeLinker().downcallHandle(address, layout)).orElse(null);
	}

	public boolean hasCaveTunnel() { return caveTunnel != null; }
	public boolean hasCanyonTunnel() { return canyonTunnel != null; }

	public int cave(int minX, int minZ, int middleX, int middleZ, int minY, int maxY,
			double x, double y, double z, double horizontalRadius, double verticalRadius,
			double floor, MemorySegment output) {
		return invoke(0, minX, minZ, middleX, middleZ, minY, maxY, x, y, z,
			horizontalRadius, verticalRadius, floor, 0, MemorySegment.NULL, output);
	}

	public int canyon(int minX, int minZ, int middleX, int middleZ, int minY, int maxY,
			double x, double y, double z, double horizontalRadius, double verticalRadius,
			int minGenY, MemorySegment widthFactors, MemorySegment output) {
		return invoke(1, minX, minZ, middleX, middleZ, minY, maxY, x, y, z,
			horizontalRadius, verticalRadius, 0.0, minGenY, widthFactors, output);
	}

	/** The sine segment is the exact read-only Minecraft Mth table. Apply no runs on failure. */
	public int caveTunnel(long seed, Bounds b, double x, double y, double z, double horizontalMultiplier,
			double verticalMultiplier, float thickness, float yaw, float pitch, int step, int distance,
			double yScale, double floor, MemorySegment sine, MemorySegment output) {
		if (caveTunnel == null || !validTunnelBuffers(sine, output)) return FALLBACK;
		try {
			return (int) caveTunnel.invokeExact(seed, b.minX, b.minZ, b.middleX, b.middleZ, b.minY, b.maxY,
				x, y, z, horizontalMultiplier, verticalMultiplier, thickness, yaw, pitch, step, distance,
				yScale, floor, sine, SINE_ENTRIES, output, outputInts(output));
		} catch (Throwable failure) {
			return FALLBACK;
		}
	}

	/** Only `0 = ConstantFloat` and `1 = UniformFloat` are supported. */
	public int canyonTunnel(long seed, Bounds b, double x, double y, double z, float thickness, float yaw,
			float pitch, int step, int distance, double yScale, int minGenY, int depth, int smoothness,
			int provider, float horizontalMin, float horizontalMax, float verticalDefault, float verticalCenter,
			MemorySegment sine, MemorySegment output) {
		if (canyonTunnel == null || !validTunnelBuffers(sine, output)) return FALLBACK;
		try {
			return (int) canyonTunnel.invokeExact(seed, b.minX, b.minZ, b.middleX, b.middleZ, b.minY, b.maxY,
				x, y, z, thickness, yaw, pitch, step, distance, yScale, minGenY, depth, smoothness, provider,
				horizontalMin, horizontalMax, verticalDefault, verticalCenter, sine, SINE_ENTRIES, output, outputInts(output));
		} catch (Throwable failure) {
			return FALLBACK;
		}
	}

	private static int outputInts(MemorySegment output) {
		return (int) (output.byteSize() / Integer.BYTES);
	}

	private static boolean validOutput(MemorySegment output) {
		return output.isNative() && !output.isReadOnly() && output.byteSize() % RUN_BYTES == 0
			&& output.byteSize() <= (long) 256 * 4096 * RUN_BYTES && (output.address() & 3L) == 0L;
	}

	private static boolean disjoint(MemorySegment a, MemorySegment b) {
		return Long.compareUnsigned(a.address() - b.address(), b.byteSize()) >= 0
			&& Long.compareUnsigned(b.address() - a.address(), a.byteSize()) >= 0;
	}

	private static boolean validTunnelBuffers(MemorySegment sine, MemorySegment output) {
		return validOutput(output) && sine.isNative() && (sine.address() & 3L) == 0L
			&& sine.byteSize() == (long) SINE_ENTRIES * Float.BYTES && disjoint(sine, output);
	}

	private int invoke(int kind, int minX, int minZ, int middleX, int middleZ, int minY, int maxY,
			double x, double y, double z, double horizontalRadius, double verticalRadius,
			double floor, int minGenY, MemorySegment widths, MemorySegment output) {
		long widthBytes = widths.byteSize();
		if (!validOutput(output)) return FALLBACK;
		if (kind == 1 && (!widths.isNative() || widthBytes == 0 || widthBytes % Float.BYTES != 0
				|| widthBytes > 4096L * Float.BYTES || (widths.address() & 3L) != 0L
				|| !disjoint(widths, output))) return FALLBACK;
		try {
			return (int) plan.invokeExact(kind, minX, minZ, middleX, middleZ, minY, maxY,
				x, y, z, horizontalRadius, verticalRadius, floor, minGenY,
				widths, (int) (widthBytes / Float.BYTES), output, outputInts(output));
		} catch (Throwable failure) {
			return FALLBACK;
		}
	}
}
