//! Stock 26.3 SnowAndFreezeFeature, preserving the observable per-column order.
//! Java owns the active region, heightmap, biome temperature cache, and block states.

const BEGIN_FREEZE: i32 = 0;
const ICE: i32 = 1;
const SHOULD_SNOW: i32 = 2;
const SNOW: i32 = 3;
const READ_SUPPORT: i32 = 4;
const MARK_SNOWY: i32 = 5;
const BEGIN_WARM: i32 = 6;
const FREEZE_BOUNDS: i32 = 7;
const FREEZE_LIGHT: i32 = 8;
const FREEZE_MATERIAL: i32 = 9;
const SNOW_PRECIPITATION: i32 = 10;
const SNOW_COLD: i32 = 11;
const SNOW_BOUNDS: i32 = 12;
const SNOW_LIGHT: i32 = 13;
const SNOW_MATERIAL: i32 = 14;
const SNOW_SURVIVES: i32 = 15;
const FREEZE_CONTEXT: i32 = 16;
const SNOW_CLIMATE: i32 = 17;
const SNOW_CONTEXT: i32 = 18;
const DELEGATED_FREEZE_OR_SNOW: i32 = 19;
const SNOW_AND_SUPPORT: i32 = 20;

type ColumnOp = extern "C" fn(op: i32, x: i32, z: i32) -> i32;

fn check(result: i32) -> Option<bool> {
    match result {
        0 => Some(false),
        1 => Some(true),
        _ => None,
    }
}

fn dark(light: i32) -> Option<bool> {
    (light != i32::MIN).then_some(light < 10)
}

fn stock_freeze(mut op: impl FnMut(i32) -> i32) -> Option<bool> {
    if check(op(BEGIN_WARM))? || !check(op(FREEZE_BOUNDS))? || !dark(op(FREEZE_LIGHT))? {
        return Some(false);
    }
    // SnowAndFreezeFeature passes false for requireWaterNeighbor. No neighbor
    // probes here; the original material test requires water AND a LiquidBlock.
    match op(FREEZE_MATERIAL) {
        0 | 1 => Some(false),
        2 => Some(true),
        _ => None,
    }
}

fn stock_snow(mut op: impl FnMut(i32) -> i32) -> Option<bool> {
    if !check(op(SNOW_PRECIPITATION))?
        || !check(op(SNOW_COLD))?
        || !check(op(SNOW_BOUNDS))?
        || !dark(op(SNOW_LIGHT))?
    {
        return Some(false);
    }
    match op(SNOW_MATERIAL) {
        0 => Some(false),
        1 | 2 => check(op(SNOW_SURVIVES)), // existing air or snow layer
        _ => None,
    }
}

// The v3 adapter only joins consecutive conditionally reached observations.
// Rust still controls the original freeze/ice/snow/write sequence.
fn batched_freeze(mut op: impl FnMut(i32) -> i32) -> Option<bool> {
    if check(op(BEGIN_WARM))? || !check(op(FREEZE_CONTEXT))? {
        return Some(false);
    }
    match op(FREEZE_MATERIAL) {
        0 | 1 => Some(false),
        2 => Some(true),
        _ => None,
    }
}

fn batched_snow(mut op: impl FnMut(i32) -> i32) -> Option<bool> {
    if !check(op(SNOW_CLIMATE))? || !check(op(SNOW_CONTEXT))? {
        return Some(false);
    }
    match op(SNOW_MATERIAL) {
        0 => Some(false),
        1 | 2 => check(op(SNOW_SURVIVES)),
        _ => None,
    }
}

fn place(
    x0: i32, z0: i32, predicates: bool,
    op: impl FnMut(i32, i32, i32) -> i32,
) -> Option<()> {
    place_mode::<false, false>(x0, z0, predicates, false, op)
}

#[inline(always)]
fn place_mode<const DELEGATED_COMBO: bool, const BATCH_SUPPORT: bool>(
    x0: i32, z0: i32, predicates: bool, batched: bool,
    mut op: impl FnMut(i32, i32, i32) -> i32,
) -> Option<()> {
    for dx in 0..16 {
        for dz in 0..16 {
            let x = x0.wrapping_add(dx);
            let z = z0.wrapping_add(dz);
            let mut c = |code| op(code, x, z);
            let snow = if DELEGATED_COMBO {
                match c(DELEGATED_FREEZE_OR_SNOW) {
                    0 => false,
                    1 => true,
                    2 => {
                        check(c(ICE))?;
                        check(c(SHOULD_SNOW))?
                    }
                    _ => return None,
                }
            } else {
                let freeze = if batched {
                    batched_freeze(&mut c)?
                } else if predicates {
                    stock_freeze(&mut c)?
                } else {
                    check(c(BEGIN_FREEZE))?
                };
                if freeze {
                    check(c(ICE))?;
                }
                // Ice can change whether the snow survives; never query it early.
                if batched {
                    batched_snow(&mut c)?
                } else if predicates {
                    stock_snow(&mut c)?
                } else {
                    check(c(SHOULD_SNOW))?
                }
            };
            if snow {
                let mark_support = if BATCH_SUPPORT {
                    check(c(SNOW_AND_SUPPORT))?
                } else {
                    check(c(SNOW))?;
                    // Reads remain after the write attempt, including rejection.
                    check(c(READ_SUPPORT))?
                };
                if mark_support {
                    check(c(MARK_SNOWY))?;
                }
            }
        }
    }
    Some(())
}

