//! `NoiseBasedChunkGenerator.doFill` with `Aquifer.NoiseBasedAquifer.computeSubstance` (Minecraft 26.3), bit-exact.
//!
//! Java samples the final density over the chunk volume and hands us the buffer; we decide every block (aquifer
//! included), write the sections directly (palette replay as in `palette.rs`), update the two worldgen heightmaps
//! and collect the positions marked for post-processing. Cell status normally comes from Java. The opt-in
//! aquifer=2 path computes it here using the same picker and bound noise samples. Mode 3 also owns the
//! per-fill quart surface lookup and stock fluid selection; mode 4 additionally batches prefetched values.
//! No opt-in mode seeds Java's per-cell status or location caches. An independent optional fill entry
//! accepts four stock scalar-noise bindings; the sampler calls stay demand-driven.

use crate::random::PositionalFactory;
use crate::surface::{
    decode_sections, BlockTable, Callback, SecIn, SecOut, BLOCKS, ERR_BAD_INPUT, ERR_OVERFLOW, ERR_UNSUPPORTED, F_FLUID,
};
use std::collections::{HashMap, HashSet, hash_map::Entry};

/// Callback: aquifer status of grid cell `a` whose location is (b, c, d). Writes fluid level / state id to cb_out[0..2].
pub const OP_AQ_STATUS: i32 = 12;
/// Callback: barrier noise at (a, b, c), returned as the float widened to double.
pub const OP_AQ_BARRIER: i32 = 13;
// Opt-in modes only: the existing 4-double callback scratch space is unchanged.
// CELL(index,x,y,z) returns 1 for a cached status, 0/2 for a fresh cell (2 requests
// a Java cross-check), or 3/4 for a freshly confirmed empty stock chunk cache
// (3/4 are native-only equivalents of 0/2 for all subsequent cells in this fill).
// cb_out[0..2] is (level, state ID) for a cached cell or mode 2; cb_out[2] is the
// DimensionType.WAY_BELOW_MIN_Y sentinel for a fresh cell.
// REFERENCE returns Vanilla's level and state ID.
pub const OP_AQ_CELL: i32 = 14;
pub const OP_AQ_SURFACE: i32 = 15; // (x, z) -> aquifer's quart-cached surface level
pub const OP_AQ_PICK: i32 = 16; // (x,y,z, verify-only=1) -> (level, state ID) in cb_out
pub const OP_AQ_EXCLUSION: i32 = 17;
pub const OP_AQ_FLOODEDNESS: i32 = 18;
pub const OP_AQ_SPREAD: i32 = 19;
pub const OP_AQ_LAVA: i32 = 20;
pub const OP_AQ_REFERENCE: i32 = 21;
/// (quart block x, quart block z, peek_only, 0) -> tag plus cb_out[0].
/// 0: raw Java f32 bits, 1: Java cached i32, 2: absent on a read-only peek (do not evaluate).
pub const OP_AQ_QUART_DATA: i32 = 22;
/// (aligned block x, quart block z, intended band size) -> presence bitmask, up to four i32s in cb_out.
pub const OP_AQ_QUART_BATCH: i32 = 23;
/// (lane, x, y, z) -> original Java sampleValue f32 bits encoded as a signed i32 in the return double.
pub const OP_AQ_SCALAR_REFERENCE: i32 = 24;
pub const ERR_AQ_MISMATCH: i32 = -41;
const NATIVE_CELL_STATUS: i32 = 2;
const NATIVE_QUART_SURFACE: i32 = 3;
const NATIVE_QUART_BATCH: i32 = 4;

/// Presence means mode 4 and its additional callback are understood; the original fill symbol/layout stay unchanged.
#[unsafe(no_mangle)]
pub extern "C" fn wg_fill_quart_batch_v1() {}

/// Presence means the optional cold-chunk replies (3/4) are understood.
#[unsafe(no_mangle)]
pub extern "C" fn wg_fill_aquifer_cold_cells_v1() {}

#[inline]
fn native_quart_surface(mode: i32) -> bool {
    matches!(mode, NATIVE_QUART_SURFACE | NATIVE_QUART_BATCH)
}

// Vanilla visits this asymmetric stencil in order and may return after any sample.
const SURFACE_OFFSETS: [(i32, i32); 13] = [
    (0, 0), (-2, -1), (-1, -1), (0, -1), (1, -1), (-3, 0), (-2, 0),
    (-1, 0), (1, 0), (-2, 1), (-1, 1), (0, 1), (1, 1),
];

const SCALAR_LANES: usize = 4;

#[repr(usize)]
#[derive(Clone, Copy)]
enum AquiferNoise {
    Barrier,
    Floodedness,
    Spread,
    Lava,
}

impl AquiferNoise {
    fn callback_op(self) -> i32 {
        match self {
            Self::Barrier => OP_AQ_BARRIER,
            Self::Floodedness => OP_AQ_FLOODEDNESS,
            Self::Spread => OP_AQ_SPREAD,
            Self::Lava => OP_AQ_LAVA,
        }
    }
}

#[derive(Clone, Copy)]
#[repr(C)]
pub struct AquiferScalarBinding {
    stack: *const crate::noise::Stack,
    xz_scale: f64,
    y_scale: f64,
}

impl AquiferScalarBinding {
    fn sample(self, x: i32, y: i32, z: i32) -> Option<f32> {
        // Only immutable stack handles from the old, checked NativeNoise transport are accepted.
        let stack = unsafe { self.stack.as_ref() }?;
        // NoiseFunction.Sampler.sampleValue: i2d, dmul, then NoiseStack.get; this is not sampleVolume.
        Some(stack.get(x as f64 * self.xz_scale, y as f64 * self.y_scale, z as f64 * self.xz_scale))
    }
}

struct AquiferScalars<'a> {
    bindings: &'a [AquiferScalarBinding; SCALAR_LANES],
    compare: bool,
    counts: Option<&'a mut [u64; SCALAR_LANES]>,
}

/// Optional extension: keep FillInput and the original symbol/replay ABI unchanged.
/// # Safety
/// Pointers must refer to the existing valid FillInput and four immutable binding slots for
/// this synchronous call. Every non-null stack was created with wg_noise_new; counts may
/// be null or point to four exclusive u64 outputs, not overlapping the input/other buffers.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn wg_fill_aquifer_scalar_v1(
    input: *const FillInput,
    bindings: *const [AquiferScalarBinding; SCALAR_LANES],
    compare: i32,
    counts: *mut [u64; SCALAR_LANES],
) -> i32 {
    let Some(inp) = (unsafe { input.as_ref() }) else { return ERR_BAD_INPUT };
    let mut counts = unsafe { counts.as_mut() };
    if let Some(out) = counts.as_deref_mut() {
        *out = [0; SCALAR_LANES];
    }
    // The recorder deliberately retains its existing callbacks, not process-local stack pointers.
    // A captured run can replay with the regular old FillInput and no reconstruction of new state.
    if crate::record::recording() || !native_quart_surface(inp.aquifer) {
        return unsafe { crate::record::fill(inp) };
    }
    let Some(bindings) = (unsafe { bindings.as_ref() }) else { return ERR_BAD_INPUT };
    if !(0..=1).contains(&compare) || bindings.iter().any(|b| !b.stack.is_null() && (!b.xz_scale.is_finite() || !b.y_scale.is_finite())) {
        return ERR_BAD_INPUT;
    }
    unsafe { fill_impl(inp, Some(AquiferScalars { bindings, compare: compare != 0, counts }), None, None, None) }
}

#[repr(C)]
pub struct AquiferRawTopBinding {
    program: *const crate::router::Program,
    root: i32,
    slot_count: i32,
    modes: *const i32,
    values: *const f32,
}

struct AquiferRawTop<'a> {
    sample: crate::router::ScalarGraph<'a>,
    compare: bool,
    count: Option<&'a mut u64>,
}

#[repr(C)]
pub struct AquiferExclusionBinding {
    graph: AquiferRawTopBinding,
    depth_root: i32,
}

struct AquiferExclusion<'a> {
    sample: crate::router::ScalarExclusion<'a>,
    compare: bool,
    counts: Option<&'a mut [u64; 2]>,
}

impl AquiferRawTopBinding {
    /// The descriptor owns no native references; the foreign caller keeps the
    /// existing immutable program and both optional arrays alive for the fill.
    unsafe fn borrowed(&self) -> Option<(&crate::router::Program, usize, crate::router::Ctx<'_>)> {
        let program = unsafe { self.program.as_ref() }?;
        let n = usize::try_from(self.slot_count).ok().filter(|&n| n <= 16)?;
        let (mode, vals) = if n == 0 { (&[][..], &[][..]) } else {
            if self.modes.is_null() || self.values.is_null() { return None; }
            unsafe { (std::slice::from_raw_parts(self.modes, n), std::slice::from_raw_parts(self.values, n)) }
        };
        Some((program, usize::try_from(self.root).ok()?, crate::router::Ctx { mode, vals }))
    }
}

/// A single optional fill entry carries optional direct-noise bindings and the raw FindTop graph.
/// # Safety
/// Fill and noise inputs obey the previous entry's contract. The program is an existing
/// immutable wg_router_new handle, and the context arrays are valid for slot_count entries
/// through this synchronous call. Output counters, if supplied, are exclusive and disjoint.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn wg_fill_aquifer_raw_top_v1(
    input: *const FillInput,
    bindings: *const [AquiferScalarBinding; SCALAR_LANES],
    graph: *const AquiferRawTopBinding,
    compare: i32,
    noise_counts: *mut [u64; SCALAR_LANES],
    top_count: *mut u64,
) -> i32 {
    unsafe { wg_fill_aquifer_exclusion_v1(input, bindings, graph, std::ptr::null(), compare,
        noise_counts, top_count, std::ptr::null_mut()) }
}

/// Add the original point exclusion to the same synchronous fill; no new base ABI.
/// # Safety
/// Same inputs as raw_top_v1, plus an optional two-root descriptor and two
/// optional exclusive u64 output counters (Erosion and Depth, in that order).
#[unsafe(no_mangle)]
pub unsafe extern "C" fn wg_fill_aquifer_exclusion_v1(
    input: *const FillInput,
    bindings: *const [AquiferScalarBinding; SCALAR_LANES],
    graph: *const AquiferRawTopBinding,
    exclusion: *const AquiferExclusionBinding,
    compare: i32,
    noise_counts: *mut [u64; SCALAR_LANES],
    top_count: *mut u64,
    exclusion_counts: *mut [u64; 2],
) -> i32 {
    unsafe { wg_fill_aquifer_quart_snapshot_v1(input, bindings, graph, exclusion, compare, noise_counts,
        top_count, exclusion_counts, std::ptr::null(), 0, std::ptr::null_mut()) }
}

/// Optionally borrow the complete original constructor's existing quart-height table.
/// # Safety
/// The other pointers obey the earlier synchronous aquifer entry contracts.
/// When non-null, snapshot is a live read-only slice of len ints with stock
/// quart bounds derived from input. Snapshot counts, if non-null, are two
/// exclusive u64 outputs: distinct cache hits and avoided live cache peeks.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn wg_fill_aquifer_quart_snapshot_v1(
    input: *const FillInput,
    bindings: *const [AquiferScalarBinding; SCALAR_LANES],
    graph: *const AquiferRawTopBinding,
    exclusion: *const AquiferExclusionBinding,
    compare: i32,
    noise_counts: *mut [u64; SCALAR_LANES],
    top_count: *mut u64,
    exclusion_counts: *mut [u64; 2],
    snapshot: *const i32,
    len: i32,
    snapshot_counts: *mut [u64; 2],
) -> i32 {
    let Some(inp) = (unsafe { input.as_ref() }) else { return ERR_BAD_INPUT };
    let mut noise_counts = unsafe { noise_counts.as_mut() };
    let mut top_count = unsafe { top_count.as_mut() };
    let mut exclusion_counts = unsafe { exclusion_counts.as_mut() };
    let mut snapshot_counts = unsafe { snapshot_counts.as_mut() };
    if let Some(out) = noise_counts.as_deref_mut() { *out = [0; SCALAR_LANES]; }
    if let Some(out) = top_count.as_deref_mut() { *out = 0; }
    if let Some(out) = exclusion_counts.as_deref_mut() { *out = [0; 2]; }
    if let Some(out) = snapshot_counts.as_deref_mut() { *out = [0; 2]; }
    if crate::record::recording() || !native_quart_surface(inp.aquifer) {
        return unsafe { crate::record::fill(inp) };
    }
    if !(0..=1).contains(&compare) { return ERR_BAD_INPUT; }
    let scalar = if let Some(bindings) = unsafe { bindings.as_ref() } {
        if bindings.iter().any(|b| !b.stack.is_null() && (!b.xz_scale.is_finite() || !b.y_scale.is_finite())) {
            return ERR_BAD_INPUT;
        }
        Some(AquiferScalars { bindings, compare: compare != 0, counts: noise_counts })
    } else {
        None
    };
    let top = (unsafe { graph.as_ref() }).and_then(|g| {
        let (program, root, ctx) = unsafe { g.borrowed() }?;
        let sample = crate::router::ScalarGraph::find_top(program, root, ctx)?;
        Some(AquiferRawTop { sample, compare: compare != 0, count: top_count })
    });
    let exclusion = (unsafe { exclusion.as_ref() }).and_then(|g| {
        let (program, erosion, ctx) = unsafe { g.graph.borrowed() }?;
        let sample = crate::router::ScalarExclusion::new(program, erosion, usize::try_from(g.depth_root).ok()?, ctx)?;
        Some(AquiferExclusion { sample, compare: compare != 0, counts: exclusion_counts })
    });
    let quart_snapshot = if top.is_some() && !snapshot.is_null() && (1..=1024).contains(&len) {
        let bounds = SeededQuarts::from_grid(inp.min_grid_x, inp.grid_size_x, inp.min_grid_z, inp.grid_size_z);
        bounds.and_then(|rect| {
            let values = unsafe { std::slice::from_raw_parts(snapshot, len as usize) };
            let width = quart_extent(rect.min_x, rect.max_x)?;
            let depth = quart_extent(rect.min_z, rect.max_z)?;
            if width.checked_mul(depth)? != values.len() { return None; }
            Some(QuartSnapshot { bounds: rect, width, levels: values, counts: snapshot_counts })
        })
    } else {
        None
    };
    unsafe { fill_impl(inp, scalar, top, exclusion, quart_snapshot) }
}

