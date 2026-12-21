const ABSOLUTE: i32 = 1;
const ABOVE_BOTTOM: i32 = 2;
const BELOW_TOP: i32 = 3;
const RELATIVE_SEA: i32 = 4;
const CONSTANT: i32 = 1;
const UNIFORM: i32 = 2;
const TRAPEZOID: i32 = 3;
const VERY_BIASED: i32 = 4;

fn anchor(kind: i32, value: i32, bottom: i32, depth: i32, sea: i32) -> Option<i32> {
    Some(match kind {
        ABSOLUTE => value,
        ABOVE_BOTTOM => bottom.wrapping_add(value),
        BELOW_TOP => depth.wrapping_sub(1).wrapping_add(bottom).wrapping_sub(value),
        RELATIVE_SEA => sea.wrapping_add(value),
        _ => return None,
    })
}

fn plan(kind: i32, mode: [i32; 2], values: [i32; 2], bottom: i32, depth: i32, sea: i32, plateau: i32) -> Option<[i32; 3]> {
    let lower = anchor(mode[0], values[0], bottom, depth, sea)?;
    if kind == CONSTANT {
        return Some([lower, 0, 0]);
    }
    if kind != UNIFORM && kind != TRAPEZOID && kind != VERY_BIASED {
        return None;
    }
    let upper = anchor(mode[1], values[1], bottom, depth, sea)?;
    if lower > upper {
        return None; // Its own vanilla provider emits/suppresses the warning.
    }
    let spread = upper.wrapping_sub(lower);
    if spread < 0 {
        return None; // Leave extreme ranges to Java's original RNG/error path.
    }
    if kind == VERY_BIASED {
        let inner = plateau;
        if inner < 1 || inner > spread {
            return None;
        }
        // The third upper bound may exceed the configured upper anchor.
        // Keep potential overflow/exceptions on the stock path *before*
        // any draw, rather than trying to recover a partial RNG stream.
        let furthest = i64::from(upper) + i64::from(inner) - 2;
        if furthest > i64::from(i32::MAX) || furthest - i64::from(lower) + 1 > i64::from(i32::MAX) {
            return None;
        }
        return Some([lower, upper, inner]);
    }
    if kind == UNIFORM || plateau >= spread {
        let bound = spread.checked_add(1)?;
        return Some([lower, bound, 0]);
    }
    let side = spread.wrapping_sub(plateau) / 2;
    let top = spread.wrapping_sub(side);
    let bound1 = top.checked_add(1)?;
    let bound2 = side.checked_add(1)?;
    (bound1 > 0 && bound2 > 0).then_some([lower, bound1, bound2])
}

/// # Safety
/// `out` must be an exclusive writable array of three i32s during the call.
/// No write is made for unsupported/invalid inputs.
#[unsafe(no_mangle)]
unsafe extern "C" fn wg_height_range_plan_v1(
    out: *mut [i32; 3], kind: i32, lower_mode: i32, lower_value: i32, upper_mode: i32,
    upper_value: i32, bottom: i32, depth: i32, sea: i32, plateau: i32,
) -> i32 {
    if out.is_null() {
        return -1;
    }
    match plan(kind, [lower_mode, upper_mode], [lower_value, upper_value], bottom, depth, sea, plateau) {
        Some(values) => {
            unsafe { out.write(values) };
            0
        }
        None => -1,
    }
}

#[unsafe(no_mangle)]
extern "C" fn wg_height_range_finish_v1(base: i32, first: i32, second: i32) -> i32 {
    base.wrapping_add(first).wrapping_add(second)
}

// State layout: [lower, upper, inner, phase, draw_base_or_result, bound].
// Re-entered only after the requested live draw. No-draw intervals are pure
// and can be skipped within the same call, just like Mth.nextInt's min>=max.
fn biased_step(s: &mut [i32; 6], reply: i32) -> i32 {
    let (lower, upper, inner, mut phase) = (s[0], s[1], s[2], s[3]);
    if !(0..=3).contains(&phase) || (phase > 0 && (reply < 0 || reply >= s[5])) {
        return -1;
    }
    let mut value = s[4].wrapping_add(reply);
    loop {
        let (start, end) = match phase {
            0 => (lower.wrapping_add(inner), upper),
            1 => (lower, value.wrapping_sub(1)),
            2 => (lower, value.wrapping_sub(1).wrapping_add(inner)),
            _ => {
                s[3] = 4;
                s[4] = value;
                s[5] = 0;
                return 0;
            }
        };
        phase += 1;
        if start < end {
            let bound = end.wrapping_sub(start).wrapping_add(1);
            if bound <= 0 {
                return -1;
            }
            s[3] = phase;
            s[4] = start;
            s[5] = bound;
            return 1;
        }
        value = start;
    }
}

