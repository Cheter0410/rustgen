package com.cheter0410.rustgen;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import net.fabricmc.api.ModInitializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class Rustgen implements ModInitializer {
	public static final Logger LOGGER = LoggerFactory.getLogger("rustgen");
	private static final Set<String> WARNED = ConcurrentHashMap.newKeySet();
	private static final AtomicLong LAST_REPORT = new AtomicLong();
	private static final long REPORT_EVERY = Long.getLong("rustgen.reportEvery", 50000);

	@Override
	public void onInitialize() {
		if ("off".equalsIgnoreCase(System.getProperty("rustgen.mode", "native"))) {
			LOGGER.info("[rustgen] turned off with -Drustgen.mode=off, no vanilla code is changed");
			return;
		}
		if (Native.AVAILABLE) {
			LOGGER.info("[rustgen] native library loaded ({}), surface mode = {}, profile = {}, checked stock defaults = {}",
			    Native.platform(), NativeSurface.MODE, System.getProperty("rustgen.profile", "base"), StockFeatureScope.defaultsActive());
		} else {
			LOGGER.warn("[rustgen] native library not available on {} ({}). World generation runs unchanged in vanilla Java code.",
			    Native.platform(), Native.ERROR);
		}
	}

	/** Chunks whose terrain was filled by the native library so far. */
	public static long nativeChunks() {
		return NativeFill.NATIVE_CHUNKS.get() + NativeFill.VERIFIED_CHUNKS.get();
	}

	static void warnOnce(String message) {
		if (WARNED.size() < 100 && WARNED.add(message)) {
			LOGGER.warn("[rustgen] {}", message);
		}
	}

	static void maybeReport() {
		long done = Math.max(NativeSurface.NATIVE_CHUNKS.get() + NativeSurface.VERIFIED_CHUNKS.get(), NativeFill.NATIVE_CHUNKS.get() + NativeFill.VERIFIED_CHUNKS.get());
		long last = LAST_REPORT.get();
		if (done - last >= REPORT_EVERY && LAST_REPORT.compareAndSet(last, done)) {
			report();
		}
	}

	public static void report() {
		LOGGER.info("[rustgen] " + NativeNoise.report());
		LOGGER.info("[rustgen] " + BlockDensity.report());
		LOGGER.info("[rustgen] {} | {} direct ore slabs", NativeRouter.report(), NativeSurface.NATIVE_SLABS.get());
		if (ClimateIndex.VERIFY) {
			LOGGER.info("[rustgen] climate: {} verified, {} mismatched", ClimateIndex.VERIFIED.sum(), ClimateIndex.MISMATCHED.sum());
		}
		LOGGER.info("[rustgen] " + BeardStats.report());
		if (NativeStarlight.ON) LOGGER.info("[rustgen] " + NativeStarlight.report());
		if (AntiXrayLean.ON) LOGGER.info("[rustgen] " + AntiXrayLean.report());
		long delta = NativeDeltaFeature.completedPlacements();
		if (delta != 0) LOGGER.info("[rustgen] Nether Delta: {} native completions", delta);
		long selectors = NativeFeatureSelect.calls();
		if (selectors != 0) LOGGER.info("[rustgen] feature selectors: {} native decisions", selectors);
		long columns = NativeBlockColumn.calls();
		if (columns != 0) LOGGER.info("[rustgen] block columns: {} native completions", columns);
		long scans = NativeEnvironmentScan.scans();
		if (scans != 0) LOGGER.info("[rustgen] environment scans: {} native completions", scans);
		if (NativeSurface.MODE == NativeSurface.Mode.VERIFY) {
			LOGGER.info("[rustgen] ore positions: {} verified, {} mismatched", OreFast.VERIFIED.sum(), OreFast.MISMATCHED.sum());
			LOGGER.info("[rustgen] palette reads checked {}, sculk spreads {}", PaletteRun.CHECKED.sum(), SculkPlan.CALLS.sum());
			LOGGER.info("[rustgen] sculk neighborhoods checked {}", SculkNeighborhood.CHECKS.sum());
			LOGGER.info("[rustgen] sculk simulation: {} patches, {} checked steps", SculkSimulation.PATCHES.sum(), SculkSimulation.STEPS.sum());
		}
		{
			long fn = NativeFill.NATIVE_CHUNKS.get(), fv = NativeFill.VERIFIED_CHUNKS.get();
			long fc = Math.max(1, fn + fv);
			LOGGER.info("[rustgen] fill: {} native, {} verified, {} mismatched, {} fallback, {} nested | native {} us/chunk{}", fn, fv,
				NativeFill.MISMATCHED_CHUNKS.get(), NativeFill.FALLBACK_CHUNKS.get(), NativeFill.NESTED.get(),
				String.format("%.0f", NativeFill.NATIVE_NANOS.get() / 1000.0 / fc),
				fv > 0 ? String.format(" vs java %.0f us/chunk", NativeFill.JAVA_NANOS.get() / 1000.0 / fv) : "");
			LOGGER.info("[rustgen] fill phases:" + NativeFill.phaseReport(fc));
		}
		long nativeChunks = NativeSurface.NATIVE_CHUNKS.get();
		long verified = NativeSurface.VERIFIED_CHUNKS.get();
		long n = Math.max(1, nativeChunks + verified);
		double nativeUs = NativeSurface.NATIVE_NANOS.get() / 1000.0 / n;
		if (NativeSurface.MODE == NativeSurface.Mode.VERIFY) {
			double javaUs = NativeSurface.JAVA_NANOS.get() / 1000.0 / Math.max(1, verified);
			LOGGER.info("[rustgen] verify: {} chunks, {} mismatched, {} fallback, {} nested | native {} us/chunk vs java {} us/chunk ({}x), {} changes/chunk, slabs {}/{} skipped",
				verified, NativeSurface.MISMATCHED_CHUNKS.get(), NativeSurface.FALLBACK_CHUNKS.get(), NativeSurface.NESTED.get(), String.format("%.0f", nativeUs),
				String.format("%.0f", javaUs), String.format("%.2f", javaUs / nativeUs), NativeSurface.CHANGES.get() / n,
				NativeSurface.SLABS_SKIPPED.get(), NativeSurface.SLABS_SAMPLED.get() + NativeSurface.SLABS_SKIPPED.get());
		} else {
			if (NativeSurface.TIMING) {
				StringBuilder sb = new StringBuilder("[rustgen] timing per chunk:");
				for (int k = 0; k < 32; k++) {
					long c = NativeSurface.T_COUNT.get(k);
					if (c > 0) {
						sb.append(String.format(" %s=%.0fus(%.1f calls)", NativeSurface.T_NAMES[k], NativeSurface.T_NANOS.get(k) / 1000.0 / n, (double) c / n));
					}
				}
				LOGGER.info(sb.toString());
				LOGGER.info("[rustgen] native stats: " + Native.stats());
			}
			LOGGER.info("[rustgen] native: {} chunks, {} fallback | {} us/chunk incl. export+apply, {} changes/chunk, density slabs {} sampled / {} skipped",
				nativeChunks, NativeSurface.FALLBACK_CHUNKS.get(), String.format("%.0f", nativeUs), NativeSurface.CHANGES.get() / n,
				NativeSurface.SLABS_SAMPLED.get(), NativeSurface.SLABS_SKIPPED.get());
		}
	}
}
