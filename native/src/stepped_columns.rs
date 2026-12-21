//! The stock 26.3 Nether basalt column cluster, including the original
//! candidate sampler and the separate upward/downward live searches.

const SEA_LEVEL: i32 = 0;
const REPLACEABLE: i32 = 1;
const GROUND: i32 = 2;
const SAMPLE_HEIGHT: i32 = 3;
const SAMPLE_CLUSTER_REACH: i32 = 4;
const SAMPLE_COUNT: i32 = 5;
const NEXT_INT: i32 = 6;
const SAMPLE_COLUMN_REACH: i32 = 7;
const MIN_Y: i32 = 8;
const MAX_Y: i32 = 9;
const SEEK_AIR: i32 = 10;
const THROUGH: i32 = 11;
const WRITE: i32 = 12;

type Dispatch = extern "C" fn(op: i32, x: i32, y: i32, z: i32) -> i64;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
struct Pos(i32, i32, i32);

impl Pos {
    fn add(self, x: i32, y: i32, z: i32) -> Self {
        Self(self.0 + x, self.1 + y, self.2 + z)
    }
}

fn test(value: i64) -> Option<bool> {
    match value {
        0 => Some(false),
        1 => Some(true),
        _ => None,
    }
}

fn int(value: i64) -> Option<i32> {
    i32::try_from(value).ok()
}

fn bounded(value: i64, low: i32, high: i32) -> Option<i32> {
    let value = int(value)?;
    (low..=high).contains(&value).then_some(value)
}

fn can_place(p: Pos, access: &mut impl FnMut(i32, Pos) -> i64) -> Option<bool> {
    Some(test(access(REPLACEABLE, p))? && test(access(GROUND, p.add(0, -1, 0)))?)
}

fn find_surface(
    mut p: Pos,
    mut distance: i32,
    access: &mut impl FnMut(i32, Pos) -> i64,
) -> Option<Option<Pos>> {
    loop {
        // The original resolves the live height bound before checking its budget.
        if p.1 <= int(access(MIN_Y, p))?.wrapping_add(1) || distance <= 0 {
            return Some(None);
        }
        distance -= 1;
        if can_place(p, access)? {
            return Some(Some(p));
        }
        p.1 -= 1;
    }
}

fn find_air(
    mut p: Pos,
    mut distance: i32,
    access: &mut impl FnMut(i32, Pos) -> i64,
) -> Option<Option<Pos>> {
    loop {
        if p.1 > int(access(MAX_Y, p))? || distance <= 0 {
            return Some(None);
        }
        distance -= 1;
        match access(SEEK_AIR, p) {
            0 => p.1 += 1,
            1 => return Some(Some(p)),
            2 => return Some(None), // the original forbidden block check precedes isAir
            _ => return None,
        }
    }
}

fn column(
    p: Pos,
    height: i32,
    reach: i32,
    access: &mut impl FnMut(i32, Pos) -> i64,
) -> Option<bool> {
    let mut wrote = false;
    for z in -reach..=reach {
        for x in -reach..=reach {
            let q = p.add(x, 0, z);
            let distance = x.abs() + z.abs();
            let base = if test(access(REPLACEABLE, q))? {
                find_surface(q, distance, access)?
            } else {
                find_air(q, distance, access)?
            };
            let Some(mut base) = base else { continue };
            // Vanilla includes zero remaining height and uses truncating
            // integer division for the size reduction around each candidate.
            let mut remaining = height - distance / 2;
            while remaining >= 0 {
                if test(access(REPLACEABLE, base))? {
                    test(access(WRITE, base))?;
                    wrote = true;
                } else if !test(access(THROUGH, base))? {
                    break;
                }
                base.1 += 1;
                remaining -= 1;
            }
        }
    }
    Some(wrote)
}

