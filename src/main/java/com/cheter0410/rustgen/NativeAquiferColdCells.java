package com.cheter0410.rustgen;

import com.cheter0410.rustgen.mixin.NoiseBasedAquiferAccess;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicLong;
import net.minecraft.world.level.levelgen.NoiseChunk;

/** Optional single inspection of the original stock aquifer's two initially empty cell arrays. */
final class NativeAquiferColdCells {
	static final boolean TRACE = Boolean.getBoolean("rustgen.aquiferColdTrace");
	static final AtomicLong REQUESTS = new AtomicLong(), COLD = new AtomicLong(), WARM = new AtomicLong();
	record Sample(int x, int y, int z, int level, int state) {}
	static final ConcurrentLinkedQueue<Sample> SAMPLES = TRACE ? new ConcurrentLinkedQueue<>() : null;

	private static final boolean ENABLED = StockFeatureScope.enabled("rustgen.aquiferColdCells")
		&& System.getenv("RUSTGEN_RECORD") == null && StockFeatureScope.verified() && supported();

	private NativeAquiferColdCells() {}

	private static boolean supported() {
		try {
			var symbols = Native.optionalSymbols();
			return symbols != null && symbols.find("wg_fill_aquifer_cold_cells_v1").isPresent();
		} catch (Exception | LinkageError unavailable) {
			return false;
		}
	}

	static boolean candidate(NoiseChunk noiseChunk, NoiseBasedAquiferAccess aquifer) {
		// NativeFill has already checked the exact NoiseBasedAquifer and the generator's stock picker.
		return ENABLED && noiseChunk.getClass() == NoiseChunk.class && noiseChunk.aquifer() == aquifer;
	}

	static boolean pristine(NoiseBasedAquiferAccess aquifer) {
		long[] locations = aquifer.wg$aquiferLocationCache();
		var statuses = aquifer.wg$aquiferCache();
		if (locations.length == 0 || locations.length != statuses.length) return false;
		for (int i = 0; i < locations.length; i++) {
			if (locations[i] != Long.MAX_VALUE || statuses[i] != null) return false;
		}
		return true;
	}
}
