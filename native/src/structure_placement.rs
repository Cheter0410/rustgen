//! Stock Minecraft 26.3 random-spread placement and reference predicates.
//!
//! Java retains registry lookup, non-stock or recursive exclusions, biome and
//! terrain tests, start creation and reference writes.

const MULTIPLIER: u64 = 25_214_903_917;
const MASK: u64 = (1 << 48) - 1;

struct Legacy(u64);

impl Legacy {
    fn new(seed: i64) -> Self {
        Self((seed as u64 ^ MULTIPLIER) & MASK)
    }

    fn bits(&mut self, n: u32) -> i32 {
        self.0 = self.0.wrapping_mul(MULTIPLIER).wrapping_add(11) & MASK;
        (self.0 >> (48 - n)) as i32
    }

    fn next_long(&mut self) -> i64 {
        let hi = i64::from(self.bits(32));
        let lo = i64::from(self.bits(32));
        // Java sign-extends the lower int before adding, not a u32 OR.
        (hi << 32).wrapping_add(lo)
    }

    fn next_float(&mut self) -> f32 {
        self.bits(24) as f32 * 5.960_464_5e-8_f32
    }

    fn next_double(&mut self) -> f64 {
        let hi = i64::from(self.bits(26));
        let lo = i64::from(self.bits(27));
        // The 26.3 bytecode is l2d then dmul by 2^-53. Some decompilers print
        // an F-suffixed literal here even though no float rounding occurs.
        ((hi << 27) + lo) as f64 * (1.0 / ((1u64 << 53) as f64))
    }

    fn next_int(&mut self, bound: i32) -> i32 {
        if bound & (bound - 1) == 0 {
            return ((i64::from(bound) * i64::from(self.bits(31))) >> 31) as i32;
        }
        loop {
            let draw = self.bits(31);
            let rest = draw % bound;
            // Java's signed int overflow rejects the biased suffix.
            if (draw - rest).wrapping_add(bound - 1) >= 0 {
                return rest;
            }
        }
    }

    fn spread(&mut self, bound: i32, triangular: bool) -> i32 {
        let first = self.next_int(bound);
        if triangular {
            (first + self.next_int(bound)) / 2
        } else {
            first
        }
    }
}

fn with_salt(seed: i64, x: i32, z: i32, salt: i32) -> Legacy {
    let mixed = i64::from(x)
        .wrapping_mul(341_873_128_712)
        .wrapping_add(i64::from(z).wrapping_mul(132_897_987_541))
        .wrapping_add(seed)
        .wrapping_add(i64::from(salt));
    Legacy::new(mixed)
}

fn with_large_feature_seed(seed: i64, x: i32, z: i32) -> Legacy {
    let mut rng = Legacy::new(seed);
    let x_scale = rng.next_long();
    let z_scale = rng.next_long();
    let mixed = i64::from(x).wrapping_mul(x_scale) ^ i64::from(z).wrapping_mul(z_scale) ^ seed;
    Legacy::new(mixed)
}

fn potential(
    seed: i64,
    x: i32,
    z: i32,
    spacing: i32,
    separation: i32,
    salt: i32,
    spread: i32,
) -> Option<(i32, i32)> {
    if !valid_spread(spacing, separation, salt, spread) {
        return None;
    }
    Some(potential_validated(
        seed,
        x,
        z,
        spacing,
        separation,
        salt,
        spread == 1,
    ))
}

fn valid_spread(spacing: i32, separation: i32, salt: i32, spread: i32) -> bool {
    // Match the stock descriptor codec; non-codec Java constructors still run in Java.
    (1..=4096).contains(&spacing)
        && (0..spacing).contains(&separation)
        && salt >= 0
        && (0..=1).contains(&spread)
}

fn potential_validated(
    seed: i64,
    x: i32,
    z: i32,
    spacing: i32,
    separation: i32,
    salt: i32,
    triangular: bool,
) -> (i32, i32) {
    let gx = x.div_euclid(spacing);
    let gz = z.div_euclid(spacing);
    let mut random = with_salt(seed, gx, gz, salt);
    let limit = spacing - separation;
    let ox = random.spread(limit, triangular);
    let oz = random.spread(limit, triangular);
    (
        gx.wrapping_mul(spacing).wrapping_add(ox),
        gz.wrapping_mul(spacing).wrapping_add(oz),
    )
}

/// Write the vanilla packed ChunkPos (x low, z high). Returns 0 on success,
/// -1 for fallback with no output touched. No allocation, callbacks or world writes.
///
/// # Safety
/// A non-null, aligned destination must permit writing one i64 exclusively.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn wg_structure_spread_v1(
    seed: i64,
    x: i32,
    z: i32,
    spacing: i32,
    separation: i32,
    salt: i32,
    spread: i32,
    out: *mut i64,
) -> i32 {
    if out.is_null() || !out.is_aligned() {
        return -1;
    }
    let Some((x, z)) = potential(seed, x, z, spacing, separation, salt, spread) else {
        return -1;
    };
    let packed = u64::from(x as u32) | (u64::from(z as u32) << 32);
    unsafe { out.write(packed as i64) };
    0
}

/// Small second predicate of AbstractSpreadingStructurePlacement. Neither
/// the potential-chunk check nor exclusion/neighbor/biome checks live here.
fn frequency(reducer: i32, seed: i64, x: i32, z: i32, salt: i32, chance: f32) -> Option<bool> {
    if salt < 0 || !(0.0..1.0).contains(&chance) {
        return None;
    }
    Some(match reducer {
        // The DEFAULT reducer in 26.3 passes salt, x, z in that order.
        0 => with_salt(seed, salt, x, z).next_float() < chance,
        1 => {
            let block = (x >> 4) ^ ((z >> 4) << 4);
            let mut rng = Legacy::new(i64::from(block) ^ seed);
            let _ = rng.bits(32);
            // fdiv/f2i saturates infinity, including a +0 probability.
            // -0 instead throws for the computed negative bound in Java.
            let bound = (1.0_f32 / chance) as i32;
            if bound <= 0 {
                return None;
            }
            rng.next_int(bound) == 0
        }
        2 => with_salt(seed, x, z, 10_387_320).next_float() < chance,
        3 => with_large_feature_seed(seed, x, z).next_double() < f64::from(chance),
        _ => return None,
    })
}