#[repr(C)]
pub struct FillInput {
    pub min_y: i32,
    pub height: i32,
    pub section_count: i32,
    pub chunk_min_x: i32,
    pub chunk_min_z: i32,

    pub sec_bits: *const i32,
    pub sec_pal_off: *const i32,
    pub sec_pal_len: *const i32,
    pub sec_data_off: *const i32,
    pub pal_ids: *const i32,
    pub data: *const i64,

    /// The noise volume: 16 x vol_size_y x 16 blocks starting at (chunk_min_x, vol_min_y, chunk_min_z);
    /// `density[y + (x + z * 16) * vol_size_y]` (DensityVolume.indexUnchecked).
    pub vol_min_y: i32,
    pub vol_size_y: i32,
    pub density: *const f32,

    pub default_block: i32,
    /// `Blocks.AIR.defaultBlockState()`
    pub air: i32,
    pub water_block: i32,
    pub lava_block: i32,
    /// `Blocks.LAVA.defaultBlockState()`
    pub lava_state: i32,
    pub sea_level: i32,
    pub default_fluid: i32,

    /// 0 = disabled, 1 = Java cell status, 2 = Rust cell status, 3 = also Rust quart surfaces and stock picker,
    /// 4 = mode 3 and batch reads of existing constructor-seeded quart surface values
    pub aquifer: i32,
    pub min_grid_x: i32,
    pub min_grid_y: i32,
    pub min_grid_z: i32,
    pub grid_size_x: i32,
    pub grid_size_y: i32,
    pub grid_size_z: i32,
    pub skip_sampling_above_y: i32,
    pub aq_seed_lo: i64,
    pub aq_seed_hi: i64,

    /// `Heightmap.Types` ordinals of OCEAN_FLOOR_WG and WORLD_SURFACE_WG; values: 2 x 256 first-available heights
    /// (index x + z * 16), updated in place.
    pub hm_types: *const i32,
    pub hm_values: *mut i32,

    pub out_sec_kind: *mut i32,
    pub out_sec_pal_off: *mut i32,
    pub out_sec_pal_len: *mut i32,
    pub out_sec_data_off: *mut i32,
    pub out_pal: *mut i32,
    pub out_pal_cap: i32,
    pub out_data: *mut i64,
    pub out_data_cap: i32,
    pub out_pp: *mut i32,
    pub out_pp_cap: i32,
    /// [0] = number of post-processing positions, [1] = number of block changes
    // v2: four header ints followed by four LevelChunkSection counts per section.
    pub out_counts: *mut i32,

    pub callback: Callback,
    pub cb_out: *const f64,
}

#[derive(Clone, Copy, PartialEq, Eq)]
struct FluidStatus {
    level: i32,
    state: u32,
}

#[derive(Clone, Copy)]
struct SeededQuarts {
    min_x: i32,
    max_x: i32,
    min_z: i32,
    max_z: i32,
}

impl SeededQuarts {
    fn from_grid(min_x: i32, size_x: i32, min_z: i32, size_z: i32) -> Option<Self> {
        fn extent(min: i32, size: i32) -> Option<(i32, i32)> {
            // 26.3 NoiseBasedAquifer ctor calls maxSurfaceLevel from grid offsets 0 to 9,
            // inclusive. QuartPos rounds block offset 9 down to offset 8; grid spacing is 16.
            // Unrepresentable coordinates use legacy individual lookups.
            if size <= 0 {
                return None;
            }
            Some((min.checked_mul(16)?, min.checked_add(size - 1)?.checked_mul(16)?.checked_add(8)?))
        }
        let (min_x, max_x) = extent(min_x, size_x)?;
        let (min_z, max_z) = extent(min_z, size_z)?;
        Some(Self { min_x, max_x, min_z, max_z })
    }

    fn band(self, qx: i32, qz: i32) -> Option<(i32, usize)> {
        if !(self.min_x..=self.max_x).contains(&qx) || !(self.min_z..=self.max_z).contains(&qz) {
            return None;
        }
        let start = qx & !15;
        Some((start, 1 + (self.max_x.min(start + 12) - start) as usize / 4))
    }
}

fn quart_extent(min: i32, max: i32) -> Option<usize> {
    let span = max as i64 - min as i64;
    if span < 0 || span % 4 != 0 { return None; }
    usize::try_from(span / 4 + 1).ok()
}

struct QuartSnapshot<'a> {
    bounds: SeededQuarts,
    width: usize,
    levels: &'a [i32],
    counts: Option<&'a mut [u64; 2]>,
}

impl QuartSnapshot<'_> {
    fn lookup(&mut self, qx: i32, qz: i32) -> Option<i32> {
        if ((qx | qz) & 3) != 0 || !(self.bounds.min_x..=self.bounds.max_x).contains(&qx)
            || !(self.bounds.min_z..=self.bounds.max_z).contains(&qz) {
            return None;
        }
        let x = ((qx as i64 - self.bounds.min_x as i64) / 4) as usize;
        let z = ((qz as i64 - self.bounds.min_z as i64) / 4) as usize;
        let height = *self.levels.get(z * self.width + x)?;
        if let Some(out) = self.counts.as_deref_mut() { out[0] += 1; }
        Some(height)
    }

    fn skipped_peek(&mut self) {
        if let Some(out) = self.counts.as_deref_mut() { out[1] += 1; }
    }
}

struct QuartValue {
    level: i32,
    checked: bool,
}

#[derive(Default)]
struct QuartSurfaces {
    levels: HashMap<(i32, i32), QuartValue>,
    seeded: Option<SeededQuarts>,
    loaded_bands: HashSet<(i32, i32)>,
}

impl QuartSurfaces {
    fn get_or_try_insert(
        &mut self, x: i32, z: i32,
        load_band: impl FnOnce(i32, i32, usize) -> Result<[Option<i32>; 4], i32>,
        load_one: impl FnOnce(i32, i32) -> Result<i32, i32>,
        compare: Option<impl FnOnce(i32, i32) -> Result<i32, i32>>,
    ) -> Result<i32, i32> {
        // QuartPos.toBlock(QuartPos.fromBlock(n)), including negative block positions.
        let (qx, qz) = (x & !3, z & !3);
        let key = (qx, qz);
        if let Some(bounds) = self.seeded
            && !self.levels.contains_key(&key)
            && let Some((start, lanes)) = bounds.band(qx, qz)
            && self.loaded_bands.insert((start, qz))
        {
            for (k, level) in load_band(start, qz, lanes)?.into_iter().take(lanes).enumerate() {
                if let Some(level) = level {
                    self.levels.entry((start + 4 * k as i32, qz)).or_insert(QuartValue { level, checked: false });
                }
            }
        }
        let value = match self.levels.entry(key) {
            Entry::Occupied(found) => found.into_mut(),
            Entry::Vacant(slot) => slot.insert(QuartValue { level: load_one(qx, qz)?, checked: false }),
        };
        // A prefetched value is only checked when the original ordered stencil first consumes it.
        // Unused lanes never call the sampler or create Java entries, even in VERIFY.
        if !value.checked && let Some(compare) = compare {
            if value.level != compare(x, z)? {
                return Err(ERR_AQ_MISMATCH);
            }
            value.checked = true;
        }
        Ok(value.level)
    }
}

#[inline]
fn exact_i32(value: f64) -> Result<i32, i32> {
    let int = value as i32;
    if value == int as f64 { Ok(int) } else { Err(ERR_BAD_INPUT) }
}

#[inline]
fn floor_java_float_bits(bits: i32) -> i32 {
    // Original 26.3 Mth.floor(float) is f2d -> Math.floor -> d2i. The
    // saturating Rust conversion also gives Java's infinity/NaN behavior.
    (f32::from_bits(bits as u32) as f64).floor() as i32
}

impl FluidStatus {
    #[inline(always)]
    fn at(self, y: i32, air: u32) -> u32 {
        if y < self.level { self.state } else { air }
    }
}

const LAVA_LEVEL: i32 = -54;

// Only the three actual state-to-block answers for the immutable global picker.
// None of the lazily sampled per-cell aquifer states belong to this cache.
#[derive(Clone, Copy, Default)]
struct GlobalLava {
    lava: bool,
    sea: bool,
    air: bool,
}

impl GlobalLava {
    fn classify(lava_fluid: u32, sea_fluid: u32, air: u32, lava_block: i32) -> Self {
        let target = lava_block as u32;
        Self { lava: lava_fluid == target, sea: sea_fluid == target, air: air == target }
    }

    #[inline(always)]
    fn at(self, y: i32, lava_below: i32, sea_level: i32) -> bool {
        // Below the lower boundary the Lava status is necessarily below its
        // own level. Otherwise FluidStatus::at chooses Sea or Air.
        if y < lava_below { self.lava } else if y < sea_level { self.sea } else { self.air }
    }
}

// Initial table reads, real global lava checks, and real lazy below-water checks.
#[cfg(feature = "stats")]
static GLOBAL_LAVA_WITNESS: [std::sync::atomic::AtomicU64; 3] = [const { std::sync::atomic::AtomicU64::new(0) }; 3];

#[cfg(feature = "stats")]
#[unsafe(no_mangle)]
pub extern "C" fn wg_fill_global_lava_count_witness_v1(lane: i32) -> u64 {
    GLOBAL_LAVA_WITNESS.get(lane as usize).map_or(0, |v| v.load(std::sync::atomic::Ordering::Relaxed))
}

#[cfg(feature = "stats")]
#[unsafe(no_mangle)]
pub extern "C" fn wg_fill_global_lava_picker_witness_v1(
    y: i32, sea_level: i32, lava_fluid: i32, sea_fluid: i32, air: i32, lava_block: i32,
) -> i32 {
    let flags = GlobalLava::classify(lava_fluid as u32, sea_fluid as u32, air as u32, lava_block);
    i32::from(flags.at(y, LAVA_LEVEL.min(sea_level), sea_level))
}

/// The generator's stock picker is independent of x,z (with debug fluids disabled).
#[inline(always)]
fn stock_fluid_at(y: i32, lava_below: i32, lava: FluidStatus, sea: FluidStatus) -> FluidStatus {
    if y < lava_below { lava } else { sea }
}

#[derive(Clone, Copy)]
struct FreshCell {
    dry: i32,
    verify: bool,
}

impl FreshCell {
    fn read(mode: i32, tag: f64, dry: f64) -> Result<(Self, bool), i32> {
        let (verify, all_cold) = match tag {
            0.0 => (false, false),
            2.0 => (true, false),
            3.0 if native_quart_surface(mode) => (false, true),
            4.0 if native_quart_surface(mode) => (true, true),
            _ => return Err(ERR_UNSUPPORTED),
        };
        Ok((Self { dry: exact_i32(dry)?, verify }, all_cold))
    }
}

const MAX_RETAINED_AQUIFER_BYTES: usize = 1024 * 1024;
const AQUIFER_CELL_BYTES: usize = std::mem::size_of::<[i32; 3]>() + std::mem::size_of::<Option<FluidStatus>>();
const EMPTY_AQUIFER_LOCATION: [i32; 3] = [i32::MIN; 3];

#[derive(Default)]
struct AquiferScratch {
    locations: Vec<[i32; 3]>,
    statuses: Vec<Option<FluidStatus>>,
}

