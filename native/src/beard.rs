//! Structure terrain adjustment, in vanilla piece order. Restrict each piece
//! to columns and heights where it can make a nonzero contribution.
use std::sync::OnceLock;

const N: usize = 24 * 24 * 24;
const BURY_LIMIT: usize = 4 * 6 * 6;
const BURY: i32 = 1;
const THIN: i32 = 2;
const BOX: i32 = 3;
const ENCAPSULATE: i32 = 4;
const JUNCTION: i32 = 5;

#[inline]
fn index(x: i32, y: i32, z: i32) -> usize {
    ((z + 12) * 576 + (x + 12) * 24 + y + 12) as usize
}

#[inline]
fn beard(x: i32, y: i32, z: i32, height: i32, kernel: &[f32]) -> f32 {
    if !(-12..12).contains(&y) { return 0.0; }
    let h = height as f32 + 0.5;
    let dist = x as f32 * x as f32 + h * h + z as f32 * z as f32;
    // Mth.fastInvSqrt(double), with the original float conversions.
    let a = (dist / 2.0) as f64;
    let b = f64::from_bits(6910469410427058090 - (a.to_bits() >> 1));
    let inv = b * (1.5 - (0.5 * a) * b * b);
    (-h * inv as f32 / 2.0) * kernel[index(x, y, z)]
}

#[inline]
fn bury_from_squared(d: f32) -> f32 {
    if d >= 36.0 { 0.0 } else { 1.0 - (d as f64).sqrt() as f32 / 6.0 }
}

fn bury(dx: f32, dy: f32, dz: f32) -> f32 {
    bury_from_squared(dx * dx + dy * dy + dz * dz)
}

#[inline]
fn bury_on_grid<const HALF_XZ: bool>(
    table: &[f32; BURY_LIMIT], horizontal: i32, dx: i32, dy: i32, dz: i32,
) -> f32 {
    if !(-12..=12).contains(&dy) {
        // Keep the original float path outside the clipped-Y contract.
        let scale = if HALF_XZ { 0.5 } else { 1.0 };
        return bury(dx as f32 * scale, dy as f32 / 2.0, dz as f32 * scale);
    }
    // Distances are integral multiples of 1/2. Under the X/Z clipping
    // and Y bound these products and both sums are exact in f32.
    let key = horizontal + dy * dy;
    table.get(key as usize).copied().unwrap_or(0.0)
}

struct Tables {
    thin: Vec<f32>,
    junction: Vec<f32>,
    bury: [f32; BURY_LIMIT],
}

impl Tables {
    fn new(kernel: &[f32]) -> Self {
        let mut thin = vec![0.0; N];
        let mut junction = vec![0.0; N];
        for z in -12..12 {
            for x in -12..12 {
                for y in -12..12 {
                    let i = index(x, y, z);
                    let b = beard(x, y, z, y, kernel);
                    thin[i] = b * 0.8;
                    junction[i] = b * 0.4;
                }
            }
        }
        let bury = std::array::from_fn(|key| bury_from_squared(key as f32 / 4.0));
        Self { thin, junction, bury }
    }
}

#[inline]
fn outside(x: i32, lo: i32, hi: i32) -> i32 {
    0.max(lo - x).max(x - hi)
}

fn apply(input: &[i32], kernel: &[f32], out: &mut [f32]) -> i64 {
    // All chunks in a JVM use the same immutable Beardifier.BEARD_KERNEL.
    static TABLES: OnceLock<Tables> = OnceLock::new();
    let tables = TABLES.get_or_init(|| Tables::new(kernel));
    let [sx, sy, _, bx, by, bz, tx, tz, x0, x1, y0, y1, z0, z1] =
        <[i32; 14]>::try_from(&input[..14]).unwrap();
    out.fill(0.0);
    let mut terms = 0i64;
    for piece in input[14..].chunks_exact(8) {
        let [kind, ax, ay, az, mx, my, mz, ground] = <[i32; 8]>::try_from(piece).unwrap();
        let (low, high) = match kind {
            BURY => (ground - 12, ground + 12),
            THIN | JUNCTION => (ground - 12, ground + 11),
            BOX => (ground.min(my) - 12, ground.max(my) + 12),
            ENCAPSULATE => (ay - 12, my + 12),
            _ => continue,
        };
        let lo = low.max(y0 + by);
        let hi = high.min(y1 + by);
        if hi < lo { continue; }
        let len = (hi - lo + 1) as usize;
        for z in z0..=z1 {
            let wz = bz + z * tz;
            let dz = if kind == JUNCTION { wz - az } else { outside(wz, az, mz) };
            if !(-12..12).contains(&dz) { continue; }
            for x in x0..=x1 {
                let wx = bx + x * tx;
                let dx = if kind == JUNCTION { wx - ax } else { outside(wx, ax, mx) };
                if !(-12..12).contains(&dx) { continue; }
                let radius = dx * dx + dz * dz;
                if (kind == BURY && radius >= 36) || (kind == ENCAPSULATE && radius >= 144) { continue; }
                let start = ((z * sx + x) * sy + (lo - by)) as usize;
                let column = &mut out[start..start + len];
                terms += len as i64;
                if kind == THIN || kind == JUNCTION {
                    let table = if kind == THIN { &tables.thin } else { &tables.junction };
                    let at = index(dx, lo - ground, dz);
                    for (dst, &value) in column.iter_mut().zip(&table[at..at + len]) {
                        *dst += value;
                    }
                } else if kind == BURY {
                    let horizontal = 4 * radius;
                    for (dst, y) in column.iter_mut().zip(lo..=hi) {
                        *dst += bury_on_grid::<false>(&tables.bury, horizontal, dx, y - ground, dz);
                    }
                } else if kind == ENCAPSULATE {
                    for (dst, y) in column.iter_mut().zip(lo..=hi) {
                        *dst += bury_on_grid::<true>(&tables.bury, radius, dx, outside(y, ay, my), dz) * 0.8;
                    }
                } else {
                    for (dst, y) in column.iter_mut().zip(lo..=hi) {
                        *dst += beard(dx, outside(y, ground, my), dz, y - ground, kernel) * 0.8;
                    }
                }
            }
        }
    }
    terms
}