/// -1 means Java fallback; 0/1 means a successful predicate result.
#[unsafe(no_mangle)]
pub extern "C" fn wg_structure_frequency_v1(
    reducer: i32,
    seed: i64,
    x: i32,
    z: i32,
    salt: i32,
    chance: f32,
) -> i32 {
    frequency(reducer, seed, x, z, salt, chance)
        .map(i32::from)
        .unwrap_or(-1)
}

/// Whether an excluded, non-recursive stock random-spread set has a placement
/// anywhere in the square. The order is X outer, Z inner, spread then frequency;
/// Java retains the resolved Holder and guards the target and state classes.
/// -1: use the original Java traversal; 0/1: absent/present.
#[unsafe(no_mangle)]
pub extern "C" fn wg_structure_exclusion_v1(
    seed: i64,
    x: i32,
    z: i32,
    radius: i32,
    spacing: i32,
    separation: i32,
    salt: i32,
    spread: i32,
    reducer: i32,
    chance: f32,
) -> i32 {
    if !(1..=16).contains(&radius)
        || !valid_spread(spacing, separation, salt, spread)
        || !(0..=3).contains(&reducer)
        || !(0.0..=1.0).contains(&chance)
        // Vanilla increments each signed Java loop variable even at its upper
        // bound; leave wrapping and non-codec constructor inputs to Java.
        || x < i32::MIN + radius
        || z < i32::MIN + radius
        || x >= i32::MAX - radius
        || z >= i32::MAX - radius
    {
        return -1;
    }
    for cx in x - radius..=x + radius {
        for cz in z - radius..=z + radius {
            if potential_validated(seed, cx, cz, spacing, separation, salt, spread == 1) != (cx, cz)
            {
                continue;
            }
            if chance == 1.0 {
                return 1;
            }
            match frequency(reducer, seed, cx, cz, salt, chance) {
                Some(true) => return 1,
                Some(false) => (),
                // Leave unusual Java errors (legacy -0 frequency) untouched.
                None => return -1,
            }
        }
    }
    0
}

const START_HEADER: usize = 3;
const START_INITIALIZED: u64 = 1 << 48;

/// Advance exactly one bounded draw of the stock weighted start retry loop.
/// The caller retains this bounded packed cursor between attempts; neither
/// side draws again unless the original Java start attempt returns false.
/// words: [48-bit LCG state + present bit, remaining mask, remaining sum, ...weights].
/// Returns a stable original index, -1 for unsupported input (no output changed),
/// or -2 at exhaustion (no draw).
///
/// # Safety
/// A valid non-null aligned pointer must address START_HEADER + count i64s
/// populated as above and exclusively writable for the duration of the call.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn wg_structure_start_next_v1(
    seed: i64,
    x: i32,
    z: i32,
    data: *mut i64,
    count: i32,
) -> i32 {
    if data.is_null() || !data.is_aligned() || !(2..=32).contains(&count) {
        return -1;
    }
    let words = unsafe { std::slice::from_raw_parts_mut(data, START_HEADER + count as usize) };
    let previous = words[0] as u64;
    let active = words[1] as u64;
    let total = words[2];
    if active == 0 && total == 0 {
        return -2;
    }
    if total <= 0
        || total > i64::from(i32::MAX)
        || active == 0
        || active >= (1 << count)
        || (previous != 0 && previous & !MASK != START_INITIALIZED)
    {
        return -1;
    }
    let mut sum = 0_i64;
    for (i, &weight) in words[START_HEADER..].iter().enumerate() {
        if weight <= 0 || weight > i64::from(i32::MAX) {
            return -1;
        }
        if active & (1 << i) != 0 {
            sum += weight;
        }
    }
    if sum != total {
        return -1;
    }
    let mut rng = if previous == 0 {
        with_large_feature_seed(seed, x, z)
    } else {
        Legacy(previous & MASK)
    };
    let mut roll = i64::from(rng.next_int(total as i32));
    for i in 0..count as usize {
        let bit = 1 << i;
        if active & bit == 0 {
            continue;
        }
        let weight = words[START_HEADER + i];
        roll -= weight;
        if roll < 0 {
            words[0] = (rng.0 | START_INITIALIZED) as i64;
            words[1] = (active & !bit) as i64;
            words[2] = total - weight;
            return i as i32;
        }
    }
    -1
}

/// Plan the exact signed Java altitude adjustment for a stock piece builder.
/// Java draws (if flagged) from its original RandomSource and moves the pieces.
/// Result words are [delta before draw, nextInt bound, draw required].
///
/// # Safety
/// A supported non-null aligned output must permit exactly three i32 writes.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn wg_structure_piece_height_v1(
    mode: i32,
    a: i32,
    b: i32,
    padding: i32,
    min_y: i32,
    max_y: i32,
    out: *mut i32,
) -> i32 {
    if out.is_null() || !out.is_aligned() || !(0..=1).contains(&mode) {
        return -1;
    }
    let span = max_y.wrapping_sub(min_y).wrapping_add(1);
    let (base, bound, draw) = if mode == 0 {
        let limit = a.wrapping_sub(padding);
        let ceiling = span.wrapping_add(b).wrapping_add(1);
        (
            ceiling.wrapping_sub(max_y),
            limit.wrapping_sub(ceiling),
            ceiling < limit,
        )
    } else {
        let free = b.wrapping_sub(a).wrapping_add(1).wrapping_sub(span);
        (a.wrapping_sub(min_y), free, free > 1)
    };
    unsafe {
        out.write(base);
        out.add(1).write(bound);
        out.add(2).write(i32::from(draw));
    }
    0
}

const PIECE_BOUNDS_STRIDE: usize = 6;

/// Reduce [seed min XYZ/max XYZ, count boxes, output six coordinates].
/// No mutation of Java boxes; Java retains the first-box normalization and
/// reads each subsequent piece at its original visit.
///
/// # Safety
/// A supported non-null aligned input must be exclusively accessible for
/// count * 6 + 12 initialized i32s, including writable output.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn wg_structure_piece_bounds_v1(words: *mut i32, count: i32) -> i32 {
    if words.is_null() || !words.is_aligned() || !(1..=64).contains(&count) {
        return -1;
    }
    let n = PIECE_BOUNDS_STRIDE * (count as usize + 1);
    let data = unsafe { std::slice::from_raw_parts_mut(words, n + PIECE_BOUNDS_STRIDE) };
    let mut extrema = [0; PIECE_BOUNDS_STRIDE];
    extrema.copy_from_slice(&data[..PIECE_BOUNDS_STRIDE]);
    for b in data[PIECE_BOUNDS_STRIDE..n].chunks_exact(PIECE_BOUNDS_STRIDE) {
        for dim in 0..3 {
            extrema[dim] = extrema[dim].min(b[dim]);
            extrema[dim + 3] = extrema[dim + 3].max(b[dim + 3]);
        }
    }
    data[n..].copy_from_slice(&extrema);
    count
}

