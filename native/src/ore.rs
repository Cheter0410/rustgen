//! OreFeature.doPlace geometry. Java supplies the world RNG draws
//! and applies the resulting positions in order, retaining every rule call.
const LIMIT: usize = 64;
const CAPACITY: usize = 16384;

// Packed rows for n=1..=LIMIT; n=0 has an empty row. Preserve the
// division's rounded f32 result before the Java-style widening to f64.
const LERP_STEP_COUNT: usize = LIMIT * (LIMIT + 1) / 2;
static LERP_STEPS: [f32; LERP_STEP_COUNT] = {
    let mut steps = [0.0; LERP_STEP_COUNT];
    let mut n = 1;
    let mut start = 0;
    while n <= LIMIT {
        let mut i = 0;
        while i < n {
            steps[start + i] = i as f32 / n as f32;
            i += 1;
        }
        start += n;
        n += 1;
    }
    steps
};

fn lerp_steps(n: usize) -> &'static [f32] {
    let start = n * n.saturating_sub(1) / 2;
    &LERP_STEPS[start..start + n]
}

// Vanilla's n <= 64 and ordinary draws yield radii below 4.5, so a
// span of 10 is enough. Oversized inputs still use the original loop.
const Z_TERMS: usize = 16;
const Y_TERMS: usize = 16;

fn positions(spheres: &mut [[f64; 4]], start: [i32; 3], width: i32, height: i32, min_y: i32, max_y: i32,
             out: &mut [[i32; 3]]) -> Option<usize> {
    positions_impl::<true, true>(spheres, start, width, height, min_y, max_y, out, || {}, || {})
}

fn positions_impl<const CACHE_Z: bool, const CACHE_Y: bool>(
    spheres: &mut [[f64; 4]], start: [i32; 3], width: i32, height: i32, min_y: i32, max_y: i32,
    out: &mut [[i32; 3]], mut z_division: impl FnMut(), mut y_division: impl FnMut(),
) -> Option<usize> {
    for i in 0..spheres.len() {
        let (left, right) = spheres.split_at_mut(i + 1);
        let a = &mut left[i];
        if a[3] <= 0.0 { continue; }
        for b in right {
            if b[3] <= 0.0 { continue; }
            let dx = a[0] - b[0];
            let dy = a[1] - b[1];
            let dz = a[2] - b[2];
            let dr = a[3] - b[3];
            if dr * dr > dx * dx + dy * dy + dz * dz {
                // Vanilla keeps comparing the current sphere after setting
                // its radius to -1. Do not break this inner loop early.
                if dr > 0.0 { b[3] = -1.0; } else { a[3] = -1.0; }
            }
        }
    }

    let mut seen = [0u64; CAPACITY / 64];
    let mut z_terms = [0.0; Z_TERMS]; // allocation-free storage, rewritten for each reached sphere
    let mut y_terms = [0.0; Y_TERMS];
    let mut count = 0;
    for &[cx, cy, cz, r] in spheres.iter() {
        if r < 0.0 { continue; }
        let bounds = |center: f64, base: i32| {
            let lo = base.max((center - r).floor() as i32);
            (lo, lo.max((center + r).floor() as i32))
        };
        let (x0, x1) = bounds(cx, start[0]);
        let (y0, y1) = bounds(cy, start[1]);
        let (z0, z1) = bounds(cz, start[2]);
        let z_span = i64::from(z1) - i64::from(z0) + 1;
        let cache = CACHE_Z && z_span <= Z_TERMS as i64;
        let mut populated = false;
        let mut z_squared = |z: i32| {
            z_division();
            let dz = (z as f64 + 0.5 - cz) / r;
            dz * dz
        };
        let low_y = y0.max(min_y);
        let high_y = y1.min(max_y);
        let y_span = i64::from(high_y) - i64::from(low_y) + 1;
        let cache_y = CACHE_Y && x0 < x1 && (1..=Y_TERMS as i64).contains(&y_span);
        let mut y_populated = false;
        for x in x0..=x1 {
            let dx = (x as f64 + 0.5 - cx) / r;
            let xx = dx * dx;
            if xx >= 1.0 { continue; }
            // Populate only as the first accepted X row reaches each Y.
            // Never compute an extra division on an early output failure.
            for y in low_y..=high_y {
                let yy = if cache_y && y_populated {
                    y_terms[y.wrapping_sub(low_y) as usize]
                } else {
                    y_division();
                    let dy = (y as f64 + 0.5 - cy) / r;
                    let yy = dy * dy;
                    if cache_y { y_terms[y.wrapping_sub(low_y) as usize] = yy; }
                    yy
                };
                let xy = xx + yy;
                if xy >= 1.0 { continue; }
                let row = x - start[0] + (y - start[1]) * width;
                let mut visit = |z: i32, zz: f64| -> Option<()> {
                    if xy + zz < 1.0 {
                        let bit = (row + (z - start[2]) * width * height) as usize;
                        let word = seen.get_mut(bit >> 6)?;
                        let mask = 1u64 << (bit & 63);
                        if *word & mask == 0 {
                            *word |= mask;
                            *out.get_mut(count)? = [x, y, z];
                            count += 1;
                        }
                    }
                    Some(())
                };
                if cache {
                    // The first accepted X/Y strip fills the cache in point order.
                    // No speculative term, reciprocal, or reordered float operation.
                    let terms = &mut z_terms[..z_span as usize];
                    if populated {
                        for (z, &zz) in (z0..=z1).zip(terms.iter()) { visit(z, zz)?; }
                    } else {
                        for (z, zz) in (z0..=z1).zip(terms) {
                            *zz = z_squared(z);
                            visit(z, *zz)?;
                        }
                        populated = true;
                    }
                } else {
                    for z in z0..=z1 { visit(z, z_squared(z))?; }
                }
            }
            y_populated = cache_y;
        }
    }
    Some(count)
}

