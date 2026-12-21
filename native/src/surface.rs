//! Native port of `MaterialSystem.buildSurface` (Minecraft 26.3).
//!
//! The chunk's block states are decoded once into a flat column-major array; the material rule tree is
//! evaluated with a plain `match` over an arena instead of a tree of megamorphic lambdas. Everything that is
//! not available natively (some noise/density handles and the JVM biome temperature cache) is fetched lazily
//! through a callback into Java, in the same query order as the original implementation.

mod badlands;
mod clay_bands;
mod iceberg;
mod temperature;

use crate::program::{Cond, CondId, FOLD_ALWAYS, FOLD_NEVER, Program, Rule, RuleId, Spec};
use crate::random::PositionalFactory;
use std::cell::{Cell, RefCell};
use std::collections::HashMap;
use std::rc::Rc;
use std::sync::OnceLock;

/// Biome values returned by Java are `id | kind << 24`.
pub const BIOME_ID_MASK: u32 = 0x00FF_FFFF;
pub const BIOME_KIND_ERODED_BADLANDS: u32 = 1;
pub const BIOME_KIND_FROZEN_OCEAN: u32 = 2;

// ---- block state flags (filled once from Java) ----
pub const F_AIR: u8 = 1; // BlockState.isAir()
pub const F_FLUID: u8 = 2; // !getFluidState().isEmpty()
pub const F_WATER: u8 = 4; // is(Blocks.WATER)
pub const F_AIR_BLOCK: u8 = 8; // is(Blocks.AIR)
pub const F_TICK_BLOCK: u8 = 16;
pub const F_TICK_FLUID: u8 = 32;

pub struct BlockTable {
    pub flags: Vec<u8>,
    pub block_of: Vec<u32>,
    /// bit t = `Heightmap.Types.values()[t].isOpaque().test(state)`
    pub hm_flags: Vec<u8>,
    /// `Mth.ceillog2(Block.BLOCK_STATE_REGISTRY.size())`, the global palette's bits in memory
    pub global_bits: u32,
}

pub static BLOCKS: OnceLock<BlockTable> = OnceLock::new();

/// Stand-in for `Blocks.VOID_AIR`, returned for reads outside the build height.
const VOID_AIR: u32 = u32::MAX;

// ---- callback ops (implemented in NativeSurface.java) ----
pub const OP_NOISE_2D: i32 = 1;
pub const OP_NOISE_3D: i32 = 2;
pub const OP_DENSITY: i32 = 3;
pub const OP_COLD_ENOUGH_TO_SNOW: i32 = 4;
pub const OP_MIN_SURFACE_LEVEL: i32 = 5;
pub const OP_SURFACE_SECONDARY: i32 = 6;
pub const OP_BAND_OFFSET: i32 = 7;
pub const OP_BADLANDS_START: i32 = 8;
pub const OP_ICEBERG: i32 = 9;
pub const OP_NOISE_BIOME: i32 = 10;
/// Fill one 16-block-high slab of a lazily prefilled density buffer: (slot, slab).
pub const OP_DENSITY_SLAB: i32 = 11;
const OP_MIN_SURFACE_BATCH: i32 = 31; // v6 only; disjoint from NativeFill dispatch.
const OP_MIN_SURFACE_PLANE: i32 = 32; // v7 only; disjoint from NativeFill dispatch.

pub type Callback = extern "C" fn(op: i32, a: i32, b: i32, c: i32, d: i32) -> f64;

#[repr(C)]
pub struct SurfaceInput {
    pub min_y: i32,
    pub height: i32,
    pub chunk_min_x: i32,
    pub chunk_min_z: i32,
    pub sea_level: i32,
    pub default_block: i32,
    pub snow_block: i32,
    pub packed_ice: i32,
    pub update_heightmap: i32,
    pub way_below_min_y: i32,
    pub section_count: i32,

    pub sec_bits: *const i32,
    pub sec_pal_off: *const i32,
    pub sec_pal_len: *const i32,
    pub sec_data_off: *const i32,
    pub pal_ids: *const i32,
    pub data: *const i64,

    pub heightmap: *const i32,
    pub surface_depth: *const i32,

    pub biome_zoom_seed: i64,
    pub bq_x0: i32,
    pub bq_y0: i32,
    pub bq_z0: i32,
    pub bq_nx: i32,
    pub bq_ny: i32,
    pub bq_nz: i32,
    pub possible_biomes: *const i32,
    pub possible_biomes_len: i32,

    pub random_seeds: *const i64,
    pub random_slot_count: i32,
    pub noise_random_lo: i64,
    pub noise_random_hi: i64,

    pub dens_size_x: i32,
    pub dens_size_y: i32,
    pub dens_size_z: i32,
    pub dens_min_x: i32,
    pub dens_min_y: i32,
    pub dens_min_z: i32,
    pub dens_ptrs: *const *const f32,
    pub dens_slot_count: i32,

    pub clay_bands: *const i32,
    pub clay_bands_len: i32,

    pub out_changes: *mut i32,
    pub out_changes_cap: i32,
    pub out_final: *mut i32,
    pub out_heightmap: *mut i32,

    pub callback: Callback,
    pub cb_out: *const f64,

    // ---- direct section output (optional; null out_sec_kind = only the change list) ----
    /// Number of heightmap types to maintain (the chunk status's `heightmapsAfter`).
    pub hm_count: i32,
    /// per type: `Heightmap.Types` ordinal (bit index into the hm flag table)
    pub hm_types: *const i32,
    /// per type: 256 first-available heights (index x + z * 16); updated in place
    pub hm_values: *mut i32,
    pub out_sec_kind: *mut i32,
    pub out_sec_pal_off: *mut i32,
    pub out_sec_pal_len: *mut i32,
    pub out_sec_data_off: *mut i32,
    pub out_pal: *mut i32,
    pub out_pal_cap: i32,
    pub out_data: *mut i64,
    pub out_data_cap: i32,
    /// positions marked for post-processing, in order (packed like changes)
    pub out_pp: *mut i32,
    pub out_pp_cap: i32,
    /// [0] = number of post-processing positions
    // v2: four header ints followed by four LevelChunkSection counts per section.
    pub out_counts: *mut i32,
}

/// `out_sec_kind`: -1 = section unchanged; otherwise low 16 bits = the bit count Java's last `onResize` would have looked
/// the configuration up with (`Strategy.getConfigurationForBitCount`), or GLOBAL_KEEP (1000) if the section kept its
/// configuration; high 16 bits = bits per entry the storage was packed with.
/// Section storage of a chunk as exported by Java (see `NativeSurface.Worker.exportSections`).
#[derive(Clone, Copy)]
pub struct SecIn {
    pub count: i32,
    pub height: i32,
    pub bits: *const i32,
    pub pal_off: *const i32,
    pub pal_len: *const i32,
    pub data_off: *const i32,
    pub pal_ids: *const i32,
    pub data: *const i64,
}

/// Buffers for directly built section containers (see `palette::build_sections`).
#[derive(Clone, Copy)]
pub struct SecOut {
    pub counts: *mut i32,
    pub kind: *mut i32,
    pub pal_off: *mut i32,
    pub pal_len: *mut i32,
    pub data_off: *mut i32,
    pub pal: *mut i32,
    pub pal_cap: i32,
    pub data: *mut i64,
    pub data_cap: i32,
}

impl SurfaceInput {
    pub fn sec_in(&self) -> SecIn {
        SecIn {
            count: self.section_count,
            height: self.height,
            bits: self.sec_bits,
            pal_off: self.sec_pal_off,
            pal_len: self.sec_pal_len,
            data_off: self.sec_data_off,
            pal_ids: self.pal_ids,
            data: self.data,
        }
    }
    pub fn sec_out(&self) -> SecOut {
        SecOut {
            counts: self.out_counts,
            kind: self.out_sec_kind,
            pal_off: self.out_sec_pal_off,
            pal_len: self.out_sec_pal_len,
            data_off: self.out_sec_data_off,
            pal: self.out_pal,
            pal_cap: self.out_pal_cap,
            data: self.out_data,
            data_cap: self.out_data_cap,
        }
    }
}

pub const SEC_UNCHANGED: i32 = -1;
pub const SEC_GLOBAL_KEEP: i32 = 1000;

pub const ERR_UNSUPPORTED: i32 = -1;
pub const ERR_OVERFLOW: i32 = -2;
pub const ERR_BAD_INPUT: i32 = -3;

// ------------------------------------------------------------------------------------------------
// Chunk block storage
// ------------------------------------------------------------------------------------------------

pub struct Chunk {
    pub min_y: i32,
    pub max_y: i32,
    pub h: usize,
    /// column-major: `(x + z * 16) * h + (y - min_y)`
    pub blocks: Vec<u32>,
    pub non_empty: Vec<i32>,
    /// `Heightmap.getFirstAvailable` (world y) for WORLD_SURFACE_WG, index `x + z * 16`.
    pub hm: [i32; 256],
}

impl Chunk {
    /// The main descending scan has already established y >= min_y. Keep
    /// the virtual air above build height, but don't recheck the lower edge.
    #[inline(always)]
    fn descending_flags(&self, flags: &[u8], col_base: usize, y: i32) -> u8 {
        debug_assert!(y >= self.min_y);
        if y > self.max_y {
            return F_AIR;
        }
        // Successful decode validates every real state ID, including
        // the general palette path; set() indexes flags before storing.
        // VOID_AIR is synthesized by out-of-range reads, never stored here.
        flags[self.blocks[col_base + (y - self.min_y) as usize] as usize]
    }

    /// Start just below the current stone, visiting the actual column in
    /// descending order. No rule can mutate these blocks during this scan.
    fn ceiling_stone_floor(&self, flags: &[u8], col: usize, y: i32, mut visit: impl FnMut(u32)) -> i32 {
        debug_assert!((self.min_y..=self.max_y).contains(&y));
        let start = col * self.h;
        let below = (y - self.min_y) as usize;
        let last_non_stone = self.blocks[start..start + below].iter().rposition(|&state| {
            visit(state);
            state == VOID_AIR || flags[state as usize] & (F_AIR | F_FLUID) != 0
        });
        if let Some(offset) = last_non_stone {
            self.min_y + offset as i32 + 1
        } else {
            // The previous get(min_y - 1) yielded virtual void air. Do not
            // touch a neighboring column, and retain the profiling count.
            visit(VOID_AIR);
            self.min_y
        }
    }
}

fn decode_nibble_rows<const CHECK_MAX: bool, const COUNT_SOLID: bool>(
    data: &[u64], ids: &[u32; 16], solid: &[i32; 16], blocks: &mut [u32], h: usize, y0: usize,
) -> (i32, usize) {
    let mut count = 0;
    let mut max_index = 0;
    // Each long is a complete row of 16 x positions; store 16 contiguous
    // heights in each column exactly as the general section decoder does.
    for z in 0..16 {
        let words: [u64; 16] = std::array::from_fn(|y| data[y * 16 + z]);
        for x in 0..16 {
            let base = (z * 16 + x) * h + y0;
            let dst = &mut blocks[base..base + 16];
            for y in 0..16 {
                let index = ((words[y] >> (x * 4)) & 15) as usize;
                if CHECK_MAX {
                    max_index = max_index.max(index);
                }
                dst[y] = ids[index];
                if COUNT_SOLID {
                    count += solid[index];
                }
            }
        }
    }
    (count, max_index)
}

/// The caller validated that all indices are 0/1 and checked AVX2.
#[cfg(target_arch = "x86_64")]
#[target_feature(enable = "avx2")]
unsafe fn decode_two_nibble_avx2(data: &[u64], ids: [u32; 2], blocks: &mut [u32], h: usize, y0: usize) {
    use std::arch::x86_64::*;
    let id0 = _mm256_set1_epi32(ids[0] as i32);
    let id1 = _mm256_set1_epi32(ids[1] as i32);
    let zero = _mm256_setzero_si256();
    let low_dwords = _mm256_setr_epi32(0, 2, 4, 6, 0, 2, 4, 6);
    for z in 0..16 {
        let words: [u64; 16] = std::array::from_fn(|y| data[y * 16 + z]);
        // Four disjoint groups, all inside the complete 16-word local row.
        let groups: [__m256i; 4] = std::array::from_fn(|i| unsafe {
            _mm256_loadu_si256(words.as_ptr().add(i * 4).cast())
        });
        for x in 0..16 {
            let base = (z * 16 + x) * h + y0;
            let dst = &mut blocks[base..base + 16];
            let shift = _mm_cvtsi32_si128(63 - (4 * x) as i32);
            for (i, group) in groups.into_iter().enumerate() {
                // The selected nibble's low bit becomes the sign bit in
                // each qword. Signed compare yields a whole-lane mask.
                let bit_mask = _mm256_cmpgt_epi64(zero, _mm256_sll_epi64(group, shift));
                let selected = _mm256_blendv_epi8(id0, id1, bit_mask);
                let packed = _mm256_permutevar8x32_epi32(selected, low_dwords);
                // Each group stores four dwords in the same column.
                unsafe { _mm_storeu_si128(dst.as_mut_ptr().add(i * 4).cast(), _mm256_castsi256_si128(packed)) };
            }
        }
    }
}

