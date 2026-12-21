//! Stock 26.3 BlueIceFeature. Keep the RNG and region live: each accepted
//! attempt can change which neighbors qualify for the following attempts.

const SEA_LEVEL: i32 = 0;
const IS_WATER: i32 = 1;
const IS_PACKED_ICE: i32 = 2;
const NEXT_INT: i32 = 3;
const REPLACEABLE: i32 = 4;
const IS_BLUE_ICE: i32 = 5;
const WRITE: i32 = 6;
const DRAW_Y: i32 = 7;
const DRAW_XZ: i32 = 8;
const ANCHOR: i32 = 9;
const PROPAGATE: i32 = 10;
const DRAW_ATTEMPT: i32 = 11;
const FAILED: i32 = i32::MIN;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
struct Pos(i32, i32, i32);

impl Pos {
    fn offset(self, dx: i32, dy: i32, dz: i32) -> Self {
        Self(
            self.0.wrapping_add(dx),
            self.1.wrapping_add(dy),
            self.2.wrapping_add(dz),
        )
    }
    fn neighbor(self, Pos(x, y, z): Self) -> Self {
        self.offset(x, y, z)
    }
}

// Original Direction.values() order, not a distance or index sort.
const DIRECTIONS: [Pos; 6] = [
    Pos(0, -1, 0),
    Pos(0, 1, 0),
    Pos(0, 0, -1),
    Pos(0, 0, 1),
    Pos(-1, 0, 0),
    Pos(1, 0, 0),
];
type Dispatch = extern "C" fn(op: i32, x: i32, y: i32, z: i32) -> i32;

fn test(value: i32) -> Option<bool> {
    match value {
        0 => Some(false),
        1 => Some(true),
        _ => None,
    }
}

fn draw(op: &mut impl FnMut(i32, Pos) -> i32, bound: i32) -> Option<i32> {
    let value = op(NEXT_INT, Pos(bound, 0, 0));
    (0..bound).contains(&value).then_some(value)
}

fn anchor(p: Pos, op: &mut impl FnMut(i32, Pos) -> i32) -> Option<bool> {
    let sea = op(SEA_LEVEL, p);
    if sea == FAILED {
        return None;
    }
    if p.1 > sea.wrapping_sub(1) {
        return Some(false);
    }
    if !test(op(IS_WATER, p))? && !test(op(IS_WATER, p.neighbor(DIRECTIONS[0])))? {
        return Some(false);
    }
    let mut packed = false;
    for dir in &DIRECTIONS[1..] {
        // The anchor expressly ignores DOWN.
        if test(op(IS_PACKED_ICE, p.neighbor(*dir)))? {
            packed = true;
            break;
        }
    }
    Some(packed)
}

fn place(p: Pos, op: impl FnMut(i32, Pos) -> i32) -> Option<bool> {
    place_draws(p, false, op)
}

fn place_draws(p: Pos, batched: bool, op: impl FnMut(i32, Pos) -> i32) -> Option<bool> {
    place_impl(p, batched, false, false, false, op)
}

// Java signed integer division, including odd negative offsets, truncates towards zero.
fn width(dy: i32) -> i32 {
    if dy < 2 { 3 + dy / 2 } else { 3 }
}

fn unpack_xz(packed: i32, width: i32) -> Option<(i32, i32)> {
    if !(0..25).contains(&packed) { return None; }
    let (dx, dz) = (packed / 5 - 2, packed % 5 - 2);
    (dx.abs() < width && dz.abs() < width).then_some((dx, dz))
}

fn unpack_attempt(packed: i32) -> Option<(i32, i32, i32)> {
    if !(0..250).contains(&packed) { return None; }
    let dy = packed / 25 - 5;
    let (dx, dz) = unpack_xz(packed % 25, width(dy))?;
    Some((dx, dy, dz))
}

fn place_impl(p: Pos, batched: bool, anchored: bool, propagated: bool, whole_attempt: bool, mut op: impl FnMut(i32, Pos) -> i32) -> Option<bool> {
    if anchored {
        if !test(op(ANCHOR, p))? {
            return Some(false);
        }
    } else if !anchor(p, &mut op)? {
        return Some(false);
    }

    test(op(WRITE, p))?;
    for _ in 0..200 {
        let (dx, dy, dz) = if whole_attempt {
            unpack_attempt(op(DRAW_ATTEMPT, Pos(0, 0, 0)))?
        } else {
            let dy = if batched {
                let dy = op(DRAW_Y, Pos(0, 0, 0));
                if !(-5..=4).contains(&dy) { return None; }
                dy
            } else {
                draw(&mut op, 5)? - draw(&mut op, 6)?
            };
            let width = width(dy);
            if width < 1 {
                continue;
            }
            let (dx, dz) = if batched {
                unpack_xz(op(DRAW_XZ, Pos(width, 0, 0)), width)?
            } else {
                (draw(&mut op, width)? - draw(&mut op, width)?, draw(&mut op, width)? - draw(&mut op, width)?)
            };
            (dx, dy, dz)
        };
        let target = p.offset(dx, dy, dz);
        if propagated {
            if test(op(PROPAGATE, target))? {
                test(op(WRITE, target))?;
            }
            continue;
        }
        if !test(op(REPLACEABLE, target))? {
            continue;
        }
        for dir in DIRECTIONS {
            // Unlike the anchor, propagation checks DOWN first.
            if test(op(IS_BLUE_ICE, target.neighbor(dir)))? {
                test(op(WRITE, target))?;
                break;
            }
        }
    }
    Some(true)
}

