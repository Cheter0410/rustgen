//! SculkPatchFeature world generation. Cursors never merge in a WorldGenRegion.
//! Java performs ordered, live world accesses and draws from the feature RNG.
//! The callbacks are synchronous and may fail after mutations: never retry a patch.
const BEGIN: i32 = 0;
const FINISH: i32 = 1;
const DEAD: i32 = -1;
const FAILED: i32 = -2;
const KEEP: i32 = 0;
const DEFAULT: i32 = 1;
const SPEND_ONE: i32 = 2;
const HALVE: i32 = 3;
const DECAY: i32 = 4;
const GROW: i32 = 5;

#[derive(Clone, Copy)]
struct Cursor {
    pos: i32, // signed byte offsets x,y,z relative to origin, at most 64 moves
    charge: i32,
    decay: bool,
}

fn penalty(pos: i32, charge: i32, radius: i32) -> i32 {
    let square = |shift: u32| i32::from((pos >> shift) as i8).pow(2);
    let distance = (f64::from(square(0) + square(8) + square(16))).sqrt() as f32;
    let outer = distance - radius as f32;
    let factor = (outer * outer / (24 - radius).pow(2) as f32).min(1.0);
    ((charge as f32 * factor * 0.5) as i32).max(1)
}

impl Cursor {
    fn consume(&mut self, event: i32, cost: i32, radius: i32) -> Option<bool> {
        let mut grow = false;
        match event {
            KEEP => {}
            DEFAULT => {
                if !self.decay {
                    self.charge = 0;
                }
            }
            SPEND_ONE => self.charge -= 1,
            HALVE => self.charge /= 2,
            DECAY => self.charge -= penalty(self.pos, self.charge, radius),
            draw if (GROW..GROW + cost).contains(&draw) => {
                grow = draw - GROW < self.charge;
                self.charge = (self.charge - cost).max(0);
            }
            _ => return None,
        }
        self.decay = event != DEFAULT;
        Some(grow)
    }
}

// Bit i follows BlockPos.betweenClosedStream: X fastest, then Y, then Z.
// Keep all 18 entries in the shuffle, including neighbours outside the radius.
const fn movement_masks() -> [[i32; 25]; 25] {
    let mut masks = [[0; 25]; 25];
    let mut z = -12;
    while z <= 12 {
        let mut x = -12;
        while x <= 12 {
            let mut bit = 1;
            let mut n = 0;
            while n < 27 {
                let dx = n % 3 - 1;
                let dy = n / 3 % 3 - 1;
                let dz = n / 9 - 1;
                if n != 13 && dx * dy * dz == 0 {
                    let nx = x + dx;
                    let nz = z + dz;
                    if nx * nx + nz * nz <= 144 {
                        masks[(z + 12) as usize][(x + 12) as usize] |= bit;
                    }
                    bit <<= 1;
                }
                n += 1;
            }
            x += 1;
        }
        z += 1;
    }
    masks
}

const MOVES: [[i32; 25]; 25] = movement_masks();

fn movement(pos: i32) -> Option<i32> {
    let x = i32::from(pos as i8) + 12;
    let z = i32::from((pos >> 16) as i8) + 12;
    MOVES.get(z as usize)?.get(x as usize).copied()
}

