//! Stock 26.3 underwater magma: search the live water column, then generate
//! each candidate in the original lazy stream order (draw, reads, write).

const SCAN_ORIGIN: i32 = 0;
const SCAN_WATER: i32 = 1;
const SCAN_BOUNDARY: i32 = 2;
const DRAW: i32 = 3;
const TARGET: i32 = 4;
const FACE_UP: i32 = 5;
const FACE_SOUTH: i32 = 6;
const FACE_WEST: i32 = 7;
const FACE_NORTH: i32 = 8;
const FACE_EAST: i32 = 9;
const WRITE: i32 = 10;
const INVALID_COLUMN: i32 = 11;
const TARGET_FACES: i32 = 12;

type Dispatch = extern "C" fn(op: i32, x: i32, y: i32, z: i32) -> i64;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
struct Pos(i32, i32, i32);

impl Pos {
    fn add(self, x: i32, y: i32, z: i32) -> Self {
        Self(self.0 + x, self.1 + y, self.2 + z)
    }
}

const FACES: [(i32, Pos); 5] = [
    (FACE_UP, Pos(0, -1, 0)),
    (FACE_SOUTH, Pos(0, 0, -1)), // the north neighbor's south face
    (FACE_WEST, Pos(1, 0, 0)),
    (FACE_NORTH, Pos(0, 0, 1)),
    (FACE_EAST, Pos(-1, 0, 0)),
];

fn test(result: i64) -> Option<bool> {
    match result {
        0 => Some(false),
        1 => Some(true),
        _ => None,
    }
}

fn boundary(
    origin: Pos,
    direction: i32,
    range: i32,
    access: &mut impl FnMut(i32, Pos) -> i64,
) -> Option<Option<i32>> {
    let mut p = origin;
    // Start at the origin again for each direction. The terminal boundary check
    // is a distinct live read, even if isWater just failed at the same position.
    for _ in 1..range {
        if !test(access(SCAN_WATER, p))? {
            break;
        }
        p.1 += direction;
    }
    Some(test(access(SCAN_BOUNDARY, p))?.then_some(p.1))
}

fn can_replace(p: Pos, access: &mut impl FnMut(i32, Pos) -> i64) -> Option<bool> {
    if !test(access(TARGET, p))? {
        return Some(false);
    }
    for (face, Pos(x, y, z)) in FACES {
        // Vanilla rejects an exposed face. The top is not checked.
        if test(access(face, p.add(x, y, z)))? {
            return Some(false);
        }
    }
    Some(true)
}

fn place(
    origin: Pos,
    range: i32,
    radius: i32,
    probability: f32,
    mut access: impl FnMut(i32, Pos) -> i64,
) -> Option<bool> {
    if !test(access(SCAN_ORIGIN, origin))? {
        return Some(false);
    }
    place_after_origin(origin, range, radius, probability, access)
}

fn place_after_origin(
    origin: Pos, range: i32, radius: i32, probability: f32,
    access: impl FnMut(i32, Pos) -> i64,
) -> Option<bool> {
    place_after_origin_impl::<false>(origin, range, radius, probability, access)
}

fn place_after_origin_impl<const BATCH_FACES: bool>(
    origin: Pos, range: i32, radius: i32, probability: f32,
    mut access: impl FnMut(i32, Pos) -> i64,
) -> Option<bool> {
    let ceiling = boundary(origin, 1, range, &mut access)?;
    let Some(floor) = boundary(origin, -1, range, &mut access)? else {
        return Some(false);
    };
    if let Some(ceiling) = ceiling
        && ceiling <= floor
    {
        // A changed world can turn the initially watery origin into both
        // boundaries. Use the original Column.Range exception in that case.
        access(INVALID_COLUMN, Pos(floor, ceiling, 0));
        return None;
    }

    let mut placed = false;
    let center = Pos(origin.0, floor, origin.2);
    for z in -radius..=radius {
        for y in -radius..=radius {
            for x in -radius..=radius {
                let p = center.add(x, y, z);
                let bits = u32::try_from(access(DRAW, p)).ok()?;
                if f32::from_bits(bits) < probability {
                    let accepted = if BATCH_FACES {
                        test(access(TARGET_FACES, p))?
                    } else {
                        can_replace(p, &mut access)?
                    };
                    if accepted {
                        // Vanilla counts a qualifying position even if the write is denied.
                        test(access(WRITE, p))?;
                        placed = true;
                    }
                }
            }
        }
    }
    Some(placed)
}