const TWO_NIBBLE_INVALID: u64 = 0xeeee_eeee_eeee_eeee;

#[inline(always)]
fn validated_nibble_ones(data: &[u64]) -> Option<i32> {
    data.iter().try_fold(0i32, |ones, &word| {
        if word & TWO_NIBBLE_INVALID != 0 { None } else { Some(ones + word.count_ones() as i32) }
    })
}

#[cfg(target_arch = "x86_64")]
#[target_feature(enable = "popcnt")]
unsafe fn validated_nibble_ones_popcnt(data: &[u64]) -> Option<i32> {
    validated_nibble_ones(data)
}

/// Count non-air blocks while validating a two-entry nibble palette.
fn two_nibble_solid_count(data: &[u64], solid: [i32; 2]) -> Option<i32> {
    if solid[0] == solid[1] {
        return data.iter().all(|word| word & TWO_NIBBLE_INVALID == 0).then_some(4096 * solid[0]);
    }
    #[cfg(target_arch = "x86_64")]
    let ones = if std::is_x86_feature_detected!("popcnt") {
        // One cached feature check per section, before executing any POPCNT instructions.
        unsafe { validated_nibble_ones_popcnt(data) }
    } else {
        validated_nibble_ones(data)
    }?;
    #[cfg(not(target_arch = "x86_64"))]
    let ones = validated_nibble_ones(data)?;
    Some(if solid[1] != 0 { ones } else { 4096 - ones })
}

fn validate_general_nibbles(data: &[u64], pal_len: usize) -> bool {
    const ONES: u64 = 0x1111_1111_1111_1111;
    const LOW: u64 = 7 * ONES;
    const HIGH: u64 = 8 * ONES;
    // Compare the low three bits in each nibble by adding a bias. Each sum
    // is at most 14, so no carry can cross into the next nibble.
    let bias = (8 - (pal_len & 7)) as u64 * ONES;
    if pal_len < 8 {
        // Either the original high bit or the comparison bit is sufficient.
        data.iter().all(|&word| (((word & LOW) + bias) | word) & HIGH == 0)
    } else {
        // An index below 8 is always valid in this branch.
        data.iter().all(|&word| ((word & LOW) + bias) & word & HIGH == 0)
    }
}

fn fill_uniform_sections(blocks: &mut [u32], height: usize, from: usize, to: usize, state: u32) {
    for column in blocks.chunks_exact_mut(height) {
        column[from * 16..to * 16].fill(state);
    }
}

/// Decode all sections from palette + packed `long[]` storage into the flat array.
pub unsafe fn decode_sections(inp: &SecIn, flags: &[u8], blocks: &mut Vec<u32>, non_empty: &mut Vec<i32>) -> Result<(), i32> {
    let h = inp.height as usize;
    let n_sec = inp.count as usize;
    if n_sec * 16 != h {
        return Err(ERR_BAD_INPUT);
    }
    blocks.resize(256 * h, 0);
    non_empty.clear();
    non_empty.resize(n_sec, 0);
    let n_states = flags.len() as u32;
    let mut pending: Option<(usize, u32)> = None;
    unsafe {
        for s in 0..n_sec {
            let bits = *inp.bits.add(s);
            let pal_off = *inp.pal_off.add(s) as usize;
            let pal_len = *inp.pal_len.add(s) as usize;
            let data_off = *inp.data_off.add(s) as usize;
            let pal = std::slice::from_raw_parts(inp.pal_ids.add(pal_off), pal_len);
            let y0 = s * 16;
            let mut count = 0i32;
            // Only inspect the current section. A pending run contains
            // exclusively earlier, fully validated sections.
            if bits == 0 && pal_len == 1 {
                let state = pal[0] as u32;
                if let Some((from, previous)) = pending {
                    if previous != state {
                        fill_uniform_sections(blocks, h, from, s, previous);
                        pending = None;
                    }
                }
                if state >= n_states { return Err(ERR_BAD_INPUT); }
                if pending.is_none() { pending = Some((s, state)); }
                non_empty[s] = if flags[state as usize] & F_AIR == 0 { 4096 } else { 0 };
                continue;
            }
            if let Some((from, previous)) = pending.take() {
                fill_uniform_sections(blocks, h, from, s, previous);
            }
            if bits == 0 {
                let v = *pal.first().ok_or(ERR_BAD_INPUT)? as u32;
                if v >= n_states { return Err(ERR_BAD_INPUT); }
                if flags[v as usize] & F_AIR == 0 { count = 4096; }
                fill_uniform_sections(blocks, h, s, s + 1, v);
            } else if bits == 4 && (1..=16).contains(&pal_len) {
                // A long holds one complete row of 16 x positions. Gather
                // the 16 heights per column into contiguous output instead
                // of scattering through the whole chunk for each height.
                let mut ids = [u32::MAX; 16];
                let mut solid = [0i32; 16];
                for (i, &v) in pal.iter().enumerate() {
                    if v as u32 >= n_states { return Err(ERR_BAD_INPUT); }
                    ids[i] = v as u32;
                    solid[i] = i32::from(flags[v as usize] & F_AIR == 0);
                }
                let data = std::slice::from_raw_parts(inp.data.add(data_off).cast::<u64>(), 256);
                let pair_count = if pal_len == 2 {
                    two_nibble_solid_count(data, [solid[0], solid[1]])
                } else {
                    None
                };
                let validated = match pal_len {
                    16 => true,
                    1 | 4 | 8 => {
                        // At lengths 2^k, a nibble is invalid iff any of its
                        // bits k..3 is set. One test covers the entire row.
                        let invalid_bits = (16 - pal_len) as u64 * 0x1111_1111_1111_1111;
                        data.iter().all(|word| word & invalid_bits == 0)
                    }
                    2 => false, // Its dedicated count above also performs validation.
                    _ => validate_general_nibbles(data, pal_len),
                };
                if let Some(pair_count) = pair_count {
                    #[cfg(target_arch = "x86_64")]
                    if std::is_x86_feature_detected!("avx2") {
                        // All input words and both registry IDs are validated above.
                        decode_two_nibble_avx2(data, [ids[0], ids[1]], blocks, h, y0);
                    } else {
                        decode_nibble_rows::<false, false>(data, &ids, &solid, blocks, h, y0);
                    }
                    #[cfg(not(target_arch = "x86_64"))]
                    decode_nibble_rows::<false, false>(data, &ids, &solid, blocks, h, y0);
                    count = pair_count;
                } else if validated {
                    count = decode_nibble_rows::<false, true>(data, &ids, &solid, blocks, h, y0).0;
                } else {
                    // Keep the general and invalid-input path, including its
                    // original write/validate order and ERR_BAD_INPUT result.
                    let (n, max_index) = decode_nibble_rows::<true, true>(data, &ids, &solid, blocks, h, y0);
                    if max_index >= pal_len { return Err(ERR_BAD_INPUT); }
                    count = n;
                }
            } else {
                let bits = bits as u32;
                let per_long = 64 / bits;
                let mask = (1u64 << bits) - 1;
                let n_longs = 4096usize.div_ceil(per_long as usize);
                let data = std::slice::from_raw_parts(inp.data.add(data_off) as *const u64, n_longs);
                let global = pal_len == 0;
                let mut idx = 0usize;
                'outer: for &word in data {
                    let mut w = word;
                    for _ in 0..per_long {
                        if idx == 4096 {
                            break 'outer;
                        }
                        let raw = (w & mask) as u32;
                        w >>= bits;
                        let v = if global {
                            raw
                        } else {
                            *pal.get(raw as usize).ok_or(ERR_BAD_INPUT)? as u32
                        };
                        if v >= n_states {
                            return Err(ERR_BAD_INPUT);
                        }
                        if flags[v as usize] & F_AIR == 0 {
                            count += 1;
                        }
                        let ly = idx >> 8;
                        let lz = (idx >> 4) & 15;
                        let lx = idx & 15;
                        blocks[(lx + lz * 16) * h + y0 + ly] = v;
                        idx += 1;
                    }
                }
                if idx != 4096 {
                    return Err(ERR_BAD_INPUT);
                }
            }
            non_empty[s] = count;
        }
    }
    if let Some((from, state)) = pending {
        fill_uniform_sections(blocks, h, from, n_sec, state);
    }
    Ok(())
}

// ------------------------------------------------------------------------------------------------
// Evaluation state
// ------------------------------------------------------------------------------------------------

#[derive(Clone, Copy)]
struct Stamped<T: Copy> {
    stamp: u64,
    value: T,
}

use crate::program::FOLD_LAZY;

const SPEC_CACHE_ADMISSIONS: usize = 1024;
const SPEC_INPUT_IDS_LIMIT: usize = 64;
const MAX_RETAINED_SCRATCH_BYTES: usize = 1024 * 1024;

struct FoldedSpec {
    fold: Rc<[u8]>,
    rules: Spec,
}

#[derive(Default)]
struct ProgramSpecs {
    known: HashMap<Rc<[i32]>, Rc<FoldedSpec>>,
    unknown: Option<Rc<FoldedSpec>>,
    by_pattern: HashMap<Rc<[u8]>, Rc<FoldedSpec>>,
}

struct RecentSpec {
    id: u64,
    input: Option<Rc<[i32]>>,
    spec: Rc<FoldedSpec>,
}

#[derive(Default)]
struct SpecCache {
    recent: Option<RecentSpec>,
    programs: HashMap<u64, ProgramSpecs>,
    admissions: usize,
}

#[derive(Default)]
struct SurfaceScratch {
    randoms: Vec<PositionalFactory>,
    dens: Vec<*const f32>,
    hm_types: Vec<u32>,
    slab: Vec<f32>,
    slab_ready: Vec<bool>,
    quarts: Vec<Cell<u32>>,
    biome_fiddles: BiomeFiddles,
    noise2d: Vec<Stamped<f64>>,
    noise3d: Vec<Stamped<f64>>,
}

impl SurfaceScratch {
    fn retained_capacity_bytes(&self) -> usize {
        fn bytes<T>(buffer: &Vec<T>) -> usize {
            buffer.capacity() * size_of::<T>()
        }
        [
            bytes(&self.randoms),
            bytes(&self.dens),
            bytes(&self.hm_types),
            bytes(&self.slab),
            bytes(&self.slab_ready),
            bytes(&self.quarts),
            bytes(&self.biome_fiddles.entries),
            bytes(&self.noise2d),
            bytes(&self.noise3d),
        ].into_iter().fold(0, usize::saturating_add)
    }
}

thread_local! {
    static SPECS: RefCell<SpecCache> = Default::default();
    static SURFACE_SCRATCH: Cell<SurfaceScratch> = Cell::new(SurfaceScratch::default());
}

struct ScratchLease(SurfaceScratch);

impl ScratchLease {
    fn take() -> Self {
        Self(SURFACE_SCRATCH.take())
    }
}

impl Drop for ScratchLease {
    fn drop(&mut self) {
        // Never preserve a live Java pointer in the TLS pool. A re-entrant
        // callback gets another lease, not this call's density/scratch slots.
        self.0.dens.clear();
        // A large custom generation can use the space for this call, but must
        // not pin it to the worker. Keep a smaller nested lease if it returned.
        if self.0.retained_capacity_bytes() <= MAX_RETAINED_SCRATCH_BYTES {
            SURFACE_SCRATCH.set(std::mem::take(&mut self.0));
        }
    }
}

fn fold_biomes(prog: &Program, possible: Option<&[i32]>) -> Vec<u8> {
    let mut fold = vec![FOLD_LAZY; prog.biome_conds as usize];
    if let Some(possible) = possible {
        for cond in &prog.conds {
            if let Cond::Biome { biomes, fold_index } = cond {
                fold[*fold_index as usize] = if !biomes.iter().any(|b| possible.contains(&(*b as i32))) {
                    // A known empty set is never, not the unknown/lazy case.
                    FOLD_NEVER
                } else if possible.iter().all(|p| *p >= 0 && biomes.binary_search(&(*p as u32)).is_ok()) {
                    FOLD_ALWAYS
                } else {
                    FOLD_LAZY
                };
            }
        }
    }
    fold
}