fn template_point(
    mirror: i32,
    rotation: i32,
    [mut x, y, mut z]: [i32; 3],
    [px, pz]: [i32; 2],
) -> [i32; 3] {
    match mirror {
        1 => z = z.wrapping_neg(),
        2 => x = x.wrapping_neg(),
        _ => (),
    }
    let (xx, zz) = match rotation {
        1 => (
            px.wrapping_sub(pz).wrapping_add(z),
            px.wrapping_add(pz).wrapping_sub(x),
        ),
        2 => (
            px.wrapping_add(pz).wrapping_sub(z),
            pz.wrapping_sub(px).wrapping_add(x),
        ),
        3 => (
            px.wrapping_add(px).wrapping_sub(x),
            pz.wrapping_add(pz).wrapping_sub(z),
        ),
        _ => (x, z),
    };
    [xx, y, zz]
}

/// Transform a bounded batch of position snapshots from the *already picked*
/// Java template palette. Buffer layout is [mirror, rotation, px, pz, XYZ...].
/// Output XYZ replaces input XYZ; nothing touches RNG, clipping, states or NBT.
///
/// # Safety
/// Supported pointers must have exclusive access to 4 + 3*count i32s.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn wg_structure_template_filter_v1(data: *mut i32, count: i32) -> i32 {
    if data.is_null() || !data.is_aligned() || !(2..=256).contains(&count) {
        return -1;
    }
    let words = unsafe { std::slice::from_raw_parts_mut(data, 4 + count as usize * 3) };
    let (mirror, rot, pivot) = (words[0], words[1], [words[2], words[3]]);
    if !(0..=2).contains(&mirror) || !(0..=3).contains(&rot) {
        return -1;
    }
    for point in words[4..].chunks_exact_mut(3) {
        let xyz = [point[0], point[1], point[2]];
        point.copy_from_slice(&template_point(mirror, rot, xyz, pivot));
    }
    count
}

/// Transform the two template-level points together, not the per-block path.
/// Input records are [mirror, rotation, x, y, z, pivot_x, pivot_z] twice,
/// followed by the two output XYZ records. Every operation wraps as a Java int.
///
/// # Safety
/// A supported pointer must permit exclusive reads and writes of 20 i32s.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn wg_structure_template_pair_v1(data: *mut i32, length: i32) -> i32 {
    if data.is_null() || !data.is_aligned() || length != 20 {
        return -1;
    }
    let words = unsafe { std::slice::from_raw_parts_mut(data, length as usize) };
    if !(0..=2).contains(&words[0])
        || !(0..=3).contains(&words[1])
        || !(0..=2).contains(&words[7])
        || !(0..=3).contains(&words[8])
    {
        return -1;
    }
    for point in 0..2 {
        let off = point * 7;
        let xyz = [words[off + 2], words[off + 3], words[off + 4]];
        let pivot = [words[off + 5], words[off + 6]];
        let transformed = template_point(words[off], words[off + 1], xyz, pivot);
        let out = 14 + point * 3;
        words[out..out + 3].copy_from_slice(&transformed);
    }
    0
}

/// Ground height from the columns Java actually read. Vanilla average
/// accumulates in a wrapping int and truncates toward zero; lowest starts at
/// the caller's inclusive LevelAccessor maximum plus one. Output is written
/// after the input samples, with no Java world access.
///
/// # Safety
/// A supported pointer must permit reading count i32s and writing one more.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn wg_structure_ground_height_v1(
    mode: i32,
    ceiling: i32,
    data: *mut i32,
    count: i32,
) -> i32 {
    if data.is_null()
        || !data.is_aligned()
        || !(0..=1).contains(&mode)
        || !(1..=4096).contains(&count)
    {
        return -1;
    }
    let samples = unsafe { std::slice::from_raw_parts_mut(data, count as usize + 1) };
    let heights = &samples[..count as usize];
    let result = if mode == 0 {
        heights.iter().copied().fold(0_i32, i32::wrapping_add) / count
    } else {
        heights.iter().copied().fold(ceiling, i32::min)
    };
    samples[count as usize] = result;
    0
}

/// Exact Java signed-int arithmetic for the two stock directional box
/// constructors. Geometry stays in raw order so Java normalizes and reports
/// invalid boxes once, just as the original constructors do.
/// words: [mode (orient=0/make=1), direction (S,N,W,E,UP,DOWN), xyz, dxyz, sizes, out6].
///
/// # Safety
/// A valid aligned output must be exclusive and hold 17 initialized i32s.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn wg_structure_box_orientation_v1(words: *mut i32, count: i32) -> i32 {
    if words.is_null() || !words.is_aligned() || count != 17 {
        return -1;
    }
    let data = unsafe { std::slice::from_raw_parts_mut(words, count as usize) };
    let (mode, dir) = (data[0], data[1]);
    if !(0..=1).contains(&mode) || !(0..=5).contains(&dir) {
        return -1;
    }
    let (x, y, z) = (data[2], data[3], data[4]);
    let (dx, dy, dz) = (data[5], data[6], data[7]);
    let (sx, sy, sz) = (data[8], data[9], data[10]);
    let end = |origin: i32, size: i32| origin.wrapping_add(size).wrapping_sub(1);
    let back = |origin: i32, size: i32| origin.wrapping_sub(size).wrapping_add(1);
    let result = if mode == 1 {
        let (width, depth) = if dir <= 1 { (sx, sz) } else { (sz, sx) };
        [x, y, z, end(x, width), end(y, sy), end(z, depth)]
    } else {
        let yy = y.wrapping_add(dy);
        let top = end(yy, sy);
        match dir {
            1 => {
                let xx = x.wrapping_add(dx);
                let zz = z.wrapping_add(dz);
                [xx, yy, back(zz, sz), end(xx, sx), top, zz]
            }
            2 => {
                let xx = x.wrapping_add(dz);
                let zz = z.wrapping_add(dx);
                [back(xx, sz), yy, zz, xx, top, end(zz, sx)]
            }
            3 => {
                let xx = x.wrapping_add(dz);
                let zz = z.wrapping_add(dx);
                [xx, yy, zz, end(xx, sz), top, end(zz, sx)]
            }
            _ => {
                let xx = x.wrapping_add(dx);
                let zz = z.wrapping_add(dz);
                [xx, yy, zz, end(xx, sx), top, end(zz, sz)]
            }
        }
    };
    data[11..].copy_from_slice(&result);
    0
}

