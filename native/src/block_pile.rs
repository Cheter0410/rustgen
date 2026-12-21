//! Stock 26.3 BlockPileFeature. The packed shape is driven by the original
//! interleaved random stream, and a successful provider can consume more RNG.

const MIN_Y: i32 = 0;
const NEXT_INT: i32 = 1;
const FIRST_FLOAT: i32 = 2;
const NEXT_FLOAT: i32 = 3;
const EMPTY: i32 = 4;
const SUPPORT: i32 = 5;
const NEXT_BOOL: i32 = 6;
const WRITE: i32 = 7;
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

fn float(result: i64) -> Option<f32> {
    Some(f32::from_bits(u32::try_from(result).ok()?))
}

fn width(result: i64) -> Option<i32> {
    match result {
        0 | 1 => Some(result as i32 + 2),
        _ => None,
    }
}

fn place(origin: Pos, mut access: impl FnMut(i32, Pos) -> i64) -> Option<bool> {
    let min_y = i32::try_from(access(MIN_Y, origin)).ok()?;
    if origin.1 < min_y.wrapping_add(5) {
        return Some(false);
    }
    let rx = width(access(NEXT_INT, origin))?;
    let rz = width(access(NEXT_INT, origin))?;

    for z in -rz..=rz {
        for y in 0..=1 {
            for x in -rx..=rx {
                let p = Pos(origin.0 + x, origin.1 + y, origin.2 + z);
                let outer = float(access(FIRST_FLOAT, p))? * 10.0_f32;
                let inner = float(access(NEXT_FLOAT, p))? * 6.0_f32;
                let in_shape = (x * x + z * z) as f32 <= outer - inner;
                // The rarely reached second test uses Java's double literal,
                // not an f32 constant. It must consume the third float only if
                // the first comparison failed (including unordered values).
                let accepted = in_shape || f64::from(float(access(NEXT_FLOAT, p))?) < 0.031_f64;
                if !accepted {
                    continue;
                }
                if !test(access(EMPTY, p))? {
                    continue;
                }
                let holds = match access(SUPPORT, p) {
                    0 => false,
                    1 => true,
                    2 => test(access(NEXT_BOOL, p))?, // original Dirt Path exception
                    _ => return None,
                };
                if holds {
                    test(access(WRITE, p))?;
                }
            }
        }
    }
    // Above the build floor, stock succeeds even if every candidate was denied.
    Some(true)
}

fn supported(p: Pos) -> bool {
    let horizontal = (i32::MIN + 3)..=(i32::MAX - 3);
    horizontal.contains(&p.0) && horizontal.contains(&p.2) && p.1 > i32::MIN && p.1 < i32::MAX
}

/// 0/1 is the stock result; -1 declines before its first read; -2 stops after an error.
#[unsafe(no_mangle)]
pub extern "C" fn wg_block_pile_v1(x: i32, y: i32, z: i32, dispatch: Option<Dispatch>) -> i32 {
    let origin = Pos(x, y, z);
    let Some(dispatch) = dispatch.filter(|_| supported(origin)) else {
        return -1;
    };
    place(origin, |op, p| dispatch(op, p.0, p.1, p.2)).map_or(-2, i32::from)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn bits(f: f32) -> i64 {
        i64::from(f.to_bits())
    }

    #[test]
    fn uses_the_double_rare_cutoff_and_preserves_row_order() {
        let p = Pos(-16, 62, -17);
        let mut first = Vec::new();
        let mut second = 0;
        let mut targets = Vec::new();
        assert_eq!(
            place(p, |op, q| match op {
                MIN_Y => -64,
                NEXT_INT => 0,
                FIRST_FLOAT => {
                    first.push(q);
                    second = 0;
                    bits(0.0)
                }
                NEXT_FLOAT => {
                    second += 1;
                    if second == 1 {
                        bits(0.9)
                    } else if first.len() == 1 {
                        bits(0.031_f32)
                    } else if first.len() == 2 {
                        bits(f32::NAN)
                    } else {
                        bits(f32::from_bits(0.031_f32.to_bits() + 1))
                    }
                }
                EMPTY => {
                    targets.push(q);
                    0
                }
                _ => panic!("unexpected provider or write"),
            }),
            Some(true)
        );
        assert_eq!(first.len(), 50);
        assert_eq!(first[0], Pos(-18, 62, -19));
        assert_eq!(first[5], Pos(-18, 63, -19));
        assert_eq!(first[10], Pos(-18, 62, -18));
        assert_eq!(targets, [first[0]]);
    }

    #[test]
    fn provider_is_after_live_empty_support_and_path_draw_and_stops_on_error() {
        let mut events = Vec::new();
        assert_eq!(
            place(Pos(0, 40, 0), |op, _| {
                events.push(op);
                match op {
                    MIN_Y => -64,
                    NEXT_INT => 0,
                    FIRST_FLOAT => bits(0.99),
                    NEXT_FLOAT => bits(0.0),
                    EMPTY => 1,
                    SUPPORT => 2,
                    NEXT_BOOL => 1,
                    WRITE => i64::MIN,
                    _ => unreachable!(),
                }
            }),
            None
        );
        assert_eq!(
            events,
            [
                MIN_Y,
                NEXT_INT,
                NEXT_INT,
                FIRST_FLOAT,
                NEXT_FLOAT,
                EMPTY,
                SUPPORT,
                NEXT_BOOL,
                WRITE
            ]
        );
    }

    #[test]
    fn origin_below_original_limit_consumes_no_rng() {
        let mut events = Vec::new();
        assert_eq!(
            place(Pos(1, -60, 1), |op, _| {
                events.push(op);
                -64
            }),
            Some(false)
        );
        assert_eq!(events, [MIN_Y]);
        assert_eq!(wg_block_pile_v1(0, 0, 0, None), -1);
    }
}