impl SpecCache {
    fn get(&mut self, prog: &Program, possible: Option<&[i32]>) -> Rc<FoldedSpec> {
        let possible = if prog.biome_conds == 0 { None } else { possible };
        let cache_input = possible.is_none_or(|ids| ids.len() <= SPEC_INPUT_IDS_LIMIT);
        if cache_input {
            if let Some(recent) = &self.recent {
                if recent.id == prog.id && recent.input.as_deref() == possible {
                    return recent.spec.clone();
                }
            }
            if let Some(entries) = self.programs.get(&prog.id) {
                let hit = match possible {
                    Some(ids) => entries.known.get_key_value(ids).map(|(key, spec)| (Some(key.clone()), spec.clone())),
                    None => entries.unknown.as_ref().map(|spec| (None, spec.clone())),
                };
                if let Some((input, spec)) = hit {
                    self.recent = Some(RecentSpec { id: prog.id, input, spec: spec.clone() });
                    return spec;
                }
            }
        }
        let pattern = fold_biomes(prog, possible);
        if !cache_input {
            // Datapacks can supply large sets. Their fold still shares the
            // old pattern cache, but neither exact-key index retains the set.
            if let Some(spec) = self.programs.get(&prog.id).and_then(|p| p.by_pattern.get(pattern.as_slice())) {
                return spec.clone();
            }
        }
        // Charge both a new exact key and a new oversized-input pattern to
        // the same limit. An oversized-input pattern hit never evicts hot keys.
        if self.admissions >= SPEC_CACHE_ADMISSIONS {
            *self = Self::default();
        }
        let entries = self.programs.entry(prog.id).or_default();
        let spec = if let Some(spec) = entries.by_pattern.get(pattern.as_slice()) {
            spec.clone()
        } else {
            let fold: Rc<[u8]> = pattern.into();
            let spec = Rc::new(FoldedSpec { rules: prog.specialize_chunk(&fold), fold: fold.clone() });
            entries.by_pattern.insert(fold, spec.clone());
            spec
        };
        self.admissions += 1;
        if cache_input {
            // The Java caller overwrites its FFM buffer next call.
            let input = possible.map(Rc::<[i32]>::from);
            if let Some(ids) = &input {
                entries.known.insert(ids.clone(), spec.clone());
            } else {
                entries.unknown = Some(spec.clone());
            }
            self.recent = Some(RecentSpec { id: prog.id, input, spec: spec.clone() });
        }
        spec
    }
}

fn spec_for(prog: &Program, possible: Option<&[i32]>) -> Rc<FoldedSpec> {
    SPECS.with(|cache| cache.borrow_mut().get(prog, possible))
}

/// Optional per-slot program. Only context-independent roots are sent here.
/// The pointer is borrowed for this call and never persisted by the recorder.
#[repr(C)]
pub struct VeinPlan {
    program: *const crate::router::Program,
    root: i32,
    verify: i32,
}
const _: () = assert!(size_of::<VeinPlan>() == 16);

fn preliminary_level(value: f32, surface_depth: i32) -> i32 {
    let truncated = value as i32;
    // Java 26.3 Mth.floor(float) is (int)Math.floor(value).
    let floor = if value < truncated as f32 { truncated.saturating_sub(1) } else { truncated };
    floor.wrapping_add(surface_depth).wrapping_sub(8)
}

struct Eval<'a> {
    prog: &'a Program,
    rules: &'a [Rule],
    root: RuleId,
    below_roots: &'a [RuleId],
    ore_pairs: &'a [Option<crate::program::OrePair>],
    inp: &'a SurfaceInput,
    flags: &'a [u8],
    block_of: &'a [u32],
    chunk: Chunk,
    biome_fold: &'a [u8],
    legacy: bool,
    noise_stacks: &'a [*const crate::noise::Stack],
    badlands: badlands::Stacks<'a>,
    iceberg: Option<iceberg::Stacks<'a>>,
    noise_mismatch: Cell<bool>,
    randoms: &'a [PositionalFactory],
    dens: &'a [*const f32],
    veins: &'a [VeinPlan],
    slab_buffer: &'a mut Vec<f32>,
    slab_counts: [i32; 2],
    slab_mismatch: bool,
    /// Per (density slot, 16-high slab): already populated.
    slab_ready: &'a mut [bool],
    n_slabs: usize,
    /// index of the current column in the density buffers ((rx + rz * sx) * sy), or -1 if outside
    col_dens: isize,
    clay_bands: &'a [i32],
    quarts: &'a [Cell<u32>],
    biome_fiddles: &'a mut BiomeFiddles,
    cnt: [Cell<u64>; 9],
    changes: &'a mut [i32],
    n_changes: usize,
    pp: &'a mut [i32],
    n_pp: usize,
    hm_flags: &'a [u8],
    hm_types: &'a [u32],
    hm_values: &'a mut [i32],
    overflow: bool,

    // column state (MaterialRuleContext.updateXZ)
    xz: u64,
    block_x: i32,
    block_z: i32,
    grad_x: i32,
    grad_z: i32,
    surface_depth: i32,
    surface_secondary: Stamped<f64>,
    min_surface: Stamped<i32>,
    preliminary_batch: bool,
    preliminary_plane: PreliminaryPlane,
    preliminary_error: bool,
    preliminary_values: [f32; 4],
    band_offset: Stamped<i32>,
    noise2d: &'a mut [Stamped<f64>],
    // block state (updateY)
    yst: u64,
    block_y: i32,
    water_height: i32,
    stone_below: i32,
    stone_above: i32,
    biome: Stamped<u32>,
    noise3d: &'a mut [Stamped<f64>],
}

#[inline(always)]
fn lcg_next(rval: i64, c: i64) -> i64 {
    rval.wrapping_mul(rval.wrapping_mul(6364136223846793005).wrapping_add(1442695040888963407)).wrapping_add(c)
}

#[inline(always)]
fn fiddle(rval: i64) -> f64 {
    let uniform = (rval >> 24).rem_euclid(1024) as f64 / 1024.0;
    (uniform - 0.5) * 0.9
}

#[inline(always)]
fn fiddle_offsets(seed: i64, [x, y, z]: [i32; 3]) -> [f64; 3] {
    let mut r = seed;
    r = lcg_next(r, x as i64);
    r = lcg_next(r, y as i64);
    r = lcg_next(r, z as i64);
    r = lcg_next(r, x as i64);
    r = lcg_next(r, y as i64);
    r = lcg_next(r, z as i64);
    let fx = fiddle(r);
    r = lcg_next(r, seed);
    let fy = fiddle(r);
    r = lcg_next(r, seed);
    [fx, fy, fiddle(r)]
}

#[inline(always)]
fn fiddled_distance([fx, fy, fz]: [f64; 3], dx: f64, dy: f64, dz: f64) -> f64 {
    let sz = dz + fz;
    let sy = dy + fy;
    let sx = dx + fx;
    sz * sz + sy * sy + sx * sx
}

// Stock chunks use at most six neighboring quart positions in x/z. Indexing
// eight per horizontal axis and sixteen vertically keeps nearby columns hot.
// Full coordinate tags handle vertical collisions and i32 wraparound.
const BIOME_FIDDLE_SLOTS: usize = 8 * 8 * 16;

#[derive(Clone, Copy, Default)]
struct FiddleEntry {
    epoch: u32,
    pos: [i32; 3],
    offsets: [f64; 3],
}

#[derive(Default)]
struct BiomeFiddles {
    seed: i64,
    epoch: u32,
    entries: Vec<FiddleEntry>,
}

impl BiomeFiddles {
    fn begin_chunk(&mut self, seed: i64) {
        self.seed = seed;
        self.epoch = self.epoch.wrapping_add(1);
        if self.entries.is_empty() || self.epoch == 0 {
            self.epoch = 1;
            self.entries.clear();
            self.entries.resize(BIOME_FIDDLE_SLOTS, FiddleEntry::default());
        }
    }

    #[inline(always)]
    fn offsets(&mut self, pos: [i32; 3]) -> [f64; 3] {
        let [x, y, z] = pos;
        let at = (((x as usize & 7) << 3) | (z as usize & 7)) << 4 | (y as usize & 15);
        let entry = &mut self.entries[at];
        if entry.epoch != self.epoch || entry.pos != pos {
            *entry = FiddleEntry { epoch: self.epoch, pos, offsets: fiddle_offsets(self.seed, pos) };
        }
        entry.offsets
    }

    fn nearest(&mut self, x: i32, y: i32, z: i32) -> [i32; 3] {
        let abs_x = x.wrapping_sub(2);
        let abs_y = y.wrapping_sub(2);
        let abs_z = z.wrapping_sub(2);
        let px = abs_x >> 2;
        let py = abs_y >> 2;
        let pz = abs_z >> 2;
        let fx = (abs_x & 3) as f64 / 4.0;
        let fy = (abs_y & 3) as f64 / 4.0;
        let fz = (abs_z & 3) as f64 / 4.0;
        let mut min_i = 0;
        let mut min_d = f64::INFINITY;
        for i in 0..8 {
            let x_even = i & 4 == 0;
            let y_even = i & 2 == 0;
            let z_even = i & 1 == 0;
            let cx = if x_even { px } else { px + 1 };
            let cy = if y_even { py } else { py + 1 };
            let cz = if z_even { pz } else { pz + 1 };
            let dx = if x_even { fx } else { fx - 1.0 };
            let dy = if y_even { fy } else { fy - 1.0 };
            let dz = if z_even { fz } else { fz - 1.0 };
            let d = fiddled_distance(self.offsets([cx, cy, cz]), dx, dy, dz);
            if min_d > d {
                min_i = i;
                min_d = d;
            }
        }
        [
            if min_i & 4 == 0 { px } else { px + 1 },
            if min_i & 2 == 0 { py } else { py + 1 },
            if min_i & 1 == 0 { pz } else { pz + 1 },
        ]
    }
}

/// Profiling counters (summed over all chunks), read with `wg_stats`.
pub static STATS: [std::sync::atomic::AtomicU64; 20] = [const { std::sync::atomic::AtomicU64::new(0) }; 20];
pub const STAT_NAMES: [&str; 20] = [
    "chunks", "decode_ns", "run_ns", "sections_ns", "cb_ns", "cb_calls", "apply", "test", "biome_at", "random_at", "solid_blocks",
    "ceiling_steps", "hm_steps", "total_ns", "fill_loop_ns", "fill_build_ns", "fill_chunks", "fill_full_aq", "fill_placed", "fill_cell_loads",
];
#[inline(always)]
pub fn stat(i: usize, v: u64) {
    STATS[i].fetch_add(v, std::sync::atomic::Ordering::Relaxed);
}