/// # Safety
/// The Java adapter passes a 14-int volume header, eight ints per piece,
/// the immutable 24³ vanilla kernel, and a disjoint volume-sized output.
#[unsafe(no_mangle)]
unsafe extern "C" fn wg_beard(input: *const i32, n: i32, kernel: *const f32, out: *mut f32, size: i32) -> i64 {
    unsafe {
        apply(
            std::slice::from_raw_parts(input, 14 + 8 * n as usize),
            std::slice::from_raw_parts(kernel, N),
            std::slice::from_raw_parts_mut(out, size as usize),
        )
    }
}

#[test]
fn bury_table_matches_every_quarter_square_and_signed_grid_distance() {
    let table = Tables::new(&[0.0; N]).bury;
    // Include the zero-weight boundary even though no entry is stored for it.
    for key in 0..=BURY_LIMIT {
        let square = key as f32 * 0.25;
        let original = if square >= 36.0 {
            0.0
        } else {
            1.0 - (square as f64).sqrt() as f32 / 6.0
        };
        let table_weight = table.get(key).copied().unwrap_or(0.0);
        assert_eq!(table_weight.to_bits(), original.to_bits(), "key {key}");
    }
    for dx in -12..12 {
        for dz in -12..12 {
            let radius = dx * dx + dz * dz;
            let fallback = [i32::MIN, -25, -13, 13, 25, i32::MAX];
            for dy in (-12..=12).chain(fallback) {
                let old_bury = bury(dx as f32, dy as f32 / 2.0, dz as f32);
                let old_encapsulate = bury(dx as f32 / 2.0, dy as f32 / 2.0, dz as f32 / 2.0) * 0.8;
                let new_bury = bury_on_grid::<false>(&table, 4 * radius, dx, dy, dz);
                let new_encapsulate = bury_on_grid::<true>(&table, radius, dx, dy, dz) * 0.8;
                assert_eq!(new_bury.to_bits(), old_bury.to_bits(), "BURY ({dx}, {dy}, {dz})");
                assert_eq!(new_encapsulate.to_bits(), old_encapsulate.to_bits(), "ENCAPSULATE ({dx}, {dy}, {dz})");
            }
        }
    }
}

#[test]
fn clipped_columns_preserve_piece_order_and_signed_offsets() {
    let kernel: Vec<_> = (0..N).map(|i| (i as f32 + 1.0) / N as f32).collect();
    let input = [
        4, 32, 2, -15, -16, 10, 4, 3, 1, 3, 1, 31, 0, 1,
        THIN, -6, -1, 10, -5, 1, 12, 0,
        JUNCTION, -1, 0, 12, 0, 0, 0, 1,
        BOX, -9, -2, 9, -8, 4, 13, -2,
        ENCAPSULATE, -2, -6, 8, 5, 0, 10, -6,
        BURY, -8, 4, 11, -7, 5, 12, 3,
    ];
    let mut out = [f32::NAN; 256];
    assert!(apply(&input, &kernel, &mut out) > 0);
    for (i, &got) in out.iter().enumerate() {
        let x = (i / 32 % 4) as i32;
        let y = (i % 32) as i32 - 16;
        let z = (i / 128) as i32;
        let bx = -15 + 4 * x;
        let bz = 10 + 3 * z;
        let mut want = 0.0f32;
        if x > 0 && y > -16 {
            want += beard(outside(bx, -6, -5), y, outside(bz, 10, 12), y, &kernel) * 0.8;
            want += beard(bx + 1, y - 1, bz - 12, y - 1, &kernel) * 0.4;
            want += beard(outside(bx, -9, -8), outside(y, -2, 4), 0, y + 2, &kernel) * 0.8;
            want += bury(outside(bx, -2, 5) as f32 / 2.0, outside(y, -6, 0) as f32 / 2.0,
                         outside(bz, 8, 10) as f32 / 2.0) * 0.8;
            want += bury(outside(bx, -8, -7) as f32, (y - 3) as f32 / 2.0, outside(bz, 11, 12) as f32);
        }
        assert_eq!(got.to_bits(), want.to_bits(), "index {i}");
    }
}
