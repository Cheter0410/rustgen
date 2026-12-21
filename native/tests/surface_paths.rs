//! Exercise the Java-facing surface entry point with a single uniform section.
use std::cell::RefCell;
use std::ptr::{null, null_mut};
use rustgen::{program::*, surface::*, wg_build_surface_v5, wg_init_blocks};

const AIR: i32 = 0;
const STONE: i32 = 1;
const PLANT: i32 = 2; // Non-air but transparent to the second heightmap.
const X: i32 = -16;
const Z: i32 = 32;

type Call = [i32; 5];
thread_local! {
    static CALLS: RefCell<Vec<Call>> = const { RefCell::new(Vec::new()) };
}

extern "C" fn callback(op: i32, a: i32, b: i32, c: i32, d: i32) -> f64 {
    match op {
        OP_NOISE_BIOME => return 7.,
        OP_MIN_SURFACE_LEVEL => return 0.,
        _ => CALLS.with_borrow_mut(|calls| calls.push([op, a, b, c, d])),
    }
    match op {
        OP_NOISE_2D => ((b + c) & 1) as f64,
        OP_NOISE_3D => ((b + c + d) & 1) as f64,
        OP_DENSITY if a == 0 && (c == 2 || c == 13) => 1.,
        // The middle eight layers already contain the slab's reference density, zero.
        _ => 0.,
    }
}

fn check(
    code: &[i32],
    initial: i32,
    direct: bool,
    update: bool,
    expected: impl Fn(i32, i32, i32) -> i32,
) -> Vec<Call> {
    let flags = [F_AIR | F_AIR_BLOCK, 0, 0];
    let ids = [0, 1, 2];
    let hm_flags = [0, 3, 1];
    // All tests in this binary install the same immutable table.
    assert_eq!(
        unsafe { wg_init_blocks(flags.as_ptr(), ids.as_ptr(), hm_flags.as_ptr(), 3) },
        0
    );
    let program = Program::parse(code, &[1., 1.]).unwrap();
    let mut changes = vec![-1; 8192];
    let mut states = vec![-1; 4096];
    let mut heights = [-1; 256];
    let mut generic = [16; 512];
    if initial == PLANT {
        generic[256..].fill(0);
    }
    let mut counts = [-1; 8];
    let (mut kind, mut pal_off, mut pal_len, mut data_off) = (-1, -1, -1, -1);
    let mut palette = [-1; 256];
    let mut words = [0; 256];
    let heightmap = [16; 256];
    let surface_depth = [3; 256];
    let seeds = [13, 17];
    let callback_out = [0.; 4];
    let types = [0, 1];
    let slab = [0f32; 256 * 8];
    let densities = [slab.as_ptr(), null(), null()];
    let noises = [null(), null()];
    assert!(program.noise_slots <= 1 && program.density_slots <= 3 && program.random_slots <= 1);
    let input = SurfaceInput {
        min_y: 0,
        height: 16,
        chunk_min_x: X,
        chunk_min_z: Z,
        sea_level: 8,
        default_block: STONE,
        snow_block: STONE,
        packed_ice: STONE,
        update_heightmap: update.into(),
        way_below_min_y: -64,
        section_count: 1,
        sec_bits: &0,
        sec_pal_off: &0,
        sec_pal_len: &1,
        sec_data_off: &0,
        pal_ids: &initial,
        data: &0,
        heightmap: heightmap.as_ptr(),
        surface_depth: surface_depth.as_ptr(),
        biome_zoom_seed: 7,
        bq_x0: (X - 2) >> 2,
        bq_y0: -1,
        bq_z0: (Z - 2) >> 2,
        bq_nx: 6,
        bq_ny: 6,
        bq_nz: 6,
        possible_biomes: null(),
        possible_biomes_len: -1,
        random_seeds: seeds.as_ptr(),
        random_slot_count: program.random_slots as i32,
        noise_random_lo: 0,
        noise_random_hi: 0,
        dens_size_x: 16,
        dens_size_y: 8,
        dens_size_z: 16,
        dens_min_x: X,
        dens_min_y: 4,
        dens_min_z: Z,
        dens_ptrs: densities.as_ptr(),
        dens_slot_count: program.density_slots as i32,
        clay_bands: &STONE,
        clay_bands_len: 1,
        out_changes: changes.as_mut_ptr(),
        out_changes_cap: changes.len() as i32,
        out_final: states.as_mut_ptr(),
        out_heightmap: heights.as_mut_ptr(),
        callback,
        cb_out: callback_out.as_ptr(),
        hm_count: if direct { 2 } else { 0 },
        hm_types: types.as_ptr(),
        hm_values: generic.as_mut_ptr(),
        out_sec_kind: if direct { &mut kind } else { null_mut() },
        out_sec_pal_off: &mut pal_off,
        out_sec_pal_len: &mut pal_len,
        out_sec_data_off: &mut data_off,
        out_pal: palette.as_mut_ptr(),
        out_pal_cap: palette.len() as i32,
        out_data: words.as_mut_ptr(),
        out_data_cap: words.len() as i32,
        out_pp: null_mut(),
        out_pp_cap: 0,
        out_counts: counts.as_mut_ptr(),
    };
    CALLS.with_borrow_mut(Vec::clear);
    // Buffers live through this synchronous call. The palette has one state;
    // a single replacement state needs at most 256 four-bit words.
    let count = unsafe { wg_build_surface_v5(&program, &input, null(), 0, noises.as_ptr()) };
    if direct {
        assert_eq!((kind, pal_off, pal_len, data_off), ((4 << 16) | 1, 0, 2, 0));
        assert_eq!(palette[0], initial);
    }
    let mut edits = Vec::new();
    let mut non_air = 0;
    for x in 0..16 {
        for z in 0..16 {
            let col = (x + 16 * z) as usize;
            let mut first = [0; 2];
            for y in (0..16).rev() {
                let state = expected(X + x, y, Z + z);
                assert_eq!(states[col * 16 + y as usize], state);
                if state != initial {
                    edits.extend([col as i32 | (y << 8), state]);
                }
                if direct {
                    let index = (words[(y * 16 + z) as usize] >> (x * 4)) & 15;
                    assert_eq!(palette[index as usize], state);
                    if state == STONE {
                        first[1] = first[1].max(y + 1);
                    }
                }
                if state != AIR {
                    non_air += 1;
                    first[0] = first[0].max(y + 1);
                }
            }
            assert_eq!(heights[col], if update { first[0] } else { 16 });
            if direct {
                assert_eq!([generic[col], generic[256 + col]], first);
            }
        }
    }
    assert_eq!(count, (edits.len() / 2) as i32);
    assert_eq!(changes[..edits.len()], edits);
    assert!(changes[edits.len()..].iter().all(|&x| x == -1));
    assert_eq!(&counts[..4], &[0; 4]);
    if direct {
        assert_eq!(&counts[4..], &[non_air, 0, 0, 0]);
    } else {
        assert_eq!((kind, pal_off, pal_len, data_off), (-1, -1, -1, -1));
        assert_eq!(&counts[4..], &[-1; 4]);
    }
    CALLS.with_borrow_mut(std::mem::take)
}