impl Eval<'_> {
    #[inline(always)]
    fn cb(&self, op: i32, a: i32, b: i32, c: i32, d: i32) -> f64 {
        if cfg!(feature = "stats") {
            let t = std::time::Instant::now();
            let r = (self.inp.callback)(op, a, b, c, d);
            self.cnt[0].set(self.cnt[0].get() + t.elapsed().as_nanos() as u64);
            self.cnt[1].set(self.cnt[1].get() + 1);
            r
        } else {
            (self.inp.callback)(op, a, b, c, d)
        }
    }
    #[inline(always)]
    fn count(&self, i: usize) {
        if cfg!(feature = "stats") {
            self.cnt[i].set(self.cnt[i].get() + 1);
        }
    }

    #[inline(always)]
    fn col_index(x: usize, z: usize) -> usize {
        x + z * 16
    }

    /// `ProtoChunk.getBlockState` for the column being processed.
    #[inline(always)]
    fn get(&self, col: usize, y: i32) -> u32 {
        if y < self.chunk.min_y || y > self.chunk.max_y {
            return VOID_AIR;
        }
        self.chunk.blocks[col * self.chunk.h + (y - self.chunk.min_y) as usize]
    }

    #[inline(always)]
    fn fl(&self, state: u32) -> u8 {
        if state == VOID_AIR { F_AIR } else { self.flags[state as usize] }
    }

    #[cold]
    fn ceiling_stone_floor_at_i32_min(&self, col: usize, y: i32) -> i32 {
        // Keep the old arithmetic for the one artificial height where
        // min_y - 1 is not representable; Java stock heights never reach it.
        let mut ly = y - 1;
        while ly >= self.chunk.min_y - 1 {
            self.count(7);
            if self.fl(self.get(col, ly)) & (F_AIR | F_FLUID) != 0 {
                return ly + 1;
            }
            ly -= 1;
        }
        self.inp.way_below_min_y
    }

    /// The anonymous `BlockColumn.setBlock` in `buildSurface` followed by `ProtoChunk.setBlockState`.
    fn set(&mut self, col: usize, y: i32, state: u32) {
        if y < self.chunk.min_y || y > self.chunk.max_y {
            return;
        }
        let sec = ((y - self.chunk.min_y) >> 4) as usize;
        let new_flags = self.flags[state as usize];
        // BlockColumn.setBlock marks fluids for post-processing whether or not the state changed
        if new_flags & F_FLUID != 0 {
            if self.n_pp < self.pp.len() {
                self.pp[self.n_pp] = col as i32 | ((y - self.chunk.min_y) << 8);
                self.n_pp += 1;
            } else {
                self.overflow = true;
            }
        }
        if self.chunk.non_empty[sec] == 0 && new_flags & F_AIR_BLOCK != 0 {
            return;
        }
        let i = col * self.chunk.h + (y - self.chunk.min_y) as usize;
        let old = self.chunk.blocks[i];
        if old == state {
            return;
        }
        self.chunk.blocks[i] = state;
        let old_air = self.flags[old as usize] & F_AIR != 0;
        let new_air = new_flags & F_AIR != 0;
        if !old_air {
            self.chunk.non_empty[sec] -= 1;
        }
        if !new_air {
            self.chunk.non_empty[sec] += 1;
        }
        if self.n_changes + 2 > self.changes.len() {
            self.overflow = true;
        } else {
            self.changes[self.n_changes] = col as i32 | ((y - self.chunk.min_y) << 8);
            self.changes[self.n_changes + 1] = state as i32;
            self.n_changes += 2;
        }
        if self.inp.update_heightmap != 0 {
            self.heightmap_update(col, y, new_air);
        }
        for k in 0..self.hm_types.len() {
            self.heightmap_update_generic(k, col, y, state);
        }
    }

    /// `Heightmap.update` for heightmap type `k` of the status's `heightmapsAfter`.
    fn heightmap_update_generic(&mut self, k: usize, col: usize, y: i32, state: u32) {
        let index = k * 256 + col;
        let first_available = self.hm_values[index];
        if y <= first_available - 2 {
            return;
        }
        // The live height already excludes buried writes. Only consult the
        // immutable block predicate when this particular map could change.
        let bit = self.hm_types[k];
        if self.hm_flags[state as usize] >> bit & 1 != 0 {
            if y >= first_available {
                self.hm_values[index] = y + 1;
            }
        } else if first_available - 1 == y {
            let mut yy = y - 1;
            while yy >= self.chunk.min_y {
                self.count(8);
                let s = self.get(col, yy);
                if s != VOID_AIR && self.hm_flags[s as usize] >> bit & 1 != 0 {
                    self.hm_values[index] = yy + 1;
                    return;
                }
                yy -= 1;
            }
            self.hm_values[index] = self.chunk.min_y;
        }
    }

    /// `Heightmap.update` for WORLD_SURFACE_WG (predicate NOT_AIR).
    fn heightmap_update(&mut self, col: usize, y: i32, new_is_air: bool) {
        let first_available = self.chunk.hm[col];
        if y <= first_available - 2 {
            return;
        }
        if !new_is_air {
            if y >= first_available {
                self.chunk.hm[col] = y + 1;
            }
        } else if first_available - 1 == y {
            let mut yy = y - 1;
            while yy >= self.chunk.min_y {
                // getBlockState returns AIR for all-air sections; their flags are air either way.
                if self.fl(self.get(col, yy)) & F_AIR == 0 {
                    self.chunk.hm[col] = yy + 1;
                    return;
                }
                yy -= 1;
            }
            self.chunk.hm[col] = self.chunk.min_y;
        }
    }

    #[inline(always)]
    fn height(&self, x: usize, z: usize) -> i32 {
        // ChunkAccess.getHeight = firstAvailable - 1
        self.chunk.hm[Self::col_index(x, z)] - 1
    }

    // ---- biomes ----

    fn noise_biome(&self, qx: i32, qy: i32, qz: i32) -> u32 {
        let i = self.inp;
        let rx = qx - i.bq_x0;
        let ry = qy - i.bq_y0;
        let rz = qz - i.bq_z0;
        if rx >= 0 && ry >= 0 && rz >= 0 && rx < i.bq_nx && ry < i.bq_ny && rz < i.bq_nz {
            let cell = &self.quarts[((rx * i.bq_nz + rz) * i.bq_ny + ry) as usize];
            let v = cell.get();
            if v != u32::MAX {
                return v;
            }
            let v = self.cb(OP_NOISE_BIOME, qx, qy, qz, 0) as u32;
            cell.set(v);
            v
        } else {
            self.cb(OP_NOISE_BIOME, qx, qy, qz, 0) as u32
        }
    }

    /// `BiomeManager.getBiome(x, y, z)`
    fn biome_at(&mut self, x: i32, y: i32, z: i32) -> u32 {
        self.count(4);
        let [bx, by, bz] = self.biome_fiddles.nearest(x, y, z);
        // Only the winning corner touches the original biome source.
        self.noise_biome(bx, by, bz)
    }

    #[inline(always)]
    fn current_biome(&mut self) -> u32 {
        if self.biome.stamp != self.yst {
            self.biome = Stamped { stamp: self.yst, value: self.biome_at(self.block_x, self.block_y, self.block_z) };
        }
        self.biome.value
    }

    // ---- lazily computed column values ----

    fn min_surface_level(&mut self) -> i32 {
        if self.min_surface.stamp == self.xz {
            return self.min_surface.value;
        }
        if !matches!(self.preliminary_plane, PreliminaryPlane::Off) {
            let x = self.block_x.wrapping_sub(self.inp.chunk_min_x) as usize;
            let z = self.block_z.wrapping_sub(self.inp.chunk_min_z) as usize;
            // run() walks the guarded 16×16 chunk. No reference into the
            // FFM segment exists before (or during) the Java write.
            match unsafe { self.preliminary_plane.resolve(x, z, || {
                self.cb(OP_MIN_SURFACE_PLANE, self.block_x, self.block_z, 0, 0)
            }) } {
                Ok((next, Some(value))) => {
                    self.preliminary_plane = next;
                    let v = preliminary_level(value, self.surface_depth);
                    self.min_surface = Stamped { stamp: self.xz, value: v };
                    return v;
                }
                Ok((next, None)) => self.preliminary_plane = next,
                Err(()) => {
                    self.preliminary_error = true;
                    return 0;
                }
            }
        }
        let lane = (self.block_z.wrapping_sub(self.inp.chunk_min_z) & 3) as usize;
        if self.preliminary_batch && lane == 0 {
            match self.cb(OP_MIN_SURFACE_BATCH, self.block_x, self.block_z, 4, 0) {
                1.0 => {
                    // Same signed integer payload as Float.floatToRawIntBits.
                    for (i, value) in self.preliminary_values.iter_mut().enumerate() {
                        *value = f32::from_bits(unsafe { *self.inp.cb_out.add(i) } as i32 as u32);
                    }
                }
                0.0 => self.preliminary_batch = false,
                _ => {
                    self.preliminary_error = true;
                    return 0;
                }
            }
        }
        let v = if self.preliminary_batch {
            preliminary_level(self.preliminary_values[lane], self.surface_depth)
        } else {
            self.cb(OP_MIN_SURFACE_LEVEL, self.block_x, self.block_z, self.surface_depth, 0) as i32
        };
        self.min_surface = Stamped { stamp: self.xz, value: v };
        self.min_surface.value
    }

    fn sample_noise(&self, slot: usize, op: i32, a: i32, b: i32, c: i32, d: i32) -> f64 {
        if let Some(&ptr) = self.noise_stacks.get(slot) {
            if !ptr.is_null() {
                let y = if op == OP_NOISE_3D { self.block_y } else { 0 };
                let result = unsafe { &*ptr }.get(self.block_x as f64, y as f64, self.block_z as f64) as f64;
                if !self.inp.out_final.is_null() {
                    let expected = self.cb(op, a, b, c, d);
                    if result.to_bits() != expected.to_bits() { self.noise_mismatch.set(true); }
                    return expected;
                }
                return result;
            }
        }
        self.cb(op, a, b, c, d)
    }

    fn surface_secondary(&mut self) -> f64 {
        if self.surface_secondary.stamp != self.xz {
            let v = self.sample_noise(0, OP_SURFACE_SECONDARY, self.block_x, self.block_z, 0, 0);
            self.surface_secondary = Stamped { stamp: self.xz, value: v };
        }
        self.surface_secondary.value
    }

    /// Verification must still consume the Java answer so a mismatch cannot cascade.
    /// A missing stack (including all old recordings) always uses the original callback.
    fn badlands_value(&self, op: i32, native: Option<f64>) -> f64 {
        let Some(value) = native else { return self.cb(op, self.block_x, self.block_z, 0, 0) };
        if self.inp.out_final.is_null() {
            return value;
        }
        let reference = self.cb(op, self.block_x, self.block_z, 1, 0);
        if value.to_bits() != reference.to_bits() {
            self.noise_mismatch.set(true);
        }
        reference
    }

    fn band(&mut self, y: i32) -> u32 {
        if self.band_offset.stamp != self.xz {
            let offset = self.badlands.band(self.block_x, self.block_z);
            let v = self.badlands_value(OP_BAND_OFFSET, offset) as i32;
            self.band_offset = Stamped { stamp: self.xz, value: v };
        }
        let len = self.clay_bands.len() as i32;
        // Java: (y + offset + length) % length, with Java's truncating remainder.
        let idx = y.wrapping_add(self.band_offset.value).wrapping_add(len) % len;
        self.clay_bands[idx as usize] as u32
    }

    fn sample_slab(&mut self, slot: usize, slab: i32) {
        let fallback = || self.cb(OP_DENSITY_SLAB, slot as i32, slab, 0, 0);
        let Some(plan) = self.veins.get(slot).filter(|p| !p.program.is_null()) else {
            fallback();
            return;
        };
        let program = unsafe { &*plan.program };
        let i = self.inp;
        let y0 = slab * 16;
        let sy = 16.min(i.dens_size_y - y0);
        let v = crate::noise::Volume {
            size: [i.dens_size_x, sy, i.dens_size_z],
            min: [i.dens_min_x, i.dens_min_y + y0, i.dens_min_z],
            step: [1; 3],
        };
        let ctx = crate::router::Ctx { mode: &[], vals: &[] };
        let mut router = crate::router::Eval::new(program, &ctx);
        if plan.root as usize >= program.len() {
            fallback();
            return;
        }
        self.slab_buffer.resize((v.size[0] * sy * v.size[2]) as usize, 0.0);
        let sampled = router.slab(plan.root as usize, &v, self.slab_buffer);
        if router.error != 0 {
            self.cb(OP_DENSITY_SLAB, slot as i32, slab, 0, 0);
            return;
        }
        if plan.verify != 0 {
            self.cb(OP_DENSITY_SLAB, slot as i32, slab, 0, 0);
        }
        self.slab_counts[sampled as usize] += 1;
        // The JVM owns a writable, y-contiguous volume for each prefill slot.
        for (col, src) in self.slab_buffer.chunks_exact(sy as usize).enumerate() {
            let offset = col * i.dens_size_y as usize + y0 as usize;
            unsafe {
                let dst = self.dens[slot].add(offset).cast_mut();
                if plan.verify != 0 {
                    let java = std::slice::from_raw_parts(dst, src.len());
                    self.slab_mismatch |= java.iter().zip(src).any(|(x, y)| x.to_bits() != y.to_bits());
                } else {
                    std::ptr::copy_nonoverlapping(src.as_ptr(), dst, src.len());
                }
            }
        }
    }

    /// `density(slot, block_x, block_y, block_z)` for the current block, using the column's precomputed index.
    #[inline(always)]
    fn density_here(&mut self, slot: u32) -> f32 {
        let p = self.dens[slot as usize];
        if !p.is_null() && self.col_dens >= 0 {
            let ry = self.block_y - self.inp.dens_min_y;
            if ry >= 0 && ry < self.inp.dens_size_y {
                let k = slot as usize * self.n_slabs + (ry >> 4) as usize;
                if !self.slab_ready[k] {
                    self.sample_slab(slot as usize, ry >> 4);
                    self.slab_ready[k] = true;
                }
                return unsafe { *p.add(self.col_dens as usize + ry as usize) };
            }
        }
        self.cb(OP_DENSITY, slot as i32, self.block_x, self.block_y, self.block_z) as f32
    }

    /// `OreVeinRule` (26.3) at the current block.
    #[inline(always)]
    fn ore_vein(&mut self, rule: &Rule) -> Option<u32> {
        let Rule::OreVein { density_slot, .. } = rule else {
            unreachable!()
        };
        let density = self.density_here(*density_slot);
        self.ore_vein_with_density(rule, density)
    }

    #[inline(always)]
    fn ore_vein_with_density(&mut self, rule: &Rule, density: f32) -> Option<u32> {
        let Rule::OreVein { ore, raw_ore, filler, raw_ore_chance, richness_slot, filler_gap_slot, random_slot, .. } = rule else {
            unreachable!()
        };
        let (x, y, z) = (self.block_x, self.block_y, self.block_z);
        if density <= 0.0 {
            return None;
        }
        let mut rnd = { self.count(5); self.randoms[*random_slot as usize] }.surface(x, y, z, self.legacy);
        if rnd.next_float() > density {
            return None;
        }
        let richness = self.density_here(*richness_slot);
        if rnd.next_float() < richness && (self.cb(OP_DENSITY, *filler_gap_slot as i32, x, y, z) as f32) < 0.0 {
            Some(if rnd.next_float() < *raw_ore_chance { *raw_ore } else { *ore })
        } else {
            Some(*filler)
        }
    }

    // ---- rule evaluation ----

    #[inline(always)]
    fn apply_below(&mut self, interval: usize) -> Option<u32> {
        if let Some(pair) = self.ore_pairs[interval] {
            let [a, b] = pair.slots;
            let ry = self.block_y - self.inp.dens_min_y;
            // Only probe slab-backed slots, so a failed probe never repeats a scalar callback.
            // Short-circuit in rule order, including for NaNs, exactly as in ore_vein.
            if self.col_dens >= 0 && ry >= 0 && ry < self.inp.dens_size_y
                && !self.dens[a as usize].is_null() && !self.dens[b as usize].is_null()
            {
                let first_density = self.density_here(a);
                if first_density <= 0.0 {
                    if self.density_here(b) <= 0.0 {
                        return pair.fallback;
                    }
                } else {
                    // No second probe or callback intervened after reading A.
                    // The detected sequence starts with this very same rule.
                    self.count(2);
                    let Rule::Sequence(children) = &self.rules[self.below_roots[interval] as usize] else {
                        unreachable!()
                    };
                    let [first, second, ..] = children.as_ref() else { unreachable!() };
                    return self.ore_vein_with_density(&self.rules[*first as usize], first_density)
                        .or_else(|| self.ore_vein(&self.rules[*second as usize]))
                        .or(pair.fallback);
                }
            }
        }
        self.apply(self.below_roots[interval])
    }

    fn apply(&mut self, r: RuleId) -> Option<u32> {
        self.count(2);
        let rules = self.rules;
        match &rules[r as usize] {
            Rule::Block(s) => Some(*s),
            Rule::Bandlands => Some(self.band(self.block_y)),
            Rule::Sequence(children) => {
                // common children are handled inline instead of through a recursive call
                for &c in children.iter() {
                    let v = match &rules[c as usize] {
                        Rule::Block(s) => return Some(*s),
                        ov @ Rule::OreVein { .. } => self.ore_vein(ov),
                        Rule::ConditionBlock(cond, state) => {
                            if self.test(*cond) {
                                return Some(*state);
                            }
                            continue;
                        }
                        Rule::Condition(cond, then) => {
                            if !self.test(*cond) {
                                continue;
                            }
                            match &rules[*then as usize] {
                                Rule::Block(s) => return Some(*s),
                                _ => self.apply(*then),
                            }
                        }
                        _ => self.apply(c),
                    };
                    if v.is_some() {
                        return v;
                    }
                }
                None
            }
            Rule::ConditionBlock(c, state) => {
                if self.test(*c) {
                    self.count(2); // the original recursive Block application
                    Some(*state)
                } else {
                    None
                }
            }
            Rule::Condition(c, then) => {
                if self.test(*c) {
                    self.apply(*then)
                } else {
                    None
                }
            }
            ov @ Rule::OreVein { .. } => self.ore_vein(ov),
        }
    }

    fn test(&mut self, c: CondId) -> bool {
        self.count(3);
        let prog = self.prog;
        match &prog.conds[c as usize] {
            Cond::Biome { biomes, fold_index } => match self.biome_fold[*fold_index as usize] {
                FOLD_NEVER => false,
                FOLD_ALWAYS => true,
                _ => {
                    let b = self.current_biome() & BIOME_ID_MASK;
                    biomes.binary_search(&b).is_ok()
                }
            },
            Cond::Noise { slot, is3d, min, max } => {
                let v = if *is3d {
                    let e = self.noise3d[*slot as usize];
                    if e.stamp == self.yst {
                        e.value
                    } else {
                        let v = self.sample_noise(1 + *slot as usize, OP_NOISE_3D, *slot as i32, self.block_x, self.block_y, self.block_z);
                        self.noise3d[*slot as usize] = Stamped { stamp: self.yst, value: v };
                        v
                    }
                } else {
                    let e = self.noise2d[*slot as usize];
                    if e.stamp == self.xz {
                        e.value
                    } else {
                        let v = self.sample_noise(1 + *slot as usize, OP_NOISE_2D, *slot as i32, self.block_x, self.block_z, 0);
                        self.noise2d[*slot as usize] = Stamped { stamp: self.xz, value: v };
                        v
                    }
                };
                v >= *min && v <= *max
            }
            Cond::VerticalGradient { random_slot, true_at_and_below, false_at_and_above } => {
                let y = self.block_y;
                if y <= *true_at_and_below {
                    return true;
                }
                if y >= *false_at_and_above {
                    return false;
                }
                // Mth.map(blockY, trueAtAndBelow, falseAtAndAbove, 1.0, 0.0) on doubles
                let t = (y as f64 - *true_at_and_below as f64) / (*false_at_and_above as f64 - *true_at_and_below as f64);
                let probability = 1.0 + t * (0.0 - 1.0);
                let mut rnd = { self.count(5); self.randoms[*random_slot as usize] }.surface(self.block_x, y, self.block_z, self.legacy);
                (rnd.next_float() as f64) < probability
            }
            Cond::YAbove { anchor_y, surface_depth_multiplier, add_stone_depth } => {
                let lhs = self.block_y.wrapping_add(if *add_stone_depth { self.stone_above } else { 0 });
                lhs >= anchor_y.wrapping_add(self.surface_depth.wrapping_mul(*surface_depth_multiplier))
            }
            Cond::Water { offset, surface_depth_multiplier, add_stone_depth } => {
                self.water_height == i32::MIN
                    || self.block_y.wrapping_add(if *add_stone_depth { self.stone_above } else { 0 })
                        >= self.water_height.wrapping_add(*offset).wrapping_add(self.surface_depth.wrapping_mul(*surface_depth_multiplier))
            }
            Cond::Temperature => {
                let b = self.current_biome() & BIOME_ID_MASK;
                self.cb(OP_COLD_ENOUGH_TO_SNOW, b as i32, self.block_x, self.block_y, self.block_z) != 0.0
            }
            Cond::Steep => self.grad_x <= -4 || self.grad_z >= 4,
            Cond::Not(inner) => !self.test(*inner),
            Cond::Hole => self.surface_depth <= 0,
            Cond::AbovePreliminarySurface => {
                let m = self.min_surface_level();
                self.block_y >= m
            }
            Cond::StoneDepth { offset, add_surface_depth, secondary_depth_range, ceiling } => {
                let stone_depth = if *ceiling { self.stone_below } else { self.stone_above };
                let surface_depth = if *add_surface_depth { self.surface_depth } else { 0 };
                let secondary = if *secondary_depth_range == 0 {
                    0
                } else {
                    // (int) Mth.map(secondary, -1.0, 1.0, 0.0, range)
                    let v = self.surface_secondary();
                    let t = (v - -1.0) / (1.0 - -1.0);
                    (0.0 + t * (*secondary_depth_range as f64 - 0.0)) as i32
                };
                stone_depth <= 1i32.wrapping_add(*offset).wrapping_add(surface_depth).wrapping_add(secondary)
            }
        }
    }

    // ---- MaterialSystem extensions ----

    fn eroded_badlands_extension(&mut self, col: usize, height: i32) {
        let native = self.badlands.start(self.block_x, self.block_z);
        let start = self.badlands_value(OP_BADLANDS_START, native);
        if start.is_nan() {
            return;
        }
        let start_y = start as i32;
        if height <= start_y {
            let default_block = self.inp.default_block as u32;
            let default_owner = self.block_of[default_block as usize];
            let mut y = start_y;
            while y >= self.chunk.min_y {
                let s = self.get(col, y);
                if s != VOID_AIR && self.block_of[s as usize] == default_owner {
                    break;
                }
                if self.fl(s) & F_WATER != 0 {
                    return;
                }
                y -= 1;
            }
            let mut y = start_y;
            while y >= self.chunk.min_y && self.fl(self.get(col, y)) & F_AIR != 0 {
                self.set(col, y, default_block);
                y -= 1;
            }
        }
    }

    fn iceberg_bounds(&self, biome: u32) -> Option<(f64, f64)> {
        let sample = self.iceberg.as_ref().and_then(|s| s.sample(self.block_x, self.block_z));
        let callback = |mode| self.cb(OP_ICEBERG, biome as i32, self.block_x, self.block_z, mode);
        if let Some(top) = sample {
            if self.inp.out_final.is_null() {
                // Do not touch the biome temperature cache on a miss.
                return iceberg::bounds(top, self.inp.sea_level, top > 0.0 && callback(1) != 0.0);
            }
        }
        // Verify asks for the original result AND the one real temperature decision.
        // Never call the biome twice. Missing stacks and recordings retain the old op.
        let active = callback(if sample.is_some() { 2 } else { 0 });
        let out = self.inp.cb_out;
        let reference = (active != 0.0).then(|| unsafe { (*out, *out.add(1)) });
        if let Some(top) = sample {
            let melt = unsafe { *out.add(2) };
            let predicted = iceberg::bounds(top, self.inp.sea_level, melt == 1.0);
            let bits = |(t, b): (f64, f64)| (t.to_bits(), b.to_bits());
            if (top > 0.0) != (melt >= 0.0) || predicted.map(bits) != reference.map(bits) {
                self.noise_mismatch.set(true);
            }
        }
        reference
    }

    fn frozen_ocean_extension(&mut self, col: usize, min_surface_level: i32, biome: u32, height: i32) {
        let Some((extension_top, extension_bottom)) = self.iceberg_bounds(biome) else { return };
        let sea = self.inp.sea_level;
        let factory = PositionalFactory { seed_lo: self.inp.noise_random_lo, seed_hi: self.inp.noise_random_hi };
        let mut rnd = factory.surface(self.block_x, 0, self.block_z, self.legacy);
        let max_snow_depth = 2 + rnd.next_int_bound(4);
        let min_snow_height = sea + 18 + rnd.next_int_bound(10);
        let mut snow_depth = 0;
        let top_i = extension_top as i32;
        let bottom_i = extension_bottom as i32;
        let mut y = height.max(top_i + 1);
        while y >= min_surface_level {
            let s = self.get(col, y);
            let f = self.fl(s);
            let hit = (f & F_AIR != 0 && y < top_i && rnd.next_double() > 0.01)
                || (f & F_WATER != 0 && y > bottom_i && y < sea && rnd.next_double() > 0.15);
            if hit {
                if snow_depth <= max_snow_depth && y > min_snow_height {
                    self.set(col, y, self.inp.snow_block as u32);
                    snow_depth += 1;
                } else {
                    self.set(col, y, self.inp.packed_ice as u32);
                }
            }
            y -= 1;
        }
    }

    // ---- main loop ----

    fn run(&mut self) {
        let min_y = self.chunk.min_y;
        let max_y = self.chunk.max_y;
        for x in 0..16usize {
            for z in 0..16usize {
                let col = Self::col_index(x, z);
                let block_x = self.inp.chunk_min_x + x as i32;
                let block_z = self.inp.chunk_min_z + z as i32;
                let starting_height = self.height(x, z) + 1;
                let surface_biome = self.biome_at(block_x, starting_height, block_z);
                self.block_x = block_x;
                self.block_z = block_z;
                let surface_kind = surface_biome >> 24;
                if surface_kind == BIOME_KIND_ERODED_BADLANDS {
                    self.eroded_badlands_extension(col, starting_height);
                }
                let height = self.height(x, z) + 1;
                let grad_x = self.height((x + 1).min(15), z) - self.height(x.saturating_sub(1), z);
                let grad_z = self.height(x, (z + 1).min(15)) - self.height(x, z.saturating_sub(1));

                // context.updateXZ
                self.xz += 1;
                self.yst += 1;
                self.grad_x = grad_x;
                self.grad_z = grad_z;
                self.surface_depth = unsafe { *self.inp.surface_depth.add(col) };
                {
                    let i = self.inp;
                    let rx = block_x - i.dens_min_x;
                    let rz = block_z - i.dens_min_z;
                    self.col_dens = if rx >= 0 && rz >= 0 && rx < i.dens_size_x && rz < i.dens_size_z {
                        ((rx + rz * i.dens_size_x) * i.dens_size_y) as isize
                    } else {
                        -1
                    };
                }

                // below the preliminary surface the tree is specialised per y interval (see Program::specialize_below)
                let min_surface = self.min_surface_level();
                if self.preliminary_error { return; }
                let mut stone_above = 0i32;
                let mut water_height = i32::MIN;
                let mut next_ceiling_stone_y = i32::MAX;
                let end_y = min_y;
                // interval of y_breaks for the current y (y only decreases within a column)
                let breaks = &self.prog.y_breaks;
                let mut interval = DescendingInterval::NEW_COLUMN;
                let col_base = col * self.chunk.h;
                let mut y = height;
                while y >= end_y {
                    // The preceding downward scan already classified the
                    // rest of this stone run. Only the current Y can be
                    // changed by a surface rule, so that classification
                    // remains valid at the lower, unvisited heights.
                    let inside_stone_run = y > next_ceiling_stone_y;
                    let f = if inside_stone_run { 0 } else { self.chunk.descending_flags(self.flags, col_base, y) };
                    if f & F_AIR != 0 {
                        stone_above = 0;
                        water_height = i32::MIN;
                    } else if f & F_FLUID != 0 {
                        if water_height == i32::MIN {
                            water_height = y + 1;
                        }
                    } else {
                        if !inside_stone_run {
                            next_ceiling_stone_y = if min_y == i32::MIN {
                                self.ceiling_stone_floor_at_i32_min(col, y)
                            } else {
                                self.chunk.ceiling_stone_floor(self.flags, col, y, |_| self.count(7))
                            };
                        }
                        stone_above += 1;
                        self.count(6);
                        let stone_below = y - next_ceiling_stone_y + 1;
                        // context.updateY
                        self.yst += 1;
                        self.block_y = y;
                        self.water_height = water_height;
                        self.stone_below = stone_below;
                        self.stone_above = stone_above;
                        if y >= min_y && y <= max_y {
                            let result = if y < min_surface {
                                self.apply_below(interval.index(breaks, y))
                            } else {
                                self.apply(self.root)
                            };
                            if let Some(state) = result {
                                self.set(col, y, state);
                            }
                        }
                    }
                    y -= 1;
                }

                if surface_kind == BIOME_KIND_FROZEN_OCEAN {
                    let m = self.min_surface_level();
                    self.frozen_ocean_extension(col, m, surface_biome & BIOME_ID_MASK, starting_height);
                }
            }
        }
    }
}