fn simulate(
    count: i32,
    charge: i32,
    attempts: i32,
    spread: i32,
    growth: i32,
    cost: i32,
    radius: i32,
    mut world: impl FnMut(i32, i32, i32, i32, i32) -> i32,
) -> Option<i32> {
    let mut steps = 0;
    for round in 0..spread + growth {
        let mut slots = [Cursor {
            pos: 0,
            charge,
            decay: true,
        }; 32];
        let mut active = u32::MAX >> (32 - count);
        // All vanilla behaviours have spread delay 1. The intervening tick
        // only decrements that delay and sends particle events (no-op here).
        for tick in (0..attempts).step_by(2) {
            if active == 0 {
                break;
            }
            let mut pending = active;
            while pending != 0 {
                let i = pending.trailing_zeros();
                pending &= pending - 1;
                let c = &mut slots[i as usize];
                let flags = i32::from(round < spread)
                    | (i32::from(tick == 0) << 1)
                    | (i32::from(c.decay) << 2);
                let event = world(BEGIN, i as i32, c.pos, c.charge, flags);
                let grow = c.consume(event, cost, radius)?;
                let options = (movement(c.pos)? << 1) | i32::from(grow);
                let dest = world(FINISH, i as i32, c.pos, c.charge, options);
                match dest {
                    DEAD => active &= !(1 << i),
                    0..=0xffffff if c.charge > 0 => c.pos = dest,
                    _ => return None,
                }
                steps += 1;
            }
        }
    }
    Some(steps)
}

type World = extern "C" fn(i32, i32, i32, i32, i32) -> i32;

#[unsafe(no_mangle)]
extern "C" fn wg_sculk_patch(
    count: i32,
    charge: i32,
    attempts: i32,
    spread: i32,
    growth: i32,
    cost: i32,
    radius: i32,
    world: World,
) -> i32 {
    if !(1..=32).contains(&count)
        || !(1..=500).contains(&charge)
        || !(1..=64).contains(&attempts)
        || !(0..=8).contains(&spread)
        || !(0..=8).contains(&growth)
        || !(1..=1000).contains(&cost)
        || !(0..24).contains(&radius)
    {
        return FAILED;
    }
    simulate(
        count,
        charge,
        attempts,
        spread,
        growth,
        cost,
        radius,
        |a, b, c, d, e| world(a, b, c, d, e),
    )
    .unwrap_or(FAILED)
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn order_delay_and_round_restart() {
        let mut log = vec![];
        let n = simulate(3, 10, 5, 1, 1, 50, 1, |op, i, pos, charge, flags| {
            if op == BEGIN {
                log.push((i, flags & 3, pos, charge));
                HALVE
            } else if i == 1 {
                DEAD
            } else {
                pos + 1
            }
        });
        assert_eq!(n, Some(14));
        assert_eq!(
            &log[..7],
            &[
                (0, 3, 0, 10),
                (1, 3, 0, 10),
                (2, 3, 0, 10),
                (0, 1, 1, 5),
                (2, 1, 1, 5),
                (0, 1, 2, 2),
                (2, 1, 2, 2)
            ]
        );
        assert_eq!(log[7], (0, 2, 0, 10));
    }
    #[test]
    fn charge_limits_and_growth() {
        let mut c = Cursor {
            pos: 0,
            charge: 10,
            decay: true,
        };
        assert_eq!(c.consume(GROW + 10, 50, 1), Some(false));
        assert_eq!(c.charge, 0);
        c.charge = 10;
        assert_eq!(c.consume(GROW + 9, 50, 1), Some(true));
        c.charge = 5;
        c.consume(DEFAULT, 50, 1);
        assert_eq!(c.charge, 5);
        c.consume(DEFAULT, 50, 1);
        assert_eq!(c.charge, 0);
        assert_eq!(penalty(0, 100, 1), 1);
        assert_eq!(penalty(0xe800, 101, 1), 50);
    }
    #[test]
    fn radius_includes_vertical_moves_on_the_edge() {
        assert_eq!(movement(0), Some((1 << 18) - 1));
        assert_eq!(movement(12).unwrap().count_ones(), 7);
        assert_eq!(movement(244).unwrap().count_ones(), 7);
        assert_eq!(movement(13), None);
    }
    #[test]
    fn full_mask_and_abort() {
        assert_eq!(
            simulate(32, 500, 64, 8, 8, 50, 1, |_, _, _, _, _| 0),
            Some(16384)
        );
        assert_eq!(
            simulate(32, 500, 64, 8, 8, 50, 1, |_, _, _, _, _| FAILED),
            None
        );
    }
}