/// # Safety
/// Caller supplies six endpoints, n random draws, n sine factors and storage for capacity triples.
/// Critical FFM call: no allocation, escaping pointers or Java upcalls.
#[unsafe(no_mangle)]
unsafe extern "C" fn wg_ore_positions_v2(data: *const f64, factors: *const f64, n: i32, x: i32, y: i32, z: i32,
                                      width: i32, height: i32, min_y: i32, max_y: i32,
                                      output: *mut [i32; 3], capacity: i32) -> i32 {
    if n as usize > LIMIT || capacity < 0 { return -1; }
    let n = n as usize;
    let data = unsafe { std::slice::from_raw_parts(data, n + 6) };
    let factors = unsafe { std::slice::from_raw_parts(factors, n) };
    let mut spheres = [std::mem::MaybeUninit::<[f64; 4]>::uninit(); LIMIT];
    let prefix = &mut spheres[..n];
    let steps = lerp_steps(n);
    for (i, dst) in prefix.iter_mut().enumerate() {
        // Match Mth.lerp with a float step widened to double. Sine uses Minecraft's table.
        let step = steps[i] as f64;
        let lerp = |j: usize| data[j] + step * (data[j + 1] - data[j]);
        let scale = data[i + 6] * n as f64 / 16.0;
        dst.write([lerp(0), lerp(2), lerp(4), (factors[i] * scale + 1.0) * 0.5]);
    }
    // SAFETY: The loop wrote a whole [f64; 4] to every prefix element.
    // MaybeUninit has the same layout/alignment, and the spare tail is excluded.
    let input = unsafe { std::slice::from_raw_parts_mut(prefix.as_mut_ptr().cast::<[f64; 4]>(), n) };
    let out = unsafe { std::slice::from_raw_parts_mut(output, capacity as usize) };
    positions(input, [x, y, z], width, height, min_y, max_y, out).map_or(-1, |n| n as i32)
}

#[test]
fn ore_lerp_steps_match_all_runtime_f32_bits() {
    use std::hint::black_box;
    let mut count = 0;
    for n in 0..=LIMIT {
        let steps = lerp_steps(n);
        assert_eq!(steps.len(), n);
        for (i, &step) in steps.iter().enumerate() {
            let expected = black_box(i as f32) / black_box(n as f32);
            assert_eq!(step.to_bits(), expected.to_bits(), "ore lerp {i}/{n}");
            count += 1;
        }
    }
    assert_eq!(count, 2080);
}