struct DescendingInterval {
    index: usize,
    floor: i32,
}

impl DescendingInterval {
    const NEW_COLUMN: Self = Self { index: usize::MAX, floor: i32::MAX };

    /// Called only for descending Y strictly below another i32
    /// (minSurface), so the first valid Y is always below NEW_COLUMN.floor.
    #[inline(always)]
    fn index(&mut self, breaks: &[i32], y: i32) -> usize {
        if y < self.floor {
            self.refresh(breaks, y);
        }
        self.index
    }

    // Keep the old interval search off the steady loop, including its
    // writeback: the hit path does not write back the unchanged floor.
    #[cold]
    #[inline(never)]
    fn refresh(&mut self, breaks: &[i32], y: i32) {
        let mut index = if self.index == usize::MAX {
            breaks.partition_point(|&b| b <= y)
        } else {
            // Having crossed the last floor, start one interval lower.
            // Interval zero has floor i32::MIN and can never cross.
            self.index - 1
        };
        loop {
            let floor = if index == 0 { i32::MIN } else { breaks[index - 1] };
            if y >= floor {
                *self = Self { index, floor };
                return;
            }
            index -= 1;
        }
    }
}

/// Points at 256 initialized f32 bit patterns only after the upcall accepts.
#[derive(Clone, Copy)]
enum PreliminaryPlane {
    Off,
    Pending(*const u32),
    Ready(*const u32),
}

