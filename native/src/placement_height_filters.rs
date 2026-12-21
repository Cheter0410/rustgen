const RELATIVE_LOWER: i32 = 1;
const RELATIVE_UPPER: i32 = 2;
const WATER_DEPTH: i32 = 3;

// The relative filter promotes before adding. The water filter, in contrast,
// subtracts two Java ints and only then compares the wrapped result.
#[unsafe(no_mangle)]
extern "C" fn wg_placement_height_filter_v1(op: i32, a: i32, b: i32, c: i32) -> i32 {
    let selected = match op {
        RELATIVE_LOWER => i64::from(a) + i64::from(b) <= i64::from(c),
        RELATIVE_UPPER => i64::from(c) <= i64::from(a) + i64::from(b),
        WATER_DEPTH => b.wrapping_sub(a) <= c,
        _ => return -1,
    };
    selected as i32
}

#[cfg(test)]
mod tests {
    use super::*;
    fn hit(op: i32, a: i32, b: i32, c: i32) -> bool {
        wg_placement_height_filter_v1(op, a, b, c) == 1
    }

    #[test]
    fn relative_placement_widens_overflows_and_keeps_inclusive_bounds() {
        assert!(hit(RELATIVE_LOWER, 12, -2, 10));
        assert!(hit(RELATIVE_UPPER, 12, 2, 14));
        assert!(!hit(RELATIVE_LOWER, 12, -2, 9));
        assert!(!hit(RELATIVE_UPPER, 12, 2, 15));
        assert!(!hit(RELATIVE_LOWER, i32::MAX, 1, i32::MAX));
        assert!(!hit(RELATIVE_UPPER, i32::MIN, -1, i32::MIN));
        assert!(hit(RELATIVE_LOWER, -64, i32::MIN, i32::MIN));
        assert!(hit(RELATIVE_UPPER, 319, i32::MAX, i32::MAX));
        assert_eq!(wg_placement_height_filter_v1(0, 0, 0, 0), -1);
    }

    #[test]
    fn water_depth_placement_preserves_java_int_wrap_and_equality() {
        assert!(hit(WATER_DEPTH, 21, 29, 8));
        assert!(!hit(WATER_DEPTH, 21, 29, 7));
        assert!(hit(WATER_DEPTH, 30, 29, -1));
        assert!(hit(WATER_DEPTH, i32::MIN, i32::MAX, -1));
        assert!(!hit(WATER_DEPTH, i32::MAX, i32::MIN, 0));
    }
}