impl AquiferScratch {
    fn capacity_bytes(&self) -> usize {
        self.locations.capacity().saturating_mul(std::mem::size_of::<[i32; 3]>())
            .saturating_add(self.statuses.capacity().saturating_mul(std::mem::size_of::<Option<FluidStatus>>()))
    }
}

thread_local! {
    // Only the capacity of two logically empty scalar buffers is parked here.
    static AQUIFER_SCRATCH: std::cell::Cell<AquiferScratch> = const {
        std::cell::Cell::new(AquiferScratch { locations: Vec::new(), statuses: Vec::new() })
    };
}

#[cfg(feature = "stats")]
static AQUIFER_SCRATCH_WITNESS: [std::sync::atomic::AtomicU64; 4] = [const { std::sync::atomic::AtomicU64::new(0) }; 4];

#[cfg(feature = "stats")]
#[unsafe(no_mangle)]
pub extern "C" fn wg_fill_aquifer_scratch_witness_v1(lane: i32) -> u64 {
    AQUIFER_SCRATCH_WITNESS.get(lane as usize).map_or(0, |v| v.load(std::sync::atomic::Ordering::Relaxed))
}

struct AquiferScratchLease {
    values: AquiferScratch,
    pooled: bool,
}

impl AquiferScratchLease {
    fn take(len: usize) -> Self {
        let pooled = len > 0 && len <= MAX_RETAINED_AQUIFER_BYTES / AQUIFER_CELL_BYTES;
        let mut values = if pooled { AQUIFER_SCRATCH.take() } else { AquiferScratch::default() };
        #[cfg(feature = "stats")]
        if len > 0 {
            use std::sync::atomic::Ordering::Relaxed;
            AQUIFER_SCRATCH_WITNESS[0].fetch_add(1, Relaxed);
            if values.locations.capacity() >= len { AQUIFER_SCRATCH_WITNESS[1].fetch_add(1, Relaxed); }
            if values.statuses.capacity() >= len { AQUIFER_SCRATCH_WITNESS[2].fetch_add(1, Relaxed); }
        }
        // Begin every fill completely fresh, even if the previous grid had the same shape.
        debug_assert!(values.locations.is_empty() && values.statuses.is_empty());
        values.locations.resize(len, EMPTY_AQUIFER_LOCATION);
        values.statuses.resize(len, None);
        Self { values, pooled }
    }
}

impl Drop for AquiferScratchLease {
    fn drop(&mut self) {
        // No live world values in TLS; a nested call took separate vectors.
        // A too-large lease does not evict any smaller nested lease that returned.
        if !self.pooled || self.values.capacity_bytes() > MAX_RETAINED_AQUIFER_BYTES {
            return;
        }
        self.values.locations.clear();
        self.values.statuses.clear();
        #[cfg(feature = "stats")]
        AQUIFER_SCRATCH_WITNESS[3].fetch_add(1, std::sync::atomic::Ordering::Relaxed);
        AQUIFER_SCRATCH.set(std::mem::take(&mut self.values));
    }
}

struct Fill<'a> {
    inp: &'a FillInput,
    tab: &'a BlockTable,
    air: u32,
    lava_status: FluidStatus,
    sea_status: FluidStatus,
    lava_below: i32,
    global_lava: GlobalLava,
    // aquifer
    factory: PositionalFactory,
    /// (x, y, z) of each grid cell's aquifer center, i32::MIN = not computed yet
    locations: &'a mut [[i32; 3]],
    statuses: &'a mut [Option<FluidStatus>],
    quart_surfaces: Option<QuartSurfaces>,
    scalar_aquifer: Option<AquiferScalars<'a>>,
    raw_quart_top: Option<AquiferRawTop<'a>>,
    exclusion_aquifer: Option<AquiferExclusion<'a>>,
    quart_snapshot: Option<QuartSnapshot<'a>>,
    cold_cells: Option<FreshCell>,
    picker_edges_verified: bool,
    should_schedule: bool,
    error: i32,
    cell_key: (i32, i32, i32),
    n_full: u64,
    n_loads: u64,
    cells: [usize; 12],
    nearest: [[i16; 16]; 4],
}

/// `Aquifer.NoiseBasedAquifer.similarity`
#[inline(always)]
fn similarity(d1: i32, d2: i32) -> f64 {
    1.0 - d2.wrapping_sub(d1) as f64 / 25.0
}

#[cfg(test)]
const FLOWING_UPDATE_SIMILARITY: f64 = 1.0 - (144 - 100) as f64 / 25.0;

// The ranked key's high bits are i16 >> 4 (each distance is in -2048..=2047).
// Java subtracts the two ints before widening. The converted delta is exact,
// and adjacent integer deltas around 25 and 44 differ by 0.04 in similarity,
// far more than any rounding at either cut-off. Neither division can be NaN.
#[inline(always)]
fn has_no_similarity(delta: i32) -> bool {
    delta >= 25
}

#[inline(always)]
fn may_update_flow(delta: i32) -> bool {
    delta <= 144 - 100
}

// Stats builds only: integer-only first pair, early water/lava, integer-only fourth
// pair, actual first-pair pressure, integer-only pairs 13/23, and numeric pairs 13/23.
#[cfg(feature = "stats")]
static SIMILARITY_BRANCHES: [std::sync::atomic::AtomicU64; 8] = [const { std::sync::atomic::AtomicU64::new(0) }; 8];

#[cfg(feature = "stats")]
#[unsafe(no_mangle)]
pub extern "C" fn wg_fill_similarity_branch_witness_v1(lane: i32) -> u64 {
    SIMILARITY_BRANCHES.get(lane as usize).map_or(0, |v| v.load(std::sync::atomic::Ordering::Relaxed))
}

// Index reads performed for the second, third and fourth ranked status.
#[cfg(feature = "stats")]
static LAZY_SLOT_WITNESS: [std::sync::atomic::AtomicU64; 3] = [const { std::sync::atomic::AtomicU64::new(0) }; 3];

#[cfg(feature = "stats")]
#[unsafe(no_mangle)]
pub extern "C" fn wg_fill_lazy_slot_count_witness_v1(lane: i32) -> u64 {
    LAZY_SLOT_WITNESS.get(lane as usize).map_or(0, |v| v.load(std::sync::atomic::Ordering::Relaxed))
}

/// Original-Java boundary witness, compiled only for the stats fixture.
/// # Safety
/// `out` must point to one writable, exclusive f64 slot for the call.
#[cfg(feature = "stats")]
#[unsafe(no_mangle)]
pub unsafe extern "C" fn wg_fill_similarity_predicate_witness_v1(d1: i32, d2: i32, out: *mut f64) -> i32 {
    let Some(out) = (unsafe { out.as_mut() }) else { return ERR_BAD_INPUT };
    let delta = d2.wrapping_sub(d1);
    *out = similarity(d1, d2);
    i32::from(has_no_similarity(delta)) | (i32::from(may_update_flow(delta)) << 1)
}

const RANK_Y_MIN: i16 = -11;
const RANK_Y_ROWS: usize = 33; // -11 through +21, including gaps in the three original row bands.

#[repr(align(32))]
struct RankYTable([[i16; 16]; RANK_Y_ROWS]);

// A center at gy*12 + nextInt(9) yields dy0=(gy-anchor)*12+1+jitter.
// All three gy rows fit in the table without changing the order of any draw.
static RANK_Y_TERMS: RankYTable = {
    let mut terms = [[0; 16]; RANK_Y_ROWS];
    let mut row = 0;
    while row < RANK_Y_ROWS {
        let mut lane = 0;
        while lane < 16 {
            let dy = RANK_Y_MIN + row as i16 - lane as i16;
            terms[row][lane] = (dy * dy) << 4;
            lane += 1;
        }
        row += 1;
    }
    RankYTable(terms)
};

#[cfg(feature = "stats")]
static RANK_Y_WITNESS: [std::sync::atomic::AtomicU64; 2] = [const { std::sync::atomic::AtomicU64::new(0) }; 2];

#[cfg(feature = "stats")]
#[unsafe(no_mangle)]
pub extern "C" fn wg_fill_rank_y_count_witness_v1(lane: i32) -> u64 {
    RANK_Y_WITNESS.get(lane as usize).map_or(0, |v| v.load(std::sync::atomic::Ordering::Relaxed))
}

/// Fixed-size branchless insertion lets LLVM vectorise both paths across heights.
#[inline(always)]
fn rank_lanes(nearest: &mut [[i16; 16]; 4], base: i16, y_term: impl Fn(usize) -> i16) {
    for lane in 0..16 {
        let mut key = base + y_term(lane);
        for rank in nearest.iter_mut() {
            let old = rank[lane];
            rank[lane] = old.min(key);
            key = old.max(key);
        }
    }
}

#[inline(always)]
fn rank_formula(nearest: &mut [[i16; 16]; 4], base: i16, dy0: i16) {
    // Preserve the former arithmetic, including non-stock/near-overflow behavior.
    rank_lanes(nearest, base, |lane| {
        let dy = dy0 - lane as i16;
        (dy * dy) << 4
    });
}

/// Same signed distances and tie key; stock only replaces two vector squares and shifts with loads.
#[inline(always)]
fn rank_cell(nearest: &mut [[i16; 16]; 4], k: usize, dx: i32, dy0: i16, dz: i32) {
    let base = ((dx * dx + dz * dz) << 4) as i16 | (15 - k as i16);
    let row = (i32::from(dy0) - i32::from(RANK_Y_MIN)) as usize;
    if let Some(y_term) = RANK_Y_TERMS.0.get(row) {
        #[cfg(feature = "stats")]
        RANK_Y_WITNESS[0].fetch_add(1, std::sync::atomic::Ordering::Relaxed);
        rank_lanes(nearest, base, |lane| y_term[lane]);
    } else {
        #[cfg(feature = "stats")]
        RANK_Y_WITNESS[1].fetch_add(1, std::sync::atomic::Ordering::Relaxed);
        rank_formula(nearest, base, dy0);
    }
}

/// Bounds-check the whole 2×3×2 aquifer neighborhood once, not its
/// twelve positions separately. The window starts at the original y anchor - 1.
#[inline(always)]
fn cell_window(min: [i32; 3], size: [i32; 3], min_cell: [i32; 3]) -> Option<usize> {
    let x = min_cell[0].wrapping_sub(min[0]);
    let y = min_cell[1].wrapping_sub(min[1]);
    let z = min_cell[2].wrapping_sub(min[2]);
    if x < 0 || y < 0 || z < 0 || x >= size[0] - 1 || y >= size[1] - 2 || z >= size[2] - 1 {
        return None;
    }
    Some(((y * size[2] + z) * size[0] + x) as usize)
}

/// Only opposing Lava/Water at the actual queried Y bypass ordinary pressure.
#[inline(always)]
fn opposing_fluids(first: u32, second: u32, lava: i32, water: i32, mut is_block: impl FnMut(u32, i32) -> bool) -> bool {
    // A state cannot belong to two distinct block IDs. Keep the original
    // predicate for aliased IDs even if both states happen to match.
    (first != second || lava == water)
        && ((is_block(first, lava) && is_block(second, water))
            || (is_block(first, water) && is_block(second, lava)))
}

// Test-release only: attempts, fully equal statuses, equal states at queried Y,
// and opposing Water/Lava pairs. The normal release keeps no instrumentation.
#[cfg(feature = "stats")]
static PRESSURE_BRANCHES: [std::sync::atomic::AtomicU64; 4] = [const { std::sync::atomic::AtomicU64::new(0) }; 4];

#[cfg(feature = "stats")]
#[unsafe(no_mangle)]
pub extern "C" fn wg_fill_pressure_branch_witness_v1(lane: i32) -> u64 {
    PRESSURE_BRANCHES.get(lane as usize).map_or(0, |v| v.load(std::sync::atomic::Ordering::Relaxed))
}

/// Original-Java boundary witness only. State tags 0/1/2 mean Air/Water/Lava.
/// # Safety
/// `out` must point to three writable, exclusive f64 slots for this call.
#[cfg(feature = "stats")]
#[unsafe(no_mangle)]
pub unsafe extern "C" fn wg_fill_pressure_border_witness_v1(
    y: i32, level1: i32, state1: i32, level2: i32, state2: i32,
    initial_barrier: f64, known_barrier: f64, out: *mut [f64; 3],
) -> i32 {
    let Some(out) = (unsafe { out.as_mut() }) else { return ERR_BAD_INPUT };
    if !(0..=2).contains(&state1) || !(0..=2).contains(&state2) { return ERR_BAD_INPUT; }
    let mut barrier = initial_barrier;
    let mut samples = 0.0;
    let result = pressure_for_pair(y, 0, 72, 71, &[90, 71, 72], &mut barrier,
        FluidStatus { level: level1, state: state1 as u32 }, FluidStatus { level: level2, state: state2 as u32 }, || {
            samples += 1.0;
            known_barrier
        });
    *out = [result, barrier, samples];
    0
}

