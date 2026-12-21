//! EndIslandFunction.Sampler. Evaluate the shared footprint of neighboring
//! columns once, keeping only island centers below the simplex threshold.
use crate::noise::Volume;

#[inline]
fn simplex(p: &[i32], x: f64, y: f64) -> f32 {
    const F: f64 = 0.5 * (1.7320508075688772 - 1.0);
    const G: f64 = (3.0 - 1.7320508075688772) / 6.0;
    let s = (x + y) * F;
    let i = (x + s).floor() as i32;
    let j = (y + s).floor() as i32;
    let t = (i + j) as f64 * G;
    let x0 = x - (i as f64 - t);
    let y0 = y - (j as f64 - t);
    let a = i32::from(x0 > y0);
    let b = 1 - a;
    let perm = |k: i32| p[(k & 255) as usize];
    let corner = |u: i32, v: i32, dx: f64, dy: f64| {
        let w = 0.5 - dx * dx - dy * dy;
        if w < 0.0 { return 0.0; }
        let dot = match perm(i + u + perm(j + v)) % 12 {
            0 => dx + dy, 1 => -dx + dy, 2 => dx - dy, 3 => -dx - dy,
            4 | 6 => dx, 5 | 7 => -dx, 8 | 10 => dy, _ => -dy,
        };
        let w = w * w;
        w * w * dot
    };
    let n0 = corner(0, 0, x0, y0);
    let n1 = corner(a, b, x0 - a as f64 + G, y0 - b as f64 + G);
    let n2 = corner(1, 1, x0 - 1.0 + 2.0 * G, y0 - 1.0 + 2.0 * G);
    (70.0 * (n0 + n1 + n2)) as f32
}

fn centers(p: &[i32], x0: i32, x1: i32, z0: i32, z1: i32) -> Vec<(i32, i32, f32)> {
    let mut list = Vec::new();
    for x in x0 - 12..=x1 + 12 {
        for z in z0 - 12..=z1 + 12 {
            if x as i64 * x as i64 + z as i64 * z as i64 > 4096
                && simplex(p, x as f64, z as f64) < -0.9
            {
                let size = ((x as f32).abs() * 3439.0 + (z as f32).abs() * 147.0) % 13.0 + 9.0;
                list.push((x, z, size));
            }
        }
    }
    list
}

fn density(list: &[(i32, i32, f32)], sx: i32, sz: i32) -> f32 {
    let mut best = -100.0f32;
    for &(x, z, size) in list {
        if (x - sx / 2).abs() > 12 || (z - sz / 2).abs() > 12 { continue; }
        let dx = (sx - x * 2) as f32;
        let dz = (sz - z * 2) as f32;
        best = best.max(100.0 - ((dx * dx + dz * dz) as f64).sqrt() as f32 * size);
    }
    (best.min(80.0) - 8.0) / 128.0
}

pub fn sample(p: &[i32], v: &Volume, out: &mut [f32]) {
    // Java integer division truncates toward zero, including west/north of spawn.
    let block = |axis: usize, k: i32| v.min[axis].wrapping_add(k.wrapping_mul(v.step[axis]));
    let range = |axis: usize| {
        let first = v.min[axis];
        // Wrapped endpoints can look adjacent while an interior column is far away.
        // Share only when the linear X/Z span fits the Java block coordinate type.
        let last = i64::from(first) + (i64::from(v.size[axis]) - 1) * i64::from(v.step[axis]);
        let last = i32::try_from(last).ok()? / 16;
        let first = first / 16;
        Some((first.min(last), first.max(last)))
    };
    // Keep scratch bounded for sparse or wrapping volumes with very large strides.
    let shared = match (range(0), range(2)) {
        (Some((x0, x1)), Some((z0, z1))) if x1 - x0 <= 32 && z1 - z0 <= 32 => {
            Some(centers(p, x0, x1, z0, z1))
        }
        _ => None,
    };
    let mut columns = out.chunks_exact_mut(v.size[1] as usize);
    for z in 0..v.size[2] {
        let sz = block(2, z) / 8;
        for x in 0..v.size[0] {
            let sx = block(0, x) / 8;
            let single;
            let list = match &shared {
                Some(c) => c,
                None => {
                    single = centers(p, sx / 2, sx / 2, sz / 2, sz / 2);
                    &single
                }
            };
            columns.next().unwrap().fill(density(list, sx, sz));
        }
    }
}

#[test]
fn shared_footprint_matches_independent_neighborhoods() {
    let p: Vec<i32> = (0..256).map(|i| (i * 193 + 23) & 255).collect();
    for origin in [-29_999_999, -1331, -8, 1361, 29_999_900] {
        let v = Volume { min: [origin, 0, -37], size: [5, 3, 5], step: [8, 4, 8] };
        let mut out = [0.0; 75];
        sample(&p, &v, &mut out);
        for (i, col) in out.chunks_exact(3).enumerate() {
            let sx = (origin + (i % 5) as i32 * 8) / 8;
            let sz = (-37 + (i / 5) as i32 * 8) / 8;
            let list = centers(&p, sx / 2, sx / 2, sz / 2, sz / 2);
            assert_eq!(col, [density(&list, sx, sz); 3]);
        }
    }
}

#[inline]
fn biome_from_erosion(erosion: f32) -> i32 {
    if erosion > 0.25 { 1 }
    else if erosion >= -0.0625 { 2 }
    else if erosion < -0.21875 { 3 }
    else { 4 }
}

/// One native result supplies all quart positions and heights of a section.
/// Original TheEndBiomeSource samples the stock Y-independent erosion at the
/// section center, and skips it entirely inside the closed radius of 64.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn wg_end_section_biome_v1(
    program: *const crate::router::Program, root: i32, x: i32, z: i32,
) -> i32 {
    if !(-134_217_728..=134_217_727).contains(&x) || !(-134_217_728..=134_217_727).contains(&z) {
        return -1;
    }
    if i64::from(x) * i64::from(x) + i64::from(z) * i64::from(z) <= 4096 { return 0; }
    let Some(program) = (unsafe { program.as_ref() }) else { return -1; };
    if root < 0 || root as usize >= program.len() { return -1; }
    let v = Volume { min: [16 * x + 8, 0, 16 * z + 8], step: [1, 1, 1], size: [1, 1, 1] };
    let ctx = crate::router::Ctx { mode: &[], vals: &[] };
    let mut eval = crate::router::Eval::new(program, &ctx);
    let mut raw = [0.0];
    eval.sample(root as usize, &v, &mut raw);
    if eval.error != 0 { return -1; }
    biome_from_erosion(raw[0])
}

#[test]
fn end_biome_radius_and_signed_float_edges_match_java() {
    use std::ptr::null;
    assert_eq!(unsafe { wg_end_section_biome_v1(null(), 0, -64, 0) }, 0);
    assert_eq!(unsafe { wg_end_section_biome_v1(null(), 0, -64, -1) }, -1);
    assert_eq!(unsafe { wg_end_section_biome_v1(null(), 0, i32::MIN, 0) }, -1);
    assert_eq!(biome_from_erosion(0.25000003), 1);
    assert_eq!(biome_from_erosion(0.25), 2);
    assert_eq!(biome_from_erosion(-0.0625), 2);
    assert_eq!(biome_from_erosion(-0.06250001), 4);
    assert_eq!(biome_from_erosion(-0.21875), 4);
    assert_eq!(biome_from_erosion(-0.21875001), 3);
    assert_eq!(biome_from_erosion(f32::NAN), 4);
}
