package com.cheter0410.rustgen;

/**
 * Field offsets of the native {@code FillInput} struct (repr(C), natural alignment), generated from native/src/fill.rs.
 * {@link Native} verifies them against the offsets the library reports.
 */
final class FillInput {
	// type: 'i' = i32, 'l' = i64, 'p' = pointer
	static final String[][] FIELDS = {
		{"min_y", "i"}, {"height", "i"}, {"section_count", "i"}, {"chunk_min_x", "i"}, {"chunk_min_z", "i"},
		{"sec_bits", "p"}, {"sec_pal_off", "p"}, {"sec_pal_len", "p"}, {"sec_data_off", "p"}, {"pal_ids", "p"},
		{"data", "p"}, {"vol_min_y", "i"}, {"vol_size_y", "i"}, {"density", "p"}, {"default_block", "i"},
		{"air", "i"}, {"water_block", "i"}, {"lava_block", "i"}, {"lava_state", "i"}, {"sea_level", "i"},
		{"default_fluid", "i"}, {"aquifer", "i"}, {"min_grid_x", "i"}, {"min_grid_y", "i"}, {"min_grid_z", "i"},
		{"grid_size_x", "i"}, {"grid_size_y", "i"}, {"grid_size_z", "i"}, {"skip_sampling_above_y", "i"}, {"aq_seed_lo", "l"},
		{"aq_seed_hi", "l"}, {"hm_types", "p"}, {"hm_values", "p"}, {"out_sec_kind", "p"}, {"out_sec_pal_off", "p"},
		{"out_sec_pal_len", "p"}, {"out_sec_data_off", "p"}, {"out_pal", "p"}, {"out_pal_cap", "i"}, {"out_data", "p"},
		{"out_data_cap", "i"}, {"out_pp", "p"}, {"out_pp_cap", "i"}, {"out_counts", "p"}, {"callback", "p"},
		{"cb_out", "p"},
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
	static final long SECTION_COUNT = off("section_count");
	static final long CHUNK_MIN_X = off("chunk_min_x");
	static final long CHUNK_MIN_Z = off("chunk_min_z");
	static final long SEC_BITS = off("sec_bits");
	static final long SEC_PAL_OFF = off("sec_pal_off");
	static final long SEC_PAL_LEN = off("sec_pal_len");
	static final long SEC_DATA_OFF = off("sec_data_off");
	static final long PAL_IDS = off("pal_ids");
	static final long DATA = off("data");
	static final long VOL_MIN_Y = off("vol_min_y");
	static final long VOL_SIZE_Y = off("vol_size_y");
	static final long DENSITY = off("density");
	static final long DEFAULT_BLOCK = off("default_block");
	static final long AIR = off("air");
	static final long WATER_BLOCK = off("water_block");
	static final long LAVA_BLOCK = off("lava_block");
	static final long LAVA_STATE = off("lava_state");
	static final long SEA_LEVEL = off("sea_level");
	static final long DEFAULT_FLUID = off("default_fluid");
	static final long AQUIFER = off("aquifer");
	static final long MIN_GRID_X = off("min_grid_x");
	static final long MIN_GRID_Y = off("min_grid_y");
	static final long MIN_GRID_Z = off("min_grid_z");
	static final long GRID_SIZE_X = off("grid_size_x");
	static final long GRID_SIZE_Y = off("grid_size_y");
	static final long GRID_SIZE_Z = off("grid_size_z");
	static final long SKIP_SAMPLING_ABOVE_Y = off("skip_sampling_above_y");
	static final long AQ_SEED_LO = off("aq_seed_lo");
	static final long AQ_SEED_HI = off("aq_seed_hi");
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
	static final long CALLBACK = off("callback");
	static final long CB_OUT = off("cb_out");

	private FillInput() {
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
}
