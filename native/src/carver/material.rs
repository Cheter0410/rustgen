//! Original 26.3 carving-mask column control flow. All chunk, aquifer,
//! material-rule and deferred-update actions are synchronous Java callbacks.

use super::MAX_HEIGHT;
use crate::surface::ERR_BAD_INPUT;

const READ: i32 = 0;
const APPLY: i32 = 1;
const SCHEDULE: i32 = 2;
const FLUID: i32 = 3;
const MARK: i32 = 4;
const DIRT_BELOW: i32 = 5;
const REPAIR: i32 = 6;
const REPAIR_FLUID: i32 = 7;
const MARK_BELOW: i32 = 8;
const FILTER: i32 = 9;
const CALLBACK_FAILED: i32 = -10;

fn flag(answer: i32) -> Result<bool, i32> {
    match answer {
        0 => Ok(false),
        1 => Ok(true),
        _ => Err(CALLBACK_FAILED),
    }
}

fn effect(answer: i32) -> Result<(), i32> {
    if answer == 0 {
        Ok(())
    } else {
        Err(CALLBACK_FAILED)
    }
}

fn visit(
    lo: i32,
    hi: i32,
    filtered: bool,
    mut callback: impl FnMut(i32, i32) -> i32,
) -> Result<(), i32> {
    if !(1..=MAX_HEIGHT as i64).contains(&(i64::from(hi) - i64::from(lo) + 1)) {
        return Err(ERR_BAD_INPUT);
    }
    let mut surface_seen = false;
    for y in (lo..=hi).rev() {
        if filtered && !flag(callback(FILTER, y))? {
            continue;
        }
        match callback(READ, y) {
            0 => {}
            1 => continue,            // uncarvable: no aquifer or repair lookup
            2 => surface_seen = true, // grass/mycelium latch survives a null aquifer result
            _ => return Err(CALLBACK_FAILED),
        }
        if !flag(callback(APPLY, y))? {
            continue;
        }
        if flag(callback(SCHEDULE, y))? && flag(callback(FLUID, y))? {
            effect(callback(MARK, y))?;
        }
        if surface_seen && flag(callback(DIRT_BELOW, y))? {
            // The original top-material lookup and its arguments stay live
            // in the Java callback and preserve their evaluation order.
            if flag(callback(REPAIR, y))? && flag(callback(REPAIR_FLUID, y))? {
                effect(callback(MARK_BELOW, y))?;
            }
        }
    }
    Ok(())
}

/// Process one guarded stock span without looking ahead to the next Y.
/// A negative callback answer aborts immediately. Java decides whether a
/// pre-dispatch failure may fall back; no fallback is allowed after a callback.
///
/// # Safety
/// The callback must be valid for this call, run on the same thread, and never unwind through C.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn wg_carver_material_span_v1(
    lo: i32,
    hi: i32,
    callback: Option<unsafe extern "C" fn(i32, i32) -> i32>,
) -> i32 {
    let Some(callback) = callback else {
        return ERR_BAD_INPUT;
    };
    visit(lo, hi, false, |op, y| unsafe { callback(op, y) }).map_or_else(|error| error, |()| 0)
}

/// Filtered stock 26.3 visitor. The original Blender filter is queried
/// immediately before the block at each Y. The old unfiltered ABI is unchanged.
/// # Safety
/// The callback must be valid for this call, run on the same thread, and never unwind through C.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn wg_carver_material_filtered_span_v1(
    lo: i32,
    hi: i32,
    callback: Option<unsafe extern "C" fn(i32, i32) -> i32>,
) -> i32 {
    let Some(callback) = callback else {
        return ERR_BAD_INPUT;
    };
    visit(lo, hi, true, |op, y| unsafe { callback(op, y) }).map_or_else(|error| error, |()| 0)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn latch_survives_null_aquifer_and_no_callbacks_are_hoisted() {
        let mut order = Vec::new();
        let result = visit(2, 5, false, |op, y| {
            order.push((op, y));
            match (op, y) {
                (READ, 5) => 2,
                (APPLY, 5) => 0,
                (READ, 4) => 1,
                (APPLY | SCHEDULE | FLUID | DIRT_BELOW | REPAIR | REPAIR_FLUID, 3) | (APPLY, 2) => {
                    1
                }
                _ => 0,
            }
        });
        assert_eq!(result, Ok(()));
        assert_eq!(
            order,
            [
                (READ, 5),
                (APPLY, 5),
                (READ, 4),
                (READ, 3),
                (APPLY, 3),
                (SCHEDULE, 3),
                (FLUID, 3),
                (MARK, 3),
                (DIRT_BELOW, 3),
                (REPAIR, 3),
                (REPAIR_FLUID, 3),
                (MARK_BELOW, 3),
                (READ, 2),
                (APPLY, 2),
                (SCHEDULE, 2),
                (DIRT_BELOW, 2),
            ]
        );
    }

    #[test]
    fn filtered_cells_have_no_reads_and_a_rejection_keeps_the_surface_latch() {
        let mut trace = Vec::new();
        let result = visit(2, 6, true, |op, y| {
            trace.push((op, y));
            match (op, y) {
                (FILTER, 5 | 3) | (APPLY | SCHEDULE | FLUID | DIRT_BELOW | REPAIR, 3) => 1,
                (READ, 5) => 2,
                (FILTER, 2) => -1,
                _ => 0,
            }
        });
        assert_eq!(result, Err(CALLBACK_FAILED));
        assert_eq!(
            trace,
            [
                (FILTER, 6),
                (FILTER, 5),
                (READ, 5),
                (APPLY, 5),
                (FILTER, 4),
                (FILTER, 3),
                (READ, 3),
                (APPLY, 3),
                (SCHEDULE, 3),
                (FLUID, 3),
                (MARK, 3),
                (DIRT_BELOW, 3),
                (REPAIR, 3),
                (REPAIR_FLUID, 3),
                (FILTER, 2)
            ]
        );
    }

    #[test]
    fn exception_never_runs_later_callbacks_or_tries_the_next_cell() {
        let mut trace = Vec::new();
        let result = visit(9, 13, false, |op, y| {
            trace.push((op, y));
            match op {
                READ => 0,
                APPLY => 1,
                SCHEDULE => -1,
                _ => unreachable!(),
            }
        });
        assert_eq!(result, Err(CALLBACK_FAILED));
        assert_eq!(trace, [(READ, 13), (APPLY, 13), (SCHEDULE, 13)]);
        assert_eq!(
            visit(0, i32::MAX, false, |_, _| unreachable!()),
            Err(ERR_BAD_INPUT)
        );
    }
}