/// Return the vanilla boolean, -1 for an absent callback, or -2 after a Java failure.
/// Rejected writes return zero from the callback and must not terminate generation.
#[unsafe(no_mangle)]
pub extern "C" fn wg_blue_ice_v1(x: i32, y: i32, z: i32, dispatch: Option<Dispatch>) -> i32 {
    let Some(dispatch) = dispatch else { return -1 };
    match place(Pos(x, y, z), |op, p| dispatch(op, p.0, p.1, p.2)) {
        Some(value) => i32::from(value),
        None => -2,
    }
}

/// Same ordering as v1; only adjacent RNG callbacks are grouped.
#[unsafe(no_mangle)]
pub extern "C" fn wg_blue_ice_v2(x: i32, y: i32, z: i32, dispatch: Option<Dispatch>) -> i32 {
    let Some(dispatch) = dispatch else { return -1 };
    place_draws(Pos(x, y, z), true, |op, p| dispatch(op, p.0, p.1, p.2)).map_or(-2, i32::from)
}

/// The original initial predicate is one callback. Its decision precedes all
/// writes and draws. The separate batching flag retains the v1 draw option.
#[unsafe(no_mangle)]
pub extern "C" fn wg_blue_ice_v3(
    x: i32, y: i32, z: i32, batched: i32, dispatch: Option<Dispatch>,
) -> i32 {
    let Some(dispatch) = dispatch.filter(|_| (0..=1).contains(&batched)) else { return -1 };
    place_impl(Pos(x, y, z), batched == 1, true, false, false, |op, p| dispatch(op, p.0, p.1, p.2))
        .map_or(-2, i32::from)
}

/// Runs each reached propagation predicate as one synchronous live callback.
/// Draw and anchor batching remain independent for comparisons/fallbacks.
#[unsafe(no_mangle)]
pub extern "C" fn wg_blue_ice_v4(
    x: i32, y: i32, z: i32, flags: i32, dispatch: Option<Dispatch>,
) -> i32 {
    let Some(dispatch) = dispatch.filter(|_| (0..=3).contains(&flags)) else { return -1 };
    place_impl(Pos(x, y, z), flags & 1 != 0, flags & 2 != 0, true, false, |op, p| {
        dispatch(op, p.0, p.1, p.2)
    }).map_or(-2, i32::from)
}