/// `NoiseBasedAquifer.calculatePressure`; the barrier sampler is deliberately lazy.
#[inline(always)]
fn pressure_for_pair(y: i32, air: u32, lava: i32, water: i32, block_of: &[u32], barrier: &mut f64,
                     s1: FluidStatus, s2: FluidStatus, sample_barrier: impl FnOnce() -> f64) -> f64 {
    #[cfg(feature = "stats")]
    PRESSURE_BRANCHES[0].fetch_add(1, std::sync::atomic::Ordering::Relaxed);
    if lava != water && s1 == s2 {
        // Same state at every Y; same fluid level makes the original difference zero and its result +0.0.
        #[cfg(feature = "stats")]
        PRESSURE_BRANCHES[1].fetch_add(1, std::sync::atomic::Ordering::Relaxed);
        return 0.0;
    }
    let t1 = s1.at(y, air);
    let t2 = s2.at(y, air);
    #[cfg(feature = "stats")]
    if t1 == t2 && lava != water {
        PRESSURE_BRANCHES[2].fetch_add(1, std::sync::atomic::Ordering::Relaxed);
    }
    if opposing_fluids(t1, t2, lava, water, |state, block| block_of[state as usize] == block as u32) {
        #[cfg(feature = "stats")]
        PRESSURE_BRANCHES[3].fetch_add(1, std::sync::atomic::Ordering::Relaxed);
        return 2.0;
    }
    let fluid_y_diff = (s1.level.wrapping_sub(s2.level)).wrapping_abs();
    if fluid_y_diff == 0 {
        return 0.0;
    }
    let average_fluid_y = 0.5 * s1.level.wrapping_add(s2.level) as f64;
    let how_far_above = y as f64 + 0.5 - average_fluid_y;
    let base_value = fluid_y_diff as f64 / 2.0;
    let distance_from_edge = base_value - how_far_above.abs();
    let gradient = if how_far_above > 0.0 {
        let center = 0.0 + distance_from_edge;
        if center > 0.0 { center / 1.5 } else { center / 2.5 }
    } else {
        let center = 3.0 + distance_from_edge;
        if center > 0.0 { center / 3.0 } else { center / 10.0 }
    };
    let noise = if !(gradient < -2.0) && !(gradient > 2.0) {
        if barrier.is_nan() {
            *barrier = sample_barrier();
        }
        *barrier
    } else {
        0.0
    };
    2.0 * (noise + gradient)
}


impl Fill<'_> {
    #[inline(always)]
    fn is_block(&self, state: u32, block: i32) -> bool {
        self.tab.block_of[state as usize] == block as u32
    }

    /// The generator's global fluid picker (`NoiseBasedChunkGenerator.createFluidPicker`).
    #[inline(always)]
    fn global_fluid(&self, y: i32) -> FluidStatus {
        stock_fluid_at(y, self.lava_below, self.lava_status, self.sea_status)
    }

    #[inline(always)]
    fn location(&mut self, index: usize, gx: i32, gy: i32, gz: i32) -> [i32; 3] {
        let l = self.locations[index];
        if l[0] != i32::MIN {
            return l;
        }
        let mut r = self.factory.at(gx, gy, gz);
        let lx = (gx << 4) + r.next_int_bound(10);
        let ly = gy * 12 + r.next_int_bound(9);
        let lz = (gz << 4) + r.next_int_bound(10);
        let l = [lx, ly, lz];
        self.locations[index] = l;
        l
    }

    // A hit only reads the memoized status: keep the miss's sampler frame off this path.
    #[inline(never)]
    fn status(&mut self, index: usize) -> FluidStatus {
        if let Some(s) = self.statuses[index] {
            return s;
        }
        self.status_miss(index)
    }

    #[cold]
    #[inline(never)]
    fn status_miss(&mut self, index: usize) -> FluidStatus {
        let [x, y, z] = self.locations[index];
        let result = if self.inp.aquifer >= NATIVE_CELL_STATUS {
            self.cell_status(index as i32, x, y, z)
        } else {
            (self.inp.callback)(OP_AQ_STATUS, index as i32, x, y, z);
            self.status_answer()
        };
        match result {
            Ok(s) => {
                self.statuses[index] = Some(s);
                s
            }
            Err(e) => {
                self.error = e;
                self.sea_status
            }
        }
    }

    fn status_answer(&self) -> Result<FluidStatus, i32> {
        let (level, id) = unsafe { (*self.inp.cb_out, *self.inp.cb_out.add(1)) };
        // A missing Java registry entry (-1) must not saturate to state 0 on conversion.
        if level != level as i32 as f64 || id != id as u32 as f64 || id as usize >= self.tab.block_of.len() {
            return Err(ERR_BAD_INPUT);
        }
        Ok(FluidStatus { level: level as i32, state: id as u32 })
    }

    /// NoiseBasedAquifer.computeFluid: preserve the first matching surface, not just the minimum.
    fn cell_status(&mut self, index: i32, x: i32, y: i32, z: i32) -> Result<FluidStatus, i32> {
        let sample = self.inp.callback;
        let meta = if let Some(meta) = self.cold_cells {
            meta
        } else {
            let tag = sample(OP_AQ_CELL, index, x, y, z);
            if tag == 1.0 {
                return self.status_answer();
            }
            let (meta, all_cold) = FreshCell::read(self.inp.aquifer, tag, unsafe { *self.inp.cb_out.add(2) })?;
            if all_cold {
                // The guarded stock NoiseChunk owns the two empty Java arrays exclusively for this
                // fill. Rust's own location and status tables are the only ones this path mutates.
                self.cold_cells = Some(meta);
            }
            meta
        };
        if native_quart_surface(self.inp.aquifer) && meta.verify && !self.picker_edges_verified {
            // The actual chunk may not request each boundary coordinate. Pin both
            // sides, at real non-origin x/z, against Minecraft's original picker.
            for y in [self.lava_below.saturating_sub(1), self.lava_below,
                self.sea_status.level.saturating_sub(1), self.sea_status.level] {
                self.pick_fluid(x, y, z, true)?;
            }
            self.picker_edges_verified = true;
        }
        let status = self.compute_fluid(x, y, z, meta.dry, meta.verify)?;
        if meta.verify {
            sample(OP_AQ_REFERENCE, x, y, z, 0);
            if status != self.status_answer()? {
                return Err(ERR_AQ_MISMATCH);
            }
        }
        Ok(status)
    }

    fn surface_level(&mut self, x: i32, z: i32, verify: bool) -> Result<i32, i32> {
        let sample = self.inp.callback;
        let Some(cache) = &mut self.quart_surfaces else {
            return exact_i32(sample(OP_AQ_SURFACE, x, z, 0, 0));
        };
        let cb_out = self.inp.cb_out;
        let top = &mut self.raw_quart_top;
        let snapshot = &mut self.quart_snapshot;
        cache.get_or_try_insert(x, z, |start, qz, lanes| {
            let mask = exact_i32(sample(OP_AQ_QUART_BATCH, start, qz, lanes as i32, 0))?;
            if !(0..(1 << lanes)).contains(&mask) {
                return Err(ERR_BAD_INPUT);
            }
            let mut band = [None; 4];
            for (k, lane) in band.iter_mut().take(lanes).enumerate() {
                if mask & (1 << k) != 0 {
                    *lane = Some(exact_i32(unsafe { *cb_out.add(k) })?);
                }
            }
            Ok(band)
        }, |qx, qz| {
            if let Some(snapshot) = snapshot {
                if let Some(level) = snapshot.lookup(qx, qz) {
                    return Ok(level);
                }
            }
            if let Some(top) = top {
                // A full, pristine rectangle means an outside lookup is a
                // raw miss. Do not ask Java to reconfirm absence for each key.
                let peek = if let Some(snapshot) = snapshot {
                    snapshot.skipped_peek();
                    2.0
                } else {
                    sample(OP_AQ_QUART_DATA, qx, qz, 1, 0)
                };
                match peek {
                    1.0 => return exact_i32(unsafe { *cb_out }),
                    2.0 => {
                        if let Some(value) = top.sample.sample_top(qx, qz) {
                            let bits = value.to_bits() as i32;
                            if top.compare {
                                // At this same point, ask the original scalar Bound once, not sampleVolume.
                                let tag = sample(OP_AQ_QUART_DATA, qx, qz, 0, 0);
                                if tag != 0.0 || exact_i32(unsafe { *cb_out })? != bits {
                                    return Err(ERR_AQ_MISMATCH);
                                }
                            }
                            if let Some(count) = top.count.as_deref_mut() { *count += 1; }
                            return Ok(floor_java_float_bits(bits));
                        }
                    }
                    _ => return Err(ERR_BAD_INPUT),
                }
            }
            let tag = sample(OP_AQ_QUART_DATA, qx, qz, 0, 0);
            let payload = exact_i32(unsafe { *cb_out })?;
            match tag {
                0.0 => Ok(floor_java_float_bits(payload)),
                1.0 => Ok(payload),
                _ => Err(ERR_BAD_INPUT),
            }
        }, verify.then_some(|x, z| exact_i32(sample(OP_AQ_SURFACE, x, z, 1, 0))))
    }

    fn pick_fluid(&self, x: i32, y: i32, z: i32, verify: bool) -> Result<FluidStatus, i32> {
        let sample = self.inp.callback;
        if !native_quart_surface(self.inp.aquifer) {
            sample(OP_AQ_PICK, x, y, z, 0);
            return self.status_answer();
        }
        let picked = self.global_fluid(y);
        if verify {
            sample(OP_AQ_PICK, x, y, z, 1);
            if picked != self.status_answer()? {
                return Err(ERR_AQ_MISMATCH);
            }
        }
        Ok(picked)
    }

    fn scalar_noise(&mut self, kind: AquiferNoise, x: i32, y: i32, z: i32) -> f64 {
        let callback = self.inp.callback;
        if let Some(ref mut scalar) = self.scalar_aquifer {
            let lane = kind as usize;
            if let Some(value) = scalar.bindings[lane].sample(x, y, z) {
                if let Some(counts) = scalar.counts.as_deref_mut() {
                    counts[lane] += 1;
                }
                if scalar.compare
                    && exact_i32(callback(OP_AQ_SCALAR_REFERENCE, lane as i32, x, y, z)) != Ok(value.to_bits() as i32)
                {
                    // The fill exits before applying output. Java verifies the exact f32 bits.
                    self.error = ERR_AQ_MISMATCH;
                }
                return value as f64;
            }
        }
        callback(kind.callback_op(), x, y, z, 0)
    }

    fn excluded(&mut self, x: i32, y: i32, z: i32) -> Result<bool, i32> {
        let callback = self.inp.callback;
        if let Some(exclusion) = &mut self.exclusion_aquifer {
            if let Some(sample) = exclusion.sample.sample(x, y, z) {
                if exclusion.compare {
                    let output = self.inp.cb_out;
                    // Ordered original lane trace encoded as 1 (Erosion) or
                    // 1*4+2 (Erosion, Depth), then the raw bits of both leaves.
                    let value = callback(OP_AQ_EXCLUSION, x, y, z, 1);
                    let (order, depth) = sample.depth.map_or((1, 0), |v| (6, v.to_bits() as i32));
                    if exact_i32(value) != Ok(sample.value.to_bits() as i32)
                        || exact_i32(unsafe { *output }) != Ok(order)
                        || exact_i32(unsafe { *output.add(1) }) != Ok(sample.erosion.to_bits() as i32)
                        || exact_i32(unsafe { *output.add(2) }) != Ok(depth)
                    {
                        return Err(ERR_AQ_MISMATCH);
                    }
                }
                if let Some(counts) = exclusion.counts.as_deref_mut() {
                    counts[0] += 1;
                    counts[1] += u64::from(sample.depth.is_some());
                }
                return Ok(sample.value > 0.0);
            }
        }
        Ok(callback(OP_AQ_EXCLUSION, x, y, z, 0) > 0.0)
    }

    fn compute_fluid(&mut self, x: i32, y: i32, z: i32, dry: i32, verify: bool) -> Result<FluidStatus, i32> {
        let global = if native_quart_surface(self.inp.aquifer) {
            self.pick_fluid(x, y, z, verify)?
        } else {
            self.status_answer()?
        };
        let mut lowest = i32::MAX;
        let mut submerged = false;
        for (dx, dz) in SURFACE_OFFSETS {
            let sx = x.wrapping_add(dx * 16);
            let sz = z.wrapping_add(dz * 16);
            let surface = self.surface_level(sx, sz, verify)?;
            let adjusted = surface.wrapping_add(8);
            let center = dx == 0 && dz == 0;
            if center && y.wrapping_sub(12) > adjusted {
                return Ok(global);
            }
            let protrudes = y.wrapping_add(12) > adjusted;
            if center || protrudes {
                let here = self.pick_fluid(sx, adjusted, sz, verify)?;
                if self.tab.flags[here.at(adjusted, self.air) as usize] & crate::surface::F_AIR == 0 {
                    if protrudes {
                        return Ok(here);
                    }
                    submerged = true; // only the center can reach this branch
                }
            }
            lowest = lowest.min(surface);
        }

        let mut level = dry;
        if !self.excluded(x, y, z)? {
            let depth = lowest.wrapping_add(8).wrapping_sub(y);
            // Mth.clampedMap(depth, 0, 64, 1, 0), then Mth.map(factor, 1, 0, ...).
            let factor = if submerged { 1.0 - (depth as f64 / 64.0).clamp(0.0, 1.0) } else { 0.0 };
            let t = 1.0 - factor;
            let flooded = self.scalar_noise(AquiferNoise::Floodedness, x, y, z).clamp(-1.0, 1.0);
            if flooded > -0.3 + t * (0.8 - -0.3) {
                level = global.level;
            } else if flooded > -0.8 + t * (0.4 - -0.8) {
                let cy = y.div_euclid(40);
                // Java multiplies the sampled float by 10.0F *before* widening and quantizing.
                let spread = self.scalar_noise(AquiferNoise::Spread, x >> 4, cy, z >> 4) as f32 * 10.0;
                let quantized = ((spread as f64 / 3.0).floor() as i32).wrapping_mul(3);
                level = lowest.min(cy.wrapping_mul(40).wrapping_add(20).wrapping_add(quantized));
            }
        }
        let mut state = global.state;
        if level <= -10 && level != dry && state != self.lava_status.state
            && self.scalar_noise(AquiferNoise::Lava, x >> 6, y.div_euclid(40), z >> 6).abs() > 0.3
        {
            state = self.lava_status.state;
        }
        Ok(FluidStatus { level, state })
    }

    #[inline(always)]
    fn pressure(&mut self, x: i32, y: i32, z: i32, barrier: &mut f64, s1: FluidStatus, s2: FluidStatus) -> f64 {
        let tab = self.tab;
        pressure_for_pair(y, self.air, self.inp.lava_block, self.inp.water_block, &tab.block_of, barrier, s1, s2,
            || self.scalar_noise(AquiferNoise::Barrier, x, y, z))
    }

    /// All 12 heights of one grid interval share the same 12 candidates.
    /// Rank them together in SIMD lanes (4 padding lanes). For real lanes
    /// |dx|, |dz| <= 20, |dy| <= 22, so the distance and tie key fit i16.
    /// Vanilla inserts on >=, hence later candidates win ties.
    fn load_cells(&mut self, x: i32, z: i32, y_anchor: i32) -> bool {
        let x_anchor = (x + -5) >> 4;
        let z_anchor = (z + -5) >> 4;
        let bottom = y_anchor - 1;
        let i = self.inp;
        let Some(base) = cell_window([i.min_grid_x, i.min_grid_y, i.min_grid_z],
            [i.grid_size_x, i.grid_size_y, i.grid_size_z], [x_anchor, bottom, z_anchor])
        else {
            self.error = ERR_UNSUPPORTED;
            return false;
        };
        let stride_z = i.grid_size_x as usize;
        let stride_y = stride_z * i.grid_size_z as usize;
        let mut k = 0;
        let mut nearest = [[i16::MAX; 16]; 4];
        // Keep x/y/z order: it breaks equal-distance ties and determines
        // the first request for each deterministic position.
        for x1 in 0..2 {
            for y1 in 0..3 {
                let iy = base + x1 + y1 * stride_y;
                for z1 in 0..2 {
                    let index = iy + z1 * stride_z;
                    let (gx, gy, gz) = (x_anchor + x1 as i32, bottom + y1 as i32, z_anchor + z1 as i32);
                    let l = self.location(index, gx, gy, gz);
                    let dx = l[0] - x;
                    let dz = l[2] - z;
                    self.cells[k] = index;
                    let dy0 = (l[1] - y_anchor * 12 + 1) as i16;
                    rank_cell(&mut nearest, k, dx, dy0, dz);
                    k += 1;
                }
            }
        }
        self.nearest = nearest;
        self.cell_key = (x, z, y_anchor);
        self.n_loads += 1;
        true
    }

    /// `Aquifer.computeSubstance`; None = solid (the generator's default block).
    fn compute_substance(&mut self, x: i32, y: i32, z: i32, density: f64) -> Option<u32> {
        let air = self.air;
        if self.inp.aquifer == 0 {
            // Aquifer.createDisabled
            return if density > 0.0 { None } else { Some(self.global_fluid(y).at(y, air)) };
        }
        if density > 0.0 {
            self.should_schedule = false;
            return None;
        }
        if y > self.inp.skip_sampling_above_y {
            self.should_schedule = false;
            return Some(self.global_fluid(y).at(y, air));
        }
        #[cfg(feature = "stats")]
        GLOBAL_LAVA_WITNESS[1].fetch_add(1, std::sync::atomic::Ordering::Relaxed);
        if self.global_lava.at(y, self.lava_below, self.sea_status.level) {
            self.should_schedule = false;
            return Some(self.inp.lava_state as u32);
        }
        let y_anchor = (y + 1).div_euclid(12);
        if self.cell_key != (x, z, y_anchor) && !self.load_cells(x, z, y_anchor) {
            return None;
        }
        self.n_full += 1;
        let lane = (y + 1 - y_anchor * 12) as usize;
        let (a1, a2) = (self.nearest[0][lane], self.nearest[1][lane]);
        let cell = |cells: &[usize; 12], a: i16| cells[(15 - (a & 15)) as usize];
        let (d1, d2) = ((a1 >> 4) as i32, (a2 >> 4) as i32);
        let s1 = self.status(cell(&self.cells, a1));
        let delta12 = d2.wrapping_sub(d1);
        let fluid_state = s1.at(y, air);
        if has_no_similarity(delta12) {
            #[cfg(feature = "stats")]
            SIMILARITY_BRANCHES[0].fetch_add(1, std::sync::atomic::Ordering::Relaxed);
            if may_update_flow(delta12) {
                #[cfg(feature = "stats")]
                LAZY_SLOT_WITNESS[0].fetch_add(1, std::sync::atomic::Ordering::Relaxed);
                let s2 = self.status(cell(&self.cells, a2));
                self.should_schedule = s1 != s2;
            } else {
                self.should_schedule = false;
            }
            return Some(fluid_state);
        }
        if self.is_block(fluid_state, self.inp.water_block) && {
            #[cfg(feature = "stats")]
            GLOBAL_LAVA_WITNESS[2].fetch_add(1, std::sync::atomic::Ordering::Relaxed);
            self.global_lava.at(y - 1, self.lava_below, self.sea_status.level)
        } {
            #[cfg(feature = "stats")]
            SIMILARITY_BRANCHES[1].fetch_add(1, std::sync::atomic::Ordering::Relaxed);
            self.should_schedule = true;
            return Some(fluid_state);
        }
        // Pressure still uses the original division and subtraction (never a reciprocal or FMA).
        #[cfg(feature = "stats")]
        SIMILARITY_BRANCHES[3].fetch_add(1, std::sync::atomic::Ordering::Relaxed);
        let sim12 = similarity(d1, d2);
        let mut barrier = f64::NAN;
        #[cfg(feature = "stats")]
        LAZY_SLOT_WITNESS[0].fetch_add(1, std::sync::atomic::Ordering::Relaxed);
        let s2 = self.status(cell(&self.cells, a2));
        let barrier12 = sim12 * self.pressure(x, y, z, &mut barrier, s1, s2);
        if density + barrier12 > 0.0 {
            self.should_schedule = false;
            return None;
        }
        // Status and pressure may sample, but only load_cells above updates these ranks.
        let a3 = self.nearest[2][lane];
        let d3 = (a3 >> 4) as i32;
        #[cfg(feature = "stats")]
        LAZY_SLOT_WITNESS[1].fetch_add(1, std::sync::atomic::Ordering::Relaxed);
        let s3 = self.status(cell(&self.cells, a3));
        let delta13 = d3.wrapping_sub(d1);
        if !has_no_similarity(delta13) {
            #[cfg(feature = "stats")]
            SIMILARITY_BRANCHES[6].fetch_add(1, std::sync::atomic::Ordering::Relaxed);
            let sim13 = similarity(d1, d3);
            let barrier13 = sim12 * sim13 * self.pressure(x, y, z, &mut barrier, s1, s3);
            if density + barrier13 > 0.0 {
                self.should_schedule = false;
                return None;
            }
        } else {
            #[cfg(feature = "stats")]
            SIMILARITY_BRANCHES[4].fetch_add(1, std::sync::atomic::Ordering::Relaxed);
        }
        let delta23 = d3.wrapping_sub(d2);
        if !has_no_similarity(delta23) {
            #[cfg(feature = "stats")]
            SIMILARITY_BRANCHES[7].fetch_add(1, std::sync::atomic::Ordering::Relaxed);
            let sim23 = similarity(d2, d3);
            let barrier23 = sim12 * sim23 * self.pressure(x, y, z, &mut barrier, s2, s3);
            if density + barrier23 > 0.0 {
                self.should_schedule = false;
                return None;
            }
        } else {
            #[cfg(feature = "stats")]
            SIMILARITY_BRANCHES[5].fetch_add(1, std::sync::atomic::Ordering::Relaxed);
        }
        let may_flow12 = s1 != s2;
        let may_flow23 = may_update_flow(delta23) && s2 != s3;
        let may_flow13 = may_update_flow(delta13) && s1 != s3;
        if !may_flow12 && !may_flow23 && !may_flow13 {
            self.should_schedule = may_update_flow(delta13) && {
                #[cfg(feature = "stats")]
                SIMILARITY_BRANCHES[2].fetch_add(1, std::sync::atomic::Ordering::Relaxed);
                let a4 = self.nearest[3][lane];
                let d4 = (a4 >> 4) as i32;
                may_update_flow(d4.wrapping_sub(d1)) && {
                    #[cfg(feature = "stats")]
                    LAZY_SLOT_WITNESS[2].fetch_add(1, std::sync::atomic::Ordering::Relaxed);
                    s1 != self.status(cell(&self.cells, a4))
                }
            };
        } else {
            self.should_schedule = true;
        }
        Some(fluid_state)
    }
}