/// Return 1 for vanilla success, 0 on a terminal callback error, -1 if
/// the callback is missing. Result 0 from a write is not an abort.
#[unsafe(no_mangle)]
pub extern "C" fn wg_snow_and_freeze_v1(x: i32, z: i32, column: Option<ColumnOp>) -> i32 {
    let Some(column) = column else { return -1 };
    i32::from(place(x, z, false, |op, x, z| column(op, x, z)).is_some())
}

/// Same column pass as v1, with the original freeze/snow short-circuits in Rust.
#[unsafe(no_mangle)]
pub extern "C" fn wg_snow_and_freeze_v2(x: i32, z: i32, column: Option<ColumnOp>) -> i32 {
    let Some(column) = column else { return -1 };
    i32::from(place(x, z, true, |op, x, z| column(op, x, z)).is_some())
}

/// Same live traversal and JVM callback signature, with the v3 batched condition codes.
#[unsafe(no_mangle)]
pub extern "C" fn wg_snow_and_freeze_v3(x: i32, z: i32, column: Option<ColumnOp>) -> i32 {
    let Some(column) = column else { return -1 };
    i32::from(place_mode::<false, false>(x, z, true, true, |op, x, z| column(op, x, z)).is_some())
}

/// Calls the original delegated JVM predicates and only joins them on the
/// branch with no intervening ice write. Used instead of v1, never v2 or v3.
#[unsafe(no_mangle)]
pub extern "C" fn wg_snow_and_freeze_v4(x: i32, z: i32, column: Option<ColumnOp>) -> i32 {
    let Some(column) = column else { return -1 };
    i32::from(place_mode::<true, false>(x, z, false, false, |op, x, z| column(op, x, z)).is_some())
}

