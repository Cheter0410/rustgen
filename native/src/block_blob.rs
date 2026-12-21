//! The 26.3 BlockBlobFeature used for forest rocks. Keep every original ground
//! predicate, random draw and world write live, including the last unused shift.

const MIN_Y: i32 = 0;
const GROUND: i32 = 1;
const NEXT_INT: i32 = 2;
const BEGIN_BLOB: i32 = 3;
const WRITE: i32 = 4;
const NEXT_TRIPLE: i32 = 5;
const FAILED: i32 = i32::MIN;
type Dispatch = extern "C" fn(op: i32, x: i32, y: i32, z: i32) -> i32;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
struct Pos(i32, i32, i32);

impl Pos {
    fn add(self, x: i32, y: i32, z: i32) -> Self {
        Self(
            self.0.wrapping_add(x),
            self.1.wrapping_add(y),
            self.2.wrapping_add(z),
        )
    }
}

fn test(value: i32) -> Option<bool> {
    match value {
        0 => Some(false),
        1 => Some(true),
        _ => None,
    }
}

fn floor(access: &mut impl FnMut(i32, Pos) -> i32, p: Pos) -> Option<i32> {
    let min = access(MIN_Y, p);
    (min != FAILED).then(|| min.wrapping_add(3))
}

fn draw(access: &mut impl FnMut(i32, Pos) -> i32, p: Pos) -> Option<i32> {
    let value = access(NEXT_INT, p);
    (0..2).contains(&value).then_some(value)
}

fn triple<const BATCH: bool>(access: &mut impl FnMut(i32, Pos) -> i32, p: Pos) -> Option<[i32; 3]> {
    if BATCH {
        let bits=access(NEXT_TRIPLE, p);
        (0..8).contains(&bits).then(|| [bits & 1, (bits >> 1) & 1, bits >> 2])
    } else {
        Some([draw(access, p)?, draw(access, p)?, draw(access, p)?])
    }
}

fn place(p: Pos, access: impl FnMut(i32, Pos) -> i32) -> Option<bool> {
    place_impl::<false>(p, access)
}

fn place_impl<const BATCH: bool>(mut p: Pos, mut access: impl FnMut(i32, Pos) -> i32) -> Option<bool> {
    while p.1 > floor(&mut access, p)? {
        let below = p.add(0, -1, 0);
        if test(access(GROUND, below))? {
            break;
        }
        p = below;
    }
    // Vanilla queries getMinY again after either a successful floor lookup or
    // reaching the minimum. It doesn't sample any RNG if that check rejects.
    if p.1 <= floor(&mut access, p)? {
        return Some(false);
    }

    for _ in 0..3 {
        let [rx, ry, rz] = triple::<BATCH>(&mut access, p)?;
        let radius = (rx + ry + rz) as f32 * 0.333_f32 + 0.5_f32;
        let squared = f64::from(radius * radius);
        test(access(BEGIN_BLOB, p))?;
        // Original betweenClosed raster order: X changes fastest, then Y, then Z.
        for dz in -rz..=rz {
            for dy in -ry..=ry {
                for dx in -rx..=rx {
                    if f64::from(dx * dx + dy * dy + dz * dz) <= squared {
                        // Vanilla continues even when setBlockAndUpdate returns false.
                        test(access(WRITE, p.add(dx, dy, dz)))?;
                    }
                }
            }
        }
        let [dx, dy, dz] = triple::<BATCH>(&mut access, p)?;
        p = p.add(-1 + dx, -dy, -1 + dz);
    }
    Some(true)
}

fn supported(p: Pos) -> bool {
    let safe = (i32::MIN + 4)..=(i32::MAX - 4);
    safe.contains(&p.0) && safe.contains(&p.1) && safe.contains(&p.2)
}

/// 0/1 is the original result, -1 declines before callbacks, -2 is a terminal failure.
#[unsafe(no_mangle)]
pub extern "C" fn wg_block_blob_feature_v1(
    x: i32,
    y: i32,
    z: i32,
    dispatch: Option<Dispatch>,
) -> i32 {
    let origin = Pos(x, y, z);
    let Some(dispatch) = dispatch.filter(|_| supported(origin)) else {
        return -1;
    };
    place(origin, |op, p| dispatch(op, p.0, p.1, p.2)).map_or(-2, i32::from)
}