/// `Heightmap.update` on one column of a flat heightmap (`values` = 256 first-available heights).
#[inline(always)]
fn heightmap_update(values: &mut [i32], col: usize, y: i32, opaque: bool, min_y: i32, column: &[u32], hm_flags: &[u8], bit: u32) {
    let first_available = values[col];
    if y <= first_available - 2 {
        return;
    }
    if opaque {
        if y >= first_available {
            values[col] = y + 1;
        }
    } else if first_available - 1 == y {
        let mut yy = y - 1;
        while yy >= min_y {
            if hm_flags[column[(yy - min_y) as usize] as usize] >> bit & 1 != 0 {
                values[col] = yy + 1;
                return;
            }
            yy -= 1;
        }
        values[col] = min_y;
    }
}

/// A fresh section starts at palette [air]. The first write selects Linear(4),
/// retaining air at index zero. Each position is written at most once, so OR
/// into zeroed words is equivalent to SimpleBitStorage.set.
struct FreshSection {
    histogram: [u16; 16],
    palette: [u32; 16],
    len: usize,
    last: (u32, u64),
}

impl FreshSection {
    #[inline]
    fn id(&mut self, state: u32) -> Result<u64, i32> {
        if self.last.0 == state {
            return Ok(self.last.1);
        }
        let id = match self.palette[..self.len].iter().position(|&s| s == state) {
            Some(i) => i,
            None if self.len < 16 => {
                self.palette[self.len] = state;
                self.len += 1;
                self.len - 1
            }
            // Custom fluid callbacks could require a hash palette. Let Java
            // handle that case before any output is installed in the chunk.
            None => return Err(ERR_UNSUPPORTED),
        };
        self.last = (state, id as u64);
        Ok(id as u64)
    }
}

unsafe fn is_fresh(i: &FillInput, hm: &[i32]) -> bool {
    let n = i.section_count;
    n > 0 && n <= i.out_data_cap / 256 && n <= i.out_pal_cap / 16
        && n * 16 == i.height && i.vol_min_y == i.min_y && i.vol_size_y == i.height
        && hm.iter().all(|&y| y == i.min_y)
        && (0..n as usize).all(|s| unsafe {
            *i.sec_bits.add(s) == 0 && *i.sec_pal_len.add(s) == 1
                && *i.pal_ids.add(*i.sec_pal_off.add(s) as usize) == i.air
        })
}

