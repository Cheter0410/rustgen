const CONSTANT: i32 = 1;
const UNIFORM: i32 = 2;
const TRAPEZOID: i32 = 3;
const VALUE: i32 = 0;
const ADD: i32 = 1;
const DIFFERENCE: i32 = 2;

fn plan(kind: i32, min: i32, max: i32, plateau: i32) -> Option<[i32; 4]> {
    if kind == CONSTANT {
        return Some([VALUE, min, 0, 0]);
    }
    if min > max {
        return None;
    }
    // TrapezoidInt differs from TrapezoidHeight at both the symmetric
    // fast path and the Plateau==width fast path.
    if kind == TRAPEZOID && plateau == 0 && max == min.wrapping_neg() {
        let bound = max.checked_add(1)?;
        return (bound > 0).then_some([DIFFERENCE, 0, bound, bound]);
    }
    let width = max.wrapping_sub(min);
    if width < 0 {
        return None;
    }
    if kind == UNIFORM || (kind == TRAPEZOID && plateau == width) {
        return Some([ADD, min, width.checked_add(1)?, 0]);
    }
    if kind != TRAPEZOID {
        return None;
    }
    let side = width.wrapping_sub(plateau) / 2;
    let other = width.wrapping_sub(side);
    let first = other.checked_add(1)?;
    let second = side.checked_add(1)?;
    (first > 0 && second > 0).then_some([ADD, min, first, second])
}

fn plans(input: &[i32; 12]) -> Option<[i32; 12]> {
    let mut result = [0; 12];
    for axis in (0..12).step_by(4) {
        result[axis..axis+4].copy_from_slice(&plan(input[axis], input[axis+1], input[axis+2], input[axis+3])?);
    }
    Some(result)
}

fn finish(input: &[i32; 12], origin: [i32; 3]) -> Option<(bool, [i32; 3])> {
    let mut relative = [0; 3];
    for (axis, value) in relative.iter_mut().enumerate() {
        let i = 4 * axis;
        let (op, base, a, b) = (input[i], input[i+1], input[i+2], input[i+3]);
        *value = match op {
            VALUE => base,
            ADD => base.wrapping_add(a).wrapping_add(b),
            DIFFERENCE => a.wrapping_sub(b),
            _ => return None,
        };
    }
    Some((relative == [0; 3], std::array::from_fn(|i| origin[i].wrapping_add(relative[i]))))
}

/// # Safety
/// `state` must be exclusively writable for 12 aligned i32s. The input
/// triples are replaced only after *all three* recipes are validated.
#[unsafe(no_mangle)]
unsafe extern "C" fn wg_stock_offset_plan_v1(state: *mut [i32; 12]) -> i32 {
    if state.is_null() {
        return -1;
    }
    match plans(unsafe { &*state }) {
        Some(p) => {
            unsafe { state.write(p) };
            0
        }
        None => -1,
    }
}

/// # Safety
/// `draws` must be readable for 12 aligned i32s and `out` separately writable
/// for three aligned i32s during this synchronous call only.
#[unsafe(no_mangle)]
unsafe extern "C" fn wg_stock_offset_finish_v1(
    draws: *const [i32; 12], out: *mut [i32; 3], x: i32, y: i32, z: i32,
) -> i32 {
    if draws.is_null() || out.is_null() {
        return -1;
    }
    match finish(unsafe { &*draws }, [x, y, z]) {
        Some((same, result)) => {
            unsafe { out.write(result) };
            same as i32
        }
        None => -1,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn offset_stock_provider_draw_plans_are_ordered_and_strict() {
        assert_eq!(plan(CONSTANT, -7, 0, 0), Some([VALUE,-7,0,0]));
        assert_eq!(plan(UNIFORM, -2,-2,0), Some([ADD,-2,1,0]));
        assert_eq!(plan(TRAPEZOID, -3,3,0), Some([DIFFERENCE,0,4,4]));
        assert_eq!(plan(TRAPEZOID, 0,0,0), Some([DIFFERENCE,0,1,1]));
        assert_eq!(plan(TRAPEZOID, -2,5,2), Some([ADD,-2,6,3]));
        assert_eq!(plan(TRAPEZOID, -2,4,6), Some([ADD,-2,7,0]));
        assert_eq!(plan(TRAPEZOID, -4,-2,3), Some([ADD,-4,3,1]));
        assert_eq!(plan(UNIFORM, 3,1,0), None);
        assert_eq!(plan(UNIFORM, 0,i32::MAX,0), None);
        assert_eq!(plans(&[CONSTANT,0,0,0, UNIFORM,1,2,0, 99,3,4,0]), None);
    }

    #[test]
    fn offset_stock_position_wrap_and_identity_use_the_actual_deltas() {
        assert_eq!(finish(&[VALUE,1,0,0, ADD,-3,2,0, DIFFERENCE,0,1,4], [i32::MAX,i32::MIN,-1]),
            Some((false,[i32::MIN,i32::MAX,-4])));
        assert_eq!(finish(&[VALUE,0,0,0, ADD,-3,2,1, DIFFERENCE,0,2,2], [-1,5,6]), Some((true,[-1,5,6])));
    }
}