/// Bundles only the three adjacent logical draws. The Raster and all live
/// ground/constructor/write operations still follow the original Rust path.
#[unsafe(no_mangle)]
pub extern "C" fn wg_block_blob_feature_v2(
    x: i32, y: i32, z: i32, dispatch: Option<Dispatch>,
) -> i32 {
    let origin = Pos(x, y, z);
    let Some(dispatch) = dispatch.filter(|_| supported(origin)) else { return -1 };
    place_impl::<true>(origin, |op, p| dispatch(op, p.0, p.1, p.2))
        .map_or(-2, i32::from)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn triple_vectors_expand_to_the_exact_order_and_stop_on_the_first_bad_group() {
        let origin = Pos(-10, 70, -32);
        let compare = |batch, stop| {
            let mut stream = Vec::new();
            let mut count = 0;
            let mut legacy = |op, p| {
                stream.push((op, p));
                match op {
                    MIN_Y => -64,
                    GROUND | BEGIN_BLOB | WRITE => 1,
                    NEXT_INT => {
                        count += 1;
                        if stop == Some(count) { return FAILED; }
                        ((0x2a63a >> (count - 1)) & 1) as i32
                    }
                    _ => unreachable!(),
                }
            };
            let result = if batch {
                place_impl::<true>(origin, |op, p| {
                    if op != NEXT_TRIPLE { return legacy(op, p); }
                    let mut result = 0;
                    for b in 0..3 {
                        let draw = legacy(NEXT_INT, p);
                        if !(0..2).contains(&draw) { return FAILED; }
                        result |= draw << b;
                    }
                    result
                })
            } else { place(origin, &mut legacy) };
            (result, count, stream)
        };
        let normal = compare(false, None);
        assert_eq!(normal.0, Some(true));
        assert_eq!(normal.1, 18);
        assert_eq!(compare(true, None), normal);
        for i in 1..=18 {
            let baseline = compare(false, Some(i));
            assert_eq!(baseline.0, None);
            assert_eq!(baseline.1, i);
            assert_eq!(compare(true, Some(i)), baseline);
        }
    }

    #[test]
    fn finds_ground_before_rng_and_rechecks_min_y() {
        let mut observations = Vec::new();
        assert_eq!(
            place(Pos(-2, 5, 6), |op, p| {
                observations.push((op, p.1));
                match op {
                    MIN_Y => 0,
                    GROUND => 0,
                    _ => panic!("no draw or write below the stock floor"),
                }
            }),
            Some(false)
        );
        assert_eq!(
            observations,
            [
                (MIN_Y, 5),
                (GROUND, 4),
                (MIN_Y, 4),
                (GROUND, 3),
                (MIN_Y, 3),
                (MIN_Y, 3)
            ]
        );
    }

    #[test]
    fn three_rounded_spheres_visit_faces_and_edges_in_original_order() {
        let mut rng = 0;
        let mut streams = Vec::new();
        let p = Pos(-31, 40, -17);
        assert_eq!(
            place(p, |op, q| match op {
                MIN_Y => -64,
                GROUND => 1,
                NEXT_INT => {
                    rng += 1;
                    1
                }
                BEGIN_BLOB => {
                    streams.push(Vec::new());
                    1
                }
                WRITE => {
                    streams.last_mut().unwrap().push(q);
                    0 // rejected writes still finish all three spheres and trailing draws
                }
                _ => unreachable!(),
            }),
            Some(true)
        );
        assert_eq!(rng, 18);
        assert!(streams.iter().all(|s| s.len() == 19));
        assert_eq!(
            streams[0][..3],
            [p.add(0, -1, -1), p.add(-1, 0, -1), p.add(0, 0, -1)]
        );
        assert_eq!(streams[0][0].add(0, -1, 0), streams[1][0]);
        assert_eq!(streams[1][0].add(0, -1, 0), streams[2][0]);
    }

    #[test]
    fn terminal_failure_after_last_sphere_keeps_all_prior_writes() {
        let mut rng = 0;
        let mut writes = Vec::new();
        assert_eq!(
            place(Pos(1, 30, 1), |op, p| match op {
                MIN_Y => -64,
                GROUND | BEGIN_BLOB => 1,
                NEXT_INT => {
                    rng += 1;
                    if rng == 18 { FAILED } else { 0 }
                }
                WRITE => {
                    writes.push(p);
                    1
                }
                _ => unreachable!(),
            }),
            None
        );
        assert_eq!(rng, 18);
        assert_eq!(writes, [Pos(1, 30, 1), Pos(0, 30, 0), Pos(-1, 30, -1)]);
        assert_eq!(wg_block_blob_feature_v1(0, 0, 0, None), -1);
    }
}
