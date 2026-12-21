//! 26.3 packed-ice SpikeFeature geometry. All reads, RNG and writes are live Java calls.

const EMPTY: i32 = 0;
const MIN_Y: i32 = 1;
const CAN_PLACE: i32 = 2;
const NEXT_INT: i32 = 3;
const NEXT_FLOAT: i32 = 4;
const CAN_REPLACE: i32 = 5;
const CAN_ROOT: i32 = 6;
const WRITE: i32 = 7;
const FAILED: i32 = i32::MIN;

type Dispatch = extern "C" fn(op: i32, x: i32, y: i32, z: i32) -> i32;

#[derive(Clone, Copy)]
struct Pos(i32, i32, i32);

impl Pos {
    fn offset(self, x: i32, y: i32, z: i32) -> Self {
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

fn draw(op: &mut impl FnMut(i32, Pos) -> i32, bound: i32) -> Option<i32> {
    let value = op(NEXT_INT, Pos(bound, 0, 0));
    (0..bound).contains(&value).then_some(value)
}

fn place(mut p: Pos, mut op: impl FnMut(i32, Pos) -> i32) -> Option<bool> {
    while test(op(EMPTY, p))? {
        // The original asks for the minimum only after finding air.
        let low = op(MIN_Y, p);
        if low == FAILED {
            return None;
        }
        if p.1 <= low.wrapping_add(2) {
            break;
        }
        p = p.offset(0, -1, 0);
    }
    if !test(op(CAN_PLACE, p))? {
        return Some(false);
    }
    p = p.offset(0, draw(&mut op, 4)?, 0);
    let height = 7 + draw(&mut op, 4)?;
    let width = height / 4 + draw(&mut op, 2)?;
    if width > 1 && draw(&mut op, 60)? == 0 {
        p = p.offset(0, 10 + draw(&mut op, 30)?, 0);
    }
    for y in 0..height {
        let radius = (1.0_f32 - y as f32 / height as f32) * width as f32;
        let cells = radius.ceil() as i32;
        for x in -cells..=cells {
            let a = x.abs() as f32 - 0.25;
            for z in -cells..=cells {
                let b = z.abs() as f32 - 0.25;
                if (x != 0 || z != 0) && a * a + b * b > radius * radius {
                    continue;
                }
                if x.abs() == cells || z.abs() == cells {
                    let raw = op(NEXT_FLOAT, Pos(0, 0, 0));
                    if raw == FAILED {
                        return None;
                    }
                    if f32::from_bits(raw as u32) > 0.75 {
                        continue;
                    }
                }
                let upper = p.offset(x, y, z);
                if test(op(CAN_REPLACE, upper))? {
                    test(op(WRITE, upper))?;
                }
                // The lower read comes after the upper write attempt, even if rejected.
                if y != 0 && cells > 1 {
                    let lower = p.offset(x, -y, z);
                    if test(op(CAN_REPLACE, lower))? {
                        test(op(WRITE, lower))?;
                    }
                }
            }
        }
    }
    let radius = (width - 1).clamp(0, 1);
    for x in -radius..=radius {
        for z in -radius..=radius {
            let mut root = p.offset(x, -1, z);
            let mut length = if x.abs() == 1 && z.abs() == 1 {
                draw(&mut op, 5)?
            } else {
                50
            };
            while root.1 > 50 && test(op(CAN_ROOT, root))? {
                test(op(WRITE, root))?;
                root = root.offset(0, -1, 0);
                length -= 1;
                if length <= 0 {
                    root = root.offset(0, -1 - draw(&mut op, 5)?, 0);
                    // This draw happens even when the gap crosses the floor.
                    length = draw(&mut op, 5)?;
                }
            }
        }
    }
    Some(true)
}

/// Return -2 on a terminal Java failure, -1 for an absent callback, or the exact
/// vanilla boolean. A rejection has already executed the original placement probes.
#[unsafe(no_mangle)]
pub extern "C" fn wg_ice_spike_v1(x: i32, y: i32, z: i32, dispatch: Option<Dispatch>) -> i32 {
    let Some(dispatch) = dispatch else { return -1 };
    match place(Pos(x, y, z), |op, p| dispatch(op, p.0, p.1, p.2)) {
        Some(value) => i32::from(value),
        None => -2,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn descending_to_the_floor_does_not_start_the_rng() {
        let mut trace = Vec::new();
        assert_eq!(
            place(Pos(1, -60, 2), |op, p| {
                trace.push((op, p.1));
                match op {
                    EMPTY => 1,
                    MIN_Y => -64,
                    CAN_PLACE => 0,
                    _ => panic!("speculative query"),
                }
            }),
            Some(false)
        );
        assert_eq!(
            trace,
            [
                (EMPTY, -60),
                (MIN_Y, -60),
                (EMPTY, -61),
                (MIN_Y, -61),
                (EMPTY, -62),
                (MIN_Y, -62),
                (CAN_PLACE, -62)
            ]
        );
    }

    #[test]
    fn error_after_first_write_never_reads_the_mirror_or_does_more_rng() {
        let mut trace = Vec::new();
        let x = i32::MIN;
        assert_eq!(
            place(Pos(x, 64, 0), |op, p| {
                trace.push((op, p.0, p.1, p.2));
                match op {
                    EMPTY | NEXT_INT | NEXT_FLOAT => 0,
                    CAN_PLACE | CAN_REPLACE => 1,
                    WRITE => FAILED,
                    _ => unreachable!(),
                }
            }),
            None
        );
        assert_eq!(trace.last().unwrap().0, WRITE);
        assert_eq!(
            trace
                .iter()
                .filter(|e| e.0 == WRITE || e.0 == CAN_REPLACE)
                .count(),
            2
        );
        assert!(
            trace
                .iter()
                .filter(|e| e.0 == CAN_REPLACE)
                .all(|e| e.2 == 64)
        );
        assert_eq!(wg_ice_spike_v1(0, 0, 0, None), -1);
    }
}