impl PreliminaryPlane {
    /// The pointer must be valid and aligned for 256 words if prepare returns
    /// success. The callback is the sole writer and may not retain it.
    unsafe fn resolve(
        self, x: usize, z: usize, prepare: impl FnOnce() -> f64,
    ) -> Result<(Self, Option<f32>), ()> {
        if x >= 16 || z >= 16 {
            return Ok((Self::Off, None));
        }
        let ptr = match self {
            Self::Off => return Ok((Self::Off, None)),
            Self::Ready(ptr) => ptr,
            Self::Pending(ptr) => match prepare() {
                1.0 => ptr,
                0.0 => return Ok((Self::Off, None)),
                _ => return Err(()),
            },
        };
        Ok((Self::Ready(ptr), Some(f32::from_bits(unsafe { ptr.add(x + z * 16).read() }))))
    }
}

pub unsafe fn build_surface(prog: &Program, inp: &SurfaceInput) -> i32 {
    unsafe { build_with_veins(prog, inp, std::ptr::null(), false, std::ptr::null()) }
}

pub unsafe fn build_with_veins(prog: &Program, inp: &SurfaceInput, veins: *const VeinPlan, legacy: bool, noises: *const *const crate::noise::Stack) -> i32 {
    unsafe { build_with_preliminary_batch(prog, inp, veins, legacy, noises, false) }
}

pub unsafe fn build_with_preliminary_batch(
    prog: &Program, inp: &SurfaceInput, veins: *const VeinPlan, legacy: bool,
    noises: *const *const crate::noise::Stack, batch: bool,
) -> i32 {
    unsafe { build_with_preliminary(prog, inp, veins, legacy, noises, batch, std::ptr::null()) }
}

/// The extra FFM allocation holds exactly 256 aligned words. Only the
/// synchronous OP_MIN_SURFACE_PLANE callback may fill it; Rust reads after 1.0.
pub unsafe fn build_with_preliminary_plane(
    prog: &Program, inp: &SurfaceInput, veins: *const VeinPlan, legacy: bool,
    noises: *const *const crate::noise::Stack, plane: *const u32,
) -> i32 {
    unsafe { build_with_preliminary(prog, inp, veins, legacy, noises, false, plane) }
}

unsafe fn build_with_preliminary(
    prog: &Program, inp: &SurfaceInput, veins: *const VeinPlan, legacy: bool,
    noises: *const *const crate::noise::Stack, batch: bool, plane: *const u32,
) -> i32 {
    let Some(tab) = BLOCKS.get() else { return ERR_UNSUPPORTED };
    let t_total = std::time::Instant::now();
    let flags = &tab.flags[..];
    let mut blocks = crate::scratch::BLOCKS.take();
    let mut non_empty = crate::scratch::NON_EMPTY.take();
    if let Err(e) = unsafe { decode_sections(&inp.sec_in(), flags, &mut blocks, &mut non_empty) } {
        return e;
    }
    stat(1, t_total.elapsed().as_nanos() as u64);
    let mut hm = [0i32; 256];
    unsafe { hm.copy_from_slice(std::slice::from_raw_parts(inp.heightmap, 256)) };

    if (inp.random_slot_count as u32) < prog.random_slots || (inp.dens_slot_count as u32) < prog.density_slots || inp.dens_size_y > 16 * 128 {
        return ERR_BAD_INPUT;
    }
    let possible = match inp.possible_biomes_len {
        ..=-1 => None,
        0 => Some(&[][..]),
        len => Some(unsafe { std::slice::from_raw_parts(inp.possible_biomes, len as usize) }),
    };
    let spec = spec_for(prog, possible);
    let mut scratch_lease = ScratchLease::take();
    let scratch = &mut scratch_lease.0;
    scratch.randoms.clear();
    scratch.randoms.extend((0..inp.random_slot_count as usize)
        .map(|i| unsafe { PositionalFactory { seed_lo: *inp.random_seeds.add(2 * i), seed_hi: *inp.random_seeds.add(2 * i + 1) } }));
    scratch.dens.extend((0..inp.dens_slot_count as usize).map(|i| unsafe { *inp.dens_ptrs.add(i) }));
    let clay_bands = unsafe { std::slice::from_raw_parts(inp.clay_bands, inp.clay_bands_len as usize) };
    if clay_bands.is_empty() {
        return ERR_BAD_INPUT;
    }
    let changes = unsafe { std::slice::from_raw_parts_mut(inp.out_changes, inp.out_changes_cap as usize) };
    let pp: &mut [i32] = if inp.out_pp.is_null() { &mut [] } else { unsafe { std::slice::from_raw_parts_mut(inp.out_pp, inp.out_pp_cap as usize) } };
    scratch.hm_types.clear();
    let hm_values: &mut [i32] = if inp.hm_count > 0 {
        unsafe {
            scratch.hm_types.extend(std::slice::from_raw_parts(inp.hm_types, inp.hm_count as usize).iter().map(|t| *t as u32));
            std::slice::from_raw_parts_mut(inp.hm_values, 256 * inp.hm_count as usize)
        }
    } else {
        &mut []
    };

    let h = inp.height as usize;
    let stamp0 = Stamped { stamp: 0, value: 0.0 };
    let n_slabs = (inp.dens_size_y.max(0) as usize).div_ceil(16);
    scratch.slab.clear();
    scratch.slab_ready.clear();
    scratch.slab_ready.resize(inp.dens_slot_count.max(0) as usize * n_slabs, false);
    let n_quarts = (inp.bq_nx.max(0) * inp.bq_ny.max(0) * inp.bq_nz.max(0)) as usize;
    scratch.quarts.clear();
    scratch.quarts.resize_with(n_quarts, || Cell::new(u32::MAX));
    scratch.biome_fiddles.begin_chunk(inp.biome_zoom_seed);
    scratch.noise2d.clear();
    scratch.noise2d.resize(prog.noise_slots as usize, stamp0);
    scratch.noise3d.clear();
    scratch.noise3d.resize(prog.noise_slots as usize, stamp0);
    // BAD1 is negotiated when the program is parsed. The original v5 table length
    // remains exact for unextended programs; record/replay supplies a null table.
    let base = 1 + prog.noise_slots as usize;
    let badlands_len = if prog.badlands && !noises.is_null() { 4 } else { 0 };
    let (noise_stacks, extras) = if noises.is_null() {
        (&[][..], &[][..])
    } else {
        let len = base + badlands_len + if prog.iceberg { 3 } else { 0 };
        unsafe { std::slice::from_raw_parts(noises, len) }.split_at(base)
    };
    let mut ev = Eval {
        prog,
        rules: &spec.rules.rules,
        root: spec.rules.root,
        below_roots: &spec.rules.below_roots,
        ore_pairs: &spec.rules.ore_pairs,
        inp,
        flags,
        block_of: &tab.block_of,
        chunk: Chunk { min_y: inp.min_y, max_y: inp.min_y + inp.height - 1, h, blocks, non_empty, hm },
        biome_fold: &spec.fold,
        legacy,
        // The first stack is secondary surface noise, the others use
        // material program slot numbers. Recordings use Java callbacks.
        noise_stacks,
        badlands: unsafe { badlands::Stacks::from_table(&extras[..badlands_len]) },
        iceberg: unsafe { iceberg::Stacks::from_table(&extras[badlands_len..]) },
        noise_mismatch: Cell::new(false),
        randoms: &scratch.randoms,
        veins: if veins.is_null() { &[] } else {
            unsafe { std::slice::from_raw_parts(veins, inp.dens_slot_count as usize) }
        },
        slab_buffer: &mut scratch.slab,
        slab_counts: [0; 2],
        slab_mismatch: false,
        slab_ready: &mut scratch.slab_ready,
        n_slabs,
        col_dens: -1,
        dens: &scratch.dens,
        clay_bands,
        quarts: &scratch.quarts,
        biome_fiddles: &mut scratch.biome_fiddles,
        cnt: Default::default(),
        changes,
        n_changes: 0,
        pp,
        n_pp: 0,
        hm_flags: &tab.hm_flags,
        hm_types: &scratch.hm_types,
        hm_values,
        overflow: false,
        xz: 1,
        block_x: 0,
        block_z: 0,
        grad_x: 0,
        grad_z: 0,
        surface_depth: 0,
        surface_secondary: stamp0,
        min_surface: Stamped { stamp: 0, value: 0 },
        preliminary_batch: batch && !inp.cb_out.is_null(),
        preliminary_plane: if plane.is_null() { PreliminaryPlane::Off } else { PreliminaryPlane::Pending(plane) },
        preliminary_error: false,
        preliminary_values: [0.0; 4],
        band_offset: Stamped { stamp: 0, value: 0 },
        noise2d: &mut scratch.noise2d,
        yst: 1,
        block_y: 0,
        water_height: 0,
        stone_below: 0,
        stone_above: 0,
        biome: Stamped { stamp: 0, value: 0 },
        noise3d: &mut scratch.noise3d,
    };
    let t_run = std::time::Instant::now();
    ev.run();
    stat(2, t_run.elapsed().as_nanos() as u64);
    stat(0, 1);
    #[cfg(feature = "stats")]
    for k in 0..9 {
        stat(4 + k, ev.cnt[k].get());
    }
    if ev.preliminary_error { return ERR_BAD_INPUT; }
    if ev.overflow {
        return ERR_OVERFLOW;
    }
    if !inp.out_counts.is_null() {
        unsafe {
            *inp.out_counts = ev.n_pp as i32;
            *inp.out_counts.add(1) = i32::from(ev.slab_mismatch) | (i32::from(ev.noise_mismatch.get()) << 1);
            *inp.out_counts.add(2) = ev.slab_counts[0];
            *inp.out_counts.add(3) = ev.slab_counts[1];
        }
    }
    if !inp.out_sec_kind.is_null() {
        let t_sec = std::time::Instant::now();
        if let Err(e) = unsafe { crate::palette::build_sections(&inp.sec_in(), &inp.sec_out(), tab, &ev.changes[..ev.n_changes]) } {
            return e;
        }
        stat(3, t_sec.elapsed().as_nanos() as u64);
    }
    stat(13, t_total.elapsed().as_nanos() as u64);
    if !inp.out_final.is_null() {
        unsafe {
            std::ptr::copy_nonoverlapping(ev.chunk.blocks.as_ptr() as *const i32, inp.out_final, ev.chunk.blocks.len());
        }
    }
    if !inp.out_heightmap.is_null() {
        unsafe { std::ptr::copy_nonoverlapping(ev.chunk.hm.as_ptr(), inp.out_heightmap, 256) };
    }
    let n = (ev.n_changes / 2) as i32;
    crate::scratch::BLOCKS.set(std::mem::take(&mut ev.chunk.blocks));
    crate::scratch::NON_EMPTY.set(std::mem::take(&mut ev.chunk.non_empty));
    n
}

/// Compare the chunk as Java left it (sections in `inp`) with what native predicted.
/// Writes up to 8 mismatches as (packed pos, expected, actual) triples to `report`; returns the mismatch count.
pub unsafe fn compare(inp: &SurfaceInput, expected: *const i32, report: *mut i32) -> i32 {
    let Some(tab) = BLOCKS.get() else { return ERR_UNSUPPORTED };
    let mut blocks = Vec::new();
    let mut non_empty = Vec::new();
    if let Err(e) = unsafe { decode_sections(&inp.sec_in(), &tab.flags, &mut blocks, &mut non_empty) } {
        return e;
    }
    let h = inp.height as usize;
    let exp = unsafe { std::slice::from_raw_parts(expected as *const u32, blocks.len()) };
    let mut n = 0;
    for (i, (&a, &e)) in blocks.iter().zip(exp).enumerate() {
        if a != e {
            if n < 8 {
                let col = i / h;
                let yy = i % h;
                unsafe {
                    *report.add(n * 3) = col as i32 | ((yy as i32) << 8);
                    *report.add(n * 3 + 1) = e as i32;
                    *report.add(n * 3 + 2) = a as i32;
                }
            }
            n += 1;
        }
    }
    n as i32
}