unsafe fn fill_fresh(f: &mut Fill, density: &[f32], hm: &mut [i32], bits: &[i32], pp: &mut [i32]) -> Result<i32, i32> {
    let i = f.inp;
    let n = i.section_count as usize;
    let mut sections: Vec<_> = (0..n).map(|_| FreshSection {
        histogram: [0; 16], palette: [f.air; 16], len: 1, last: (f.air, 0)
    }).collect();
    let data = unsafe { std::slice::from_raw_parts_mut(i.out_data.cast::<u64>(), n * 256) };
    data.fill(0);
    let mut changes = 0;
    let mut scheduled = 0;
    let solid = i.default_block as u32;
    let air_from = if i.aquifer == 0 {
        i.sea_level
    } else {
        i.sea_level.max(i.skip_sampling_above_y.saturating_add(1))
    };
    let mask0 = 1u8 << bits[0];
    let mask1 = 1u8 << bits[1];
    for (col, column) in density.chunks_exact(i.height as usize).enumerate() {
        let x = i.chunk_min_x + (col & 15) as i32;
        let z = i.chunk_min_z + (col >> 4) as i32;
        let shift = (col & 15) * 4;
        let mut top0 = i.min_y;
        let mut top1 = i.min_y;
        for (s, ds) in column.chunks_exact(16).enumerate().rev() {
            let bottom = i.min_y + (s * 16) as i32;
            // Non-short-circuit reductions let LLVM compare the whole column segment in parallel.
            // Above both fluid and aquifer bounds only positive density can write.
            if bottom >= air_from && !ds.iter().fold(false, |any, &d| any | (d > 0.0)) {
                continue;
            }
            let sec = &mut sections[s];
            let words = &mut data[s * 256..][..256];
            if solid != f.air && ds.iter().fold(true, |all, &d| all & (d > 0.0)) {
                let id = sec.id(solid)?;
                sec.histogram[id as usize] += 16;
                let packed = id << shift;
                for row in words.chunks_exact_mut(16) {
                    row[col >> 4] |= packed;
                }
                changes += 16;
                let flags = f.tab.hm_flags[solid as usize];
                if top0 == i.min_y && flags & mask0 != 0 { top0 = bottom + 16; }
                if top1 == i.min_y && flags & mask1 != 0 { top1 = bottom + 16; }
                continue;
            }
            for (ly, &d) in ds.iter().enumerate().rev() {
                let y = bottom + ly as i32;
                let (state, schedule) = if d > 0.0 {
                    (solid, false)
                } else {
                    let state = f.compute_substance(x, y, z, d as f64).unwrap_or(solid);
                    if f.error != 0 {
                        return Err(f.error);
                    }
                    (state, f.should_schedule)
                };
                if state == f.air {
                    continue;
                }
                let id = sec.id(state)?;
                sec.histogram[id as usize] += 1;
                words[ly * 16 + (col >> 4)] |= id << shift;
                changes += 1;
                // Descending writes into air: first opaque block wins independently for each map.
                let flags = f.tab.hm_flags[state as usize];
                if top0 == i.min_y && flags & mask0 != 0 { top0 = y + 1; }
                if top1 == i.min_y && flags & mask1 != 0 { top1 = y + 1; }
                if schedule && f.tab.flags[state as usize] & F_FLUID != 0 {
                    *pp.get_mut(scheduled).ok_or(ERR_OVERFLOW)? = col as i32 | ((y - i.min_y) << 8);
                    scheduled += 1;
                }
            }
        }
        hm[col] = top0;
        hm[col + 256] = top1;
    }
    unsafe {
        for (s, sec) in sections.iter().enumerate() {
            if sec.len == 1 {
                *i.out_sec_kind.add(s) = crate::surface::SEC_UNCHANGED;
                continue;
            }
            // Unwritten positions are Blocks.AIR and contribute to none of the counts.
            crate::palette::write_counts(i.out_counts, s, f.tab, &sec.palette[..sec.len], &sec.histogram);
            *i.out_sec_kind.add(s) = 1 | (4 << 16);
            *i.out_sec_data_off.add(s) = (s * 256) as i32;
            *i.out_sec_pal_off.add(s) = (s * 16) as i32;
            *i.out_sec_pal_len.add(s) = sec.len as i32;
            std::ptr::copy_nonoverlapping(sec.palette.as_ptr(), i.out_pal.add(s * 16).cast(), sec.len);
        }
        *i.out_counts = scheduled as i32;
        *i.out_counts.add(1) = changes;
    }
    Ok(changes)
}

pub unsafe fn fill(inp: &FillInput) -> i32 {
    unsafe { fill_impl(inp, None, None, None, None) }
}