/// Return the first inclusive 3D collision in an ordered stock batch.
/// Input consists of the six query coordinates followed by count six-int boxes.
/// -1 means no collision, -2 means Java fallback.
///
/// # Safety
/// For a supported count, a non-null aligned pointer must be readable for
/// (count + 1) * 6 i32s for the duration of the downcall.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn wg_structure_piece_collision_v1(boxes: *const i32, count: i32) -> i32 {
    if boxes.is_null() || !boxes.is_aligned() || !(2..=64).contains(&count) {
        return -2;
    }
    let data = unsafe { std::slice::from_raw_parts(boxes, (count as usize + 1) * 6) };
    let q = &data[..6];
    for (index, b) in data[6..].chunks_exact(6).enumerate() {
        if b[3] >= q[0]
            && b[0] <= q[3]
            && b[4] >= q[1]
            && b[1] <= q[4]
            && b[5] >= q[2]
            && b[2] <= q[5]
        {
            return index as i32;
        }
    }
    -1
}

const RING_STRIDE: usize = 3;

/// Produce the exact vanilla parent RNG/layout for one concentric ring set.
/// Each record is [angle bits, distance bits, independent legacy fork seed],
/// followed by the parent LCG's final 48-bit state for verification.
/// Java keeps trig/round, schedules the independent fork RNGs, and searches biomes.
///
/// # Safety
/// On supported input, out must permit exclusive writes of count * 3 + 1 i64s.
/// A descriptor or length outside the guarded range returns -1 without writing.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn wg_structure_ring_plan_v1(
    seed: i64,
    distance: i32,
    mut spread: i32,
    count: i32,
    out: *mut i64,
    length: i32,
) -> i32 {
    if out.is_null()
        || !out.is_aligned()
        || !(0..=1023).contains(&distance)
        || !(1..=1023).contains(&spread)
        || !(1..=4095).contains(&count)
        || length != count * RING_STRIDE as i32 + 1
    {
        return -1;
    }
    let mut rng = Legacy::new(seed);
    let mut angle = rng.next_double() * std::f64::consts::PI * 2.0;
    let mut in_ring = 0;
    let mut ring = 0;
    let output = unsafe { std::slice::from_raw_parts_mut(out, length as usize) };
    for i in 0..count {
        let radius = f64::from(4 * distance + distance * ring * 6)
            + (rng.next_double() - 0.5) * f64::from(distance) * 2.5;
        let off = i as usize * RING_STRIDE;
        output[off] = angle.to_bits() as i64;
        output[off + 1] = radius.to_bits() as i64;
        // LegacyRandomSource.fork seeds an independent child from the nextLong.
        output[off + 2] = rng.next_long();
        angle += std::f64::consts::TAU / f64::from(spread);
        in_ring += 1;
        if in_ring == spread {
            ring += 1;
            in_ring = 0;
            spread += 2 * spread / (ring + 1);
            // Vanilla uses count-i, including the candidate just emitted.
            spread = spread.min(count - i);
            angle += rng.next_double() * std::f64::consts::PI * 2.0;
        }
    }
    output[length as usize - 1] = rng.0 as i64;
    count
}

const REFERENCE_RADIUS: i32 = 8;
const REFERENCE_SIDE: usize = (2 * REFERENCE_RADIUS + 1) as usize;
const REFERENCE_COUNT: usize = REFERENCE_SIDE * REFERENCE_SIDE;

/// Fill the inclusive 17x17 vanilla visit order (X outer, Z inner).
/// Packed ChunkPos values place signed X in the low and Z in the high word.
/// Returns 289 on success, -1 for Java fallback without touching output.
///
/// # Safety
/// A non-null aligned destination with the exact length must accept exclusive
/// writes of 289 consecutive i64 values.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn wg_structure_reference_plan_v1(
    x: i32,
    z: i32,
    out: *mut i64,
    length: i32,
) -> i32 {
    let r = REFERENCE_RADIUS;
    if length != REFERENCE_COUNT as i32
        || out.is_null()
        || !out.is_aligned()
        // As in vanilla's signed i32 loops, defer pathological wrapping.
        || x < i32::MIN + r
        || x >= i32::MAX - r
        || z < i32::MIN + r
        || z >= i32::MAX - r
    {
        return -1;
    }
    let mut i = 0;
    for cx in x - r..=x + r {
        for cz in z - r..=z + r {
            let packed = u64::from(cx as u32) | (u64::from(cz as u32) << 32);
            unsafe { out.add(i).write(packed as i64) };
            i += 1;
        }
    }
    i as i32
}

fn reference_intersects(bounds: [i32; 4], chunk: [i32; 4]) -> i32 {
    i32::from(
        bounds[2] >= chunk[0]
            && bounds[0] <= chunk[2]
            && bounds[3] >= chunk[1]
            && bounds[1] <= chunk[3],
    )
}

/// Evaluate ordered input records [minX,minZ,maxX,maxZ,result] in one
/// call. Vanilla's inclusive comparisons use X and Z only.
///
/// # Safety
/// A valid non-null aligned pointer must address count*5 initialized i32s,
/// with exclusive access for the in-place results.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn wg_structure_reference_bounds_v1(
    records: *mut i32,
    count: i32,
    min_x: i32,
    min_z: i32,
    max_x: i32,
    max_z: i32,
) -> i32 {
    if records.is_null() || !records.is_aligned() || !(2..=32).contains(&count) {
        return -1;
    }
    let chunk = [min_x, min_z, max_x, max_z];
    let records = unsafe { std::slice::from_raw_parts_mut(records, (count as usize) * 5) };
    for record in records.chunks_exact_mut(5) {
        record[4] = reference_intersects([record[0], record[1], record[2], record[3]], chunk);
    }
    count
}

