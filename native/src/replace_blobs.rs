//! Stock 26.3 netherrack replacement blobs: live descent followed by the
//! original Manhattan shells, with ordered live target reads and writes.

const MIN_Y: i32 = 0;
const MAX_Y: i32 = 1;
const DESCEND_TARGET: i32 = 2;
const RADIUS: i32 = 3;
const CELL_TARGET: i32 = 4;
const WRITE: i32 = 5;
const MAX_RADIUS: i32 = 12;
type Dispatch = extern "C" fn(op: i32, x: i32, y: i32, z: i32) -> i64;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
struct Pos(i32, i32, i32);

fn test(result: i64) -> Option<bool> {
    match result {
        0 => Some(false),
        1 => Some(true),
        _ => None,
    }
}

fn radius(result: i64) -> Option<i32> {
    let radius = i32::try_from(result).ok()?;
    (0..=MAX_RADIUS).contains(&radius).then_some(radius)
}

fn place(mut p: Pos, mut access: impl FnMut(i32, Pos) -> i64) -> Option<bool> {
    let bottom = i32::try_from(access(MIN_Y, p)).ok()?.wrapping_add(1);
    let top = i32::try_from(access(MAX_Y, p)).ok()?;
    p.1 = if p.1 < bottom { bottom } else { p.1.min(top) };
    loop {
        let stop = i32::try_from(access(MIN_Y, p)).ok()?.wrapping_add(1);
        if p.1 <= stop {
            return Some(false);
        }
        if test(access(DESCEND_TARGET, p))? {
            break;
        }
        p.1 = p.1.wrapping_sub(1);
    }

    // These are fresh samples, in X/Y/Z order, only after finding the anchor.
    let rx = radius(access(RADIUS, p))?;
    let ry = radius(access(RADIUS, p))?;
    let rz = radius(access(RADIUS, p))?;
    let mut placed = false;
    let mut visit = |q: Pos| -> Option<()> {
        if test(access(CELL_TARGET, q))? {
            test(access(WRITE, q))?;
            placed = true; // the original ignores the result of its write
        }
        Some(())
    };

    // Java's Manhattan iterator stops at the first shell beyond max(rx,ry,rz).
    // Within a shell it sorts by X, then Y, and visits +Z before mirrored -Z.
    for depth in 0..=rx.max(ry).max(rz) {
        let mx = depth.min(rx);
        for x in -mx..=mx {
            let remain = depth - x.abs();
            let my = remain.min(ry);
            for y in -my..=my {
                let z = remain - y.abs();
                if z > rz {
                    continue;
                }
                let px = p.0 + x;
                let py = p.1.wrapping_add(y);
                visit(Pos(px, py, p.2 + z))?;
                if z != 0 {
                    visit(Pos(px, py, p.2 - z))?;
                }
            }
        }
    }

    Some(placed)
}

fn supported(p: Pos) -> bool {
    let horizontal = (i32::MIN + MAX_RADIUS)..=(i32::MAX - MAX_RADIUS);
    horizontal.contains(&p.0) && horizontal.contains(&p.2)
}

/// 0/1 matches vanilla, -1 declines before its first read, -2 is terminal.
#[unsafe(no_mangle)]
pub extern "C" fn wg_replace_blobs_v1(x: i32, y: i32, z: i32, dispatch: Option<Dispatch>) -> i32 {
    let origin = Pos(x, y, z);
    let Some(dispatch) = dispatch.filter(|_| supported(origin)) else {
        return -1;
    };
    place(origin, |op, p| dispatch(op, p.0, p.1, p.2)).map_or(-2, i32::from)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn finds_anchor_before_sampling_radii_and_rechecks_it_live() {
        let mut events = Vec::new();
        let p = Pos(-17, 67, -33);
        assert_eq!(
            place(p, |op, q| {
                events.push((op, q.1));
                match op {
                    MIN_Y => 0,
                    MAX_Y => 63,
                    DESCEND_TARGET => i64::from(q.1 == 61),
                    RADIUS | CELL_TARGET => 0,
                    _ => panic!("did not recheck the anchor"),
                }
            }),
            Some(false)
        );
        assert_eq!(
            events,
            [
                (MIN_Y, 67),
                (MAX_Y, 67),
                (MIN_Y, 63),
                (DESCEND_TARGET, 63),
                (MIN_Y, 62),
                (DESCEND_TARGET, 62),
                (MIN_Y, 61),
                (DESCEND_TARGET, 61),
                (RADIUS, 61),
                (RADIUS, 61),
                (RADIUS, 61),
                (CELL_TARGET, 61),
            ]
        );
    }

    #[test]
    fn orders_ties_by_x_then_y_then_positive_before_negative_z() {
        let mut sampled = [2, 1, 1].into_iter();
        let mut positions = Vec::new();
        assert_eq!(
            place(Pos(0, 8, 0), |op, p| match op {
                MIN_Y => 0,
                MAX_Y => 63,
                DESCEND_TARGET => 1,
                RADIUS => sampled.next().unwrap(),
                CELL_TARGET => {
                    positions.push(p);
                    1
                }
                WRITE => 0,
                _ => unreachable!(),
            }),
            Some(true)
        );
        assert_eq!(positions.len(), 21);
        assert_eq!(
            positions[..7],
            [
                Pos(0, 8, 0),
                Pos(-1, 8, 0),
                Pos(0, 7, 0),
                Pos(0, 8, 1),
                Pos(0, 8, -1),
                Pos(0, 9, 0),
                Pos(1, 8, 0)
            ]
        );
        assert_eq!(
            positions[7..12],
            [
                Pos(-2, 8, 0),
                Pos(-1, 7, 0),
                Pos(-1, 8, 1),
                Pos(-1, 8, -1),
                Pos(-1, 9, 0)
            ]
        );
    }

    #[test]
    fn last_radius_failure_never_reads_or_writes_the_shape() {
        let mut draws = 0;
        assert_eq!(
            place(Pos(1, 91, 1), |op, _| match op {
                MIN_Y => 0,
                MAX_Y => 127,
                DESCEND_TARGET => 1,
                RADIUS => {
                    draws += 1;
                    if draws == 3 { i64::MIN } else { 3 }
                }
                _ => panic!("continued after a terminal radius error"),
            }),
            None
        );
        assert_eq!(draws, 3);
        assert_eq!(wg_replace_blobs_v1(0, 0, 0, None), -1);
    }
}