/// # Safety
/// `state` is an exclusive writable array of six i32s during this call.
#[unsafe(no_mangle)]
unsafe extern "C" fn wg_height_range_biased_step_v1(state: *mut [i32; 6], reply: i32) -> i32 {
    if state.is_null() {
        return -1;
    }
    biased_step(unsafe { &mut *state }, reply)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn height_range_resolves_stock_anchors_including_negative_origins() {
        let p = |kind, mode, vals, plateau| plan(kind, mode, vals, -64, 384, 63, plateau);
        assert_eq!(p(CONSTANT, [ABOVE_BOTTOM,0], [-5,0], 0), Some([-69,0,0]));
        assert_eq!(p(CONSTANT, [BELOW_TOP,0], [-3,0], 0), Some([322,0,0]));
        assert_eq!(p(CONSTANT, [RELATIVE_SEA,0], [-70,0], 0), Some([-7,0,0]));
        assert_eq!(p(UNIFORM, [ABOVE_BOTTOM,BELOW_TOP], [2,7], 0), Some([-62,375,0]));
        assert_eq!(p(UNIFORM, [ABSOLUTE;2], [i32::MAX;2], 0), Some([i32::MAX,1,0]));
        assert_eq!(anchor(ABOVE_BOTTOM, 1, i32::MAX, 0, 0), Some(i32::MIN));
        assert_eq!(p(CONSTANT, [99,0], [0,0], 0), None);
    }

    #[test]
    fn height_range_matches_uniform_bound_and_trapezoid_order() {
        let p = |kind, range, plateau| plan(kind, [ABSOLUTE;2], range, 0, 1, 0, plateau);
        assert_eq!(p(UNIFORM, [0,i32::MAX-1], 0), Some([0,i32::MAX,0]));
        assert_eq!(p(UNIFORM, [0,i32::MAX], 0), None);
        assert_eq!(p(TRAPEZOID, [8,24], 0), Some([8,9,9]));
        assert_eq!(p(TRAPEZOID, [-5,10], 4), Some([-5,11,6]));
        assert_eq!(p(TRAPEZOID, [-5,10], 15), Some([-5,16,0]));
        assert_eq!(p(TRAPEZOID, [0,16], -2), Some([0,8,10]));
        assert_eq!(p(TRAPEZOID, [0,16], -100), None);
        assert_eq!(p(UNIFORM, [11,10], 0), None);
        assert_eq!(wg_height_range_finish_v1(i32::MAX, 1, -1), i32::MAX);
    }
    #[test]
    fn stock_biased_height_skips_equal_bounds_and_tracks_each_live_answer() {
        let p = |lower, upper, inner| plan(VERY_BIASED, [ABSOLUTE; 2], [lower, upper], 0, 0, 0, inner);
        for (lo, hi, inner, replies, y) in [
            (-5, -4, 1, vec![], -5),
            (i32::MIN, i32::MIN + 2, 1, vec![(2, 0)], i32::MIN),
            (5, 7, 2, vec![(2, 1), (3, 2)], 7),
            (5, 10, 3, vec![(3, 2), (5, 4), (7, 6)], 11),
        ] {
            let [lower, upper, inner] = p(lo, hi, inner).unwrap();
            let mut state = [lower, upper, inner, 0, 0, 0];
            let mut answer = 0;
            for (bound, value) in replies {
                assert_eq!(biased_step(&mut state, answer), 1);
                assert_eq!(state[5], bound);
                answer = value;
            }
            assert_eq!(biased_step(&mut state, answer), 0);
            assert_eq!(state[4], y);
        }
        assert_eq!(p(10, 11, 2), None);
        assert_eq!(p(i32::MAX - 3, i32::MAX, 3), None);
        assert_eq!(p(0, i32::MAX, 1), Some([0, i32::MAX, 1]));
    }

}
