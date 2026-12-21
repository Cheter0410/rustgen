// Pinned 26.3 SimplexNoise.get(double,double). The host snapshots the live
// GradientNoise state (including the original coefficients and offsets).
const RATIO: i32 = 1;
const THRESHOLD: i32 = 2;
const INVALID: u64 = u64::MAX;

fn simplex(p: &[u8; 256], g: &[[i32; 3]; 12], x: f64, y: f64) -> f32 {
    const SQRT_3: f64 = 1.7320508075688772;
    const F2: f64 = 0.5 * (SQRT_3 - 1.0);
    const G2: f64 = (3.0 - SQRT_3) / 6.0;
    let s = (x + y) * F2;
    // 26.3 Mth.floor is Math.floor followed by Java's saturating d2i.
    let i = (x + s).floor() as i32;
    let j = (y + s).floor() as i32;
    let t = f64::from(i.wrapping_add(j)) * G2;
    let x0 = x - (f64::from(i) - t);
    let y0 = y - (f64::from(j) - t);
    let (ix, iy) = if x0 > y0 { (1, 0) } else { (0, 1) };
    let (i, j) = (i & 255, j & 255);
    let perm = |axis: i32| i32::from(p[(axis & 255) as usize]);
    let corner = |a: i32, b: i32, dx: f64, dy: f64| {
        let gradient = (perm(i + a + perm(j + b)) % 12) as usize;
        let t = 0.5 - dx * dx - dy * dy - 0.0;
        if t < 0.0 {
            return 0.0;
        }
        let t2 = t * t;
        let [gx, gy, gz] = g[gradient];
        let dot = f64::from(gx) * dx + f64::from(gy) * dy + f64::from(gz) * 0.0;
        t2 * t2 * dot
    };
    let n0 = corner(0, 0, x0, y0);
    let n1 = corner(ix, iy, x0 - f64::from(ix) + G2, y0 - f64::from(iy) + G2);
    let n2 = corner(1, 1, x0 - 1.0 + 2.0 * G2, y0 - 1.0 + 2.0 * G2);
    (70.0 * (n0 + n1 + n2)) as f32
}

fn count(mode: i32, sample: f32, arg: f64, a: i32, b: i32) -> Option<i32> {
    Some(match mode {
        RATIO => ((f64::from(sample) + arg) * f64::from(a)).ceil() as i32,
        THRESHOLD => if f64::from(sample) < arg { a } else { b },
        _ => return None,
    })
}

/// # Safety
/// Readable permutation (256 bytes) and 12 aligned triples of gradients
/// must be valid during this synchronous call. Return raw f32 bits in the
/// high half and signed count bits in the low half, or INVALID.
#[unsafe(no_mangle)]
unsafe extern "C" fn wg_stock_noise_count_v1(
    mode: i32, perms: *const [u8; 256], gradients: *const [[i32; 3]; 12],
    x: i32, z: i32, offset_x: f64, offset_y: f64, scale: f64, arg: f64, a: i32, b: i32,
) -> u64 {
    if perms.is_null() || gradients.is_null() || !scale.is_finite() || scale == 0.0 {
        return INVALID;
    }
    let (nx, nz) = (f64::from(x) / scale + offset_x, f64::from(z) / scale + offset_y);
    if !nx.is_finite() || !nz.is_finite() {
        return INVALID;
    }
    let noise = simplex(unsafe { &*perms }, unsafe { &*gradients }, nx, nz);
    if !noise.is_finite() {
        return INVALID;
    }
    match count(mode, noise, arg, a, b) {
        Some(count) => (u64::from(noise.to_bits()) << 32) | u64::from(count as u32),
        None => INVALID,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn placement_noise_counts_use_strict_f32_thresholds_and_java_ceil_narrowing() {
        let sample = -0.8_f32;
        assert_eq!(count(THRESHOLD, sample, f64::from(sample), -3, 7), Some(7));
        assert_eq!(count(THRESHOLD, f32::from_bits(sample.to_bits() + 1), f64::from(sample), -3, 7), Some(-3));
        assert_eq!(count(RATIO, -0.75, 0.0, 3, 0), Some(-2));
        assert_eq!(count(RATIO, 0.75, 0.0, 3, 0), Some(3));
        assert_eq!(count(RATIO, 0.0, f64::NAN, 1, 0), Some(0));
        assert_eq!(count(RATIO, 0.0, f64::INFINITY, 1, 0), Some(i32::MAX));
        assert_eq!(count(RATIO, 0.0, f64::NEG_INFINITY, 1, 0), Some(i32::MIN));
    }

    #[test]
    fn placement_noise_uses_the_supplied_gradient_and_permutation() {
        let p = std::array::from_fn(|i| i as u8);
        let mut g = [[0, 0, 0]; 12];
        assert_eq!(simplex(&p, &g, 0.125, 0.25).to_bits(), 0);
        g.fill([1, 1, 0]);
        assert_ne!(simplex(&p, &g, 0.125, 0.25).to_bits(), 0);
        assert_eq!(unsafe { wg_stock_noise_count_v1(RATIO, &p, &g, 1, 2, 0.0, 0.0, 0.0, 0.0, 1, 0) }, INVALID);
    }
}
