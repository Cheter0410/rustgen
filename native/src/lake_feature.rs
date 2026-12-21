//! Original 26.3 LakeFeature. The complete independent ellipsoid draw array
//! is supplied in one call. Only live world/provider operations cross back.
type Pos = [i32; 3];
type LakeIo = extern "C" fn(op: i32, x: i32, y: i32, z: i32) -> i32;
const FLUID: i32 = 0;
const SHELL_STATE: i32 = 1;
const CAN_PLACE: i32 = 2;
const CAN_REPLACE: i32 = 3;
const WRITE_AIR: i32 = 4;
const WRITE_FLUID: i32 = 5;
const BARRIER: i32 = 6;
const BARRIER_COIN: i32 = 7;
const SOLID: i32 = 8;
const CAN_BARRIER: i32 = 9;
const WRITE_BARRIER: i32 = 10;
const WATER: i32 = 11;
const SHOULD_FREEZE: i32 = 12;
const WRITE_ICE: i32 = 13;
const LIQUID: i32 = 1;
const SOLID_FLAG: i32 = 2;
const SAME_FLUID: i32 = 4;

const fn index(x: usize, y: usize, z: usize) -> usize {
    (x * 16 + z) * 8 + y
}

fn cells() -> impl Iterator<Item = (usize, usize, usize)> {
    (0..16).flat_map(|x| (0..16).flat_map(move |z| (0..8).map(move |y| (x, y, z))))
}

struct Mask([bool; 2048]);

impl Mask {
    fn from_samples(samples: &[[f64; 6]]) -> Self {
        let mut fill = [false; 2048];
        for &[a, b, c, d, e, f] in samples {
            let rx = a * 6.0 + 3.0;
            let ry = b * 4.0 + 2.0;
            let rz = c * 6.0 + 3.0;
            let cx = d * (16.0 - rx - 2.0) + 1.0 + rx / 2.0;
            let cy = e * (8.0 - ry - 4.0) + 2.0 + ry / 2.0;
            let cz = f * (16.0 - rz - 2.0) + 1.0 + rz / 2.0;
            for x in 1..15 {
                let dx = (x as f64 - cx) / (rx / 2.0);
                for z in 1..15 {
                    let dz = (z as f64 - cz) / (rz / 2.0);
                    for y in 1..7 {
                        let dy = (y as f64 - cy) / (ry / 2.0);
                        if dx * dx + dy * dy + dz * dz < 1.0 {
                            fill[index(x, y, z)] = true;
                        }
                    }
                }
            }
        }
        Self(fill)
    }

    fn inside(&self, x: usize, y: usize, z: usize) -> bool {
        self.0[index(x, y, z)]
    }

    fn shell(&self, x: usize, y: usize, z: usize) -> bool {
        !self.inside(x, y, z)
            && ((x < 15 && self.inside(x + 1, y, z))
                || (x > 0 && self.inside(x - 1, y, z))
                || (z < 15 && self.inside(x, y, z + 1))
                || (z > 0 && self.inside(x, y, z - 1))
                || (y < 7 && self.inside(x, y + 1, z))
                || (y > 0 && self.inside(x, y - 1, z)))
    }
}

fn place(
    base: Pos,
    samples: &[[f64; 6]],
    mut io: impl FnMut(i32, Pos) -> Option<i32>,
) -> Option<bool> {
    let mask = Mask::from_samples(samples);
    let pos = |x: usize, y: usize, z: usize| {
        [
            base[0].wrapping_add(x as i32),
            base[1].wrapping_add(y as i32),
            base[2].wrapping_add(z as i32),
        ]
    };
    io(FLUID, base)?;
    for (x, y, z) in cells().filter(|&(x, y, z)| mask.shell(x, y, z)) {
        let p = pos(x, y, z);
        let state = io(SHELL_STATE, p)?;
        if (y >= 4 && (state & LIQUID) != 0)
            || (y < 4 && (state & (SOLID_FLAG | SAME_FLUID)) == 0)
            || io(CAN_PLACE, p)? == 0
        {
            return Some(false);
        }
    }
    for (x, y, z) in cells().filter(|&(x, y, z)| mask.inside(x, y, z)) {
        let p = pos(x, y, z);
        if io(CAN_REPLACE, p)? != 0 {
            io(if y >= 4 { WRITE_AIR } else { WRITE_FLUID }, p)?;
        }
    }
    if io(BARRIER, base)? != 0 {
        for (x, y, z) in cells().filter(|&(x, y, z)| mask.shell(x, y, z)) {
            let p = pos(x, y, z);
            if (y < 4 || io(BARRIER_COIN, p)? != 0)
                && io(SOLID, p)? != 0
                && io(CAN_BARRIER, p)? != 0
            {
                io(WRITE_BARRIER, p)?;
            }
        }
    }
    if io(WATER, base)? != 0 {
        // This is all 256 water-level positions, not just the mask or its shell.
        for x in 0..16 {
            for z in 0..16 {
                let p = pos(x, 4, z);
                if io(SHOULD_FREEZE, p)? != 0 && io(CAN_REPLACE, p)? != 0 {
                    io(WRITE_ICE, p)?;
                }
            }
        }
    }
    Some(true)
}

/// sampled points to count contiguous six-double tuples for the duration of
/// the call (3 independent radii followed by 3 independent centers each).
/// Negative callback status is terminal. Return 0/1 as the original feature.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn wg_lake_feature_v1(
    x: i32,
    y: i32,
    z: i32,
    sampled: *const [f64; 6],
    count: i32,
    io: Option<LakeIo>,
) -> i32 {
    let Some(io) = io else { return -1 };
    if !(4..=7).contains(&count) || sampled.is_null() {
        return -1;
    }
    let samples = unsafe { std::slice::from_raw_parts(sampled, count as usize) };
    place([x, y, z], samples, |op, [x, y, z]| {
        let value = io(op, x, y, z);
        (value >= 0).then_some(value)
    })
    .map_or(-1, i32::from)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn failed_shell_cannot_mutate_or_sample_barrier() {
        let sample = [[0.5; 6]; 4];
        let mut first = true;
        let mut shell = 0;
        assert_eq!(
            place([0; 3], &sample, |op, _| {
                if first {
                    assert_eq!(op, FLUID);
                    first = false;
                    return Some(0);
                }
                match op {
                    SHELL_STATE => {
                        shell += 1;
                        Some(SOLID_FLAG)
                    }
                    CAN_PLACE => Some(0),
                    _ => panic!("attempt after rejecting the first shell state"),
                }
            }),
            Some(false)
        );
        assert_eq!(shell, 1);
    }

    #[test]
    fn water_freezes_all_columns_after_fill_and_empty_barrier() {
        let sample = [[0.5; 6]; 4];
        let mut writes = 0;
        let mut freeze = 0;
        assert_eq!(
            place([-32, 60, -17], &sample, |op, p| match op {
                SHELL_STATE => Some(SOLID_FLAG),
                CAN_PLACE | CAN_REPLACE => Some(1),
                FLUID | BARRIER => Some(0),
                WRITE_AIR | WRITE_FLUID => {
                    writes += 1;
                    Some(0)
                }
                WATER => Some(1),
                SHOULD_FREEZE => {
                    assert!(writes > 0);
                    assert_eq!(p[1], 64);
                    freeze += 1;
                    Some(0)
                }
                _ => panic!("unexpected write or barrier"),
            }),
            Some(true)
        );
        assert_eq!(freeze, 256);
    }
}
