package com.cheter0410.rustgen;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

/**
 * Field offsets of the native {@code SurfaceInput} struct (repr(C), natural alignment). The order must match
 * native/src/surface.rs exactly; {@link Native} verifies it against the offsets the library reports.
 */
final class SurfaceInput {
	// type: 'i' = i32, 'l' = i64, 'p' = pointer
	private static final String[][] FIELDS = {
		{"min_y", "i"}, {"height", "i"}, {"chunk_min_x", "i"}, {"chunk_min_z", "i"}, {"sea_level", "i"},
		{"default_block", "i"}, {"snow_block", "i"}, {"packed_ice", "i"}, {"update_heightmap", "i"},
		{"way_below_min_y", "i"}, {"section_count", "i"},
		{"sec_bits", "p"}, {"sec_pal_off", "p"}, {"sec_pal_len", "p"}, {"sec_data_off", "p"}, {"pal_ids", "p"},
		{"data", "p"}, {"heightmap", "p"}, {"surface_depth", "p"},
		{"biome_zoom_seed", "l"},
		{"bq_x0", "i"}, {"bq_y0", "i"}, {"bq_z0", "i"}, {"bq_nx", "i"}, {"bq_ny", "i"}, {"bq_nz", "i"},
		{"possible_biomes", "p"}, {"possible_biomes_len", "i"},
		{"random_seeds", "p"}, {"random_slot_count", "i"},
		{"noise_random_lo", "l"}, {"noise_random_hi", "l"},
		{"dens_size_x", "i"}, {"dens_size_y", "i"}, {"dens_size_z", "i"}, {"dens_min_x", "i"}, {"dens_min_y", "i"},
		{"dens_min_z", "i"},
		{"dens_ptrs", "p"}, {"dens_slot_count", "i"},
		{"clay_bands", "p"}, {"clay_bands_len", "i"},
		{"out_changes", "p"}, {"out_changes_cap", "i"},
		{"out_final", "p"}, {"out_heightmap", "p"},
		{"callback", "p"}, {"cb_out", "p"},
		{"hm_count", "i"}, {"hm_types", "p"}, {"hm_values", "p"},
		{"out_sec_kind", "p"}, {"out_sec_pal_off", "p"}, {"out_sec_pal_len", "p"}, {"out_sec_data_off", "p"},
		{"out_pal", "p"}, {"out_pal_cap", "i"}, {"out_data", "p"}, {"out_data_cap", "i"},
		{"out_pp", "p"}, {"out_pp_cap", "i"}, {"out_counts", "p"},
	};

	private static final int[] OFFSETS = new int[FIELDS.length];
	static final int SIZE;

	static {
		int off = 0;
		for (int i = 0; i < FIELDS.length; i++) {
			int size = FIELDS[i][1].equals("i") ? 4 : 8;
			off = (off + size - 1) / size * size;
			OFFSETS[i] = off;
			off += size;
		}
		SIZE = (off + 7) / 8 * 8;
	}

	static final long MIN_Y = off("min_y");
	static final long HEIGHT = off("height");
	static final long CHUNK_MIN_X = off("chunk_min_x");
	static final long CHUNK_MIN_Z = off("chunk_min_z");
	static final long SEA_LEVEL = off("sea_level");
	static final long DEFAULT_BLOCK = off("default_block");
	static final long SNOW_BLOCK = off("snow_block");
	static final long PACKED_ICE = off("packed_ice");
	static final long UPDATE_HEIGHTMAP = off("update_heightmap");
	static final long WAY_BELOW_MIN_Y = off("way_below_min_y");
	static final long SECTION_COUNT = off("section_count");
	static final long SEC_BITS = off("sec_bits");
	static final long SEC_PAL_OFF = off("sec_pal_off");
	static final long SEC_PAL_LEN = off("sec_pal_len");
	static final long SEC_DATA_OFF = off("sec_data_off");
	static final long PAL_IDS = off("pal_ids");
	static final long DATA = off("data");
	static final long HEIGHTMAP = off("heightmap");
	static final long SURFACE_DEPTH = off("surface_depth");
	static final long BIOME_ZOOM_SEED = off("biome_zoom_seed");
	static final long BQ_X0 = off("bq_x0");
	static final long BQ_Y0 = off("bq_y0");
	static final long BQ_Z0 = off("bq_z0");
	static final long BQ_NX = off("bq_nx");
	static final long BQ_NY = off("bq_ny");
	static final long BQ_NZ = off("bq_nz");
	static final long POSSIBLE_BIOMES = off("possible_biomes");
	static final long POSSIBLE_BIOMES_LEN = off("possible_biomes_len");
	static final long RANDOM_SEEDS = off("random_seeds");
	static final long RANDOM_SLOT_COUNT = off("random_slot_count");
	static final long NOISE_RANDOM_LO = off("noise_random_lo");
	static final long NOISE_RANDOM_HI = off("noise_random_hi");
	static final long DENS_SIZE_X = off("dens_size_x");
	static final long DENS_SIZE_Y = off("dens_size_y");
	static final long DENS_SIZE_Z = off("dens_size_z");
	static final long DENS_MIN_X = off("dens_min_x");
	static final long DENS_MIN_Y = off("dens_min_y");
	static final long DENS_MIN_Z = off("dens_min_z");
	static final long DENS_PTRS = off("dens_ptrs");
	static final long DENS_SLOT_COUNT = off("dens_slot_count");
	static final long CLAY_BANDS = off("clay_bands");
	static final long CLAY_BANDS_LEN = off("clay_bands_len");
	static final long OUT_CHANGES = off("out_changes");
	static final long OUT_CHANGES_CAP = off("out_changes_cap");
	static final long OUT_FINAL = off("out_final");
	static final long OUT_HEIGHTMAP = off("out_heightmap");
	static final long CALLBACK = off("callback");
	static final long CB_OUT = off("cb_out");
	static final long HM_COUNT = off("hm_count");
	static final long HM_TYPES = off("hm_types");
	static final long HM_VALUES = off("hm_values");
	static final long OUT_SEC_KIND = off("out_sec_kind");
	static final long OUT_SEC_PAL_OFF = off("out_sec_pal_off");
	static final long OUT_SEC_PAL_LEN = off("out_sec_pal_len");
	static final long OUT_SEC_DATA_OFF = off("out_sec_data_off");
	static final long OUT_PAL = off("out_pal");
	static final long OUT_PAL_CAP = off("out_pal_cap");
	static final long OUT_DATA = off("out_data");
	static final long OUT_DATA_CAP = off("out_data_cap");
	static final long OUT_PP = off("out_pp");
	static final long OUT_PP_CAP = off("out_pp_cap");
	static final long OUT_COUNTS = off("out_counts");

	private SurfaceInput() {
	}

	private static long off(String name) {
		for (int i = 0; i < FIELDS.length; i++) {
			if (FIELDS[i][0].equals(name)) {
				return OFFSETS[i];
			}
		}
		throw new IllegalArgumentException(name);
	}

	static int[] offsets() {
		return OFFSETS.clone();
	}

	static String name(int i) {
		return FIELDS[i][0];
	}

	static void i(MemorySegment s, long off, int v) {
		s.set(ValueLayout.JAVA_INT, off, v);
	}

	static void l(MemorySegment s, long off, long v) {
		s.set(ValueLayout.JAVA_LONG, off, v);
	}

	static void p(MemorySegment s, long off, MemorySegment v) {
		s.set(ValueLayout.ADDRESS, off, v);
	}
}
