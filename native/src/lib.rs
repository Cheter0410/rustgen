//! rustgen: native (Rust) replacements for hot Minecraft world generation steps, called from Java via FFM.

mod beard;
mod block_column;
pub mod blockden;
mod carver;
pub use carver::{wg_carver_source_seed_v1, wg_carver_start_v1, wg_cave_recipe_v1, wg_canyon_recipe_v1};
mod climate;
pub mod delta_plan;
mod end;
mod end_island_feature;
mod environment_scan;
mod feature_select;
mod snow_and_freeze;
mod placement_predicate;
mod placement_height_filters;
mod ice_spike;
mod blue_ice;
mod spring;
mod disk;
mod block_blob;
mod underwater_magma;
mod block_pile;
mod replace_blobs;
mod single_block_pillar;
mod stepped_columns;
mod lake_feature;
mod placement_gates;
mod placement_offset;
mod placement_in_square;
mod height_range;
mod prime_heightmaps;
mod sky_sources;
mod starlight;
mod antixray;
mod features;
pub mod fill;
pub mod manhattan_positions;
mod neighborhood;
pub mod noise;
mod noise_column;
mod ore;
mod count_every_layer;
mod placement_count;
mod placement_noise_count;
mod fixed_placement;
pub mod palette;
pub mod program;
pub mod random;
pub mod record;
pub mod router;
pub mod scratch;
mod sculk;
mod structure_placement;
pub mod surface;

use program::Program;
use surface::{BlockTable, SurfaceInput, BLOCKS};

/// Register the global block state table once: per state id, flag bits (see `surface::F_*`) and the id of
/// the owning block. Returns 0 on success, 1 if already initialised with a different size.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn wg_init_blocks(flags: *const u8, block_of: *const u32, hm_flags: *const u8, n: i32) -> i32 {
    let n = n as usize;
    // Mth.ceillog2(n)
    let global_bits = if n <= 1 { 0 } else { usize::BITS - (n - 1).leading_zeros() };
    let tab = unsafe {
        BlockTable {
            flags: std::slice::from_raw_parts(flags, n).to_vec(),
            block_of: std::slice::from_raw_parts(block_of, n).to_vec(),
            hm_flags: std::slice::from_raw_parts(hm_flags, n).to_vec(),
            global_bits,
        }
    };
    match BLOCKS.set(tab) {
        Ok(()) => 0,
        Err(_) => {
            if BLOCKS.get().map(|t| t.flags.len()) == Some(n) { 0 } else { 1 }
        }
    }
}

/// Parse a serialised material rule program. Returns null on error (message written to `err`, NUL-terminated).
#[unsafe(no_mangle)]
pub unsafe extern "C" fn wg_program_new(code: *const i32, n_code: i32, consts: *const f64, n_consts: i32, err: *mut u8, err_cap: i32) -> *mut Program {
    let code = unsafe { std::slice::from_raw_parts(code, n_code as usize) };
    let consts = if n_consts > 0 { unsafe { std::slice::from_raw_parts(consts, n_consts as usize) } } else { &[] };
    match Program::parse(code, consts) {
        Ok(p) => {
            record::note_program(&p, code, consts);
            Box::into_raw(Box::new(p))
        }
        Err(e) => {
            if !err.is_null() && err_cap > 0 {
                let b = e.as_bytes();
                let n = b.len().min(err_cap as usize - 1);
                unsafe {
                    std::ptr::copy_nonoverlapping(b.as_ptr(), err, n);
                    *err.add(n) = 0;
                }
            }
            std::ptr::null_mut()
        }
    }
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn wg_program_free(p: *mut Program) {
    if !p.is_null() {
        drop(unsafe { Box::from_raw(p) });
    }
}

/// Run the surface pass. Returns the number of block changes written to `out_changes`, or a negative error.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn wg_build_surface_v5(p: *const Program, input: *const SurfaceInput, veins: *const surface::VeinPlan, legacy: i32, noises: *const *const noise::Stack) -> i32 {
    unsafe { record::surface(&*p, &*input, veins, legacy != 0, noises) }
}

/// Same layout as v5, with an explicitly negotiated preliminary-plane callback.
/// Verification and recording callers use v5.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn wg_build_surface_v6(p: *const Program, input: *const SurfaceInput, veins: *const surface::VeinPlan, legacy: i32, noises: *const *const noise::Stack) -> i32 {
    unsafe { surface::build_with_preliminary_batch(&*p, &*input, veins, legacy != 0, noises, true) }
}

