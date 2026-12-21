package com.cheter0410.rustgen;

import java.util.Arrays;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.core.Holder;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Biomes;

/**
 * Dense ids for biome holders, assigned on first sight. The encoded form passed to native code carries a "kind"
 * in the top byte for the biomes {@code MaterialSystem} special-cases by key.
 */
final class BiomeIds {
	static final int KIND_ERODED_BADLANDS = 1;
	static final int KIND_FROZEN_OCEAN = 2;

	private static final ConcurrentHashMap<Holder<Biome>, Integer> IDS = new ConcurrentHashMap<>();
	private static volatile Holder<Biome>[] byId = newArray(64);
	private static volatile int[] encoded = new int[64];
	private static int next;

	private BiomeIds() {
	}

	@SuppressWarnings("unchecked")
	private static Holder<Biome>[] newArray(int n) {
		return (Holder<Biome>[]) new Holder[n];
	}

	static int id(Holder<Biome> holder) {
		Integer v = IDS.get(holder);
		return v != null ? v : assign(holder);
	}

	private static synchronized int assign(Holder<Biome> holder) {
		Integer v = IDS.get(holder);
		if (v != null) {
			return v;
		}
		int id = next++;
		if (id >= byId.length) {
			byId = Arrays.copyOf(byId, byId.length * 2);
			encoded = Arrays.copyOf(encoded, encoded.length * 2);
		}
		int kind = holder.is(Biomes.ERODED_BADLANDS) ? KIND_ERODED_BADLANDS
			: holder.is(Biomes.FROZEN_OCEAN) || holder.is(Biomes.DEEP_FROZEN_OCEAN) ? KIND_FROZEN_OCEAN : 0;
		byId[id] = holder;
		encoded[id] = id | kind << 24;
		IDS.put(holder, id);
		return id;
	}

	static int encoded(Holder<Biome> holder) {
		int id = id(holder);
		return encoded[id];
	}

	static Holder<Biome> holder(int id) {
		return byId[id];
	}
}
