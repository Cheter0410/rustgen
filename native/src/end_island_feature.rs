//! Geometry and control flow of the Minecraft 26.3 End Island feature.
//! The caller owns the live RNG and writes. In particular, do not draw the
//! radius for a later layer before the current layer's writes are complete.

type NextInt = extern "C" fn(bound: i32) -> i32;
type WriteLayer = extern "C" fn(y: i32, xz: *const [i32; 2], count: i32) -> i32;

fn place(
    mut next_int: impl FnMut(i32) -> i32,
    mut write_layer: impl FnMut(i32, &[[i32; 2]]) -> bool,
) -> bool {
    let initial = next_int(3);
    if !(0..3).contains(&initial) {
        return false;
    }
    let mut size = initial as f32 + 4.0;
    let mut y = 0;
    // The largest layer starts with size 6; all others are smaller.
    let mut positions = [[0_i32; 2]; 13 * 13];
    while size > 0.5 {
        let edge = size.ceil() as i32; // For positive size, floor(-size) == -ceil(size).
        let radius = size + 1.0;
        let radius_sq = radius * radius;
        let mut count = 0;
        for x in -edge..=edge {
            for z in -edge..=edge {
                if ((x * x + z * z) as f32) <= radius_sq {
                    positions[count] = [x, z];
                    count += 1;
                }
            }
        }
        if !write_layer(y, &positions[..count]) {
            return false;
        }
        let decrease = next_int(2);
        if !(0..2).contains(&decrease) {
            return false;
        }
        size -= decrease as f32 + 0.5;
        y -= 1;
    }
    true
}

/// Return 1 on completion, 0 if either callback fails, -1 if a callback is
/// missing. A slice of exactly `count` consecutive i32 pairs is valid only
/// during the synchronous layer callback. Callbacks must never unwind here.
#[unsafe(no_mangle)]
pub extern "C" fn wg_end_island_feature_v1(
    next_int: Option<NextInt>,
    write_layer: Option<WriteLayer>,
) -> i32 {
    let (Some(next_int), Some(write_layer)) = (next_int, write_layer) else {
        return -1;
    };
    i32::from(place(
        |bound| next_int(bound),
        |y, positions| write_layer(y, positions.as_ptr(), positions.len() as i32) == 1,
    ))
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::cell::RefCell;

    #[test]
    fn geometry_with_half_integer_radius_and_interleaved_draws() {
        let trace = RefCell::new(Vec::new());
        let draws = [0, 0, 1, 0, 1];
        let mut iter = draws.into_iter();
        assert!(place(
            |bound| {
                trace.borrow_mut().push(bound);
                iter.next().expect("too many RNG draws")
            },
            |y, positions| {
                trace.borrow_mut().push(y);
                assert!(positions.windows(2).all(|p| p[0] < p[1]));
                assert!(positions.contains(&[0, 0]));
                if y == 0 {
                    assert!(positions.contains(&[-4, -3]));
                    assert!(!positions.contains(&[-4, -4]));
                } else if y == -1 {
                    assert!(positions.contains(&[4, 2]));
                    assert!(!positions.contains(&[4, 3]));
                }
                true
            },
        ));
        assert_eq!(trace.into_inner(), [3, 0, 2, -1, 2, -2, 2, -3, 2]);
        assert_eq!(iter.next(), None);
    }

    #[test]
    fn abort_is_terminal_and_missing_callbacks_do_not_draw() {
        assert_eq!(wg_end_island_feature_v1(None, None), -1);
        let mut calls = 0;
        assert!(!place(
            |bound| {
                assert_eq!(bound, 3);
                calls += 1;
                2
            },
            |_, _| false,
        ));
        assert_eq!(calls, 1);
    }
}