fn place(origin: Pos, mut access: impl FnMut(i32, Pos) -> i64) -> Option<bool> {
    // Vanilla fetches sea level before touching the world. The configured
    // live predicates retain their own Java sea-level/height decisions.
    int(access(SEA_LEVEL, origin))?;
    if !can_place(origin, &mut access)? {
        return Some(false);
    }
    let height = bounded(access(SAMPLE_HEIGHT, origin), 1, 10)?;
    let range = height.min(bounded(access(SAMPLE_CLUSTER_REACH, origin), 5, 8)?);
    let count = bounded(access(SAMPLE_COUNT, origin), 15, 50)?;
    let bound = 2 * range + 1;
    let mut wrote = false;
    for _ in 0..count {
        let x = bounded(access(NEXT_INT, Pos(bound, 0, 0)), 0, bound - 1)? - range;
        let y = bounded(access(NEXT_INT, Pos(1, 0, 0)), 0, 0)?; // always consumes Java nextInt(1)
        let z = bounded(access(NEXT_INT, Pos(bound, 0, 0)), 0, bound - 1)? - range;
        let h = height - x.abs() - z.abs();
        if h < 0 {
            continue;
        }
        let p = origin.add(x, y, z);
        let reach = bounded(access(SAMPLE_COLUMN_REACH, p), 1, 3)?;
        wrote |= column(p, h, reach, &mut access)?;
    }
    Some(wrote)
}

fn supported(p: Pos) -> bool {
    let safe = (i32::MIN + 16)..=(i32::MAX - 16);
    safe.contains(&p.0) && safe.contains(&p.1) && safe.contains(&p.2)
}

/// 0/1 is the stock result, -1 declines before calls, -2 propagates an error.
#[unsafe(no_mangle)]
pub extern "C" fn wg_stepped_columns_v1(x: i32, y: i32, z: i32, dispatch: Option<Dispatch>) -> i32 {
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
    fn rejected_anchor_reads_sea_and_predicate_but_not_ground_or_rng() {
        let mut ops = Vec::new();
        assert_eq!(
            place(Pos(0, 32, 0), |op, _| {
                ops.push(op);
                if op == SEA_LEVEL { 32 } else { 0 }
            }),
            Some(false)
        );
        assert_eq!(ops, [SEA_LEVEL, REPLACEABLE]);
    }

    #[test]
    fn candidate_draws_x_fixed_y_then_z_and_prunes_before_reach_sample() {
        let mut draws = Vec::new();
        assert_eq!(
            place(Pos(0, 32, 0), |op, p| match op {
                SEA_LEVEL => 32,
                REPLACEABLE | GROUND => 1,
                SAMPLE_HEIGHT => 1,
                SAMPLE_CLUSTER_REACH => 5,
                SAMPLE_COUNT => 15,
                NEXT_INT => {
                    draws.push(p.0);
                    0 // x=z=-1, so height would be negative
                }
                _ => panic!("discarded candidate should not sample column reach"),
            }),
            Some(false)
        );
        assert_eq!(draws, [3, 1, 3].repeat(15));
    }

    #[test]
    fn zero_budget_checks_height_and_rejected_write_still_advances() {
        let mut ops = Vec::new();
        assert_eq!(
            find_surface(Pos(0, 10, 0), 0, &mut |op, _| {
                ops.push(op);
                0
            }),
            Some(None)
        );
        assert_eq!(ops, [MIN_Y]);
        let mut visits = Vec::new();
        assert_eq!(
            column(Pos(0, 10, 0), 0, 1, &mut |op, p| {
                visits.push((op, p));
                match op {
                    REPLACEABLE => i64::from(p.1 == 10),
                    GROUND => 1,
                    MIN_Y => 0,
                    WRITE => 0,
                    _ => unreachable!(),
                }
            }),
            Some(true)
        );
        assert!(visits.contains(&(WRITE, Pos(0, 10, -1))));
        assert!(!visits.contains(&(WRITE, Pos(0, 10, 0))));
        assert_eq!(wg_stepped_columns_v1(0, 0, 0, None), -1);
    }
}
