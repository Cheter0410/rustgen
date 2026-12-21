//! 26.3 single-block pillars: order the original live position predicate,
//! random draw, height test, provider/write, and optional cap.

const REPLACEABLE: i32 = 0;
const DRAW: i32 = 1;
const OUTSIDE: i32 = 2;
const WRITE: i32 = 3;
const MOVE: i32 = 4;
const CAP: i32 = 5;
type Dispatch = extern "C" fn(op: i32, x: i32, y: i32, z: i32) -> i64;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
struct Step(i32, i32, i32);

const HERE: Step = Step(0, 0, 0);

fn test(result: i64) -> Option<bool> {
    match result {
        0 => Some(false),
        1 => Some(true),
        _ => None,
    }
}

fn place(step: Step, chance: f32, mut access: impl FnMut(i32, Step) -> i64) -> Option<()> {
    while test(access(REPLACEABLE, HERE))? {
        let f = f32::from_bits(u32::try_from(access(DRAW, HERE)).ok()?);
        let continues = f < chance;
        if !continues || test(access(OUTSIDE, HERE))? {
            break;
        }
        // The original moves onwards even if setBlock returns false.
        test(access(WRITE, HERE))?;
        test(access(MOVE, step))?;
    }
    // The cap gets the preceding cursor position even if the pillar never wrote.
    test(access(MOVE, Step(-step.0, -step.1, -step.2)))?;
    test(access(CAP, HERE))?;
    Some(())
}

fn supported(step: Step, chance: f32) -> bool {
    (0.0..=1.0).contains(&chance)
        && matches!(
            step,
            Step(-1 | 1, 0, 0) | Step(0, -1 | 1, 0) | Step(0, 0, -1 | 1)
        )
}

/// 1 matches stock success, -1 declines before callbacks, -2 is terminal.
#[unsafe(no_mangle)]
pub extern "C" fn wg_single_block_pillar_v1(
    dx: i32,
    dy: i32,
    dz: i32,
    chance: f32,
    dispatch: Option<Dispatch>,
) -> i32 {
    let step = Step(dx, dy, dz);
    let Some(dispatch) = dispatch.filter(|_| supported(step, chance)) else {
        return -1;
    };
    if place(step, chance, |op, p| dispatch(op, p.0, p.1, p.2)).is_some() {
        1
    } else {
        -2
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn predicate_failure_backs_up_and_caps_even_without_writes() {
        let mut events = Vec::new();
        assert_eq!(
            place(Step(0, -1, 0), 0.9, |op, p| {
                events.push((op, p));
                i64::from(op != REPLACEABLE)
            }),
            Some(())
        );
        assert_eq!(
            events,
            [(REPLACEABLE, HERE), (MOVE, Step(0, 1, 0)), (CAP, HERE)]
        );
    }

    #[test]
    fn compares_float_strictly_before_build_height_and_keeps_rejected_steps() {
        let mut events = Vec::new();
        let mut draws = 0;
        assert_eq!(
            place(Step(1, 0, 0), 0.5, |op, p| {
                events.push((op, p));
                match op {
                    DRAW => {
                        draws += 1;
                        i64::from(if draws == 3 { 0.5_f32 } else { 0.0_f32 }.to_bits())
                    }
                    OUTSIDE | WRITE => 0,
                    _ => 1,
                }
            }),
            Some(())
        );
        assert_eq!(
            events,
            [
                (REPLACEABLE, HERE),
                (DRAW, HERE),
                (OUTSIDE, HERE),
                (WRITE, HERE),
                (MOVE, Step(1, 0, 0)),
                (REPLACEABLE, HERE),
                (DRAW, HERE),
                (OUTSIDE, HERE),
                (WRITE, HERE),
                (MOVE, Step(1, 0, 0)),
                (REPLACEABLE, HERE),
                (DRAW, HERE),
                (MOVE, Step(-1, 0, 0)),
                (CAP, HERE),
            ]
        );
    }

    #[test]
    fn write_failure_does_not_move_back_or_call_the_cap() {
        let mut events = Vec::new();
        assert_eq!(
            place(Step(0, -1, 0), 1.0, |op, _| {
                events.push(op);
                match op {
                    DRAW | OUTSIDE => 0,
                    WRITE => i64::MIN,
                    _ => 1,
                }
            }),
            None
        );
        assert_eq!(events, [REPLACEABLE, DRAW, OUTSIDE, WRITE]);
        assert_eq!(wg_single_block_pillar_v1(0, -1, 0, 0.9, None), -1);
    }
}