#[test]
fn ore_lerp_table_preserves_order_partial_output_and_abi_rejection() {
    use std::hint::black_box;
    let mut data = [0.0; LIMIT + 6];
    data[..6].copy_from_slice(&[-6.75, 4.125, -3.125, 2.75, -4.625, 5.375]);
    let mut factors = [0.0; LIMIT];
    for i in 0..LIMIT {
        data[6 + i] = ((i * 17 + 7) % 61) as f64 / 64.0;
        factors[i] = (i * 11 % 17) as f64 / 8.0;
    }
    let start = [-12, -8, -12];
    let width = 24;
    let height = 16;
    let mut actual = [[99; 3]; 512];
    for n in 0..=LIMIT {
        let reference: Vec<[f64; 4]> = (0..n).map(|i| {
            let step = (black_box(i as f32) / black_box(n as f32)) as f64;
            let lerp = |j: usize| data[j] + step * (data[j + 1] - data[j]);
            let scale = data[i + 6] * n as f64 / 16.0;
            [lerp(0), lerp(2), lerp(4), (factors[i] * scale + 1.0) * 0.5]
        }).collect();
        for (min_y, max_y) in [(-6, 3), (-2, -2), (0, -1)] {
            for cap in [0, 1, 37, actual.len()] {
                let mut expected = [[99; 3]; 512];
                actual.fill([99; 3]);
                let old = positions(&mut reference.clone(), start, width, height, min_y, max_y,
                    &mut expected[..cap]).map_or(-1, |count| count as i32);
                let new = unsafe { wg_ore_positions_v2(data.as_ptr(), factors.as_ptr(), n as i32,
                    start[0], start[1], start[2], width, height, min_y, max_y, actual.as_mut_ptr(), cap as i32) };
                assert_eq!(old, new, "ore size {n}, clip {min_y}..={max_y}, cap {cap}");
                assert_eq!(expected, actual, "ore output changed at size {n}, clip {min_y}..={max_y}, cap {cap}");
            }
        }
    }
    actual.fill([99; 3]);
    for (n, cap) in [(-1, 512), (i32::MIN, 512), (LIMIT as i32 + 1, 512), (i32::MAX, 512), (1, -1)] {
        let result = unsafe { wg_ore_positions_v2(data.as_ptr(), factors.as_ptr(), n, start[0], start[1],
            start[2], width, height, -6, 3, actual.as_mut_ptr(), cap) };
        assert_eq!(result, -1);
        assert_eq!(actual, [[99; 3]; 512]);
    }
}

#[test]
fn ore_order_clipping_duplicates_and_overflow() {
    let spheres = [[-0.5, 0.5, 1.5, 1.1]; 2];
    let mut out = [[0; 3]; 8];
    let start = [-3, -2, -1];
    let n = positions(&mut spheres.clone(), start, 6, 6, 0, 0, &mut out).unwrap();
    assert_eq!(&out[..n], &[[-2, 0, 1], [-1, 0, 0], [-1, 0, 1], [-1, 0, 2], [0, 0, 1]]);
    assert_eq!(positions(&mut spheres.clone(), start, 6, 6, 0, 0, &mut out[..4]), None);
}

#[test]
fn ore_z_cache_matches_original_order_and_escapes() {
    // Negative chunk edges, heights that clip the whole or part of a sphere,
    // rejected delta bounds, overlapping radii, and wide input fallback.
    let cases: &[&[[f64; 4]]] = &[
        &[[0.125,-8.5,-0.5,0.5], [3.5,-10.25,0.125,1.8125]],
        &[[0.0,-8.0,-0.125,3.5], [0.125,-8.0,0.125,2.25], [1.5,-8.0,0.5,2.125]],
        &[[4.0,-5.0,0.0,9.25]],
        &[[1.0,-8.0,0.25,f64::NAN], [3.5,-8.5,2.0,-0.0], [5.0,-9.0,0.0,-1.0]],
    ];
    for geometry in cases {
        for (min_y, max_y) in [(-16,0),(-9,-7),(1,5),(0,-1)] {
            for cap in [0,1,7,16,127,2048,4096] {
                let mut a = geometry.to_vec();
                let mut b = a.clone();
                let mut old = vec![[99;3];cap];
                let mut new = old.clone();
                let mut old_divs = 0;
                let mut new_divs = 0;
                let ra = positions_impl::<false, false>(&mut a,[-8,-16,-12],24,16,min_y,max_y,&mut old,|| old_divs+=1, || {});
                let rb = positions_impl::<true, false>(&mut b,[-8,-16,-12],24,16,min_y,max_y,&mut new,|| new_divs+=1, || {});
                assert_eq!((ra,&old),(rb,&new),"geometry {geometry:?}, {min_y}..={max_y}, cap {cap}");
                assert!(new_divs <= old_divs);
                if geometry[0][3] > 8.0 { assert_eq!(new_divs,old_divs,"wide fallback must stay original"); }
                if min_y > max_y { assert_eq!(new_divs,0,"do not calculate Z before a reachable strip"); }
            }
        }
    }
}