/// One synchronous callback per reached original six-draw attempt.
#[unsafe(no_mangle)]
pub extern "C" fn wg_blue_ice_v5(
    x: i32, y: i32, z: i32, flags: i32, dispatch: Option<Dispatch>,
) -> i32 {
    let Some(dispatch) = dispatch.filter(|_| (0..=3).contains(&flags)) else { return -1 };
    place_impl(Pos(x, y, z), false, flags & 1 != 0, flags & 2 != 0, true, |op, p| {
        dispatch(op, p.0, p.1, p.2)
    }).map_or(-2, i32::from)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn packed_attempt_accepts_only_offsets_reachable_at_each_dy() {
        for dy in -5i32..=4 {
            for dx in -2i32..=2 {
                for dz in -2i32..=2 {
                    let width = match dy { -5 | -4 => 1, -3 | -2 => 2, _ => 3 };
                    let expected = (dx.abs() < width && dz.abs() < width).then_some((dx, dy, dz));
                    assert_eq!(unpack_attempt((dy + 5) * 25 + (dx + 2) * 5 + dz + 2), expected);
                }
            }
        }
        for invalid in [FAILED, -1, 250, i32::MAX] {
            assert_eq!(unpack_attempt(invalid), None);
        }
    }

    #[test]
    fn grouped_propagation_stops_on_first_error_after_live_draws_and_write() {
        let p = Pos(i32::MAX, 32, i32::MIN);
        let mut ops = Vec::new();
        assert_eq!(place_impl(p, true, true, true, false, |op, q| {
            ops.push((op, q));
            match op {
                ANCHOR | WRITE => 1,
                DRAW_Y => 0,
                DRAW_XZ => 17,
                PROPAGATE => FAILED,
                _ => unreachable!(),
            }
        }), None);
        assert_eq!(ops, [
            (ANCHOR, p), (WRITE, p), (DRAW_Y, Pos(0, 0, 0)), (DRAW_XZ, Pos(3, 0, 0)),
            (PROPAGATE, Pos(i32::MIN, 32, i32::MIN)),
        ]);
        assert_eq!(wg_blue_ice_v4(0, 0, 0, 0, None), -1);
    }

    #[test]
    fn grouped_anchor_rejection_and_failure_never_write_or_draw() {
        for (value, expected) in [(0, Some(false)), (FAILED, None), (2, None)] {
            let p = Pos(i32::MAX, 22, i32::MIN);
            let mut seen = Vec::new();
            assert_eq!(place_impl(p, true, true, false, false, |op, q| {
                seen.push((op, q));
                value
            }), expected);
            assert_eq!(seen, [(ANCHOR, p)]);
        }
    }

    #[test]
    fn batches_preserve_width_branch_and_world_order() {
        let p = Pos(-10, 20, 30);
        let run = |batched| {
            let mut world = Vec::new();
            let mut draws = 0;
            let mut calls = 0;
            let mut attempts = 0;
            assert_eq!(place_draws(p, batched, |op, pos| {
                calls += 1;
                match op {
                    NEXT_INT => {
                        let j = draws;
                        draws += 1;
                        if pos.0 == 5 { attempts += 1; 0 }
                        else if pos.0 == 6 && j > 0 {
                            if attempts % 2 == 1 { 5 } else { 0 }
                        } else { 0 }
                    }
                    DRAW_Y => {
                        draws += 2; attempts += 1;
                        if attempts % 2 == 1 { -5 } else { 0 }
                    }
                    DRAW_XZ => { assert_eq!(pos.0, if attempts % 2 == 1 { 1 } else { 3 }); draws += 4; 12 }
                    _ => {
                        world.push((op, pos));
                        match op {
                            SEA_LEVEL => 32,
                            IS_WATER | IS_PACKED_ICE | WRITE => 1,
                            REPLACEABLE => 0,
                            _ => unreachable!(),
                        }
                    }
                }
            }), Some(true));
            (world, draws, calls)
        };
        let (a, da, ca) = run(false);
        let (b, db, cb) = run(true);
        assert_eq!(a, b);
        assert_eq!(da, db);
        assert_eq!(ca - cb, 200 + 3 * 200);
    }

    #[test]
    fn anchor_skips_down_and_never_draws_when_packed_ice_is_absent() {
        let p = Pos(9, 62, -3);
        let mut seen = Vec::new();
        assert_eq!(
            place(p, |op, q| {
                seen.push((op, q));
                match op {
                    SEA_LEVEL => 63,
                    IS_WATER => 1,
                    IS_PACKED_ICE => 0,
                    _ => unreachable!(),
                }
            }),
            Some(false)
        );
        assert_eq!(&seen[..2], &[(SEA_LEVEL, p), (IS_WATER, p)]);
        assert_eq!(
            seen[2..],
            DIRECTIONS[1..]
                .iter()
                .map(|d| (IS_PACKED_ICE, p.neighbor(*d)))
                .collect::<Vec<_>>()
        );
    }

    #[test]
    fn rejected_anchor_keeps_live_draws_and_terminal_error_does_not_retry() {
        let p = Pos(4, 61, 10);
        let mut rng = Vec::new();
        let mut neighbors = Vec::new();
        let mut writes = Vec::new();
        assert_eq!(
            place(p, |op, q| match op {
                SEA_LEVEL => 63,
                IS_WATER | IS_PACKED_ICE | REPLACEABLE => 1,
                WRITE => {
                    writes.push(q);
                    if writes.len() == 1 { 0 } else { FAILED }
                }
                NEXT_INT => {
                    rng.push(q.0);
                    0
                }
                IS_BLUE_ICE => {
                    neighbors.push(q);
                    1
                }
                _ => unreachable!(),
            }),
            None
        );
        assert_eq!(rng, [5, 6, 3, 3, 3, 3]);
        assert_eq!(neighbors, [p.neighbor(DIRECTIONS[0])]);
        assert_eq!(writes, [p, p]);
        assert_eq!(wg_blue_ice_v1(0, 0, 0, None), -1);
    }

    #[test]
    fn exactly_200_attempts_and_no_spurious_neighbors_for_blocked_targets() {
        let mut draws = Vec::new();
        let mut candidate_reads = 0;
        let mut writes = 0;
        // Every dy is -3. Java's -3 / 2 produces exactly four horizontal draws with bound 2.
        assert_eq!(
            place(Pos(-1, 60, -1), |op, p| match op {
                SEA_LEVEL => 63,
                IS_WATER | IS_PACKED_ICE => 1,
                WRITE => {
                    writes += 1;
                    1
                }
                NEXT_INT => {
                    draws.push(p.0);
                    if p.0 == 6 { 3 } else { 0 }
                }
                REPLACEABLE => {
                    candidate_reads += 1;
                    0
                }
                _ => panic!("speculative neighbor query"),
            }),
            Some(true)
        );
        assert_eq!(draws.len(), 1200);
        assert!(draws.chunks_exact(6).all(|c| c == [5, 6, 2, 2, 2, 2]));
        assert_eq!((candidate_reads, writes), (200, 1));
    }
}
