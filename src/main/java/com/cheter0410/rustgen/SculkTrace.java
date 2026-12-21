package com.cheter0410.rustgen;

import java.io.BufferedWriter;
import java.io.FileWriter;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.UncheckedIOException;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;

/** Debug trace of sculk cursor updates, enabled with -Drustgen.sculkTrace=file.
 * Vanilla and native patches write the same line format, so the first
 * differing line of two traces is the first diverging cursor update. */
public final class SculkTrace {
	public static final PrintWriter OUT = open();

	private static PrintWriter open() {
		String path = System.getProperty("rustgen.sculkTrace");
		if (path == null || path.isEmpty()) return null;
		try {
			PrintWriter out = new PrintWriter(new BufferedWriter(new FileWriter(path), 1 << 20));
			Runtime.getRuntime().addShutdownHook(new Thread(() -> { synchronized (out) { out.flush(); } }));
			return out;
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

	public static void patch(BlockPos origin) {
		synchronized (OUT) {
			OUT.println("P " + origin.getX() + " " + origin.getY() + " " + origin.getZ());
		}
	}

	public static void step(BlockPos pos, int charge, int decay, Set<Direction> faces) {
		synchronized (OUT) {
			OUT.println("S " + pos.getX() + " " + pos.getY() + " " + pos.getZ() + " " + charge + " " + decay + " " + faces);
		}
	}
}