unsafe fn fill_impl<'a>(
    inp: &'a FillInput,
    scalar_aquifer: Option<AquiferScalars<'a>>,
    raw_quart_top: Option<AquiferRawTop<'a>>,
    exclusion_aquifer: Option<AquiferExclusion<'a>>,
    quart_snapshot: Option<QuartSnapshot<'a>>,
) -> i32 {
    let Some(tab) = BLOCKS.get() else { return ERR_UNSUPPORTED };
    if !(0..=NATIVE_QUART_BATCH).contains(&inp.aquifer) {
        return ERR_UNSUPPORTED;
    }
    let h = inp.height as usize;
    if inp.vol_size_y <= 0 || inp.vol_min_y < inp.min_y || inp.vol_min_y + inp.vol_size_y > inp.min_y + inp.height {
        return ERR_UNSUPPORTED;
    }
    let n_states = tab.block_of.len() as i32;
    for s in [inp.default_block, inp.air, inp.lava_state, inp.default_fluid] {
        if s < 0 || s >= n_states {
            return ERR_BAD_INPUT;
        }
    }
    let t_start = std::time::Instant::now();
    let sec_in = SecIn {
        count: inp.section_count,
        height: inp.height,
        bits: inp.sec_bits,
        pal_off: inp.sec_pal_off,
        pal_len: inp.sec_pal_len,
        data_off: inp.sec_data_off,
        pal_ids: inp.pal_ids,
        data: inp.data,
    };
    let grid_len = if inp.aquifer != 0 {
        if inp.grid_size_x <= 0 || inp.grid_size_y <= 0 || inp.grid_size_z <= 0 {
            return ERR_BAD_INPUT;
        }
        (inp.grid_size_x * inp.grid_size_y * inp.grid_size_z) as usize
    } else {
        0
    };
    let air = inp.air as u32;
    let mut aquifer_scratch = AquiferScratchLease::take(grid_len);
    let mut f = Fill {
        inp,
        tab,
        air,
        lava_status: FluidStatus { level: LAVA_LEVEL, state: inp.lava_state as u32 },
        sea_status: FluidStatus { level: inp.sea_level, state: inp.default_fluid as u32 },
        lava_below: LAVA_LEVEL.min(inp.sea_level),
        global_lava: if inp.aquifer == 0 {
            GlobalLava::default()
        } else {
            #[cfg(feature = "stats")]
            GLOBAL_LAVA_WITNESS[0].fetch_add(3, std::sync::atomic::Ordering::Relaxed);
            GlobalLava::classify(
                tab.block_of[inp.lava_state as usize], tab.block_of[inp.default_fluid as usize],
                tab.block_of[air as usize], inp.lava_block,
            )
        },
        factory: PositionalFactory { seed_lo: inp.aq_seed_lo, seed_hi: inp.aq_seed_hi },
        locations: &mut aquifer_scratch.values.locations,
        statuses: &mut aquifer_scratch.values.statuses,
        quart_surfaces: native_quart_surface(inp.aquifer).then(|| QuartSurfaces {
            seeded: if inp.aquifer == NATIVE_QUART_BATCH && quart_snapshot.is_none() {
                SeededQuarts::from_grid(inp.min_grid_x, inp.grid_size_x, inp.min_grid_z, inp.grid_size_z)
            } else {
                None
            },
            ..QuartSurfaces::default()
        }),
        scalar_aquifer,
        raw_quart_top,
        exclusion_aquifer,
        quart_snapshot,
        cold_cells: None,
        picker_edges_verified: false,
        should_schedule: false,
        error: 0,
        cell_key: (i32::MIN, i32::MIN, i32::MIN),
        n_full: 0,
        n_loads: 0,
        cells: [0; 12],
        nearest: [[0; 16]; 4],
    };

    let hm_types = unsafe { std::slice::from_raw_parts(inp.hm_types, 2) };
    let hm = unsafe { std::slice::from_raw_parts_mut(inp.hm_values, 512) };
    let pp = unsafe { std::slice::from_raw_parts_mut(inp.out_pp, inp.out_pp_cap.max(0) as usize) };
    let mut n_pp = 0usize;
    let density = unsafe { std::slice::from_raw_parts(inp.density, 256 * inp.vol_size_y as usize) };
    if unsafe { is_fresh(inp, hm) } {
        let n = match unsafe { fill_fresh(&mut f, density, hm, hm_types, pp) } {
            Ok(n) => n,
            Err(e) => return e,
        };
        crate::surface::stat(14, t_start.elapsed().as_nanos() as u64);
        crate::surface::stat(16, 1);
        crate::surface::stat(17, f.n_full);
        crate::surface::stat(18, n as u64);
        crate::surface::stat(19, f.n_loads);
        return n;
    }
    let mut blocks = crate::scratch::BLOCKS.take();
    let mut non_empty = crate::scratch::NON_EMPTY.take();
    if let Err(e) = unsafe { decode_sections(&sec_in, &tab.flags, &mut blocks, &mut non_empty) } {
        return e;
    }
    let mut changes = crate::scratch::CHANGES.take();
    changes.clear();
    changes.reserve(2 * 256 * inp.vol_size_y as usize);
    let default_block = inp.default_block as u32;
    let min_y = inp.min_y;
    let (bit0, bit1) = (hm_types[0] as u32, hm_types[1] as u32);
    let (hm0, hm1) = hm.split_at_mut(256);

    for z in 0..16usize {
        let block_z = inp.chunk_min_z + z as i32;
        for x in 0..16usize {
            let block_x = inp.chunk_min_x + x as i32;
            let col = x + z * 16;
            let base = (x + z * 16) * inp.vol_size_y as usize;
            for yi in (0..inp.vol_size_y as usize).rev() {
                let block_y = inp.vol_min_y + yi as i32;
                let d = density[base + yi] as f64;
                let state = f.compute_substance(block_x, block_y, block_z, d).unwrap_or(default_block);
                if f.error != 0 {
                    return f.error;
                }
                if state != air {
                    let yrel = (block_y - min_y) as usize;
                    let column = &mut blocks[col * h..col * h + h];
                    column[yrel] = state;
                    changes.push(col as i32 | (yrel as i32) << 8);
                    changes.push(state as i32);
                    let flags = tab.hm_flags[state as usize];
                    heightmap_update(hm0, col, block_y, flags >> bit0 & 1 != 0, min_y, column, &tab.hm_flags, bit0);
                    heightmap_update(hm1, col, block_y, flags >> bit1 & 1 != 0, min_y, column, &tab.hm_flags, bit1);
                    if f.should_schedule && tab.flags[state as usize] & F_FLUID != 0 {
                        if n_pp == pp.len() {
                            return ERR_OVERFLOW;
                        }
                        pp[n_pp] = col as i32 | (yrel as i32) << 8;
                        n_pp += 1;
                    }
                }
            }
        }
    }
    let t_loop = std::time::Instant::now();
    crate::surface::stat(14, (t_loop - t_start).as_nanos() as u64);
    let out = SecOut {
        counts: inp.out_counts,
        kind: inp.out_sec_kind,
        pal_off: inp.out_sec_pal_off,
        pal_len: inp.out_sec_pal_len,
        data_off: inp.out_sec_data_off,
        pal: inp.out_pal,
        pal_cap: inp.out_pal_cap,
        data: inp.out_data,
        data_cap: inp.out_data_cap,
    };
    if let Err(e) = unsafe { crate::palette::build_sections(&sec_in, &out, tab, &changes) } {
        return e;
    }
    crate::surface::stat(15, t_loop.elapsed().as_nanos() as u64);
    crate::surface::stat(16, 1);
    crate::surface::stat(17, f.n_full);
    crate::surface::stat(18, (changes.len() / 2) as u64);
    crate::surface::stat(19, f.n_loads);
    unsafe {
        *inp.out_counts = n_pp as i32;
        *inp.out_counts.add(1) = (changes.len() / 2) as i32;
    }
    let n = (changes.len() / 2) as i32;
    crate::scratch::BLOCKS.set(blocks);
    crate::scratch::NON_EMPTY.set(non_empty);
    crate::scratch::CHANGES.set(changes);
    n
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn aquifer_scratch_has_separate_nested_leases_and_bounded_empty_retention() {
        let mut outer = AquiferScratchLease::take(16);
        outer.values.locations[0] = [11, -21, 31];
        outer.values.statuses[0] = Some(FluidStatus { level: -33, state: 12 });
        let outer_ptr = outer.values.locations.as_ptr();
        {
            let mut nested = AquiferScratchLease::take(16);
            assert_ne!(outer_ptr, nested.values.locations.as_ptr());
            assert!(nested.values.locations.iter().all(|&p| p == EMPTY_AQUIFER_LOCATION));
            assert!(nested.values.statuses.iter().all(Option::is_none));
            nested.values.locations[0] = [90, 91, 92];
        }
        assert_eq!(outer.values.locations[0], [11, -21, 31]);
        assert_eq!(outer.values.statuses[0].unwrap().level, -33);
        drop(outer);

        let idle = AQUIFER_SCRATCH.take();
        assert!(idle.locations.is_empty() && idle.statuses.is_empty());
        assert!(idle.capacity_bytes() <= MAX_RETAINED_AQUIFER_BYTES);
        assert_eq!(idle.locations.as_ptr(), outer_ptr);
        AQUIFER_SCRATCH.set(idle);
        // Do not take or replace the existing stock allocation for oversized/disabled worlds.
        for len in [0, MAX_RETAINED_AQUIFER_BYTES / AQUIFER_CELL_BYTES + 1] {
            let fit = AquiferScratchLease::take(len);
            assert!(!fit.pooled);
            drop(fit);
        }
        let next = AquiferScratchLease::take(16);
        assert_eq!(next.values.locations.as_ptr(), outer_ptr);
        assert!(next.values.locations.iter().all(|&p| p == EMPTY_AQUIFER_LOCATION));
        assert!(next.values.statuses.iter().all(Option::is_none));
    }

    #[test]
    fn fill_grid_error_returns_and_reinitializes_the_real_scratch_lease() {
        static CALLS: std::sync::atomic::AtomicUsize = std::sync::atomic::AtomicUsize::new(0);
        extern "C" fn callback(op: i32, _: i32, _: i32, _: i32, _: i32) -> f64 {
            if op == OP_AQ_STATUS { CALLS.fetch_add(1, std::sync::atomic::Ordering::Relaxed); }
            0.0
        }
        let _ = BLOCKS.get_or_init(|| BlockTable {
            flags: vec![crate::surface::F_AIR, 0, crate::surface::F_FLUID | crate::surface::F_WATER, crate::surface::F_FLUID],
            block_of: vec![0, 1, 2, 3], hm_flags: vec![0; 4], global_bits: 4,
        });
        let density = [-10.0f32; 4096];
        let [off, one, air] = [0, 1, 0];
        let hm_types = [0, 1];
        let mut hm = [0; 512];
        let mut out_counts = [i32::MIN; 8];
        let (mut sec_kind, mut sec_pal_off, mut sec_pal_len, mut sec_data_off) = (0, 0, 0, 0);
        let mut out_pal = [0; 16];
        let source_words = [0i64; 256];
        let mut out_data = [0i64; 256];
        let mut out_pp = [0; 8];
        let cb_out = [63.0, 2.0, 0.0, 0.0];
        let mut i = FillInput {
            min_y: 0, height: 16, section_count: 1, chunk_min_x: 0, chunk_min_z: 0,
            sec_bits: &off, sec_pal_off: &off, sec_pal_len: &one, sec_data_off: &off, pal_ids: &air, data: source_words.as_ptr(),
            vol_min_y: 0, vol_size_y: 16, density: density.as_ptr(), default_block: 1, air: 0,
            water_block: 2, lava_block: 3, lava_state: 3, sea_level: 63, default_fluid: 2, aquifer: 1,
            min_grid_x: -1, min_grid_y: -1, min_grid_z: -1, grid_size_x: 2, grid_size_y: 4, grid_size_z: 2,
            skip_sampling_above_y: 64, aq_seed_lo: 11, aq_seed_hi: 19,
            hm_types: hm_types.as_ptr(), hm_values: hm.as_mut_ptr(), out_sec_kind: &mut sec_kind, out_sec_pal_off: &mut sec_pal_off,
            out_sec_pal_len: &mut sec_pal_len, out_sec_data_off: &mut sec_data_off, out_pal: out_pal.as_mut_ptr(),
            out_pal_cap: 16, out_data: out_data.as_mut_ptr(), out_data_cap: 256, out_pp: out_pp.as_mut_ptr(), out_pp_cap: 8,
            out_counts: out_counts.as_mut_ptr(), callback, cb_out: cb_out.as_ptr(),
        };
        // Grid x=-1 works for the first five columns, then x=5 reaches an invalid
        // neighbor window. This is a real Fill failure after lazy status reads, not a mocked Drop.
        assert_eq!(unsafe { fill(&i) }, ERR_UNSUPPORTED);
        assert!(CALLS.load(std::sync::atomic::Ordering::Relaxed) > 0);
        assert_eq!(out_counts, [i32::MIN; 8]);
        let previous = AQUIFER_SCRATCH.take();
        assert!(previous.locations.is_empty() && previous.statuses.is_empty());
        assert!(previous.locations.capacity() >= 16 && previous.statuses.capacity() >= 16);
        let prev_ptr = previous.locations.as_ptr();
        AQUIFER_SCRATCH.set(previous);
        // Different seed and a valid 2x4x2 window. The same memory must be reused
        // and statuses fetched again; poisoned state from the failure may not remain.
        i.chunk_min_x = 5;
        i.chunk_min_z = 5;
        i.min_grid_x = 0;
        i.min_grid_z = 0;
        i.aq_seed_lo = 1234;
        let before = CALLS.load(std::sync::atomic::Ordering::Relaxed);
        assert_eq!(unsafe { fill(&i) }, 4096);
        assert!(CALLS.load(std::sync::atomic::Ordering::Relaxed) > before);
        assert_eq!(out_counts[1], 4096);
        let returned = AQUIFER_SCRATCH.take();
        assert_eq!(returned.locations.as_ptr(), prev_ptr);
        assert!(returned.locations.is_empty() && returned.statuses.is_empty());
    }

    #[test]
    fn quart_snapshot_copies_exact_cache_values_and_never_reads_off_grid() {
        let bounds = SeededQuarts::from_grid(-2, 1, 5, 1).unwrap();
        let width = quart_extent(bounds.min_x, bounds.max_x).unwrap();
        assert_eq!(width, 3);
        assert_eq!(quart_extent(bounds.min_z, bounds.max_z), Some(3));
        assert_eq!(quart_extent(0, -4), None);
        assert_eq!(quart_extent(0, 5), None);
        let mut counts = [0, 0];
        let levels = [i32::MIN, -5, -17, 0, 21, 7, 3, 62, i32::MAX];
        let mut snapshot = QuartSnapshot { bounds, width, levels: &levels, counts: Some(&mut counts) };
        assert_eq!(snapshot.lookup(-32, 80), Some(i32::MIN));
        assert_eq!(snapshot.lookup(-32, 84), Some(0));
        assert_eq!(snapshot.lookup(-24, 88), Some(i32::MAX));
        for (x, z) in [(-36, 80), (-20, 88), (-31, 80), (-24, 92), (i32::MAX, i32::MIN)] {
            assert_eq!(snapshot.lookup(x, z), None);
            snapshot.skipped_peek();
        }
        assert_eq!(counts, [3, 5]);
    }

    #[test]
    fn aquifer_exclusion_binding_matches_the_versioned_java_layout() {
        assert_eq!(std::mem::offset_of!(AquiferExclusionBinding, graph), 0);
        assert_eq!(std::mem::offset_of!(AquiferExclusionBinding, depth_root), 32);
        assert_eq!(std::mem::size_of::<AquiferExclusionBinding>(), 40);
    }

    #[test]
    fn aquifer_raw_top_binding_matches_the_versioned_java_layout() {
        assert_eq!(std::mem::offset_of!(AquiferRawTopBinding, program), 0);
        assert_eq!(std::mem::offset_of!(AquiferRawTopBinding, root), 8);
        assert_eq!(std::mem::offset_of!(AquiferRawTopBinding, slot_count), 12);
        assert_eq!(std::mem::offset_of!(AquiferRawTopBinding, modes), 16);
        assert_eq!(std::mem::offset_of!(AquiferRawTopBinding, values), 24);
        assert_eq!(std::mem::size_of::<AquiferRawTopBinding>(), 32);
    }

    #[test]
    fn cold_cells_require_native_quart_ability_and_exact_dry_metadata() {
        for (tag, verify, cold) in [(0.0, false, false), (2.0, true, false), (3.0, false, true), (4.0, true, true)] {
            let (meta, got_cold) = FreshCell::read(NATIVE_QUART_SURFACE, tag, -100.0).ok().unwrap();
            assert_eq!((meta.dry, meta.verify, got_cold), (-100, verify, cold));
        }
        assert_eq!(FreshCell::read(NATIVE_CELL_STATUS, 4.0, -100.0).err(), Some(ERR_UNSUPPORTED));
        assert_eq!(FreshCell::read(NATIVE_QUART_BATCH, 3.0, 0.5).err(), Some(ERR_BAD_INPUT));
        assert_eq!(FreshCell::read(NATIVE_QUART_BATCH, 5.0, -100.0).err(), Some(ERR_UNSUPPORTED));
    }

    #[test]
    fn aquifer_scalar_transport_has_four_fixed_bindings_and_nullable_lanes() {
        assert_eq!(std::mem::offset_of!(AquiferScalarBinding, stack), 0);
        assert_eq!(std::mem::offset_of!(AquiferScalarBinding, xz_scale), 8);
        assert_eq!(std::mem::offset_of!(AquiferScalarBinding, y_scale), 16);
        assert_eq!(std::mem::size_of::<[AquiferScalarBinding; SCALAR_LANES]>(), 96);
        let blank = AquiferScalarBinding { stack: std::ptr::null(), xz_scale: 0.0, y_scale: 0.0 };
        assert_eq!(blank.sample(1, 2, 3), None);
        let lanes = [AquiferNoise::Barrier, AquiferNoise::Floodedness, AquiferNoise::Spread, AquiferNoise::Lava];
        assert_eq!(lanes.map(|k| k as usize), [0, 1, 2, 3]);
        assert_eq!(lanes.map(AquiferNoise::callback_op), [13, 18, 19, 20]);
    }

    #[test]
    fn stock_picker_switches_at_lower_of_fixed_lava_and_configured_sea() {
        let lava = FluidStatus { level: LAVA_LEVEL, state: 42 };
        for sea_level in [63, LAVA_LEVEL, -60] {
            let sea = FluidStatus { level: sea_level, state: 43 };
            let boundary = LAVA_LEVEL.min(sea_level);
            let below = stock_fluid_at(boundary - 1, boundary, lava, sea);
            let at = stock_fluid_at(boundary, boundary, lava, sea);
            let above = stock_fluid_at(sea_level + 1, boundary, lava, sea);
            assert_eq!((below.level, below.state, below.at(boundary - 1, 0)), (LAVA_LEVEL, 42, 42));
            assert_eq!((at.level, at.state, at.at(boundary, 0)), (sea_level, 43, if boundary < sea_level { 43 } else { 0 }));
            assert_eq!((above.level, above.state, above.at(sea_level + 1, 0)), (sea_level, 43, 0));
        }
    }

    #[test]
    fn surface_quarts_share_first_values_including_negative_and_extreme_coordinates() {
        let mut cache = QuartSurfaces::default();
        let no_band = |_, _, _| panic!("no constructor batch in legacy mode");
        let no_compare = None::<fn(i32, i32) -> Result<i32, i32>>;
        assert_eq!(cache.get_or_try_insert(-1, -5, no_band, |qx, qz| {
            assert_eq!((qx, qz), (-4, -8));
            Ok(-23)
        }, no_compare), Ok(-23));
        assert_eq!(cache.get_or_try_insert(-4, -8, no_band, |_, _| panic!("duplicate quart probe"), no_compare), Ok(-23));
        assert_eq!(cache.get_or_try_insert(-4, -4, no_band, |_, _| Err(ERR_AQ_MISMATCH), no_compare), Err(ERR_AQ_MISMATCH));
        assert_eq!(cache.get_or_try_insert(-4, -3, no_band, |qx, qz| {
            assert_eq!((qx, qz), (-4, -4));
            Ok(i32::MIN)
        }, no_compare), Ok(i32::MIN));
        assert_eq!(cache.get_or_try_insert(i32::MAX, i32::MIN, no_band, |qx, qz| {
            assert_eq!((qx, qz), (i32::MAX - 3, i32::MIN));
            Ok(0)
        }, no_compare), Ok(0));
    }

    #[test]
    fn batches_only_inside_original_inclusive_constructor_rectangle() {
        let field = SeededQuarts::from_grid(-2, 3, -5, 3).unwrap();
        assert_eq!(field.band(-32, -80), Some((-32, 4)));
        assert_eq!(field.band(-20, -80), Some((-32, 4)));
        assert_eq!(field.band(8, -44), Some((0, 3)));
        assert_eq!(field.band(12, -48), None);
        assert_eq!(field.band(-36, -80), None);
        assert_eq!(field.band(8, -36), None);
        assert_eq!(field.band(8, -84), None);
        assert!(SeededQuarts::from_grid(i32::MAX, 2, 0, 1).is_none());
        assert!(SeededQuarts::from_grid(0, 0, 0, 1).is_none());
        let end = SeededQuarts::from_grid(i32::MAX / 16, 1, i32::MIN / 16, 1).unwrap();
        assert_eq!(end.band(i32::MAX - 7, i32::MIN), Some((i32::MAX - 15, 3)));
    }

    #[test]
    fn missing_lane_uses_one_scalar_and_unused_lanes_never_call_the_java_oracle() {
        let mut cache = QuartSurfaces {
            seeded: SeededQuarts::from_grid(-2, 3, -5, 3),
            ..QuartSurfaces::default()
        };
        let no_band = |_, _, _| panic!("unneeded constructor batch");
        let no_sample = |_, _| panic!("unneeded scalar sample");
        assert_eq!(cache.get_or_try_insert(-19, -79, |x, z, lanes| {
            assert_eq!((x, z, lanes), (-32, -80, 4));
            Ok([Some(9), None, Some(14), Some(i32::MIN)])
        }, no_sample, Some(|x, z| {
            assert_eq!((x, z), (-19, -79));
            Ok(i32::MIN)
        })), Ok(i32::MIN));
        assert_eq!(cache.get_or_try_insert(-27, -77, no_band, |x, z| {
            assert_eq!((x, z), (-28, -80));
            Ok(-12)
        }, Some(|_, _| Ok(-12))), Ok(-12));
        assert_eq!(cache.get_or_try_insert(-24, -80, no_band, no_sample, Some(|_, _| Ok(15))), Err(ERR_AQ_MISMATCH));
        assert_eq!(cache.get_or_try_insert(-20, -80, no_band, no_sample, Some(|_, _| panic!("duplicate comparison"))), Ok(i32::MIN));
        assert!(!cache.levels[&(-32, -80)].checked);
    }

    #[test]
    fn quart_mth_floor_matches_widen_floor_narrow_semantics() {
        for (value, expected) in [
            (96.75f32, 96), (-10.25, -11), (-0.0, 0), (0.0, 0),
            (-f32::from_bits(1), -1), (f32::from_bits(1), 0),
            (f32::MAX, i32::MAX), (-f32::MAX, i32::MIN),
            (f32::INFINITY, i32::MAX), (f32::NEG_INFINITY, i32::MIN), (f32::NAN, 0),
        ] {
            assert_eq!(floor_java_float_bits(value.to_bits() as i32), expected, "{value:?}");
        }
        assert_eq!(exact_i32(2_147_483_647.0), Ok(i32::MAX));
        assert_eq!(exact_i32(2_147_483_648.0), Err(ERR_BAD_INPUT));
        assert_eq!(exact_i32(0.5), Err(ERR_BAD_INPUT));
        assert_eq!(exact_i32(f64::NAN), Err(ERR_BAD_INPUT));
    }

    #[test]
    fn aquifer_window_indices_match_all_twelve_legacy_checks_in_order() {
        let min = [-9, -5, 12];
        for size in [[1, 2, 1], [2, 3, 2], [3, 34, 3], [5, 8, 6]] {
            for x in min[0] - 1..=min[0] + size[0] {
                for y in min[1] - 1..=min[1] + size[1] {
                    for z in min[2] - 1..=min[2] + size[2] {
                        let mut old = Vec::new();
                        for dx in 0..2 {
                            for dy in 0..3 {
                                for dz in 0..2 {
                                    let [cx, cy, cz] = [x + dx - min[0], y + dy - min[1], z + dz - min[2]];
                                    if cx >= 0 && cy >= 0 && cz >= 0 && cx < size[0] && cy < size[1] && cz < size[2] {
                                        old.push(((cy * size[2] + cz) * size[0] + cx) as usize);
                                    }
                                }
                            }
                        }
                        match cell_window(min, size, [x, y, z]) {
                            None => assert_ne!(old.len(), 12),
                            Some(base) => {
                                let row = size[0] as usize;
                                let plane = row * size[2] as usize;
                                let new = (0..2).flat_map(|dx| (0..3).flat_map(move |dy|
                                    (0..2).map(move |dz| base + dx + dy * plane + dz * row))).collect::<Vec<_>>();
                                assert_eq!(old, new, "{size:?} {x},{y},{z}");
                            }
                        }
                    }
                }
            }
        }
    }

    #[test]
    fn global_lava_publishes_original_actual_block_membership_even_for_aliases() {
        let states = [3, 6, 9];
        let target = 5;
        for shared in 0..8 {
            let blocks = [1, 2, 4].map(|bit| if shared & bit != 0 { target } else { 7 });
            let flags = GlobalLava::classify(blocks[0], blocks[1], blocks[2], target as i32);
            for sea in [i32::MIN, -55, -54, -53, 63, i32::MAX] {
                let lava = FluidStatus { level: LAVA_LEVEL, state: states[0] };
                let fluid = FluidStatus { level: sea, state: states[1] };
                let air = states[2];
                for y in [i32::MIN, -55, -54, -53, sea.saturating_sub(1), sea, sea.saturating_add(1), i32::MAX] {
                    let actual = stock_fluid_at(y, sea.min(LAVA_LEVEL), lava, fluid).at(y, air);
                    let block = blocks[states.iter().position(|&state| state == actual).unwrap()];
                    assert_eq!(flags.at(y, sea.min(LAVA_LEVEL), sea), block == target, "{sea}/{y}/{shared}");
                }
            }
        }
    }

    #[test]
    fn similarity_predicates_match_wrapping_java_math_in_every_packed_distance_delta() {
        let check = |d1: i32, d2: i32| {
            let delta = d2.wrapping_sub(d1);
            let original = similarity(d1, d2);
            assert_eq!(has_no_similarity(delta), original <= 0.0, "{d1}/{d2}");
            assert_eq!(may_update_flow(delta), original >= FLOWING_UPDATE_SIMILARITY, "{d1}/{d2}");
        };
        for delta in -4095..=4095 { check(0, delta); }
        for d1 in [i32::MIN, i32::MAX] {
            for delta in [i32::MIN, i32::MAX, -1, 0, 24, 25, 44, 45] {
                check(d1, d1.wrapping_add(delta));
            }
        }
        assert_eq!(similarity(0, 25).to_bits(), 0.0f64.to_bits());
        assert!(may_update_flow(44));
        assert!(!may_update_flow(45));
    }

    #[test]
    fn pressure_identical_status_is_positive_zero_without_registry_or_nan_barrier_access() {
        let no_noise = || panic!("original same-pressure path must not fetch barrier");
        for y in [i32::MIN, -64, -54, 0, 63, 319, i32::MAX] {
            for level in [i32::MIN, -54, 0, 63, i32::MAX] {
                let status = FluidStatus { level, state: 42 };
                for mut barrier in [f64::from_bits(0x7ff8_0000_0000_002a), -0.0, 0.25] {
                    let before = barrier.to_bits();
                    let result = pressure_for_pair(y, 0, 71, 72, &[], &mut barrier, status, status, no_noise);
                    assert_eq!(result.to_bits(), 0);
                    assert_eq!(barrier.to_bits(), before);
                }
            }
        }
        let blocks = [90, 71, 72];
        let status = FluidStatus { level: 0, state: 1 };
        let mut barrier = f64::NAN;
        // Equal configured block IDs must still follow the original opposing-fluid predicate.
        assert_eq!(pressure_for_pair(-1, 0, 71, 71, &blocks, &mut barrier, status, status, no_noise), 2.0);
        assert_eq!(pressure_for_pair(0, 0, 71, 71, &blocks, &mut barrier, status, status, no_noise).to_bits(), 0);
        assert!(barrier.is_nan());
        let one_higher = FluidStatus { level: 1, state: 1 };
        let near = pressure_for_pair(0, 0, 71, 72, &blocks, &mut barrier, one_higher, status, || 0.125);
        assert_eq!(near.to_bits(), (2.0f64 * (0.125 + 3.5 / 3.0)).to_bits());
        assert_eq!(barrier.to_bits(), 0.125f64.to_bits());
        assert_eq!(pressure_for_pair(0, 0, 71, 72, &blocks, &mut barrier, one_higher, status, no_noise).to_bits(), near.to_bits());
        barrier = f64::from_bits(0x7ff8_0000_0000_002a);
        assert!(pressure_for_pair(319, 0, 71, 72, &blocks, &mut barrier, one_higher, status, no_noise) < -2.0);
        assert_eq!(barrier.to_bits(), 0x7ff8_0000_0000_002a);
    }

    #[test]
    fn pressure_block_pair_shortcuts_preserve_the_original_opposition_and_read_order() {
        // Both narrow fluids, an air state, other states, and distinct block states
        // of the same fluid. Also exercise custom/aliased (even negative) block IDs.
        let block_of = [90, 71, 72, 18, 71, 72, u32::MAX];
        for (lava, water) in [(71, 72), (72, 71), (71, 71), (90, 90), (90, 18), (-1, 72), (-1, -1)] {
            for first in 0..block_of.len() as u32 {
                for second in 0..block_of.len() as u32 {
                    let mut old_reads = Vec::new();
                    let mut lookup = |state: u32, block: i32| {
                        old_reads.push((state, block));
                        block_of[state as usize] == block as u32
                    };
                    let expected = !((!lookup(first, lava) || !lookup(second, water))
                        && (!lookup(first, water) || !lookup(second, lava)));
                    let mut new_reads = Vec::new();
                    let actual = opposing_fluids(first, second, lava, water, |state, block| {
                        new_reads.push((state, block));
                        block_of[state as usize] == block as u32
                    });
                    assert_eq!(actual, expected);
                    if first == second && lava != water {
                        assert!(new_reads.is_empty() && !actual);
                    } else {
                        assert_eq!(new_reads, old_reads);
                    }
                }
            }
        }
    }

    #[test]
    fn aquifer_ranks_match_scalar_insertion() {
        // Extremal offsets, ties on all twelve candidates, and mixed cells.
        let mut seed = 42u32;
        let mut next = |range: u32| {
            seed = seed.wrapping_mul(1664525).wrapping_add(1013904223);
            (seed % range) as i32
        };
        for case in 0..1024 {
            let mut cells = [(0, 0, 0); 12];
            let mut nearest = [[i16::MAX; 16]; 4];
            for (k, cell) in cells.iter_mut().enumerate() {
                *cell = match case {
                    0 => (-20, -11, 20),
                    1 => (20, 21, -20),
                    _ => (next(41) - 20, next(33) - 11, next(41) - 20),
                };
                let (dx, dy, dz) = *cell;
                rank_cell(&mut nearest, k, dx, dy as i16, dz);
            }
            for y in 0..12 {
                let mut expected = Vec::new();
                for (k, &(dx, dy, dz)) in cells.iter().enumerate() {
                    let distance = dx * dx + (dy - y) * (dy - y) + dz * dz;
                    let at = expected.partition_point(|&(d, _)| d < distance);
                    expected.insert(at, (distance, k));
                }
                for (rank, &(d, k)) in nearest.iter().zip(&expected) {
                    let key = rank[y as usize];
                    assert_eq!(((key >> 4) as i32, 15 - (key & 15) as usize), (d, k));
                }
            }
        }
    }

    #[test]
    fn ranked_vertical_table_and_non_stock_formula_keep_all_sixteen_packed_lanes() {
        let sequences = (-12..=22).chain([-44, 44, 45]);
        for dy0 in sequences {
            // Same geometric distances for every candidate: every rank is a tie.
            let mut candidate = [[i16::MAX; 16]; 4];
            let mut old = candidate;
            for k in 0..12 {
                rank_cell(&mut candidate, k, 0, dy0, 0);
                rank_formula(&mut old, 15 - k as i16, dy0);
                assert_eq!(candidate, old, "dy0={dy0} insert={k}");
            }
            for (r, keys) in candidate.iter().enumerate() {
                for (lane, &key) in keys.iter().enumerate() {
                    let dy = dy0 - lane as i16;
                    assert_eq!(key, ((dy * dy) << 4) | (4 + r as i16));
                }
            }
        }
    }

    #[test]
    fn fresh_palette_keeps_air_and_first_seen_order() {
        let mut sec = FreshSection { histogram: [0; 16], palette: [7; 16], len: 1, last: (7, 0) };
        for (state, id) in [(12, 1), (12, 1), (5, 2), (7, 0), (12, 1)] {
            assert_eq!(sec.id(state), Ok(id));
        }
        assert_eq!(&sec.palette[..sec.len], &[7, 12, 5]);
        for id in 3..16 {
            assert_eq!(sec.id(id + 100), Ok(id as u64));
        }
        assert_eq!(sec.id(200), Err(ERR_UNSUPPORTED));
        assert_eq!(sec.id(5), Ok(2));
    }
}
