const CONSTANT: i32 = 1;
const UNIFORM: i32 = 2;
const WEIGHTED: i32 = 3;
const MAX_CHOICES: i32 = 256;

fn bound(kind: i32, min: i32, max: i32, choices: &[[i32; 2]]) -> Option<i32> {
    match kind {
        CONSTANT => Some(0),
        UNIFORM => {
            let width = max.wrapping_sub(min).wrapping_add(1);
            (min <= max && width > 0).then_some(width)
        }
        WEIGHTED => {
            let mut total = 0_i32;
            for &[weight, _] in choices {
                if weight < 0 {
                    return None;
                }
                total = total.checked_add(weight)?;
            }
            (total > 0).then_some(total)
        }
        _ => None,
    }
}

fn select(kind: i32, min: i32, mut roll: i32, choices: &[[i32; 2]]) -> Option<i32> {
    match kind {
        CONSTANT => Some(min),
        UNIFORM => Some(min.wrapping_add(roll)),
        WEIGHTED => {
            if roll < 0 {
                return None;
            }
            for &[weight, value] in choices {
                if weight < 0 {
                    return None;
                }
                if roll < weight {
                    return Some(value);
                }
                roll -= weight;
            }
            None
        }
        _ => None,
    }
}

fn dimensions_valid(kind: i32, pairs: *const [i32; 2], n: i32) -> bool {
    kind != WEIGHTED || (!pairs.is_null() && (1..=MAX_CHOICES).contains(&n))
}

/// # Safety
/// For a weighted count only, `pairs` must be readable for `n` aligned
/// [weight, constant value] records during this synchronous call.
#[unsafe(no_mangle)]
unsafe extern "C" fn wg_stock_count_bound_v1(
    kind: i32, min: i32, max: i32, pairs: *const [i32; 2], n: i32,
) -> i32 {
    if !dimensions_valid(kind, pairs, n) {
        return -1;
    }
    let entries = if kind == WEIGHTED {
        unsafe { std::slice::from_raw_parts(pairs, n as usize) }
    } else {
        &[]
    };
    bound(kind, min, max, entries).unwrap_or(-1)
}

/// # Safety
/// For a weighted count only, `pairs` must be readable for `n` aligned
/// [weight, constant value] records during this synchronous call.
/// The i64 sentinel cannot alias a valid Java integer count.
#[unsafe(no_mangle)]
unsafe extern "C" fn wg_stock_count_result_v1(
    kind: i32, min: i32, pairs: *const [i32; 2], n: i32, roll: i32,
) -> i64 {
    if !dimensions_valid(kind, pairs, n) {
        return i64::MIN;
    }
    let entries = if kind == WEIGHTED {
        unsafe { std::slice::from_raw_parts(pairs, n as usize) }
    } else {
        &[]
    };
    select(kind, min, roll, entries).map_or(i64::MIN, i64::from)
}

// These two stock provider forms extend the same Uniform plan. For Bias the
// first observed draw controls the next Java bound; for Clamp use the
// provider's actual bounds, not its advertised source-intersected bounds.
#[unsafe(no_mangle)]
extern "C" fn wg_stock_count_adjust_v1(op: i32, observed: i32, lo: i32, hi: i32) -> i64 {
    match op {
        1 => i64::from(observed.max(lo).min(hi)),
        2 => i64::from(observed.wrapping_add(1)),
        _ => i64::MIN,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn stock_count_uniform_retains_bound_one_and_signed_result() {
        assert_eq!(bound(CONSTANT, -4, 0, &[]), Some(0));
        assert_eq!(select(CONSTANT, i32::MIN, 0, &[]), Some(i32::MIN));
        assert_eq!(bound(UNIFORM, 7,7,&[]),Some(1));
        assert_eq!(bound(UNIFORM, 0,i32::MAX,&[]),None);
        assert_eq!(bound(UNIFORM, -1,i32::MAX-3,&[]),Some(i32::MAX-1));
        assert_eq!(select(UNIFORM, i32::MAX, 1,&[]),Some(i32::MIN));
    }

    #[test]
    fn stock_count_weighted_uses_order_and_never_selects_zero_weight() {
        let choices = [[5,1],[0,99],[64,-1],[1,3]];
        assert_eq!(bound(WEIGHTED,0,0,&choices),Some(70));
        assert_eq!(select(WEIGHTED,0,4,&choices),Some(1));
        assert_eq!(select(WEIGHTED,0,5,&choices),Some(-1));
        assert_eq!(select(WEIGHTED,0,68,&choices),Some(-1));
        assert_eq!(select(WEIGHTED,0,69,&choices),Some(3));
        assert_eq!(select(WEIGHTED,0,70,&choices),None);
        assert_eq!(select(WEIGHTED,0,-1,&choices),None);
        assert_eq!(bound(WEIGHTED,0,0,&[[i32::MAX,1],[1,2]]),None);
        assert_eq!(bound(WEIGHTED,0,0,&[[0,2]]),None);
    }
    #[test]
    fn stock_count_adjustment_uses_raw_clamp_and_dependent_java_bounds() {
        let clamp = |input, lower, upper| wg_stock_count_adjust_v1(1, input, lower, upper);
        assert_eq!(clamp(-4, 0, 10), 0);
        assert_eq!(clamp(20, 0, 10), 10);
        assert_eq!(clamp(3, -4, 10), 3);
        assert_eq!(clamp(1, 4, 2), 2);
        assert_eq!(wg_stock_count_adjust_v1(2, 0, 0, 0), 1);
        assert_eq!(wg_stock_count_adjust_v1(2, 3, 0, 0), 4);
        assert_eq!(wg_stock_count_adjust_v1(2, i32::MAX, 0, 0), i64::from(i32::MIN));
        assert_eq!(wg_stock_count_adjust_v1(0, 0, 0, 0), i64::MIN);
    }

}
