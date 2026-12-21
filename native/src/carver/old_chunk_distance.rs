//! Stock Blender distance to the union of the center/neighbor old-generation boxes.
const MAX_BOXES: i32 = 9;
const STRIDE: usize = 4;

fn distance(boxes: &[i32], x: f64, y: f64, z: f64) -> f64 {
    // Each original box produces a non-finite distance in this case. The
    // vanilla strict minimum starts at +infinity and never selects a NaN.
    if !x.is_finite() || !y.is_finite() || !z.is_finite() {
        return f64::INFINITY;
    }
    let mut closest = f64::INFINITY;
    for b in boxes.chunks_exact(STRIDE) {
        let half = f64::from(b[3]) / 2.0;
        let vertical_center = f64::from(b[1]) + half;
        // Original order: subtract 8 first, then the direction offset.
        let dx = ((x - 8.0 - f64::from(b[0]) * 16.0).abs() - 8.0).max(0.0);
        let dy = ((y - vertical_center).abs() - half).max(0.0);
        let dz = ((z - 8.0 - f64::from(b[2]) * 16.0).abs() - 8.0).max(0.0);
        let box_distance = ((dx * dx + dy * dy) + dz * dz).sqrt();
        if box_distance < closest {
            closest = box_distance;
        }
    }
    closest
}

/// Every descriptor is (direction step X, minimum Y, direction step Z, height).
/// # Safety
/// For nonzero `count`, `boxes` must point to that many initialized descriptors
/// in an aligned contiguous array, not mutated during this short critical call.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn wg_old_chunk_distance_v1(
    boxes: *const i32,
    count: i32,
    x: f64,
    y: f64,
    z: f64,
) -> f64 {
    if count == 0 {
        return f64::INFINITY;
    }
    if !(1..=MAX_BOXES).contains(&count) || boxes.is_null() {
        return f64::NAN;
    }
    let boxes = unsafe { std::slice::from_raw_parts(boxes, count as usize * STRIDE) };
    distance(boxes, x, y, z)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn selects_the_closest_box_with_strict_axis_and_diagonal_distances() {
        let boxes = [0, -32, 0, 64, 1, 16, -1, 112];
        assert_eq!(distance(&boxes, 0.0, -32.0, 0.0).to_bits(), 0);
        assert_eq!(distance(&boxes, 16.0, 128.0, 0.0).to_bits(), 0);
        assert_eq!(distance(&boxes, 12.0, 132.0, -4.0), 32.0_f64.sqrt());
        assert_eq!(distance(&boxes, -4.0, 0.0, 8.0), 4.0);
        assert_eq!(distance(&boxes, f64::INFINITY, 0.0, 0.0), f64::INFINITY);
        assert_eq!(distance(&boxes, 0.0, f64::NAN, 0.0), f64::INFINITY);
    }

    #[test]
    fn empty_layout_and_invalid_native_inputs_are_distinct() {
        let nil = std::ptr::null();
        assert_eq!(
            unsafe { wg_old_chunk_distance_v1(nil, 0, 0.0, 0.0, 0.0) },
            f64::INFINITY
        );
        assert!(unsafe { wg_old_chunk_distance_v1(nil, 1, 0.0, 0.0, 0.0) }.is_nan());
        assert!(unsafe { wg_old_chunk_distance_v1(nil, 10, 0.0, 0.0, 0.0) }.is_nan());
    }
}