/// Sort by descending signed priority without moving Java-owned records.
/// Input priorities are already in the original shuffle order; their original
/// indices are a deterministic tie breaker, so equal priorities stay stable.
///
/// # Safety
/// A non-null `records` must address `2 * count` writable i32 values.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn wg_structure_jigsaw_priority_v1(records: *mut i32, count: i32) -> i32 {
    if records.is_null() || !(2..=1024).contains(&count) {
        return -1;
    }
    let count = count as usize;
    let records = unsafe { std::slice::from_raw_parts_mut(records, count * 2) };
    let (priority, order) = records.split_at_mut(count);
    jigsaw_priority_order(priority, order);
    count as i32
}

fn jigsaw_priority_order(priority: &[i32], order: &mut [i32]) {
    for (index, slot) in order.iter_mut().enumerate() {
        *slot = index as i32;
    }
    order.sort_unstable_by(|a, b| {
        priority[*b as usize]
            .cmp(&priority[*a as usize])
            .then_with(|| a.cmp(b))
    });
}

fn jigsaw_orientation_wire_valid(wire: i32) -> bool {
    (wire & !127) == 0 && (wire & 7) < 6 && ((wire >> 3) & 7) < 6
}

fn jigsaw_attachment(parent: i32, child: i32) -> bool {
    // Stock Direction ordinal pairs DOWN/UP, NORTH/SOUTH, WEST/EAST.
    (parent & 7) == ((child & 7) ^ 1)
        && ((parent & 64) != 0 || (parent & 56) == (child & 56))
        // Java Identifier equality owns the exact match; child name null is a wildcard.
        && (child & 64) == 0
}

/// One stock child-list batch: stable priority sort and attachment decisions
/// against the same original parent for every available immutable connector.
///
/// # Safety
/// A non-null `records` must address `3 * count` writable i32 values:
/// priorities, child orientation/name metadata, then packed index/match outputs.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn wg_structure_jigsaw_priority_attach_v1(
    records: *mut i32,
    count: i32,
    parent: i32,
) -> i32 {
    if records.is_null() || !(1..=1024).contains(&count) || !jigsaw_orientation_wire_valid(parent) {
        return -1;
    }
    let count = count as usize;
    let records = unsafe { std::slice::from_raw_parts_mut(records, count * 3) };
    let (priority, tail) = records.split_at_mut(count);
    let (children, output) = tail.split_at_mut(count);
    if !children.iter().copied().all(jigsaw_orientation_wire_valid) {
        return -1;
    }
    jigsaw_priority_order(priority, output);
    for slot in output {
        let index = *slot;
        let attach = jigsaw_attachment(parent, children[index as usize]);
        *slot = (index << 1) | i32::from(attach);
    }
    count as i32
}

