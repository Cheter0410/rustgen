//! Stock 26.3 DiskFeature: circular traversal, top-down columns and the
//! post-processing decision for contiguous runs of replacements.

const RADIUS: i32 = 0;
const COLUMN: i32 = 1;
const TARGET: i32 = 2;
const PROVIDE: i32 = 3;
const WRITE: i32 = 4;
const MARK_ABOVE: i32 = 5;
const FIRST_TARGET: i32 = 6;
const FIRST_TARGET_PROVIDER: i32 = 7;
const TARGET_PROVIDER: i32 = 8;
const WRITE_MARK: i32 = 9;
const MAX_RADIUS: i32 = 8;
const MAX_HALF_HEIGHT: i32 = 4;

type Dispatch = extern "C" fn(op: i32, x: i32, y: i32, z: i32) -> i32;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
struct Pos(i32, i32, i32);

const ZERO: Pos = Pos(0, 0, 0);

fn test(value: i32) -> Option<bool> {
    match value {
        0 => Some(false),
        1 => Some(true),
        _ => None,
    }
}

fn place(origin: Pos, half_height: i32, access: impl FnMut(i32, Pos) -> i32) -> Option<bool> {
    place_columns::<false, false, false>(origin, half_height, access)
}

// Compact states distinguish target miss (break the run), an absent provider
// result (preserve the run) and a concrete state (write, then mark as before).
fn place_columns<const FIRST_CELL: bool, const BUNDLE_PROVIDER: bool, const BUNDLE_MARK: bool>(
    origin: Pos, half_height: i32, mut access: impl FnMut(i32, Pos) -> i32,
) -> Option<bool> {
    let top = origin.1 + half_height;
    let bottom = origin.1 - half_height;
    let radius = access(RADIUS, ZERO);
    if !(0..=MAX_RADIUS).contains(&radius) {
        return None;
    }

    let mut placed = false;
    // BlockPos.betweenClosed walks X first, then Z (one fixed Y).
    for dz in -radius..=radius {
        for dx in -radius..=radius {
            if dx * dx + dz * dz > radius * radius {
                continue;
            }
            let x = origin.0 + dx;
            let z = origin.2 + dz;
            if !FIRST_CELL {
                test(access(COLUMN, Pos(x, origin.1, z)))?;
            }
            let mut in_run = false;
            for y in (bottom..=top).rev() {
                let outcome = if BUNDLE_PROVIDER {
                    if FIRST_CELL && y == top {
                        access(FIRST_TARGET_PROVIDER, Pos(x, y, z))
                    } else {
                        access(TARGET_PROVIDER, Pos(0, y, 0))
                    }
                } else {
                    let accepted = if FIRST_CELL && y == top {
                        test(access(FIRST_TARGET, Pos(x, y, z)))?
                    } else {
                        test(access(TARGET, Pos(0, y, 0)))?
                    };
                    if accepted { 1 + i32::from(test(access(PROVIDE, ZERO))?) } else { 0 }
                };
                match outcome {
                    0 => { in_run = false; continue; }
                    1 => continue,
                    2 => (),
                    _ => return None,
                }
                // The original ignores false from a write, still reports a
                // placement, and still marks above at the beginning of the run.
                if BUNDLE_MARK && !in_run {
                    test(access(WRITE_MARK, ZERO))?;
                } else {
                    test(access(WRITE, ZERO))?;
                    if !in_run {
                        test(access(MARK_ABOVE, ZERO))?;
                    }
                }
                in_run = true;
                placed = true;
            }
        }
    }
    Some(placed)
}

fn supported(origin: Pos, half_height: i32) -> bool {
    let horizontal = (i32::MIN + MAX_RADIUS)..=(i32::MAX - MAX_RADIUS);
    let vertical = (i32::MIN + MAX_HALF_HEIGHT)..=(i32::MAX - MAX_HALF_HEIGHT);
    (0..=MAX_HALF_HEIGHT).contains(&half_height)
        && horizontal.contains(&origin.0)
        && horizontal.contains(&origin.2)
        && vertical.contains(&origin.1)
}

/// 0/1 is the original boolean, -1 declines before callbacks, -2 is terminal.
#[unsafe(no_mangle)]
pub extern "C" fn wg_disk_feature_v1(
    x: i32,
    y: i32,
    z: i32,
    half_height: i32,
    dispatch: Option<Dispatch>,
) -> i32 {
    let origin = Pos(x, y, z);
    let Some(dispatch) = dispatch.filter(|_| supported(origin, half_height)) else {
        return -1;
    };
    place(origin, half_height, |op, p| dispatch(op, p.0, p.1, p.2)).map_or(-2, i32::from)
}

