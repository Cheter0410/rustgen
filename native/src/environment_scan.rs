//! 26.3 EnvironmentScanPlacement. Predicates stay live and short-circuit in
//! their exact Java order. The selected position is the last callback cursor.
type Pos = [i32; 3];
type ScanIo = extern "C" fn(op: i32, x: i32, y: i32, z: i32) -> i32;
const ALLOWED: i32 = 0;
const TARGET: i32 = 1;
const OUTSIDE: i32 = 2;

fn scan(
    mut pos: Pos, direction: Pos, max_steps: u32, mut io: impl FnMut(i32, Pos) -> Option<bool>,
) -> Option<bool> {
    if max_steps > 64
        || !matches!(direction, [1 | -1, 0, 0] | [0, 1 | -1, 0] | [0, 0, 1 | -1])
    { return None; }
    if !io(ALLOWED, pos)? {
        return Some(false);
    }
    for _ in 0..max_steps {
        if io(TARGET, pos)? {
            return Some(true);
        }
        for i in 0..3 {
            pos[i] = pos[i].wrapping_add(direction[i]);
        }
        if io(OUTSIDE, pos)? {
            return Some(false);
        }
        if !io(ALLOWED, pos)? {
            break; // The disallowed stop can itself be the target.
        }
    }
    io(TARGET, pos)
}

#[unsafe(no_mangle)]
pub extern "C" fn wg_environment_scan_v1(
    x: i32, y: i32, z: i32, dx: i32, dy: i32, dz: i32, steps: i32, io: Option<ScanIo>,
) -> i32 {
    let (Ok(steps), Some(io)) = (u32::try_from(steps), io) else { return -1 };
    scan([x, y, z], [dx, dy, dz], steps, |op, [x, y, z]| match io(op, x, y, z) {
        0 => Some(false),
        1 => Some(true),
        _ => None,
    }).map_or(-1, i32::from)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn target_can_be_first_obstruction_inside_build_height() {
        let mut trace = Vec::new();
        assert_eq!(scan([-17, 63, 0], [0, -1, 0], 5, |op, p| {
            trace.push((op, p[1]));
            Some(match op {
                ALLOWED => p[1] > 62,
                TARGET => p[1] == 62,
                OUTSIDE => false,
                _ => unreachable!(),
            })
        }), Some(true));
        assert_eq!(trace, [(ALLOWED, 63), (TARGET, 63), (OUTSIDE, 62), (ALLOWED, 62), (TARGET, 62)]);
    }

    #[test]
    fn outside_and_initial_rejection_do_not_look_at_target() {
        assert_eq!(scan([0; 3], [0, 1, 0], 5, |op, p| {
            Some(match op {
                ALLOWED => { assert_eq!(p[1], 0); true }
                TARGET => { assert_eq!(p[1], 0); false }
                OUTSIDE => { assert_eq!(p[1], 1); true }
                _ => unreachable!(),
            })
        }), Some(false));
        assert_eq!(scan([0; 3], [0, 1, 0], 0, |op, _| { assert_eq!(op, ALLOWED); Some(false) }), Some(false));
    }
}
