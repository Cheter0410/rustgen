//! Stock Blender's ordered old-biome selection. Java keeps the live Holder objects.
const ROWS: i32 = 16;
const MAX_POINTS: i32 = 225 * ROWS;

fn row_offset(row: i32) -> (i32, i32) {
    if row < 7 {
        ((3 - row).max(0), (row - 3).max(0))
    } else {
        let outside = row - 7;
        (4 - (4 - outside).max(0), 4 - (outside - 4).max(0))
    }
}

fn first(points: &[i32], x: i32, z: i32, range: i32) -> i64 {
    let mut current = f32::INFINITY;
    let mut winner = 0_i64;
    for (i, point) in points.chunks_exact(3).enumerate() {
        let row = point[2];
        if !(0..ROWS).contains(&row) {
            return -1;
        }
        let (bx, bz) = row_offset(row);
        let px = point[0].wrapping_shl(2).wrapping_add(bx);
        let pz = point[1].wrapping_shl(2).wrapping_add(bz);
        let dx = x.wrapping_sub(px) as f32;
        let dz = z.wrapping_sub(pz) as f32;
        // Mth.length(float, float) squares and adds in float, then Math.sqrt(double).
        let distance = f64::from(dx * dx + dz * dz).sqrt() as f32;
        if distance <= range as f32 && distance < current {
            current = distance;
            winner = (((i + 1) as i64) << 32) | i64::from(distance.to_bits());
        }
    }
    winner
}

/// Signed chunk X, chunk Z, and original boundary-row index per point.
/// Returns 0 for no match, -1 for invalid inputs, otherwise a one-based index
/// above the raw float distance bits.
/// # Safety
/// `points` must point to `3 * size` readable ints for a nonzero supported size.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn wg_old_biome_pick_v1(
    points: *const i32,
    size: i32,
    x: i32,
    z: i32,
    range: i32,
) -> i64 {
    if size == 0 {
        return 0;
    }
    if !(1..=MAX_POINTS).contains(&size) || points.is_null() || !(0..=27).contains(&range) {
        return -1;
    }
    first(
        unsafe { std::slice::from_raw_parts(points, 3 * size as usize) },
        x,
        z,
        range,
    )
}

/// Final original cutoff after one Java SHIFT_NOISE sample.
#[unsafe(no_mangle)]
pub extern "C" fn wg_old_biome_accept_v1(distance: f32, noise: f32, range: i32) -> i32 {
    let shifted = noise * 12.0_f32;
    let weight = ((distance + shifted) / range.wrapping_add(1) as f32).clamp(0.0, 1.0);
    // Java rejects only when the clamped weight is greater than 0.5; a
    // NaN compares as not-greater (FCMPL), even for an unexpected sampler.
    i32::from(!(weight > 0.5))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn row_order_matches_the_stock_two_perimeters() {
        assert_eq!(
            (0..ROWS).map(row_offset).collect::<Vec<_>>(),
            [
                (3, 0),
                (2, 0),
                (1, 0),
                (0, 0),
                (0, 1),
                (0, 2),
                (0, 3),
                (0, 4),
                (1, 4),
                (2, 4),
                (3, 4),
                (4, 4),
                (4, 3),
                (4, 2),
                (4, 1),
                (4, 0),
            ]
        );
    }

    #[test]
    fn ties_stay_first_radius_is_inclusive_and_integer_difference_wraps_like_java() {
        let points = [0, 0, 1, 0, 0, 3];
        assert_eq!(
            first(&points, 1, 0, 27),
            (1_i64 << 32) | i64::from(1.0_f32.to_bits())
        );
        assert_eq!(
            first(&[0, 0, 3], 27, 0, 27),
            (1_i64 << 32) | i64::from(27.0_f32.to_bits())
        );
        assert_eq!(first(&[0, 0, 3], 28, 0, 27), 0);
        assert_eq!(
            first(&[i32::MIN / 4, 0, 3], i32::MAX, 0, 27),
            (1_i64 << 32) | i64::from(1.0_f32.to_bits())
        );
        assert_eq!(first(&[0, 0, -1], 0, 0, 27), -1);
    }

    #[test]
    fn cutoff_is_inclusive_in_float_and_nan_keeps_the_choice() {
        assert_eq!(wg_old_biome_accept_v1(14.0, -0.0, 27), 1);
        assert_eq!(wg_old_biome_accept_v1(14.0_f32.next_up(), 0.0, 27), 0);
        assert_eq!(wg_old_biome_accept_v1(20.0, -1.0, 27), 1);
        assert_eq!(wg_old_biome_accept_v1(2.0, 2.0, 27), 0);
        assert_eq!(wg_old_biome_accept_v1(14.0, f32::NAN, 27), 1);
    }
}
