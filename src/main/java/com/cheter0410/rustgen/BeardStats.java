package com.cheter0410.rustgen;

import java.util.concurrent.atomic.AtomicLong;

/** Switches and counters for the exact Beardifier fast path ({@code BeardifierMixin}). */
public final class BeardStats {
	/** -Drustgen.beard=false restores the vanilla loop. */
	public static final boolean ENABLED = Boolean.parseBoolean(System.getProperty("rustgen.beard", "true"));
	/** In verify mode every value is also computed the vanilla way and compared bitwise. */
	public static final boolean VERIFY = "verify".equals(System.getProperty("rustgen.mode"));

	static final AtomicLong CALLS = new AtomicLong(), VANILLA_TERMS = new AtomicLong(), TERMS = new AtomicLong(), MISMATCHED = new AtomicLong();

	private static final AtomicLong NATIVE = new AtomicLong();

	public static void recordNative(long vanillaTerms, long terms) {
		NATIVE.incrementAndGet();
		record(vanillaTerms, terms);
	}

	private BeardStats() {
	}

	public static void record(long vanillaTerms, long terms) {
		CALLS.incrementAndGet();
		VANILLA_TERMS.addAndGet(vanillaTerms);
		TERMS.addAndGet(terms);
	}

	public static void mismatch(int x, int y, int z, float mine, float java) {
		if (MISMATCHED.incrementAndGet() <= 5) {
			Rustgen.LOGGER.warn("[rustgen] beard MISMATCH at {} {} {}: fast {} vanilla {}", x, y, z, mine, java);
		}
	}

	static String report() {
		return String.format("beard: %s, %d volumes (%d native), %d of %d vanilla terms evaluated (%.1f%%)%s", ENABLED ? "fast" : "vanilla", CALLS.get(), NATIVE.get(), TERMS.get(),
			VANILLA_TERMS.get(), 100.0 * TERMS.get() / Math.max(1, VANILLA_TERMS.get()), VERIFY ? ", " + MISMATCHED.get() + " mismatched" : "");
	}
}