#[test]
fn four_bit_rows_decode_to_vertical_columns() {
    let data: Vec<i64> = (0..256).map(|row| {
        let y = row / 16;
        let z = row % 16;
        (0..16).fold(0u64, |w, x| w | (((3 * x + 7 * y + z) % 16) as u64) << (x * 4)) as i64
    }).collect();
    let palette: Vec<i32> = (0..16).rev().collect();
    let input = SecIn {
        count: 1, height: 16, bits: &4, pal_off: &0, pal_len: &16,
        data_off: &0, pal_ids: palette.as_ptr(), data: data.as_ptr(),
    };
    let mut flags = [0u8; 16];
    flags[0] = F_AIR;
    let mut blocks = vec![u32::MAX; 4096];
    let mut counts = vec![];
    unsafe { decode_sections(&input, &flags, &mut blocks, &mut counts).unwrap() };
    assert_eq!(counts, [3840]);
    for (i, &state) in blocks.iter().enumerate() {
        let (x, y, z) = ((i / 16) % 16, i % 16, i / 256);
        assert_eq!(state, 15 - ((3 * x + 7 * y + z) % 16) as u32);
    }
    let invalid = SecIn { pal_len: &15, ..input };
    assert_eq!(unsafe { decode_sections(&invalid, &flags, &mut blocks, &mut counts) }, Err(ERR_BAD_INPUT));
}

/// Compute the 16x16 surface depth field in one call. The grid has a
/// single y plane, so the stack can share per-axis terms across columns.
/// # Safety
/// Stack and writable 256-int output must be live and disjoint.
#[unsafe(no_mangle)]
unsafe extern "C" fn wg_surface_depth(stack: *const crate::noise::Stack, x: i32, z: i32, lo: i64, hi: i64,
                                      legacy: i32, out: *mut [i32; 256]) {
    let v = crate::noise::Volume { size: [16, 1, 16], min: [x, 0, z], step: [1; 3] };
    let mut noise = [0.0; 256];
    unsafe { &*stack }.add_to_volume(&mut noise, &v, 1.0, 1.0, 1.0);
    let factory = PositionalFactory { seed_lo: lo, seed_hi: hi };
    let out = unsafe { &mut *out };
    for (col, value) in out.iter_mut().enumerate() {
        let mut r = factory.surface(x + (col & 15) as i32, 0, z + (col >> 4) as i32, legacy != 0);
        *value = (noise[col] as f64 * 2.75 + 3.0 + r.next_double() * 0.25) as i32;
    }
}


#[test]
fn surface_cached_folds_reuse_a_program_without_retaining_the_input_buffer() {
    use crate::program::{C_BIOME, R_BLOCK, R_CONDITION};
    let p = Program::parse(&[R_CONDITION, C_BIOME, 2, 3, 7, R_BLOCK, 8], &[]).unwrap();
    let q = Program::parse(&[R_CONDITION, C_BIOME, 2, 3, 7, R_BLOCK, 9], &[]).unwrap();
    let mut cache = SpecCache::default();
    let mut input = [3, 7];
    let always = cache.get(&p, Some(&input));
    assert_eq!(&*always.fold, &[FOLD_ALWAYS]);
    for _ in 0..256 {
        assert!(Rc::ptr_eq(&cache.get(&p, Some(&input)), &always));
    }
    assert_eq!(cache.admissions, 1);
    assert_eq!(cache.programs[&p.id].by_pattern.len(), 1);

    input[1] = -1;
    let mixed = cache.get(&p, Some(&input));
    assert_eq!(&*mixed.fold, &[FOLD_LAZY]);
    assert!(Rc::ptr_eq(&cache.get(&p, None), &mixed));
    assert_eq!(&*cache.get(&p, Some(&[])).fold, &[FOLD_NEVER]);
    assert!(Rc::ptr_eq(&cache.get(&p, Some(&[7, 3])), &always));
    assert!(Rc::ptr_eq(&cache.get(&p, Some(&[3, 7])), &always));
    assert!(!Rc::ptr_eq(&cache.get(&q, Some(&[3, 7])), &always));
    assert_eq!(cache.programs[&p.id].by_pattern.len(), 3);
}

#[test]
fn surface_scratch_reuses_capacities_but_nested_calls_are_independent() {
    let mut outer = ScratchLease::take();
    outer.0.quarts.resize_with(1024, || Cell::new(u32::MAX));
    outer.0.quarts[0].set(17);
    outer.0.slab.resize(4096, 0.0);
    outer.0.dens.push(std::ptr::dangling());
    let quart_allocation = outer.0.quarts.as_ptr();
    let slab_allocation = outer.0.slab.as_ptr();
    {
        let mut nested = ScratchLease::take();
        assert!(nested.0.quarts.is_empty() && nested.0.dens.is_empty());
        nested.0.quarts.resize_with(1024, || Cell::new(0));
        assert_ne!(nested.0.quarts.as_ptr(), quart_allocation);
    }
    assert_eq!(outer.0.quarts[0].get(), 17);
    drop(outer);
    let later = ScratchLease::take();
    assert!(later.0.dens.is_empty());
    assert_eq!(later.0.quarts.as_ptr(), quart_allocation);
    assert_eq!(later.0.slab.as_ptr(), slab_allocation);
}

#[test]
fn surface_large_possible_sets_share_patterns_without_retaining_keys() {
    use crate::program::{C_BIOME, R_BLOCK, R_CONDITION};
    let parse = || Program::parse(&[R_CONDITION, C_BIOME, 2, 3, 7, R_BLOCK, 8], &[]).unwrap();
    let program = parse();
    let mut cache = SpecCache::default();
    let mut ids = [3; SPEC_INPUT_IDS_LIMIT + 1];
    let always = cache.get(&program, Some(&ids[..SPEC_INPUT_IDS_LIMIT]));
    assert_eq!(&*always.fold, &[FOLD_ALWAYS]);
    assert!(Rc::ptr_eq(&cache.get(&program, Some(&ids)), &always));
    assert_eq!(cache.admissions, 1);

    ids[SPEC_INPUT_IDS_LIMIT] = i32::MAX;
    let mixed = cache.get(&program, Some(&ids));
    assert_eq!(&*mixed.fold, &[FOLD_LAZY]);
    ids[SPEC_INPUT_IDS_LIMIT] = -1;
    assert!(Rc::ptr_eq(&cache.get(&program, Some(&ids)), &mixed));
    ids.fill(i32::MAX);
    let never = cache.get(&program, Some(&ids));
    assert_eq!(&*never.fold, &[FOLD_NEVER]);
    assert_eq!(cache.programs[&program.id].known.len(), 1);
    assert_eq!(cache.programs[&program.id].by_pattern.len(), 3);
    assert!(Rc::ptr_eq(&cache.recent.as_ref().unwrap().spec, &always));
    assert_eq!(cache.admissions, 3);

    // Large sets alone cannot grow the pattern cache indefinitely. An old
    // spec still borrowed by an outer call remains valid across eviction.
    for _ in cache.admissions..SPEC_CACHE_ADMISSIONS {
        cache.get(&parse(), Some(&ids));
    }
    assert_eq!(cache.admissions, SPEC_CACHE_ADMISSIONS);
    assert!(Rc::ptr_eq(&cache.get(&program, Some(&ids)), &never));
    let next = parse();
    cache.get(&next, Some(&ids));
    assert_eq!(cache.admissions, 1);
    assert_eq!(cache.programs.len(), 1);
    assert!(cache.recent.is_none());
    assert_eq!(&*always.fold, &[FOLD_ALWAYS]);
    assert_eq!(&*mixed.fold, &[FOLD_LAZY]);
    assert_eq!(&*never.fold, &[FOLD_NEVER]);
}

#[test]
fn surface_scratch_releases_oversized_capacity_and_keeps_smaller_nested_buffer() {
    let mut outer = ScratchLease::take();
    outer.0.slab.reserve_exact(MAX_RETAINED_SCRATCH_BYTES / size_of::<f32>());
    outer.0.dens.reserve_exact(1);
    // No logical elements (and no single buffer over the threshold):
    // retention must use the combined allocated capacities.
    assert!(outer.0.slab.is_empty());
    assert!(outer.0.retained_capacity_bytes() > MAX_RETAINED_SCRATCH_BYTES);
    let nested_ptr;
    {
        let mut nested = ScratchLease::take();
        nested.0.slab.resize(4096, 1.0);
        nested_ptr = nested.0.slab.as_ptr();
    }
    drop(outer);
    let reused = ScratchLease::take();
    assert_eq!(reused.0.slab.as_ptr(), nested_ptr);
    assert!(reused.0.retained_capacity_bytes() <= MAX_RETAINED_SCRATCH_BYTES);
}

#[test]
fn surface_biome_fiddles_reuse_corners_but_not_aliases_or_old_seeds() {
    fn bits(offsets: [f64; 3]) -> [u64; 3] {
        offsets.map(f64::to_bits)
    }
    let mut cache = BiomeFiddles::default();
    let a = [-1, 15, 3];
    let aliases = [[7, 15, 3], [-1, -1, 3], [-1, 15, 11], [i32::MAX, 15, 3]];
    cache.begin_chunk(i64::MAX);
    let allocation = cache.entries.as_ptr();
    for pos in aliases {
        assert_eq!(bits(cache.offsets(a)), bits(fiddle_offsets(i64::MAX, a)));
        assert_eq!(bits(cache.offsets(pos)), bits(fiddle_offsets(i64::MAX, pos)));
        assert_eq!(bits(cache.offsets(a)), bits(fiddle_offsets(i64::MAX, a)));
        assert_eq!(bits(cache.offsets(a)), bits(fiddle_offsets(i64::MAX, a)));
    }
    let old_seed = bits(cache.offsets(a));
    cache.begin_chunk(i64::MIN);
    assert_eq!(cache.entries.as_ptr(), allocation);
    let new_seed = bits(cache.offsets(a));
    assert_eq!(new_seed, bits(fiddle_offsets(i64::MIN, a)));
    assert_ne!(new_seed, old_seed);

    cache.epoch = u32::MAX;
    cache.begin_chunk(0);
    assert_eq!(cache.entries.as_ptr(), allocation);
    assert_eq!(cache.epoch, 1);
    assert_eq!(bits(cache.offsets([0; 3])), [(-0.45f64).to_bits(); 3]);
    assert_eq!(bits(cache.offsets(a)), bits(fiddle_offsets(0, a)));
}

#[test]
fn surface_ceiling_scan_stops_on_live_fluid_air_and_virtual_void() {
    const AIR: u32 = 0;
    const STONE: u32 = 1;
    const LAVA: u32 = 2;
    const OTHER_STONE: u32 = 3;
    const WATER: u32 = 4;
    let flags = [F_AIR, 0, F_FLUID, 0, F_FLUID | F_WATER];
    let mut chunk = Chunk {
        min_y: -64,
        max_y: -59,
        h: 6,
        // Adjacent column and stone above the search must not be visited.
        blocks: vec![WATER, AIR, AIR, AIR, AIR, WATER, STONE, AIR, LAVA, OTHER_STONE, STONE, STONE],
        non_empty: vec![],
        hm: [0; 256],
    };
    let mut visited = Vec::new();
    let mut find = |chunk: &Chunk, col, y, floor, order: &[u32]| {
        visited.clear();
        assert_eq!(chunk.ceiling_stone_floor(&flags, col, y, |s| visited.push(s)), floor);
        assert_eq!(visited, order);
    };
    find(&chunk, 1, -59, -61, &[STONE, OTHER_STONE, LAVA]);

    // Another operation changes only this column. No previously cached
    // Floor (and no later/neighboring stone) may affect the new scan.
    chunk.blocks[8] = STONE;
    find(&chunk, 1, -59, -62, &[STONE, OTHER_STONE, STONE, AIR]);
    chunk.blocks[7] = STONE;
    find(&chunk, 1, -59, -64, &[STONE, OTHER_STONE, STONE, STONE, STONE, VOID_AIR]);
    find(&chunk, 1, -64, -64, &[VOID_AIR]);

    chunk.blocks[9] = WATER;
    find(&chunk, 1, -59, -60, &[STONE, WATER]);
    chunk.blocks[10] = VOID_AIR;
    find(&chunk, 1, -59, -59, &[VOID_AIR]);
}

