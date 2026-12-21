//! Stock 26.3 fluid-spring decisions. World reads, the block update and fluid
//! scheduling use the live Java region, each exactly where vanilla calls them.

const VALID: i32 = 0;
const AIR_OR_VALID: i32 = 1;
const EMPTY: i32 = 2;
const WRITE: i32 = 3;
const TICK: i32 = 4;
const NEIGHBOR_TAPE: i32 = 5;

const ORIGIN: i32 = 0;
const ABOVE: i32 = 1;
const BELOW: i32 = 2;
const SIDES_AND_BELOW: [i32; 5] = [3, 4, 5, 6, BELOW]; // west, east, north, south, below

type Dispatch = extern "C" fn(op: i32, pos: i32) -> i32;

fn test(value: i32) -> Option<bool> {
    match value {
        0 => Some(false),
        1 => Some(true),
        _ => None,
    }
}

fn place(
    requires_below: bool,
    expected_rock: i32,
    expected_holes: i32,
    mut access: impl FnMut(i32, i32) -> i32,
) -> Option<bool> {
    if !test(access(VALID, ABOVE))?
        || (requires_below && !test(access(VALID, BELOW))?)
        || !test(access(AIR_OR_VALID, ORIGIN))?
    {
        return Some(false);
    }

    finish(expected_rock, expected_holes, access)
}

fn finish(
    expected_rock: i32,
    expected_holes: i32,
    mut access: impl FnMut(i32, i32) -> i32,
) -> Option<bool> {
    let mut rock = 0;
    for pos in SIDES_AND_BELOW {
        rock += i32::from(test(access(VALID, pos))?);
    }
    // Do not derive holes from the first pass or prune it when the rock count
    // already fails. Vanilla makes these separate and freshly ordered reads.
    let mut holes = 0;
    for pos in SIDES_AND_BELOW {
        holes += i32::from(test(access(EMPTY, pos))?);
    }
    if rock != expected_rock || holes != expected_holes {
        return Some(false);
    }
    write_and_tick(access)
}

fn write_and_tick(mut access: impl FnMut(i32, i32) -> i32) -> Option<bool> {
    // Vanilla ignores setBlock's false return and still schedules the fluid.
    test(access(WRITE, ORIGIN))?;
    test(access(TICK, ORIGIN))?;
    Some(true)
}

/// 0/1 returns the stock result; -1 is unbound; -2 stops after Java failure.
#[unsafe(no_mangle)]
pub extern "C" fn wg_spring_feature_v1(
    requires_below: i32,
    expected_rock: i32,
    expected_holes: i32,
    dispatch: Option<Dispatch>,
) -> i32 {
    let Some(dispatch) = dispatch else { return -1 };
    place(
        requires_below != 0,
        expected_rock,
        expected_holes,
        |op, pos| dispatch(op, pos),
    )
    .map_or(-2, i32::from)
}

/// As v1, after the caller has performed the ordered three-question prefix.
#[unsafe(no_mangle)]
pub extern "C" fn wg_spring_feature_v2(
    expected_rock: i32,
    expected_holes: i32,
    dispatch: Option<Dispatch>,
) -> i32 {
    let Some(dispatch) = dispatch else { return -1 };
    finish(expected_rock, expected_holes, |op, pos| dispatch(op, pos)).map_or(-2, i32::from)
}

/// Like v2, but the adapter returns the two separate, ordered observation passes as bits.
#[unsafe(no_mangle)]
pub extern "C" fn wg_spring_feature_v3(
    expected_rock: i32,
    expected_holes: i32,
    dispatch: Option<Dispatch>,
) -> i32 {
    let Some(dispatch) = dispatch else { return -1 };
    finish_tape(dispatch(NEIGHBOR_TAPE, ORIGIN), expected_rock, expected_holes, dispatch)
}

fn finish_tape(bits: i32, expected_rock: i32, expected_holes: i32, dispatch: Dispatch) -> i32 {
    if !(0..(1 << 10)).contains(&bits) { return -2; }
    let rock = (bits & 31).count_ones() as i32;
    let holes = (bits >> 5).count_ones() as i32;
    if rock != expected_rock || holes != expected_holes { return 0; }
    write_and_tick(|op, pos| dispatch(op, pos)).map_or(-2, i32::from)
}