#[test]
fn ore_z_cache_counts_same_float_divisions_only_once_per_sphere() {
    // Stock-size spheres and the no-extra-work first-row case.
    let geometry = [[-0.5,0.5,1.5,0.5],[-2.3,-4.25,5.4,3.0625],[3.0,-9.625,3.5,2.25]];
    let mut old = [[0;3];512];
    let mut new = old;
    let mut baseline = geometry;
    let mut candidate = geometry;
    let mut old_divs = 0;
    let mut new_divs = 0;
    let ra = positions_impl::<false, false>(&mut baseline,[-8,-16,-8],24,24,-16,7,&mut old,|| old_divs+=1, || {});
    let rb = positions_impl::<true, false>(&mut candidate,[-8,-16,-8],24,24,-16,7,&mut new,|| new_divs+=1, || {});
    assert_eq!((ra,old),(rb,new));
    assert!(ra.is_some_and(|n| n>64));
    assert!(new_divs>0 && new_divs*5<old_divs);
    println!("Ore Z division evidence: {old_divs} original, {new_divs} cached ({} candidates)", ra.unwrap());
}

#[test]
fn ore_y_cache_preserves_clips_order_and_short_outputs() {
    for (min_y, max_y, capacity) in [(-5, -5, 512), (-11, -3, 512), (8, -9, 512), (-14, 8, 1)] {
        let geometry = [[-2.3, -4.25, 5.4, 3.0625], [3.0, -9.625, 3.5, 2.25]];
        let mut old = [[i32::MIN; 3]; 512];
        let mut new = old;
        let (mut old_divs, mut new_divs) = (0, 0);
        let a = positions_impl::<true, false>(&mut geometry.clone(), [-8,-16,-8],24,24,min_y,max_y,
            &mut old[..capacity], || {}, || old_divs += 1);
        let b = positions_impl::<true, true>(&mut geometry.clone(), [-8,-16,-8],24,24,min_y,max_y,
            &mut new[..capacity], || {}, || new_divs += 1);
        assert_eq!((a, old), (b, new));
        assert!(new_divs <= old_divs);
        if min_y == -5 {
            assert!(new_divs > 0 && new_divs < old_divs && a.is_some_and(|n| n > 0));
        }
    }
}

// Ordered replacement continuation. The chunk and its Java RNG stay with
// their owner. Each request yields exactly at the original side-effect
// boundary; no RNG or neighbor access is speculatively replayed.
const TARGET_LIMIT: usize = 32;
const DECISION_WIDTH: i32 = 32;
const WRITE: i32 = DECISION_WIDTH;
const DRAW: i32 = 2 * DECISION_WIDTH;
const CHECK_AIR: i32 = 3 * DECISION_WIDTH;

fn select_replacement(
    flags: u64, ranges: &[[i32; 2]], y: i32, discard: f32, pending: i32, reply: f32,
) -> i32 {
    if !(0.0..=1.0).contains(&discard) { return -1; }
    let mut first = 0;
    if pending != 0 {
        let slot = (pending & (DECISION_WIDTH - 1)) as usize;
        if slot >= ranges.len() { return -1; }
        match pending - slot as i32 {
            DRAW => return (if reply >= discard { WRITE } else { CHECK_AIR }) + slot as i32,
            CHECK_AIR => {
                if reply == 0.0 { return WRITE + slot as i32; }
                first = slot + 1;
            }
            _ => return -1,
        }
    }
    for (slot, &[min, max]) in ranges.iter().enumerate().skip(first) {
        let matched = match (flags >> (slot * 2)) & 3 {
            0 => false,
            1 => true,
            2 => min <= y && y <= max,
            _ => return -1,
        };
        if matched {
            return slot as i32 + if discard == 0.0 {
                WRITE
            } else if discard == 1.0 {
                CHECK_AIR
            } else {
                DRAW
            };
        }
    }
    0
}

/// # Safety
/// `bounds` is a pointer to `n` aligned pairs of signed 32-bit bounds,
/// valid only for the synchronous downcall. The packed flags have 2 bits
/// per target: miss, unconditional, or inclusive height match.
#[unsafe(no_mangle)]
unsafe extern "C" fn wg_ore_replacement_v1(
    flags: u64, bounds: *const [i32; 2], n: i32, y: i32, discard: f32,
    pending: i32, reply: f32,
) -> i32 {
    if n <= 0 || n as usize > TARGET_LIMIT || bounds.is_null() { return -1; }
    let ranges = unsafe { std::slice::from_raw_parts(bounds, n as usize) };
    select_replacement(flags, ranges, y, discard, pending, reply)
}