fn supported(origin: Pos, range: i32, radius: i32, probability: f32) -> bool {
    if !(0..=512).contains(&range)
        || !(0..=64).contains(&radius)
        || !(0.0..=1.0).contains(&probability)
    {
        return false;
    }
    let hor = radius + 1;
    let vert = range + radius + 1;
    (i32::MIN + hor..=i32::MAX - hor).contains(&origin.0)
        && (i32::MIN + vert..=i32::MAX - vert).contains(&origin.1)
        && (i32::MIN + hor..=i32::MAX - hor).contains(&origin.2)
}

/// 0/1 matches vanilla, -1 declines before world access, -2 is a terminal error.
#[unsafe(no_mangle)]
pub extern "C" fn wg_underwater_magma_v1(
    x: i32,
    y: i32,
    z: i32,
    range: i32,
    radius: i32,
    probability: f32,
    dispatch: Option<Dispatch>,
) -> i32 {
    let origin = Pos(x, y, z);
    let Some(dispatch) = dispatch.filter(|_| supported(origin, range, radius, probability)) else {
        return -1;
    };
    place(origin, range, radius, probability, |op, p| {
        dispatch(op, p.0, p.1, p.2)
    })
    .map_or(-2, i32::from)
}

/// Continues after the caller has consumed the initial affirmative water read.
#[unsafe(no_mangle)]
pub extern "C" fn wg_underwater_magma_v2(
    x: i32, y: i32, z: i32, range: i32, radius: i32, probability: f32,
    dispatch: Option<Dispatch>,
) -> i32 {
    let origin = Pos(x, y, z);
    let Some(dispatch) = dispatch.filter(|_| supported(origin, range, radius, probability)) else {
        return -2; // the initial live callback has already been consumed
    };
    place_after_origin(origin, range, radius, probability, |op, p| dispatch(op, p.0, p.1, p.2))
        .map_or(-2, i32::from)
}