/// Optional v7: the extra pointer stays unread until the lazy upcall fills
/// the caller-owned 16×16 plane of raw f32 bits. No SurfaceInput layout change.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn wg_build_surface_v7(p: *const Program, input: *const SurfaceInput, veins: *const surface::VeinPlan, legacy: i32, noises: *const *const noise::Stack, plane: *const u32) -> i32 {
    unsafe { surface::build_with_preliminary_plane(&*p, &*input, veins, legacy != 0, noises, plane) }
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn wg_compare(input: *const SurfaceInput, expected: *const i32, report: *mut i32) -> i32 {
    unsafe { surface::compare(&*input, expected, report) }
}

#[unsafe(no_mangle)]
pub extern "C" fn wg_version() -> i32 {
    2
}

/// Field offsets of `SurfaceInput` in declaration order, followed by its size, so Java can verify its layout.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn wg_input_layout(out: *mut i32, cap: i32) -> i32 {
    use std::mem::offset_of;
    let v: &[usize] = &[offset_of!(SurfaceInput, min_y), offset_of!(SurfaceInput, height), offset_of!(SurfaceInput, chunk_min_x), offset_of!(SurfaceInput, chunk_min_z), offset_of!(SurfaceInput, sea_level), offset_of!(SurfaceInput, default_block), offset_of!(SurfaceInput, snow_block), offset_of!(SurfaceInput, packed_ice), offset_of!(SurfaceInput, update_heightmap), offset_of!(SurfaceInput, way_below_min_y), offset_of!(SurfaceInput, section_count), offset_of!(SurfaceInput, sec_bits), offset_of!(SurfaceInput, sec_pal_off), offset_of!(SurfaceInput, sec_pal_len), offset_of!(SurfaceInput, sec_data_off), offset_of!(SurfaceInput, pal_ids), offset_of!(SurfaceInput, data), offset_of!(SurfaceInput, heightmap), offset_of!(SurfaceInput, surface_depth), offset_of!(SurfaceInput, biome_zoom_seed), offset_of!(SurfaceInput, bq_x0), offset_of!(SurfaceInput, bq_y0), offset_of!(SurfaceInput, bq_z0), offset_of!(SurfaceInput, bq_nx), offset_of!(SurfaceInput, bq_ny), offset_of!(SurfaceInput, bq_nz), offset_of!(SurfaceInput, possible_biomes), offset_of!(SurfaceInput, possible_biomes_len), offset_of!(SurfaceInput, random_seeds), offset_of!(SurfaceInput, random_slot_count), offset_of!(SurfaceInput, noise_random_lo), offset_of!(SurfaceInput, noise_random_hi), offset_of!(SurfaceInput, dens_size_x), offset_of!(SurfaceInput, dens_size_y), offset_of!(SurfaceInput, dens_size_z), offset_of!(SurfaceInput, dens_min_x), offset_of!(SurfaceInput, dens_min_y), offset_of!(SurfaceInput, dens_min_z), offset_of!(SurfaceInput, dens_ptrs), offset_of!(SurfaceInput, dens_slot_count), offset_of!(SurfaceInput, clay_bands), offset_of!(SurfaceInput, clay_bands_len), offset_of!(SurfaceInput, out_changes), offset_of!(SurfaceInput, out_changes_cap), offset_of!(SurfaceInput, out_final), offset_of!(SurfaceInput, out_heightmap), offset_of!(SurfaceInput, callback), offset_of!(SurfaceInput, cb_out), offset_of!(SurfaceInput, hm_count), offset_of!(SurfaceInput, hm_types), offset_of!(SurfaceInput, hm_values), offset_of!(SurfaceInput, out_sec_kind), offset_of!(SurfaceInput, out_sec_pal_off), offset_of!(SurfaceInput, out_sec_pal_len), offset_of!(SurfaceInput, out_sec_data_off), offset_of!(SurfaceInput, out_pal), offset_of!(SurfaceInput, out_pal_cap), offset_of!(SurfaceInput, out_data), offset_of!(SurfaceInput, out_data_cap), offset_of!(SurfaceInput, out_pp), offset_of!(SurfaceInput, out_pp_cap), offset_of!(SurfaceInput, out_counts), std::mem::size_of::<SurfaceInput>()];
    let n = v.len().min(cap as usize);
    for (i, x) in v.iter().take(n).enumerate() { unsafe { *out.add(i) = *x as i32 } }
    v.len() as i32
}