#[test]
fn ore_replacement_preserves_rule_order_and_y_bounds() {
    let ranges = [[-3, 2], [0, 0], [8, 9]];
    let flags = 0b10_01_10;
    for y in [-3, 2] {
        assert_eq!(select_replacement(flags, &ranges, y, -0.0, 0, 0.0), WRITE);
    }
    for y in [-4, 3] {
        assert_eq!(select_replacement(flags, &ranges, y, 0.0, 0, 0.0), WRITE + 1);
    }
    assert_eq!(select_replacement(0, &ranges, 0, 0.0, 0, 0.0), 0);
    let last = [[i32::MIN, i32::MAX]; TARGET_LIMIT];
    assert_eq!(select_replacement(2 << 62, &last, i32::MIN, 0.0, 0, 0.0), WRITE + 31);
    assert_eq!(select_replacement(2, &[[5, 4]], 5, 0.0, 0, 0.0), 0);
}
#[test]
fn ore_replacement_resumes_after_exactly_one_draw_or_air_check() {
    let ranges = [[0, 0]; 3];
    let flags = 0b01_00_01; // two eligible targets with a miss between
    let go = |discard, pending, reply| select_replacement(flags, &ranges, 0, discard, pending, reply);
    assert_eq!(go(0.5, 0, 0.0), DRAW);
    assert_eq!(go(0.5, DRAW, 0.5), WRITE); // equality skips the check
    assert_eq!(go(0.5, DRAW, f32::from_bits(0.5f32.to_bits() - 1)), CHECK_AIR);
    assert_eq!(go(0.5, DRAW, f32::NAN), CHECK_AIR);
    assert_eq!(go(0.5, CHECK_AIR, 0.0), WRITE);
    assert_eq!(go(0.5, CHECK_AIR, 1.0), DRAW + 2);
    assert_eq!(go(0.5, CHECK_AIR + 2, 1.0), 0);
    assert_eq!(go(1.0, 0, 0.0), CHECK_AIR);
    assert_eq!(go(1.0, CHECK_AIR, 1.0), CHECK_AIR + 2);
    assert_eq!(go(f32::NAN, 0, 0.0), -1);
    assert_eq!(go(0.0, WRITE, 0.0), -1);
    assert_eq!(go(0.0, DRAW + 3, 0.0), -1);
}

// Java's Math.round(float) rounds ties toward +infinity without first
// rounding the intermediate addition to float. Preserve the preceding two
// float operations and Java's signed block-coordinate wrapping separately.
#[inline]
fn scatter_axis(origin: i32, distance: f32, a: f32, b: f32) -> i32 {
    let relative = (a - b) * distance;
    origin.wrapping_add((f64::from(relative) + 0.5).floor() as i32)
}

#[inline]
fn scatter_position(origin: [i32; 3], attempt: i32, draws: [f32; 6]) -> [i32; 3] {
    let distance = attempt.min(7) as f32;
    [
        scatter_axis(origin[0], distance, draws[0], draws[1]),
        scatter_axis(origin[1], distance, draws[2], draws[3]),
        scatter_axis(origin[2], distance, draws[4], draws[5]),
    ]
}

/// # Safety
/// `out` must be writable for three i32s during this synchronous call.
#[unsafe(no_mangle)]
unsafe extern "C" fn wg_scattered_ore_position_v1(
    out: *mut [i32; 3], attempt: i32, x: i32, y: i32, z: i32,
    x0: f32, x1: f32, y0: f32, y1: f32, z0: f32, z1: f32,
) -> i32 {
    if out.is_null() || attempt < 0 {
        return -1;
    }
    let pos = scatter_position([x, y, z], attempt, [x0, x1, y0, y1, z0, z1]);
    unsafe { out.write(pos) };
    0
}

#[test]
fn scattered_ore_preserves_java_rounding_and_coordinate_wrapping() {
    let smaller_than_half = f32::from_bits(0.5_f32.to_bits() - 1);
    let larger_than_half = f32::from_bits(0.5_f32.to_bits() + 1);
    assert_eq!(scatter_axis(0, 1.0, smaller_than_half, 0.0), 0);
    assert_eq!(scatter_axis(0, 1.0, 0.5, 0.0), 1);
    assert_eq!(scatter_axis(0, 1.0, 0.0, 0.5), 0);
    assert_eq!(scatter_axis(0, 1.0, 0.0, larger_than_half), -1);
    assert_eq!(scatter_axis(i32::MAX, 1.0, 0.5, 0.0), i32::MIN);
    assert_eq!(scatter_axis(i32::MIN, 1.0, 0.0, larger_than_half), i32::MAX);
    assert_eq!(scatter_axis(-3, 0.0, f32::INFINITY, f32::INFINITY), -3);
    assert_eq!(scatter_position([-2, 9, 4], 0, [0.9; 6]), [-2, 9, 4]);
    let draws = [0.9, 0.0, 0.0, 0.9, 0.8, 0.3];
    assert_eq!(scatter_position([-2, 9, 4], 7, draws), [4, 3, 8]);
    assert_eq!(scatter_position([-2, 9, 4], 30, draws), [4, 3, 8]);
}