/// Receive the exact observations already read by Java on the original path.
/// Rust still validates the tape and owns the success/side-effect sequence.
#[unsafe(no_mangle)]
pub extern "C" fn wg_spring_feature_v4(
    expected_rock: i32, expected_holes: i32, bits: i32, dispatch: Option<Dispatch>,
) -> i32 {
    let Some(dispatch) = dispatch else { return -1 };
    finish_tape(bits, expected_rock, expected_holes, dispatch)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn packed_neighbor_tape_keeps_counts_and_stops_before_writes_on_error() {
        extern "C" fn gets_four_rocks_one_hole(op: i32, pos: i32) -> i32 {
            assert_eq!(pos, ORIGIN);
            match op {
                NEIGHBOR_TAPE => 0b00010_11110,
                WRITE => 0, // still ticks on denied writes
                TICK => 1,
                _ => panic!("went back to scalar probes"),
            }
        }
        extern "C" fn fails(op: i32, _: i32) -> i32 {
            assert_eq!(op, NEIGHBOR_TAPE);
            i32::MIN
        }
        assert_eq!(wg_spring_feature_v3(4, 1, Some(gets_four_rocks_one_hole)), 1);
        assert_eq!(wg_spring_feature_v3(4, 0, Some(gets_four_rocks_one_hole)), 0);
        assert_eq!(wg_spring_feature_v3(4, 1, Some(fails)), -2);
        assert_eq!(wg_spring_feature_v3(4, 1, None), -1);
    }

    #[test]
    fn supplied_tape_is_revalidated_and_stops_before_any_extra_effect() {
        extern "C" fn denied_then_tick(op: i32, pos: i32) -> i32 {
            assert_eq!(pos, ORIGIN);
            match op { WRITE => 0, TICK => 1, _ => panic!("replayed observations") }
        }
        extern "C" fn failing_write(op: i32, _: i32) -> i32 {
            assert_eq!(op, WRITE);
            i32::MIN
        }
        extern "C" fn forbidden(_: i32, _: i32) -> i32 { panic!("unexpected callback") }
        let bits = 0b00100_11011;
        assert_eq!(wg_spring_feature_v4(4, 1, bits, Some(denied_then_tick)), 1);
        assert_eq!(wg_spring_feature_v4(4, 1, bits, Some(failing_write)), -2);
        assert_eq!(wg_spring_feature_v4(4, 2, bits, Some(forbidden)), 0);
        assert_eq!(wg_spring_feature_v4(4, 1, -1, Some(forbidden)), -2);
        assert_eq!(wg_spring_feature_v4(4, 1, 1024, Some(forbidden)), -2);
        assert_eq!(wg_spring_feature_v4(4, 1, bits, None), -1);
    }

    #[test]
    fn prechecked_entry_never_replays_the_original_prefix() {
        let mut ops = Vec::new();
        assert_eq!(finish(5, 0, |op, pos| {
            ops.push((op, pos));
            match op {
                VALID | WRITE | TICK => 1,
                EMPTY => 0,
                _ => unreachable!("the caller already performed the prefix"),
            }
        }), Some(true));
        assert_eq!(ops.len(), 12);
        assert_eq!(ops[0], (VALID, SIDES_AND_BELOW[0]));
        assert_eq!(ops[10..], [(WRITE, ORIGIN), (TICK, ORIGIN)]);
        assert_eq!(wg_spring_feature_v2(0, 5, None), -1);
    }

    #[test]
    fn scans_separately_in_stock_order_even_when_rock_count_fails() {
        let mut events = Vec::new();
        assert_eq!(
            place(false, 1, 5, |op, pos| {
                events.push((op, pos));
                match (op, pos) {
                    (VALID, ABOVE) | (AIR_OR_VALID, ORIGIN) | (EMPTY, _) => 1,
                    (VALID, _) => 0,
                    _ => panic!("unexpected side effect"),
                }
            }),
            Some(false)
        );
        assert_eq!(
            events,
            [
                (VALID, ABOVE),
                (AIR_OR_VALID, ORIGIN),
                (VALID, 3),
                (VALID, 4),
                (VALID, 5),
                (VALID, 6),
                (VALID, BELOW),
                (EMPTY, 3),
                (EMPTY, 4),
                (EMPTY, 5),
                (EMPTY, 6),
                (EMPTY, BELOW),
            ]
        );
    }

    #[test]
    fn schedules_after_a_rejected_write_but_not_after_a_throwing_write() {
        for (write_result, expected, tick) in [(0, Some(true), true), (i32::MIN, None, false)] {
            let mut actions = Vec::new();
            assert_eq!(
                place(true, 4, 1, |op, pos| match op {
                    VALID => i32::from(pos != 4),
                    AIR_OR_VALID => 1,
                    EMPTY => i32::from(pos == 4),
                    WRITE | TICK => {
                        actions.push((op, pos));
                        if op == WRITE { write_result } else { 1 }
                    }
                    _ => unreachable!(),
                }),
                expected
            );
            assert_eq!(
                actions,
                if tick {
                    vec![(WRITE, ORIGIN), (TICK, ORIGIN)]
                } else {
                    vec![(WRITE, ORIGIN)]
                }
            );
        }
    }

    #[test]
    fn short_circuits_failed_required_bottom_and_propagates_tick_failure() {
        let mut events = Vec::new();
        assert_eq!(
            place(true, 4, 1, |op, pos| {
                events.push((op, pos));
                i32::from(pos == ABOVE)
            }),
            Some(false)
        );
        assert_eq!(events, [(VALID, ABOVE), (VALID, BELOW)]);
        assert_eq!(
            place(false, 5, 0, |op, _| match op {
                VALID | AIR_OR_VALID | WRITE => 1,
                EMPTY => 0,
                TICK => i32::MIN,
                _ => unreachable!(),
            }),
            None
        );
        assert_eq!(wg_spring_feature_v1(0, 5, 0, None), -1);
    }
}