/// Retains the v2 prechecked origin and bundles one already qualified target
/// with its live, original short-circuit face reads. Rust still owns drawing,
/// world-column scanning, choosing the write, and the raster position.
#[unsafe(no_mangle)]
pub extern "C" fn wg_underwater_magma_v3(
    x: i32,
    y: i32,
    z: i32,
    range: i32,
    radius: i32,
    probability: f32,
    dispatch: Option<Dispatch>,
) -> i32 {
    let origin = Pos(x, y, z);
    let Some(dispatch) = dispatch.filter(|_| supported(origin, range, radius, probability)) else {
        return -2;
    };
    place_after_origin_impl::<true>(origin, range, radius, probability, |op, p| {
        dispatch(op, p.0, p.1, p.2)
    })
    .map_or(-2, i32::from)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn bundled_target_is_only_reached_after_a_qualifying_draw_and_stops_on_error() {
        for (bits, disposition, expected) in [
            (f32::NAN.to_bits(), -1, Some(false)),
            (0.5f32.to_bits(), -1, Some(false)),
            ((-0.0f32).to_bits(), -1, None),
            (0.0f32.to_bits(), 0, Some(false)),
            (0.0f32.to_bits(), 1, Some(true)),
        ] {
            let p = Pos(-3, 2, 1);
            let mut seen = Vec::new();
            assert_eq!(place_after_origin_impl::<true>(p, 0, 0, 0.5, |op, q| {
                seen.push((op, q));
                match op {
                    SCAN_BOUNDARY => if seen.len() == 1 { 0 } else { 1 },
                    DRAW => i64::from(bits),
                    TARGET_FACES => disposition,
                    WRITE => 0,
                    _ => unreachable!(),
                }
            }), expected);
            assert_eq!(seen[..3], [(SCAN_BOUNDARY, p), (SCAN_BOUNDARY, p), (DRAW, p)]);
            assert_eq!(seen.len(), if !(f32::from_bits(bits) < 0.5) { 3 } else if disposition == 1 { 5 } else { 4 });
            if seen.len() > 3 { assert_eq!(seen[3], (TARGET_FACES, p)); }
            if seen.len() > 4 { assert_eq!(seen[4], (WRITE, p)); }
        }
    }

    #[test]
    fn wet_continuation_starts_each_scan_at_the_origin_without_replaying_precheck() {
        let origin = Pos(4, -7, 2);
        let mut trace = Vec::new();
        let result = place_after_origin(origin, 2, 0, 1.0, |op, p| {
            trace.push((op, p.1));
            match op {
                SCAN_WATER => i64::from(p == origin),
                // A watery lower end has no floor; no draws or mutations follow.
                SCAN_BOUNDARY => 0,
                _ => panic!("unexpected operation {op}"),
            }
        });
        assert_eq!(result, Some(false));
        assert_eq!(trace, [
            (SCAN_WATER, -7), (SCAN_BOUNDARY, -6),
            (SCAN_WATER, -7), (SCAN_BOUNDARY, -8),
        ]);
    }

    #[test]
    fn scans_up_then_down_and_repeats_each_boundary_read() {
        let p = Pos(-2, 40, -3);
        let mut reads = Vec::new();
        assert_eq!(
            place(p, 5, 0, 0.5, |op, q| {
                if op == DRAW {
                    return i64::from(0.5_f32.to_bits());
                }
                reads.push((op, q.1));
                match op {
                    SCAN_ORIGIN => 1,
                    SCAN_WATER => i64::from((39..=41).contains(&q.1)),
                    SCAN_BOUNDARY => 1,
                    _ => unreachable!(),
                }
            }),
            Some(false)
        );
        assert_eq!(
            reads,
            [
                (SCAN_ORIGIN, 40),
                (SCAN_WATER, 40),
                (SCAN_WATER, 41),
                (SCAN_WATER, 42),
                (SCAN_BOUNDARY, 42),
                (SCAN_WATER, 40),
                (SCAN_WATER, 39),
                (SCAN_WATER, 38),
                (SCAN_BOUNDARY, 38),
            ]
        );
    }

    #[test]
    fn interleaves_draw_face_checks_and_write_with_next_candidate() {
        let p = Pos(0, 40, 0);
        let mut draws = Vec::new();
        let mut checks = Vec::new();
        let mut previous = None;
        assert_eq!(
            place(p, 5, 1, 0.5, |op, q| match op {
                SCAN_ORIGIN => 1,
                SCAN_WATER => i64::from(q.1 == 40),
                SCAN_BOUNDARY => 1,
                DRAW => {
                    draws.push(q);
                    i64::from(if draws.len() <= 2 { 0.0_f32 } else { f32::NAN }.to_bits())
                }
                WRITE => {
                    checks.push((op, q));
                    previous = Some(q);
                    0
                }
                TARGET | FACE_UP | FACE_SOUTH | FACE_WEST | FACE_NORTH | FACE_EAST => {
                    checks.push((op, q));
                    i64::from(op == TARGET || (op == FACE_EAST && previous == Some(q)))
                }
                _ => unreachable!(),
            }),
            Some(true)
        );
        assert_eq!(draws.len(), 27);
        assert_eq!(draws[0], Pos(-1, 38, -1));
        assert_eq!(draws[1], Pos(0, 38, -1));
        assert_eq!(draws[26], Pos(1, 40, 1));
        assert_eq!(
            checks.iter().map(|(op, _)| *op).collect::<Vec<_>>(),
            [
                TARGET, FACE_UP, FACE_SOUTH, FACE_WEST, FACE_NORTH, FACE_EAST, WRITE, TARGET,
                FACE_UP, FACE_SOUTH, FACE_WEST, FACE_NORTH, FACE_EAST,
            ]
        );
    }

    #[test]
    fn degenerate_live_column_raises_before_the_first_draw() {
        let mut failed = false;
        assert_eq!(
            place(Pos(0, 40, 0), 5, 1, 0.5, |op, p| match op {
                SCAN_ORIGIN | SCAN_BOUNDARY => 1,
                SCAN_WATER => 0,
                INVALID_COLUMN => {
                    assert_eq!(p, Pos(40, 40, 0));
                    failed = true;
                    -1
                }
                _ => panic!("bypassed the original Column error"),
            }),
            None
        );
        assert!(failed);
        assert_eq!(wg_underwater_magma_v1(0, 0, 0, 5, 1, 0.5, None), -1);
    }
}