/// Profiling counters as "name=value" lines into `out` (NUL-terminated); returns the length.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn wg_stats(out: *mut u8, cap: i32) -> i32 {
    let mut text = String::new();
    for (i, name) in surface::STAT_NAMES.iter().enumerate() {
        if !name.is_empty() {
            text.push_str(&format!("{}={} ", name, surface::STATS[i].load(std::sync::atomic::Ordering::Relaxed)));
        }
    }
    let n = text.len().min(cap as usize - 1);
    unsafe {
        std::ptr::copy_nonoverlapping(text.as_ptr(), out, n);
        *out.add(n) = 0;
    }
    n as i32
}

/// `NoiseBasedChunkGenerator.doFill` for one chunk (see `fill.rs`). Returns the number of block changes or an ERR_*.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn wg_fill_v2(input: *const fill::FillInput) -> i32 {
    unsafe { record::fill(&*input) }
}

/// Field offsets of `FillInput` followed by its size (for the Java-side layout check).
#[unsafe(no_mangle)]
pub unsafe extern "C" fn wg_fill_layout(out: *mut i32, cap: i32) -> i32 {
    use std::mem::offset_of;
    let v: &[usize] = &[offset_of!(fill::FillInput, min_y), offset_of!(fill::FillInput, height), offset_of!(fill::FillInput, section_count), offset_of!(fill::FillInput, chunk_min_x), offset_of!(fill::FillInput, chunk_min_z), offset_of!(fill::FillInput, sec_bits), offset_of!(fill::FillInput, sec_pal_off), offset_of!(fill::FillInput, sec_pal_len), offset_of!(fill::FillInput, sec_data_off), offset_of!(fill::FillInput, pal_ids), offset_of!(fill::FillInput, data), offset_of!(fill::FillInput, vol_min_y), offset_of!(fill::FillInput, vol_size_y), offset_of!(fill::FillInput, density), offset_of!(fill::FillInput, default_block), offset_of!(fill::FillInput, air), offset_of!(fill::FillInput, water_block), offset_of!(fill::FillInput, lava_block), offset_of!(fill::FillInput, lava_state), offset_of!(fill::FillInput, sea_level), offset_of!(fill::FillInput, default_fluid), offset_of!(fill::FillInput, aquifer), offset_of!(fill::FillInput, min_grid_x), offset_of!(fill::FillInput, min_grid_y), offset_of!(fill::FillInput, min_grid_z), offset_of!(fill::FillInput, grid_size_x), offset_of!(fill::FillInput, grid_size_y), offset_of!(fill::FillInput, grid_size_z), offset_of!(fill::FillInput, skip_sampling_above_y), offset_of!(fill::FillInput, aq_seed_lo), offset_of!(fill::FillInput, aq_seed_hi), offset_of!(fill::FillInput, hm_types), offset_of!(fill::FillInput, hm_values), offset_of!(fill::FillInput, out_sec_kind), offset_of!(fill::FillInput, out_sec_pal_off), offset_of!(fill::FillInput, out_sec_pal_len), offset_of!(fill::FillInput, out_sec_data_off), offset_of!(fill::FillInput, out_pal), offset_of!(fill::FillInput, out_pal_cap), offset_of!(fill::FillInput, out_data), offset_of!(fill::FillInput, out_data_cap), offset_of!(fill::FillInput, out_pp), offset_of!(fill::FillInput, out_pp_cap), offset_of!(fill::FillInput, out_counts), offset_of!(fill::FillInput, callback), offset_of!(fill::FillInput, cb_out), std::mem::size_of::<fill::FillInput>()];
    let n = v.len().min(cap as usize);
    for (i, x) in v.iter().take(n).enumerate() { unsafe { *out.add(i) = *x as i32 } }
    v.len() as i32
}

/// Creates a native noise stack (see `noise::new_stack` for the argument layout); never freed (one per noise).
#[unsafe(no_mangle)]
pub unsafe extern "C" fn wg_noise_new(n: i32, perms: *const u8, doubles: *const f64, amps: *const f32, kinds: *const u8) -> *mut noise::Stack {
    let stack = Box::into_raw(Box::new(unsafe { noise::new_stack(n as usize, perms, doubles, amps, kinds) }));
    if record::recording() && record::note_noise_stack(stack as u64) {
        let n = n as usize;
        unsafe {
            record::noise_stack(stack as u64, n, std::slice::from_raw_parts(perms, n * 256), std::slice::from_raw_parts(doubles, n * 5),
                std::slice::from_raw_parts(amps, n), std::slice::from_raw_parts(kinds, n));
        }
    }
    stack
}