/// Retains the v4 delegated predicates and joins the already selected snow
/// write attempt with its immediately following live support observation.
#[unsafe(no_mangle)]
pub extern "C" fn wg_snow_and_freeze_v5(x: i32, z: i32, column: Option<ColumnOp>) -> i32 {
    let Some(column) = column else { return -1 };
    i32::from(place_mode::<true, true>(x, z, false, false, |op, x, z| column(op, x, z)).is_some())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn bundled_snow_support_keeps_mark_in_rust_and_aborts_without_retry() {
        for (result, marks) in [(0, false), (1, true), (i32::MIN, false)] {
            let mut first = Vec::new();
            assert_eq!(place_mode::<true, true>(0, 0, false, false, |op, x, z| {
                if x != 0 || z != 0 { return i32::MIN; }
                first.push(op);
                match op {
                    DELEGATED_FREEZE_OR_SNOW => 1,
                    SNOW_AND_SUPPORT => result,
                    MARK_SNOWY => 0,
                    _ => unreachable!(),
                }
            }), None);
            let mut expected = vec![DELEGATED_FREEZE_OR_SNOW, SNOW_AND_SUPPORT];
            if marks { expected.push(MARK_SNOWY); }
            assert_eq!(first, expected);
        }
    }

    #[test]
    fn delegated_combo_keeps_ice_before_snow_and_never_replays_errors() {
        for (start, ice, expected) in [
            (0, 0, vec![DELEGATED_FREEZE_OR_SNOW]),
            (1, 0, vec![DELEGATED_FREEZE_OR_SNOW, SNOW, READ_SUPPORT]),
            (2, 0, vec![DELEGATED_FREEZE_OR_SNOW, ICE, SHOULD_SNOW, SNOW, READ_SUPPORT]),
            (2, i32::MIN, vec![DELEGATED_FREEZE_OR_SNOW, ICE]),
            (i32::MIN, 0, vec![DELEGATED_FREEZE_OR_SNOW]),
        ] {
            let mut first = Vec::new();
            let result = place_mode::<true, false>(0, 0, false, false, |op, x, z| {
                if x != 0 || z != 0 { return i32::MIN; }
                first.push(op);
                match op {
                    DELEGATED_FREEZE_OR_SNOW => start,
                    ICE => ice,
                    SHOULD_SNOW => 1,
                    SNOW | READ_SUPPORT => 0,
                    _ => unreachable!(),
                }
            });
            assert_eq!(result, None);
            assert_eq!(first, expected);
        }
        assert_eq!(wg_snow_and_freeze_v4(0, 0, None), -1);
    }

    #[test]
    fn x_major_wrapping_and_branch_order_after_rejected_writes() {
        let mut log = Vec::new();
        let x = i32::MAX;
        assert_eq!(
            place(x, -1, false, |op, a, b| {
                log.push((op, a, b));
                match op {
                    BEGIN_FREEZE | SHOULD_SNOW | READ_SUPPORT => i32::from(a == x && b == -1),
                    _ => 0, // Rejected writes still continue as in the original.
                }
            }),
            Some(())
        );
        assert_eq!(log.len(), 16 * 16 * 2 + 4);
        assert_eq!(
            log[0..7],
            [
                (0, x, -1),
                (1, x, -1),
                (2, x, -1),
                (3, x, -1),
                (4, x, -1),
                (5, x, -1),
                (0, x, 0)
            ]
        );
        assert_eq!(log[36], (0, i32::MIN, -1));
    }

    #[test]
    fn callback_failure_never_replays_successful_writes() {
        assert_eq!(wg_snow_and_freeze_v1(0, 0, None), -1);
        let mut trace = Vec::new();
        assert_eq!(
            place(-1, 1, false, |op, _, _| {
                trace.push(op);
                if op == SHOULD_SNOW { -1 } else { 1 }
            }),
            None
        );
        assert_eq!(trace, [BEGIN_FREEZE, ICE, SHOULD_SNOW]);
    }

    #[test]
    fn freeze_and_snow_leave_later_live_queries_untouched_on_rejection() {
        let mut seen = Vec::new();
        assert_eq!(
            stock_freeze(|op| {
                seen.push(op);
                1
            }),
            Some(false)
        );
        assert_eq!(seen, [BEGIN_WARM]);
        seen.clear();
        assert_eq!(
            stock_freeze(|op| {
                seen.push(op);
                match op {
                    BEGIN_WARM => 0,
                    FREEZE_BOUNDS => 1,
                    FREEZE_LIGHT => 10,
                    _ => unreachable!(),
                }
            }),
            Some(false)
        );
        assert_eq!(seen, [BEGIN_WARM, FREEZE_BOUNDS, FREEZE_LIGHT]);
        for (material, expected) in [(0, false), (1, false), (2, true)] {
            seen.clear();
            assert_eq!(
                stock_freeze(|op| {
                    seen.push(op);
                    match op {
                        BEGIN_WARM => 0,
                        FREEZE_BOUNDS => 1,
                        FREEZE_LIGHT => 9,
                        FREEZE_MATERIAL => material,
                        _ => unreachable!(),
                    }
                }),
                Some(expected)
            );
            assert_eq!(
                seen,
                [BEGIN_WARM, FREEZE_BOUNDS, FREEZE_LIGHT, FREEZE_MATERIAL]
            );
        }
        seen.clear();
        assert_eq!(
            stock_snow(|op| {
                seen.push(op);
                0
            }),
            Some(false)
        );
        assert_eq!(seen, [SNOW_PRECIPITATION]);
        for (material, expected) in [(0, false), (1, true), (2, true)] {
            seen.clear();
            assert_eq!(
                stock_snow(|op| {
                    seen.push(op);
                    match op {
                        SNOW_LIGHT => 9,
                        SNOW_MATERIAL => material,
                        _ => 1,
                    }
                }),
                Some(expected)
            );
            assert_eq!(
                seen[..5],
                [
                    SNOW_PRECIPITATION,
                    SNOW_COLD,
                    SNOW_BOUNDS,
                    SNOW_LIGHT,
                    SNOW_MATERIAL
                ]
            );
            assert_eq!(seen.get(5).copied(), expected.then_some(SNOW_SURVIVES));
        }
        assert_eq!(dark(i32::MIN), None);
    }

    #[test]
    fn batch_keeps_ice_write_before_snow_and_original_short_circuits() {
        let mut reached = Vec::new();
        assert_eq!(place_mode::<false, false>(-7, 3, true, true, |op, x, z| {
            if (x, z) != (-7, 3) {
                return match op {
                    BEGIN_WARM => 1,
                    SNOW_CLIMATE => 0,
                    _ => unreachable!("warm non-snow column issued an extra read"),
                };
            }
            reached.push(op);
            match op {
                BEGIN_WARM | ICE | SNOW => 0,
                FREEZE_MATERIAL => 2,
                FREEZE_CONTEXT | SNOW_CLIMATE | SNOW_CONTEXT | SNOW_MATERIAL |
                SNOW_SURVIVES | READ_SUPPORT | MARK_SNOWY => 1,
                _ => unreachable!(),
            }
        }), Some(()));
        assert_eq!(reached, [BEGIN_WARM, FREEZE_CONTEXT, FREEZE_MATERIAL, ICE, SNOW_CLIMATE,
            SNOW_CONTEXT, SNOW_MATERIAL, SNOW_SURVIVES, SNOW, READ_SUPPORT, MARK_SNOWY]);
        assert_eq!(batched_snow(|op| {
            assert_eq!(op, SNOW_CLIMATE);
            i32::MIN
        }), None);
        assert_eq!(wg_snow_and_freeze_v3(0, 0, None), -1);
    }

}