/// Same traversal as v1; FIRST_TARGET also positions the original Java column cursor.
#[unsafe(no_mangle)]
pub extern "C" fn wg_disk_feature_v2(
    x: i32, y: i32, z: i32, half_height: i32, dispatch: Option<Dispatch>,
) -> i32 {
    let origin = Pos(x, y, z);
    let Some(dispatch) = dispatch.filter(|_| supported(origin, half_height)) else {
        return -1;
    };
    place_columns::<true, false, false>(origin, half_height, |op, p| dispatch(op, p.0, p.1, p.2))
        .map_or(-2, i32::from)
}

/// Same traversal as v2, bundling the immediately adjacent target and provider.
#[unsafe(no_mangle)]
pub extern "C" fn wg_disk_feature_v3(
    x: i32, y: i32, z: i32, half_height: i32, dispatch: Option<Dispatch>,
) -> i32 {
    let origin = Pos(x, y, z);
    let Some(dispatch) = dispatch.filter(|_| supported(origin, half_height)) else {
        return -1;
    };
    place_columns::<true, true, false>(origin, half_height, |op, p| dispatch(op, p.0, p.1, p.2))
        .map_or(-2, i32::from)
}

/// Same traversal as v3; the first concrete replacement in each run
/// performs the immediately adjacent write and post-processing mark together.
#[unsafe(no_mangle)]
pub extern "C" fn wg_disk_feature_v4(
    x: i32, y: i32, z: i32, half_height: i32, dispatch: Option<Dispatch>,
) -> i32 {
    let origin = Pos(x, y, z);
    let Some(dispatch) = dispatch.filter(|_| supported(origin, half_height)) else {
        return -1;
    };
    place_columns::<true, true, true>(origin, half_height, |op, p| dispatch(op, p.0, p.1, p.2))
        .map_or(-2, i32::from)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn bundled_mark_expands_to_exact_v3_order_for_denials_and_errors() {
        for failure in [None, Some(WRITE), Some(MARK_ABOVE)] {
            let collect = |bundle| {
                let mut trace = Vec::new();
                let mut live = |op, p: Pos| {
                    trace.push((op, p));
                    match op {
                        RADIUS => 0,
                        FIRST_TARGET_PROVIDER | TARGET_PROVIDER => match p.1 {
                            2 => 1,
                            0 => 0,
                            _ => 2,
                        },
                        WRITE | MARK_ABOVE if Some(op) == failure => i32::MIN,
                        WRITE => 0, // Denied write still goes on to mark.
                        MARK_ABOVE => 1,
                        _ => unreachable!(),
                    }
                };
                let result = if bundle {
                    place_columns::<true, true, true>(ZERO, 3, |op, p| {
                        if op == WRITE_MARK {
                            if test(live(WRITE, ZERO)).is_some() {
                                live(MARK_ABOVE, ZERO)
                            } else {
                                i32::MIN
                            }
                        } else {
                            live(op, p)
                        }
                    })
                } else {
                    place_columns::<true, true, false>(ZERO, 3, &mut live)
                };
                (result, trace)
            };
            let (result, trace) = collect(false);
            assert_eq!(result, if failure.is_none() { Some(true) } else { None });
            assert_eq!(collect(true), (result, trace));
        }
        assert_eq!(wg_disk_feature_v4(0, 0, 0, 0, None), -1);
    }

    #[test]
    fn combined_callbacks_expand_to_exact_v1_order_and_save_one_per_column() {
        let origin = Pos(-17, -62, -33);
        let capture = |combined| {
            let mut events = Vec::new();
            let access = |op, p| {
                events.push((op, p));
                if op == RADIUS { 2 } else { 1 }
            };
            assert_eq!(if combined { place_columns::<true, false, false>(origin, 1, access) }
                else { place_columns::<false, false, false>(origin, 1, access) }, Some(true));
            events
        };
        let v1 = capture(false);
        let v2 = capture(true);
        let columns = v1.iter().filter(|(op, _)| *op == COLUMN).count();
        let expanded: Vec<_> = v2.iter().flat_map(|&(op, p)| {
            if op == FIRST_TARGET {
                [Some((COLUMN, Pos(p.0, origin.1, p.2))), Some((TARGET, Pos(0, p.1, 0)))]
            } else { [Some((op, p)), None] }
        }).flatten().collect();
        assert_eq!(columns, 13);
        assert_eq!(v1.len() - v2.len(), columns);
        assert_eq!(expanded, v1);
    }

    #[test]
    fn bundled_provider_expands_to_exact_v2_order_and_stops_on_error() {
        // Cover top miss, a null provider that must not reset the run, a later
        // miss that does, write denial and an exception in an accepted target.
        for fail in [false, true] {
            let capture = |bundle| {
                let mut trace = Vec::new();
                let mut y = 0;
                let result = {
                    let mut live = |op, p: Pos| {
                        trace.push((op, p));
                        match op {
                            RADIUS => 0,
                            TARGET | FIRST_TARGET => { y = p.1; i32::from(y != 4 && y != 0) }
                            PROVIDE if fail && y == -2 => i32::MIN,
                            PROVIDE => i32::from(y != 2),
                            WRITE => 0,
                            MARK_ABOVE => 1,
                            _ => unreachable!(),
                        }
                    };
                    if bundle {
                        place_columns::<true, true, false>(ZERO, 4, |op, p| match op {
                            TARGET_PROVIDER | FIRST_TARGET_PROVIDER => {
                                match live(if op == TARGET_PROVIDER { TARGET } else { FIRST_TARGET }, p) {
                                    0 => 0,
                                    1 => match live(PROVIDE, ZERO) {
                                        0 => 1,
                                        1 => 2,
                                        err => err,
                                    },
                                    err => err,
                                }
                            }
                            _ => live(op, p),
                        })
                    } else {
                        place_columns::<true, false, false>(ZERO, 4, &mut live)
                    }
                };
                (result, trace)
            };
            let (result, expected) = capture(false);
            assert_eq!(result, if fail { None } else { Some(true) });
            assert_eq!(capture(true), (result, expected));
        }
        assert_eq!(wg_disk_feature_v3(0, 0, 0, 3, None), -1);
        extern "C" fn invalid(op: i32, _: i32, _: i32, _: i32) -> i32 {
            if op == RADIUS { 0 } else { 3 }
        }
        assert_eq!(wg_disk_feature_v3(0, 0, 0, 3, Some(invalid)), -2);
    }

    #[test]
    fn radius_draw_precedes_circular_order_and_both_vertical_endpoints() {
        let mut events = Vec::new();
        let origin = Pos(-17, -62, -33);
        assert_eq!(
            place(origin, 1, |op, p| {
                events.push((op, p));
                i32::from(op == RADIUS || op == COLUMN)
            }),
            Some(false)
        );
        assert_eq!(events[0], (RADIUS, ZERO));
        let columns = [(-17, -34), (-18, -33), (-17, -33), (-16, -33), (-17, -32)];
        for (batch, (x, z)) in events[1..].chunks_exact(4).zip(columns) {
            assert_eq!(
                batch,
                [
                    (COLUMN, Pos(x, -62, z)),
                    (TARGET, Pos(0, -61, 0)),
                    (TARGET, Pos(0, -62, 0)),
                    (TARGET, Pos(0, -63, 0)),
                ]
            );
        }
        assert_eq!(events.len(), 1 + 4 * columns.len());
    }

    #[test]
    fn null_state_preserves_run_false_target_breaks_it_and_denial_still_marks() {
        let mut y = 0;
        let mut writes = Vec::new();
        let mut marks = Vec::new();
        assert_eq!(
            place(ZERO, 3, |op, p| match op {
                RADIUS => 0,
                COLUMN => 1,
                TARGET => {
                    y = p.1;
                    i32::from(y != 0)
                }
                PROVIDE => i32::from(y != 2),
                WRITE => {
                    writes.push(y);
                    0
                }
                MARK_ABOVE => {
                    marks.push(y);
                    1
                }
                _ => unreachable!(),
            }),
            Some(true)
        );
        assert_eq!(writes, [3, 1, -1, -2, -3]);
        assert_eq!(marks, [3, -1]);
    }

    #[test]
    fn mark_exception_is_terminal_after_the_first_write() {
        let mut events = Vec::new();
        assert_eq!(
            place(ZERO, 2, |op, _| {
                events.push(op);
                match op {
                    MARK_ABOVE => i32::MIN,
                    _ => 1,
                }
            }),
            None
        );
        assert_eq!(events, [RADIUS, COLUMN, TARGET, PROVIDE, WRITE, MARK_ABOVE]);
        assert!(!supported(Pos(i32::MIN, 0, 0), 2));
        assert_eq!(wg_disk_feature_v1(0, 0, 0, 2, None), -1);
    }
}