/// `NoiseStack.addToVolume(buffer, volume, xzScale, yScale, amplitude)`; `buf` holds at least sx * sy * sz floats.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn wg_noise_add_volume(
    stack: *const noise::Stack, buf: *mut f32, sx: i32, sy: i32, sz: i32, mx: i32, my: i32, mz: i32, tx: i32, ty: i32, tz: i32,
    xz_scale: f64, y_scale: f64, amplitude: f32,
) {
    let volume = noise::Volume { size: [sx, sy, sz], min: [mx, my, mz], step: [tx, ty, tz] };
    let buf = unsafe { std::slice::from_raw_parts_mut(buf, (sx * sy * sz) as usize) };
    if record::recording() {
        let before = buf.to_vec();
        unsafe { &*stack }.add_to_volume(buf, &volume, xz_scale, y_scale, amplitude);
        record::noise_call(stack as u64, &[sx, sy, sz, mx, my, mz, tx, ty, tz], [xz_scale, y_scale], amplitude, &before, buf);
        return;
    }
    unsafe { &*stack }.add_to_volume(buf, &volume, xz_scale, y_scale, amplitude);
}

/// Fused block-level density (see `blockden`); output volume step 1, `dst` = sx * sy * sz floats.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn wg_block_density(
    code: *const i32, ncode: i32, consts: *const f32, nconsts: i32, leaves: *const blockden::Leaf, nleaves: i32,
    sx: i32, sy: i32, sz: i32, mx: i32, my: i32, mz: i32, dst: *mut f32,
) -> i32 {
    let (code, consts, leaves) = unsafe {
        (std::slice::from_raw_parts(code, ncode as usize), std::slice::from_raw_parts(consts, nconsts as usize),
            std::slice::from_raw_parts(leaves, nleaves as usize))
    };
    let dst = unsafe { std::slice::from_raw_parts_mut(dst, (sx * sy * sz) as usize) };
    blockden::eval(code, consts, leaves, &blockden::Out { size: [sx, sy, sz], min: [mx, my, mz] }, dst)
}

/// Translate a density sampler graph (see `router`). Returns null on a malformed program.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn wg_router_new(
    nodes: *const i32, n_nodes: i32, f32s: *const f32, n_f32: i32, f64s: *const f64, n_f64: i32, stacks: *const u64, n_stacks: i32,
    ints: *const i32, n_ints: i32, root: i32,
) -> *mut router::Program {
    fn sl<'a, T>(p: *const T, n: i32) -> &'a [T] {
        if n <= 0 || p.is_null() { &[] } else { unsafe { std::slice::from_raw_parts(p, n as usize) } }
    }
    match router::Program::new(sl(nodes, n_nodes * 8), sl(f32s, n_f32), sl(f64s, n_f64), sl(stacks, n_stacks), sl(ints, n_ints), root) {
        Ok(p) => Box::into_raw(Box::new(p)),
        Err(_) => std::ptr::null_mut(),
    }
}

/// Evaluate `n_roots` program nodes over one volume, sharing caches; `outs[k]` receives sx * sy * sz floats for
/// `roots[k]`. `ctx_mode` / `ctx_vals`: per context slot, 0 = fallback, 1 = constant. Returns 0 or a negative error.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn wg_router_eval(
    prog: *const router::Program, roots: *const i32, n_roots: i32, ctx_mode: *const i32, ctx_vals: *const f32, n_ctx: i32,
    sx: i32, sy: i32, sz: i32, mx: i32, my: i32, mz: i32, tx: i32, ty: i32, tz: i32, outs: *const *mut f32,
) -> i32 {
    let p = unsafe { &*prog };
    let (mode, vals) = if n_ctx > 0 {
        unsafe { (std::slice::from_raw_parts(ctx_mode, n_ctx as usize), std::slice::from_raw_parts(ctx_vals, n_ctx as usize)) }
    } else {
        (&[][..], &[][..])
    };
    let ctx = router::Ctx { mode, vals };
    let v = noise::Volume { size: [sx, sy, sz], min: [mx, my, mz], step: [tx, ty, tz] };
    let n = (sx * sy * sz) as usize;
    let mut e = router::Eval::new(p, &ctx);
    for k in 0..n_roots as usize {
        let (root, out) = unsafe { (*roots.add(k) as usize, std::slice::from_raw_parts_mut(*outs.add(k), n)) };
        if root >= p.len() {
            return -2;
        }
        e.sample(root, &v, out);
    }
    e.error
}