#[test]
fn descending_flags_keep_virtual_air_and_observe_live_column_state() {
    let mut chunk = Chunk {
        min_y: -16,
        max_y: -1,
        h: 16,
        blocks: vec![0; 256 * 16],
        non_empty: vec![4096],
        hm: [0; 256],
    };
    let flags = [0, F_AIR | F_AIR_BLOCK, F_FLUID | F_WATER, F_AIR];
    let col = 17 * chunk.h;
    let adjacent = 18 * chunk.h;
    chunk.blocks[col] = 2;
    chunk.blocks[col + 15] = 3;
    chunk.blocks[adjacent] = 1;
    assert_eq!(chunk.descending_flags(&flags, col, i32::MAX), F_AIR);
    assert_eq!(chunk.descending_flags(&flags, col, 0), F_AIR);
    assert_eq!(chunk.descending_flags(&flags, col, -1), F_AIR);
    assert_eq!(chunk.descending_flags(&flags, col, -16), F_FLUID | F_WATER);
    chunk.blocks[col] = 1;
    assert_eq!(chunk.descending_flags(&flags, col, -16), F_AIR | F_AIR_BLOCK);
    assert_eq!(chunk.descending_flags(&flags, adjacent, -16), F_AIR | F_AIR_BLOCK);
    assert_eq!(chunk.descending_flags(&flags, col, -15), 0);
}

#[test]
fn cached_interval_matches_partition_on_descents_and_new_columns() {
    let stock = [-63, -59, 1, 8, 60, 62, 63, 256];
    let signed = [i32::MIN, i32::MIN + 1, -3, 0, 9, i32::MAX - 1, i32::MAX];
    for breaks in [&[][..], &stock, &signed, &[i32::MIN], &[i32::MAX]] {
        for start in [i32::MAX - 1, 256, 61, 0, -63, i32::MIN] {
            let mut it = DescendingInterval::NEW_COLUMN;
            let descents = [start, start, start.saturating_sub(1), start.saturating_sub(99), i32::MIN];
            for y in descents.into_iter().chain([i32::MIN]) {
                assert_eq!(it.index(breaks, y), breaks.partition_point(|&b| b <= y));
            }
        }
        // Dense crossing and repeated exact lower bounds.
        let mut it = DescendingInterval::NEW_COLUMN;
        for y in (-80..=270).rev().flat_map(|y| [y, y]) {
            assert_eq!(it.index(breaks, y), breaks.partition_point(|&b| b <= y));
        }
    }
}

#[test]
fn preliminary_plane_publishes_only_on_success_and_preserves_raw_order() {
    let mut words = std::mem::MaybeUninit::<[u32; 256]>::uninit();
    let dst = words.as_mut_ptr().cast::<u32>();
    let pending = PreliminaryPlane::Pending(dst);
    let raw = |i: usize| [0x7fa0_0001, 0x8000_0000, 0x3f7f_ffff, 0xff80_0000][i % 4] ^ (i as u32 >> 2);
    let (ready, first) = unsafe { pending.resolve(0, 0, || {
        for i in 0..256 {
            dst.add(i).write(raw(i));
        }
        1.0
    }) }.unwrap();
    assert_eq!(first.unwrap().to_bits(), raw(0));
    // Runtime traversal is X-outer, Z-inner; storage is X-fastest.
    for x in 0..16 {
        for z in 0..16 {
            let (_, value) = unsafe { ready.resolve(x, z, || panic!("repeated upcall")) }.unwrap();
            assert_eq!(value.unwrap().to_bits(), raw(x + 16 * z));
        }
    }

    let unreadable = PreliminaryPlane::Pending(std::ptr::NonNull::<u32>::dangling().as_ptr());
    let (off, value) = unsafe { unreadable.resolve(0, 0, || 0.0) }.unwrap();
    assert!(value.is_none() && matches!(off, PreliminaryPlane::Off));
    assert!(unsafe { off.resolve(8, 8, || panic!("unexpected retry")) }.unwrap().1.is_none());
    assert!(unsafe { unreadable.resolve(0, 0, || -1.0) }.is_err());
    assert!(unsafe { unreadable.resolve(0, 0, || f64::NAN) }.is_err());
    assert!(unsafe { unreadable.resolve(16, 0, || panic!("out of bounds upcall")) }.unwrap().1.is_none());
}

#[test]
fn general_nibble_validation_matches_scalar_at_adjacent_lanes() {
    // Compare every pair of adjacent values, with the rest at the largest
    // valid value to detect accidental carry propagation or high-bit leakage.
    const ONES: u64 = 0x1111_1111_1111_1111;
    for len in [3, 5, 6, 7, 9, 10, 11, 12, 13, 14, 15] {
        let fill = ONES * (len as u64 - 1);
        for lane in 0..15 {
            let shift = 4 * lane;
            for a in 0..16 {
                for b in 0..16 {
                    let word = (fill & !(0xff << shift)) | ((a | b << 4) as u64) << shift;
                    assert_eq!(validate_general_nibbles(&[fill, word], len), a < len && b < len);
                }
            }
        }
    }
}

#[test]
fn four_bit_palette_precheck_matches_all_lengths_and_rejects_edge_nibbles() {
    let ids: Vec<i32> = (0..16).rev().collect();
    let flags: Vec<u8> = (0..16).map(|state| if state % 3 == 0 { F_AIR } else { 0 }).collect();
    let mut blocks = Vec::new();
    let mut counts = Vec::new();
    for pal_len in 1..=16 {
        let words: Vec<i64> = (0..256).map(|row| {
            (0..16).fold(0_u64, |word, x| {
                word | ((((x + row * 7) % pal_len) as u64) << (x * 4))
            }) as i64
        }).collect();
        let input = SecIn {
            count: 1, height: 16, bits: &4, pal_off: &0, pal_len: &(pal_len as i32),
            data_off: &0, pal_ids: ids.as_ptr(), data: words.as_ptr(),
        };
        unsafe { decode_sections(&input, &flags, &mut blocks, &mut counts) }.unwrap();
        let mut expected_count = 0;
        for x in 0..16 {
            for z in 0..16 {
                for y in 0..16 {
                    let state = ids[(x + (y * 16 + z) * 7) % pal_len];
                    assert_eq!(blocks[(x + z * 16) * 16 + y], state as u32);
                    expected_count += i32::from(flags[state as usize] & F_AIR == 0);
                }
            }
        }
        assert_eq!(counts, [expected_count]);
        if pal_len < 16 {
            for (row, shift) in [(0, 0), (255, 60)] {
                let mut bad = words.clone();
                bad[row] = ((bad[row] as u64 & !(15 << shift)) | (pal_len as u64) << shift) as i64;
                let invalid = SecIn { data: bad.as_ptr(), ..input };
                assert_eq!(unsafe { decode_sections(&invalid, &flags, &mut blocks, &mut counts) }, Err(ERR_BAD_INPUT));
                // As before, this error is reported after the invalid
                // section was decoded using sentinel IDs; count is uncommitted.
                for (col, heights) in blocks.chunks_exact(16).enumerate() {
                    for (y, &state) in heights.iter().enumerate() {
                        let word = bad[y * 16 + col / 16] as u64;
                        let index = ((word >> ((col % 16) * 4)) & 15) as usize;
                        let expected = if index < pal_len { ids[index] as u32 } else { u32::MAX };
                        assert_eq!(state, expected);
                    }
                }
                assert_eq!(counts, [0]);
            }
        }
    }
    let invalid_ids = [-1, 0];
    let raw = [0i64; 256];
    let invalid = SecIn {
        count: 1, height: 16, bits: &4, pal_off: &0, pal_len: &2,
        data_off: &0, pal_ids: invalid_ids.as_ptr(), data: raw.as_ptr(),
    };
    assert_eq!(unsafe { decode_sections(&invalid, &flags, &mut blocks, &mut counts) }, Err(ERR_BAD_INPUT));
}

#[test]
fn two_nibble_section_counts_follow_palette_airness_and_validate_each_word() {
    let mut packed = [0u64; 256];
    packed[0] = 0x1111_0000_1111_0000;
    packed[127] = 1u64 << 60;
    packed[255] = 1;
    for (solid, expected) in [([0, 0], 0), ([1, 1], 4096), ([0, 1], 10), ([1, 0], 4086)] {
        assert_eq!(two_nibble_solid_count(&packed, solid), Some(expected));
        for (word, nibble) in [(0, 0), (255, 60)] {
            let mut invalid = packed;
            invalid[word] |= 2 << nibble;
            assert_eq!(two_nibble_solid_count(&invalid, solid), None);
        }
    }
}

#[test]
fn packed_nibble_popcnt_matches_portable_count_and_invalid_inputs() {
    let mut packed = [0u64; 256];
    let mut seed = 0x123456789abcdef0u64;
    for word in &mut packed {
        seed = seed.wrapping_mul(6364136223846793005).wrapping_add(1);
        *word = seed & !TWO_NIBBLE_INVALID;
    }
    let portable = validated_nibble_ones(&packed);
    assert!(portable.is_some_and(|n| n > 0 && n < 4096));
    #[cfg(target_arch = "x86_64")]
    if std::is_x86_feature_detected!("popcnt") {
        assert_eq!(unsafe { validated_nibble_ones_popcnt(&packed) }, portable);
        for (i, shift) in [(0, 0), (255, 60)] {
            let mut invalid = packed;
            invalid[i] |= 2 << shift;
            assert_eq!(unsafe { validated_nibble_ones_popcnt(&invalid) }, None);
            assert_eq!(validated_nibble_ones(&invalid), None);
        }
    }
}

#[test]
fn uniform_sections_merge_only_same_valid_neighbors_and_keep_error_prefix() {
    let ids = [1, 1, 0, 2, 0, 9];
    let flags = [F_AIR, 0, 0];
    let bits = [0, 0, 4, 0, 0];
    let offsets = [0, 1, 2, 3, 4];
    let lengths = [1, 1, 1, 1, 1];
    let data_offsets = [0; 5];
    let data = [0i64; 256];
    let sec = SecIn {
        count: 5, height: 80, bits: bits.as_ptr(), pal_off: offsets.as_ptr(), pal_len: lengths.as_ptr(),
        data_off: data_offsets.as_ptr(), pal_ids: ids.as_ptr(), data: data.as_ptr(),
    };
    let mut blocks = vec![77; 256 * 80];
    let mut counts = Vec::new();
    let check_prefix = |blocks: &[u32]| {
        for col in blocks.chunks_exact(80) {
            assert_eq!(&col[..32], &[1; 32]);
            assert_eq!(&col[32..48], &[0; 16]);
            assert_eq!(&col[48..64], &[2; 16]);
        }
    };
    unsafe { decode_sections(&sec, &flags, &mut blocks, &mut counts) }.unwrap();
    check_prefix(&blocks);
    assert!(blocks.chunks_exact(80).all(|c| c[64..] == [0; 16]));
    assert_eq!(counts, [4096, 4096, 0, 4096, 0]);

    // The valid prefix, including the unfinished run at section 3, is
    // committed; unlike it, the invalid section must retain the old scratch.
    blocks.fill(77);
    let invalid_offsets = [0, 1, 2, 3, 5];
    let invalid = SecIn { pal_off: invalid_offsets.as_ptr(), ..sec };
    assert_eq!(unsafe { decode_sections(&invalid, &flags, &mut blocks, &mut counts) }, Err(ERR_BAD_INPUT));
    check_prefix(&blocks);
    assert!(blocks.chunks_exact(80).all(|c| c[64..] == [77; 16]));
    assert_eq!(counts, [4096, 4096, 0, 4096, 0]);
}

#[test]
fn batched_preliminary_floor_preserves_java_cast_and_wrap() {
    let explicit = [f32::NAN, f32::INFINITY, f32::NEG_INFINITY, -0.0, 0.0,
        -0.25, -6.5, 6.999, i32::MIN as f32, i32::MAX as f32];
    let mut rng = 7u32;
    let anywhere = (0..4096).map(|_| {
        rng = rng.wrapping_mul(1664525).wrapping_add(1013904223);
        f32::from_bits(rng)
    });
    for value in explicit.into_iter().chain(anywhere) {
        let from_java_callback = f32::from_bits((value.to_bits() as i32 as f64) as i32 as u32);
        assert_eq!(value.to_bits(), from_java_callback.to_bits());
        for depth in [-16i32, 0, 7, i32::MIN, i32::MAX] {
            let reference = (((value as f64).floor() as i32).wrapping_add(depth)).wrapping_sub(8);
            assert_eq!(preliminary_level(value, depth), reference, "bits {:08x}", value.to_bits());
        }
    }
}

#[cfg(target_arch = "x86_64")]
#[test]
fn two_nibble_avx2_preserves_exact_ids_and_column_offsets() {
    if !std::is_x86_feature_detected!("avx2") { return; }
    let ids = [0x5b89_c30du32, 0xace2_54efu32];
    let mut wide_ids = [u32::MAX; 16];
    wide_ids[..2].copy_from_slice(&ids);
    let mut seed = 0x1234_5678_9abc_def0_u64;
    let words: [u64; 256] = std::array::from_fn(|_| {
        seed = seed.wrapping_mul(6364136223846793005).wrapping_add(1);
        seed & !TWO_NIBBLE_INVALID
    });
    for (height, offset) in [(16, 0), (32, 16), (384, 224)] {
        let mut expected = vec![77; 256 * height];
        let mut actual = expected.clone();
        decode_nibble_rows::<false, false>(&words, &wide_ids, &[0; 16], &mut expected, height, offset);
        unsafe { decode_two_nibble_avx2(&words, ids, &mut actual, height, offset) };
        assert_eq!(actual, expected);
    }
}
