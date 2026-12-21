package com.cheter0410.rustgen;

/** Switches for the exact Java fast paths in the feature step. */
public final class FeatureFast {
	/** WorldGenRegion block/fluid/height reads inside the write zone. */
	public static final boolean REGION = Boolean.parseBoolean(System.getProperty("rustgen.fastRegion", "true"));
	/** OreFeature.doPlace with direct section access and cached tag tests. */
	public static final boolean ORE = Boolean.parseBoolean(System.getProperty("rustgen.fastOre", "true"));

	private FeatureFast() {
	}
}