/// Apply the existing Java RNG draw tape to a private stock weighted pool copy.
///
/// # Safety
/// `draws` and `order` may not overlap. Non-null `draws` must contain
/// `count - 1` integers and non-null `order` must have `count` writable integers.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn wg_structure_pool_shuffle_v1(
    draws: *const i32,
    order: *mut i32,
    count: i32,
) -> i32 {
    if draws.is_null() || order.is_null() || !(2..=16_384).contains(&count) {
        return -1;
    }
    let count = count as usize;
    let draws = unsafe { std::slice::from_raw_parts(draws, count - 1) };
    if draws
        .iter()
        .enumerate()
        .any(|(step, &draw)| draw < 0 || draw as usize >= count - step)
    {
        return -1;
    }
    let order = unsafe { std::slice::from_raw_parts_mut(order, count) };
    for (i, slot) in order.iter_mut().enumerate() {
        *slot = i as i32;
    }
    for (step, &draw) in draws.iter().enumerate() {
        order.swap(count - 1 - step, draw as usize);
    }
    count as i32
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn structure_pool_shuffle_replays_the_exact_descending_bound_tape() {
        let mut order = [-1, -1, -1, -1, -1];
        for invalid in [[5, 0, 0, 0], [0, -1, 0, 0], [0, 0, 3, 0], [0, 0, 0, 2]] {
            assert_eq!(unsafe { wg_structure_pool_shuffle_v1(invalid.as_ptr(), order.as_mut_ptr(), 5) }, -1);
            assert_eq!(order, [-1; 5]);
        }
        let tape = [1, 0, 2, 0];
        assert_eq!(unsafe { wg_structure_pool_shuffle_v1(tape.as_ptr(), order.as_mut_ptr(), 5) }, 5);
        assert_eq!(order, [4, 3, 2, 0, 1]);
        let self_swaps = [4, 3, 2, 1];
        assert_eq!(unsafe { wg_structure_pool_shuffle_v1(self_swaps.as_ptr(), order.as_mut_ptr(), 5) }, 5);
        assert_eq!(order, [0, 1, 2, 3, 4]);
        assert_eq!(unsafe { wg_structure_pool_shuffle_v1(tape.as_ptr(), order.as_mut_ptr(), 1) }, -1);
        assert_eq!(unsafe { wg_structure_pool_shuffle_v1(tape.as_ptr(), order.as_mut_ptr(), 16_385) }, -1);
    }

    #[test]
    fn structure_jigsaw_attachment_is_combined_with_stable_signed_order() {
        let wire = |front: i32, top: i32, flag: bool| front | (top << 3) | (i32::from(flag) << 6);
        for front in 0..6 {
            for child in 0..6 {
                assert_eq!(jigsaw_attachment(wire(front, 1, false), wire(child, 1, false)), front == child ^ 1);
            }
        }
        let p = wire(1, 2, false);
        let mut data = [
            i32::MIN, 7, 7, i32::MAX, 7,
            wire(0, 2, false), wire(0, 2, true), wire(0, 3, false),
            wire(1, 2, false), wire(0, 2, false),
            9, 9, 9, 9, 9,
        ];
        assert_eq!(unsafe { wg_structure_jigsaw_priority_attach_v1(data.as_mut_ptr(), 5, p) }, 5);
        assert_eq!(&data[10..], &[6, 2, 4, 9, 1]);
        assert_eq!(unsafe { wg_structure_jigsaw_priority_attach_v1(data.as_mut_ptr(), 5, p | 64) }, 5);
        assert_eq!(&data[10..], &[6, 2, 5, 9, 1]);
        data[7] = -1;
        assert_eq!(unsafe { wg_structure_jigsaw_priority_attach_v1(data.as_mut_ptr(), 5, p) }, -1);
        assert_eq!(&data[10..], &[6, 2, 5, 9, 1]);
        assert_eq!(unsafe { wg_structure_jigsaw_priority_attach_v1(data.as_mut_ptr(), 0, p) }, -1);
        assert_eq!(unsafe { wg_structure_jigsaw_priority_attach_v1(data.as_mut_ptr(), 5, 128) }, -1);
    }

    #[test]
    fn structure_jigsaw_priorities_are_signed_stable_and_leave_input_untouched() {
        let mut records = [i32::MIN, 0, i32::MAX, 0, i32::MAX, -1, i32::MIN, 9, 9, 9, 9, 9, 9, 9];
        assert_eq!(unsafe { wg_structure_jigsaw_priority_v1(records.as_mut_ptr(), 7) }, 7);
        assert_eq!(&records[..7], &[i32::MIN, 0, i32::MAX, 0, i32::MAX, -1, i32::MIN]);
        assert_eq!(&records[7..], &[2, 4, 1, 3, 5, 0, 6]);
        assert_eq!(unsafe { wg_structure_jigsaw_priority_v1(records.as_mut_ptr(), 1) }, -1);
        assert_eq!(unsafe { wg_structure_jigsaw_priority_v1(records.as_mut_ptr(), 1025) }, -1);
        assert_eq!(unsafe { wg_structure_jigsaw_priority_v1(std::ptr::null_mut(), 7) }, -1);
        assert_eq!(&records[7..], &[2, 4, 1, 3, 5, 0, 6]);
    }

    #[test]
    fn structure_spread_wraps_and_consumes_rejected_draws_in_order() {
        // For grid (0,0), first next(31) is INT_MAX, which bound 24 rejects.
        let seed = 186_643_050_248_275;
        let mut rng = Legacy::new(seed + 14_357_617);
        assert_eq!(rng.bits(31), i32::MAX);
        assert_eq!(potential(seed, 0, 0, 32, 8, 14_357_617, 0), Some((11, 5)));
        assert_eq!(potential(seed, 0, 0, 32, 8, 14_357_617, 1), Some((8, 17)));
        assert_eq!(
            potential(-42, -33, 31, 32, 8, 14_357_617, 0),
            Some((-45, 0))
        );
        assert_eq!(
            potential(i64::MAX, i32::MAX, i32::MIN, 31, 7, 14_357_617, 0),
            Some((-2_147_483_644, 2_147_483_627))
        );
        assert_eq!(
            potential(i64::MIN, i32::MIN, i32::MAX, 1, 0, 0, 1),
            Some((i32::MIN, i32::MAX))
        );
    }

    #[test]
    fn structure_frequency_reducers_keep_26_3_draw_and_rounding_order() {
        assert_eq!(frequency(0, -42, -33, 31, 14_357_617, 0.5), Some(true));
        assert_eq!(frequency(2, -42, -33, 31, 14_357_617, 0.5), Some(false));
        // For this seed the second next(31) is INT_MAX and rejected for bound 3.
        // The following accepted sample is 555284607 and divisible by 3.
        assert_eq!(
            frequency(1, 27_919_389_831_269, 0, 0, 0, 1.0 / 3.0),
            Some(true)
        );
        let cutoff = f32::from_bits(0x3c5c16d0);
        // The double lies between two floats. Rounding to f32 would make
        // the strict comparison at the upper boundary incorrectly fail.
        assert_eq!(frequency(3, -42, -33, 31, 14_357_617, cutoff), Some(true));
        assert_eq!(
            frequency(
                3,
                -42,
                -33,
                31,
                14_357_617,
                f32::from_bits(cutoff.to_bits() - 1)
            ),
            Some(false)
        );
    }

    #[test]
    fn structure_frequency_ffi_defers_input_outside_codec_and_java_errors() {
        assert_eq!(wg_structure_frequency_v1(0, 0, 0, 0, 0, 0.0), 0);
        assert_eq!(wg_structure_frequency_v1(1, 0, 0, 0, 0, -0.0), -1);
        for chance in [-1.0, 1.0, f32::NAN, f32::INFINITY] {
            assert_eq!(wg_structure_frequency_v1(0, 0, 0, 0, 0, chance), -1);
        }
        assert_eq!(wg_structure_frequency_v1(4, 0, 0, 0, 0, 0.5), -1);
        assert_eq!(wg_structure_frequency_v1(0, 0, 0, 0, -1, 0.5), -1);
    }

    #[test]
    fn structure_exclusion_witnesses_inclusive_range_and_neighbor_frequency() {
        let scan = |x, z, radius, reducer, chance| {
            wg_structure_exclusion_v1(-42, x, z, radius, 32, 8, 14_357_617, 0, reducer, chance)
        };
        assert_eq!(scan(-45, 0, 1, 0, 1.0), 1);
        assert_eq!(scan(-44, 1, 1, 0, 1.0), 1); // Inclusive negative-side corner.
        assert_eq!(scan(-43, 2, 1, 0, 1.0), 0);
        assert_eq!(scan(-43, 2, 2, 0, 1.0), 1);
        assert_eq!(scan(-45, 0, 1, 0, 0.0), 0);
        assert_eq!(scan(-45, 0, 1, 1, -0.0), -1); // Java throws at the candidate.
        assert_eq!(scan(-43, 2, 1, 1, -0.0), 0); // No frequency check without a candidate.
    }

    #[test]
    fn structure_exclusion_leaves_unsupported_bounds_and_descriptors_in_java() {
        let scan = |x, z, radius| wg_structure_exclusion_v1(0, x, z, radius, 1, 0, 0, 0, 0, 1.0);
        assert_eq!(scan(0, 0, 0), -1);
        assert_eq!(scan(0, 0, 17), -1);
        assert_eq!(scan(i32::MAX - 1, 0, 1), -1);
        assert_eq!(scan(0, i32::MAX - 1, 1), -1);
        assert_eq!(scan(i32::MIN, 0, 1), -1);
        assert_eq!(scan(i32::MIN + 1, i32::MAX - 2, 1), 1);
        assert_eq!(
            wg_structure_exclusion_v1(0, 0, 0, 1, 0, 0, 0, 0, 0, 1.0),
            -1
        );
        assert_eq!(
            wg_structure_exclusion_v1(0, 0, 0, 1, 1, 0, 0, 0, 4, 1.0),
            -1
        );
        assert_eq!(
            wg_structure_exclusion_v1(0, 0, 0, 1, 1, 0, 0, 0, 0, f32::NAN),
            -1
        );
    }

    #[test]
    fn structure_start_cursor_advances_one_retry_at_a_time_in_weight_order() {
        let mut cursor = [0, 0b111, 9, 1, 7, 1];
        let mut rng = with_large_feature_seed(-42, -33, 31);
        let mut java_order = vec![(0, 1), (1, 7), (2, 1)];
        while !java_order.is_empty() {
            let before = cursor;
            let bound: i32 = java_order.iter().map(|(_, weight)| weight).sum();
            assert_eq!(cursor[2], i64::from(bound));
            let mut roll = rng.next_int(bound);
            let chosen = java_order
                .iter()
                .position(|(_index, weight)| {
                    roll -= weight;
                    roll < 0
                })
                .unwrap();
            let expected = java_order.remove(chosen).0;
            assert_eq!(
                unsafe { wg_structure_start_next_v1(-42, -33, 31, cursor.as_mut_ptr(), 3) },
                expected
            );
            assert_eq!(cursor[0] as u64 & MASK, rng.0);
            assert_ne!(cursor[0], before[0]);
        }
        let done = cursor;
        assert_eq!(
            unsafe { wg_structure_start_next_v1(-42, -33, 31, cursor.as_mut_ptr(), 3) },
            -2
        );
        assert_eq!(cursor, done);
    }

    #[test]
    fn structure_start_invalid_weight_state_does_not_change_cursor() {
        for mut invalid in [
            [0, 3, 1, 0, 1],
            [0, 3, 2, 1, 2],
            [0, 3, 4_294_967_294, 2_147_483_647, 2_147_483_647],
        ] {
            let before = invalid;
            assert_eq!(
                unsafe { wg_structure_start_next_v1(0, 0, 0, invalid.as_mut_ptr(), 2) },
                -1
            );
            assert_eq!(invalid, before);
        }
    }

    #[test]
    fn structure_ground_height_keeps_signed_java_average_and_lowest_ceiling() {
        let mut heights = [i32::MAX, 3, 1, 54];
        assert_eq!(
            unsafe { wg_structure_ground_height_v1(0, 0, heights.as_mut_ptr(), 3) },
            0
        );
        assert_eq!(heights[3], -715_827_881);
        assert_eq!(
            unsafe { wg_structure_ground_height_v1(1, -64, heights.as_mut_ptr(), 3) },
            0
        );
        assert_eq!(heights, [i32::MAX, 3, 1, -64]);
        assert_eq!(
            unsafe { wg_structure_ground_height_v1(1, 0, heights.as_mut_ptr(), 0) },
            -1
        );
        assert_eq!(heights, [i32::MAX, 3, 1, -64]);
    }

    #[test]
    fn structure_template_filter_updates_xy_z_in_place_without_changing_order() {
        let mut data = [1, 1, -3, 13, -20, 7, 50, 18, 2, -80];
        assert_eq!(
            unsafe { wg_structure_template_filter_v1(data.as_mut_ptr(), 2) },
            2
        );
        assert_eq!(&data, &[1, 1, -3, 13, -66, 7, 30, 64, 2, -8]);
        assert_eq!(
            unsafe { wg_structure_template_filter_v1(data.as_mut_ptr(), 1) },
            -1
        );
        assert_eq!(&data, &[1, 1, -3, 13, -66, 7, 30, 64, 2, -8]);
    }

    #[test]
    fn structure_template_pair_preserves_mirror_pivot_and_signed_wrap() {
        let mut words = [
            1,
            1,
            -20,
            7,
            50,
            -3,
            13,
            2,
            2,
            i32::MIN,
            -8,
            4,
            4,
            -5,
            0,
            0,
            0,
            0,
            0,
            0,
        ];
        assert_eq!(
            unsafe { wg_structure_template_pair_v1(words.as_mut_ptr(), 20) },
            0
        );
        assert_eq!(&words[14..], &[-66, 7, 30, -5, -8, i32::MAX - 8]);
        words[7] = 3;
        let before = words;
        assert_eq!(
            unsafe { wg_structure_template_pair_v1(words.as_mut_ptr(), 20) },
            -1
        );
        assert_eq!(words, before);
    }

    #[test]
    fn structure_box_orientation_keeps_asymmetric_directions_and_raw_wrap() {
        let mut data = [0, 0, -31, 70, -97, -3, 4, 25, 5, 7, 11, 0, 0, 0, 0, 0, 0];
        let mut orient = |dir| {
            data[1] = dir;
            assert_eq!(
                unsafe { wg_structure_box_orientation_v1(data.as_mut_ptr(), 17) },
                0
            );
            <[i32; 6]>::try_from(&data[11..]).unwrap()
        };
        assert_eq!(orient(0), [-34, 74, -72, -30, 80, -62]);
        assert_eq!(orient(1), [-34, 74, -82, -30, 80, -72]);
        assert_eq!(orient(2), [-16, 74, -100, -6, 80, -96]);
        assert_eq!(orient(3), [-6, 74, -100, 4, 80, -96]);
        assert_eq!(orient(4), orient(0));
        data[0] = 1;
        data[1] = 4;
        data[2] = i32::MAX;
        assert_eq!(
            unsafe { wg_structure_box_orientation_v1(data.as_mut_ptr(), 17) },
            0
        );
        assert_eq!(&data[11..], &[i32::MAX, 70, -97, i32::MIN + 9, 76, -93]);
        let before = data;
        assert_eq!(
            unsafe { wg_structure_box_orientation_v1(data.as_mut_ptr(), 16) },
            -1
        );
        assert_eq!(data, before);
    }

    #[test]
    fn structure_piece_collision_respects_inclusive_three_axis_first_hit() {
        let boxes = [
            -20, -8, -14, -10, 2, -3, -13, 3, -7, -12, 9, -6, // Y is disjoint.
            -21, -10, -7, -20, -8, -6, // Touching X and Y edges.
            -18, -5, -9, -12, -2, -7, // Later hit must lose.
        ];
        assert_eq!(
            unsafe { wg_structure_piece_collision_v1(boxes.as_ptr(), 3) },
            1
        );
        assert_eq!(
            unsafe { wg_structure_piece_collision_v1(boxes.as_ptr(), 1) },
            -2
        );
        let mut moved = boxes;
        moved[2] = 100;
        moved[5] = 205;
        assert_eq!(
            unsafe { wg_structure_piece_collision_v1(moved.as_ptr(), 3) },
            -1
        );
    }

    #[test]
    fn structure_piece_height_preserves_optional_draw_and_wrapping_bounds() {
        let mut desc = [0; 3];
        let mut plan = |mode, a, b, padding, y1, y2| {
            assert_eq!(
                unsafe {
                    wg_structure_piece_height_v1(mode, a, b, padding, y1, y2, desc.as_mut_ptr())
                },
                0
            );
            desc
        };
        assert_eq!(plan(0, 63, -64, 10, -6, 12), [-56, 97, 1]);
        assert_eq!(plan(0, 5, 5, 0, 5, 10), [2, -7, 0]);
        assert_eq!(plan(1, 48, 70, 0, 4, 10), [44, 16, 1]);
        assert_eq!(plan(1, 48, 54, 0, 4, 10), [44, 0, 0]);
        // Comparison happens before the nextInt bound subtraction wraps.
        assert_eq!(plan(0, i32::MAX, -3, 0, 0, 0), [-1, i32::MIN, 1]);
        assert_eq!(
            unsafe { wg_structure_piece_height_v1(2, 0, 0, 0, 0, 0, desc.as_mut_ptr()) },
            -1
        );
        assert_eq!(desc, [-1, i32::MIN, 1]);
    }

    #[test]
    fn structure_piece_bounds_reduces_all_axes_without_touching_inputs() {
        let mut data = [
            -80,
            3_000_000,
            -64,
            -15,
            3_000_010,
            -60,
            -20,
            -99,
            123,
            5,
            20,
            130,
            i32::MIN,
            -7,
            -65,
            -8,
            i32::MAX,
            -62,
            0,
            0,
            0,
            0,
            0,
            0,
        ];
        let before = data;
        assert_eq!(
            unsafe { wg_structure_piece_bounds_v1(data.as_mut_ptr(), 0) },
            -1
        );
        assert_eq!(data, before);
        assert_eq!(
            unsafe { wg_structure_piece_bounds_v1(data.as_mut_ptr(), 2) },
            2
        );
        assert_eq!(&data[..18], &before[..18]);
        assert_eq!(&data[18..], &[i32::MIN, -99, -65, 5, i32::MAX, 130]);
    }

    #[test]
    fn structure_ring_plan_forks_in_draw_order_and_keeps_the_final_jitter() {
        let mut output = [0_i64; 4];
        // One member fills its ring, so vanilla still takes a final jitter draw.
        let mut rng = Legacy::new(-42);
        let angle = rng.next_double() * std::f64::consts::PI * 2.0;
        let radius = 128.0 + (rng.next_double() - 0.5) * 32.0 * 2.5;
        let fork = rng.next_long();
        let _ = rng.next_double();
        assert_eq!(
            unsafe { wg_structure_ring_plan_v1(-42, 32, 1, 1, output.as_mut_ptr(), 4) },
            1
        );
        assert_eq!(
            output,
            [
                angle.to_bits() as i64,
                radius.to_bits() as i64,
                fork,
                rng.0 as i64
            ]
        );
        assert_eq!(
            unsafe { wg_structure_ring_plan_v1(-42, 0, 0, 1, output.as_mut_ptr(), 4) },
            -1
        );
        assert_eq!(
            unsafe { wg_structure_ring_plan_v1(-42, 32, 1, 1, output.as_mut_ptr(), 3) },
            -1
        );
        assert_eq!(
            output,
            [
                angle.to_bits() as i64,
                radius.to_bits() as i64,
                fork,
                rng.0 as i64
            ]
        );
    }

    #[test]
    fn structure_reference_plan_orders_and_packs_the_entire_signed_window() {
        let mut output = [9_i64; REFERENCE_COUNT];
        for (x, z, length) in [(i32::MAX - 8, -6, 289), (-3, i32::MIN, 289), (-3, -6, 288)] {
            assert_eq!(
                unsafe { wg_structure_reference_plan_v1(x, z, output.as_mut_ptr(), length) },
                -1
            );
            assert_eq!(output, [9; REFERENCE_COUNT]);
        }
        assert_eq!(
            unsafe { wg_structure_reference_plan_v1(-3, -6, output.as_mut_ptr(), 289) },
            289
        );
        for (i, coords) in (-11..=5)
            .flat_map(|x| (-14..=2).map(move |z| (x, z)))
            .enumerate()
        {
            assert_eq!((output[i] as i32, (output[i] >> 32) as i32), coords);
        }
    }

    #[test]
    fn structure_reference_intersection_accepts_exact_xz_edges_not_adjacent_blocks() {
        let hits = |lo_x, lo_z, hi_x, hi_z| {
            reference_intersects([lo_x, lo_z, hi_x, hi_z], [-16, -32, -1, -17])
        };
        assert_eq!(hits(-16, -32, -16, -32), 1);
        assert_eq!(hits(-1, -17, 3, -12), 1);
        assert_eq!(hits(-17, -32, -17, -32), 0);
        assert_eq!(hits(0, -32, 0, -32), 0);
        assert_eq!(hits(-16, -33, -16, -33), 0);
        assert_eq!(hits(-16, -16, -16, -16), 0);
        let mut records = [-16, -32, -16, -32, 9, 0, -32, 0, -32, 9];
        assert_eq!(
            unsafe { wg_structure_reference_bounds_v1(records.as_mut_ptr(), 1, -16, -32, -1, -17) },
            -1
        );
        assert_eq!((records[4], records[9]), (9, 9));
        assert_eq!(
            unsafe { wg_structure_reference_bounds_v1(records.as_mut_ptr(), 2, -16, -32, -1, -17) },
            2
        );
        assert_eq!((records[4], records[9]), (1, 0));
    }

    #[test]
    fn structure_spread_ffi_checks_bounds_without_modifying_destination() {
        let mut out = -1;
        for (spacing, separation, salt, spread) in [
            (0, 0, 0, 0),
            (8, 8, 0, 0),
            (8, -1, 0, 0),
            (8, 1, -1, 0),
            (8, 1, 0, -1),
            (4097, 0, 0, 0),
            (12, 0, 17, 2),
        ] {
            assert_eq!(
                unsafe {
                    wg_structure_spread_v1(0, 0, 0, spacing, separation, salt, spread, &mut out)
                },
                -1
            );
            assert_eq!(out, -1);
        }
        assert_eq!(
            unsafe { wg_structure_spread_v1(0, 0, 0, 1, 0, 0, 0, std::ptr::null_mut()) },
            -1
        );
        assert_eq!(
            unsafe { wg_structure_spread_v1(0, i32::MIN, -25, 1, 0, 0, 1, &mut out) },
            0
        );
        assert_eq!((out as i32, (out >> 32) as i32), (i32::MIN, -25));
    }
}
