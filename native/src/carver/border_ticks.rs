//! Stock Blender edge + old-generation plane scan, with live original effects.
use super::MAX_HEIGHT;
use crate::surface::ERR_BAD_INPUT;

const NEIGHBOR: i32 = 0;
const HEIGHT: i32 = 1;
const LEAVES: i32 = 2;
const FLUID: i32 = 3;
const MARK: i32 = 4;
const CALLBACK_FAILED: i32 = -10;

fn flag(value: i64) -> Result<bool, i32> {
    match value {
        0 => Ok(false),
        1 => Ok(true),
        _ => Err(CALLBACK_FAILED),
    }
}

fn cell(
    call: &mut impl FnMut(i32, i32, i32, i32) -> i64,
    x: i32,
    y: i32,
    z: i32,
) -> Result<(), i32> {
    // These are deliberately separate. In original Java the fluid is fetched
    // after the leaf mark, and waterlogged leaves are marked twice.
    if flag(call(LEAVES, x, y, z))? && call(MARK, x, y, z) != 0 {
        return Err(CALLBACK_FAILED);
    }
    if flag(call(FLUID, x, y, z))? && call(MARK, x, y, z) != 0 {
        return Err(CALLBACK_FAILED);
    }
    Ok(())
}

fn visit(
    low: i32,
    high: i32,
    old: bool,
    mut call: impl FnMut(i32, i32, i32, i32) -> i64,
) -> Result<(), i32> {
    if !(1..=MAX_HEIGHT as i64).contains(&(i64::from(high) - i64::from(low) + 1)) {
        return Err(ERR_BAD_INPUT);
    }
    if old {
        for x in 0..16 {
            for z in 0..16 {
                for y in [low.wrapping_sub(1), low, high, high.wrapping_add(1)] {
                    cell(&mut call, x, y, z)?;
                }
            }
        }
    }

    // Direction.Plane.HORIZONTAL's original North, East, South, West order.
    for (dx, dz, xs, xe, zs, ze) in [
        (0, -1, 0, 15, 0, 0),
        (1, 0, 15, 15, 0, 15),
        (0, 1, 0, 15, 15, 15),
        (-1, 0, 0, 0, 0, 15),
    ] {
        if flag(call(NEIGHBOR, dx, 0, dz))? == old {
            continue;
        }
        for x in xs..=xe {
            for z in zs..=ze {
                let top = i32::try_from(call(HEIGHT, x, 0, z)).map_err(|_| CALLBACK_FAILED)?;
                for y in low..high.min(top).wrapping_add(1) {
                    cell(&mut call, x, y, z)?;
                }
            }
        }
    }
    Ok(())
}

/// Process the stock original order without prefetching neighbors or columns.
/// # Safety
/// `callback` must remain valid on the calling thread and cannot unwind across C.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn wg_blend_border_ticks_v1(
    low: i32,
    high: i32,
    old: i32,
    callback: Option<unsafe extern "C" fn(i32, i32, i32, i32) -> i64>,
) -> i32 {
    let Some(callback) = callback else {
        return ERR_BAD_INPUT;
    };
    if !(0..=1).contains(&old) {
        return ERR_BAD_INPUT;
    }
    visit(low, high, old == 1, |op, x, y, z| unsafe {
        callback(op, x, y, z)
    })
    .map_or_else(|error| error, |()| 0)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn north_edge_reads_each_current_height_and_marks_waterlogged_leaf_twice() {
        let mut log = Vec::new();
        let answer = visit(-2, 7, false, |op, x, y, z| {
            log.push((op, x, y, z));
            match (op, x, y, z) {
                (NEIGHBOR, 0, _, -1) => 1,
                (HEIGHT, 0, _, _) => -2,
                (HEIGHT, _, _, _) => -3,
                (LEAVES | FLUID, 0, -2, 0) => 1,
                _ => 0,
            }
        });
        assert_eq!(answer, Ok(()));
        assert_eq!(
            &log[..6],
            &[
                (NEIGHBOR, 0, 0, -1),
                (HEIGHT, 0, 0, 0),
                (LEAVES, 0, -2, 0),
                (MARK, 0, -2, 0),
                (FLUID, 0, -2, 0),
                (MARK, 0, -2, 0),
            ]
        );
        assert_eq!(
            &log[21..],
            &[
                (NEIGHBOR, 1, 0, 0),
                (NEIGHBOR, 0, 0, 1),
                (NEIGHBOR, -1, 0, 0)
            ]
        );
    }

    #[test]
    fn old_planes_visit_the_original_y_order_and_stop_after_first_fault() {
        let mut log = Vec::new();
        let answer = visit(-2, 7, true, |op, x, y, z| {
            log.push((op, x, y, z));
            if y == 7 && op == FLUID {
                i64::MIN
            } else if y == 7 && op == LEAVES {
                1
            } else {
                0
            }
        });
        assert_eq!(answer, Err(CALLBACK_FAILED));
        assert_eq!(
            log,
            [
                (LEAVES, 0, -3, 0),
                (FLUID, 0, -3, 0),
                (LEAVES, 0, -2, 0),
                (FLUID, 0, -2, 0),
                (LEAVES, 0, 7, 0),
                (MARK, 0, 7, 0),
                (FLUID, 0, 7, 0),
            ]
        );
    }
}