#[test]
fn unknown_biomes_are_not_an_empty_biome_set() {
    let rule = [R_CONDITION, C_BIOME, 1, 7, R_BLOCK, AIR];
    // A status that does not maintain WORLD_SURFACE_WG still emits all edits.
    assert!(check(&rule, STONE, false, false, |_, _, _| AIR).is_empty());
    // The second map starts below all plants and must stay there when they go.
    assert!(check(&rule, PLANT, true, true, |_, _, _| AIR).is_empty());
    let other = [R_CONDITION, C_BIOME, 1, 8, R_BLOCK, AIR];
    assert!(check(&other, STONE, false, true, |_, _, _| STONE).is_empty());
}

#[test]
fn unavailable_noise_stack_uses_the_right_cache_key() {
    for is_3d in [false, true] {
        let rule = [R_CONDITION, C_NOISE, 0, is_3d.into(), 0, 1, R_BLOCK, PLANT];
        let calls = check(&rule, STONE, true, true, |x, y, z| {
            let sum = if is_3d { x + y + z } else { x + z };
            if sum & 1 != 0 { PLANT } else { STONE }
        });
        let mut expected = Vec::new();
        for x in X..X + 16 {
            for z in Z..Z + 16 {
                if is_3d {
                    for y in (0..16).rev() {
                        expected.push([OP_NOISE_3D, 0, x, y, z]);
                    }
                } else {
                    expected.push([OP_NOISE_2D, 0, x, z, 0]);
                }
            }
        }
        assert_eq!(calls, expected);
    }
}

#[test]
fn partial_ore_slab_falls_back_only_outside_the_buffer() {
    let rule = [R_ORE_VEIN, STONE, STONE, PLANT, 0, 0, 1, 2, 0];
    let calls = check(&rule, STONE, false, true, |_, y, _| {
        if y == 2 || y == 13 { PLANT } else { STONE }
    });
    let mut expected = Vec::new();
    for x in X..X + 16 {
        for z in Z..Z + 16 {
            for y in (0..16).rev() {
                if !(4..12).contains(&y) {
                    expected.push([OP_DENSITY, 0, x, y, z]);
                    if y == 2 || y == 13 {
                        expected.push([OP_DENSITY, 1, x, y, z]);
                    }
                } else if (x, y, z) == (X, 11, Z) {
                    expected.push([OP_DENSITY_SLAB, 0, 0, 0, 0]);
                }
            }
        }
    }
    assert_eq!(calls, expected);
}
