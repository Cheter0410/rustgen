//! MC 26.3 terrain density next to old chunks, using an ordered snapshot of
//! Blender's two maps. Alpha/offset slots can also read the game's quart grid.
use crate::noise::Volume;

const COLUMNS: usize = 16;
const NO_VALUE: f32 = f32::MAX;

struct Chunk<'a> {
    x: i32,
    z: i32,
    min_y: i32,
    columns: [&'a [i32]; COLUMNS],
}

impl<'a> Chunk<'a> {
    fn read(data: &mut &'a [i32]) -> Option<Self> {
        let &[x, z, min_y, ref rest @ ..] = *data else {
            return None;
        };
        *data = rest;
        let mut columns = [&[] as &[i32]; COLUMNS];
        for column in &mut columns {
            let n = usize::try_from(*data.first()?).ok()?;
            (*column, *data) = data.get(1..)?.split_at_checked(n)?;
        }
        Some(Self {
            x,
            z,
            min_y,
            columns,
        })
    }

    fn direct(&self, x: i32, y: i32, z: i32) -> f32 {
        if y == self.min_y {
            return 0.1;
        }
        let x = x.wrapping_sub(self.x.wrapping_mul(4));
        let z = z.wrapping_sub(self.z.wrapping_mul(4));
        let index = if x == 4 || z == 4 {
            11 + x - z
        } else if x == 0 || z == 0 {
            3 - x + z
        } else {
            return NO_VALUE;
        };
        let iy = y.wrapping_sub(self.min_y.wrapping_add(1));
        self.columns
            .get(index as usize)
            .and_then(|col| col.get(iy as usize))
            .map_or(NO_VALUE, |&bits| f32::from_bits(bits as u32) * 0.1)
    }
}

/// Module-private wire: header [direct chunk count, ordered density chunk count],
/// then each chunk [x, z, min density cell y, 16 × [column size, raw f32 bits...]].
/// Never sort the density list or columns: Java accumulates in this order.
pub(super) struct Snapshot<'a> {
    direct: Vec<Chunk<'a>>,
    density: Vec<Chunk<'a>>,
}

impl<'a> Snapshot<'a> {
    pub(super) fn parse(data: &'a [i32]) -> Option<Self> {
        let &[ndirect, ndensity, ref tail @ ..] = data else {
            return None;
        };
        let mut rest = tail;
        fn chunks<'a>(count: i32, data: &mut &'a [i32]) -> Option<Vec<Chunk<'a>>> {
            let n = usize::try_from(count).ok()?;
            if n > data.len() / (3 + COLUMNS) {
                return None;
            }
            (0..n).map(|_| Chunk::read(data)).collect()
        }
        let direct = chunks(ndirect, &mut rest)?;
        let density = chunks(ndensity, &mut rest)?;
        rest.is_empty().then_some(Self { direct, density })
    }

    fn blend(&self, bx: i32, by: i32, bz: i32, value: f32) -> f32 {
        let (x, y, z) = (bx >> 2, by / 8, bz >> 2);
        let (cx, cz) = (x >> 2, z >> 2);
        let (edge_x, edge_z) = (x & 3 == 0, z & 3 == 0);
        // At overlapping boundaries vanilla checks this section, then diagonal,
        // west, and north, not the iteration order of the weighted map.
        for (sx, sz, enabled) in [
            (cx, cz, true),
            (cx - 1, cz - 1, edge_x && edge_z),
            (cx - 1, cz, edge_x),
            (cx, cz - 1, edge_z),
        ] {
            if enabled
                && let Some(chunk) = self
                    .direct
                    .iter()
                    .find(|chunk| chunk.x == sx && chunk.z == sz)
            {
                let v = chunk.direct(x, y, z);
                if v != NO_VALUE {
                    return v;
                }
            }
        }
        let mut weight = 0.0;
        let mut sum = 0.0;
        let mut closest = f64::INFINITY;
        for chunk in &self.density {
            let (start_x, start_z) = (chunk.x.wrapping_mul(4), chunk.z.wrapping_mul(4));
            if !(-2..=6).contains(&x.wrapping_sub(start_x))
                || !(-2..=6).contains(&z.wrapping_sub(start_z))
            {
                continue;
            }
            for (i, col) in chunk.columns.iter().enumerate() {
                let i = i as i32;
                let (dx, dz) = if i < 7 {
                    ((3 - i).max(0), (i - 3).max(0))
                } else {
                    let j = i - 7;
                    (j.min(4), (8 - j).min(4))
                };
                let dx = x.wrapping_sub(start_x.wrapping_add(dx)) as f32;
                let dz = z.wrapping_sub(start_z.wrapping_add(dz)) as f32;
                if dx.abs() > 2.0 || dz.abs() > 2.0 {
                    continue;
                }
                // iterateDensities covers [y - 1, y + 1), ascending.
                for iy in [y - 1, y] {
                    let Some(&bits) =
                        col.get(iy.wrapping_sub(chunk.min_y.wrapping_add(1)) as usize)
                    else {
                        continue;
                    };
                    let dy = ((y - iy) * 2) as f32;
                    let d = ((dx * dx + dy * dy + dz * dz) as f64).sqrt() as f32 as f64;
                    if d > 2.0 {
                        continue;
                    }
                    closest = closest.min(d);
                    let w = 1.0 / (d * d * d * d);
                    sum += (f32::from_bits(bits as u32) * 0.1) as f64 * w;
                    weight += w;
                }
            }
        }
        if closest == f64::INFINITY {
            return value;
        }
        let old = sum / weight;
        let alpha = (closest / 3.0).clamp(0.0, 1.0);
        (old + alpha * (value as f64 - old)) as f32
    }

    pub(super) fn apply(&self, v: &Volume, out: &mut [f32]) {
        let mut i = 0;
        for z in 0..v.size[2] {
            for x in 0..v.size[0] {
                for y in 0..v.size[1] {
                    let pos = |axis: usize, at: i32| {
                        v.min[axis].wrapping_add(at.wrapping_mul(v.step[axis]))
                    };
                    out[i] = self.blend(pos(0, x), pos(1, y), pos(2, z), out[i]);
                    i += 1;
                }
            }
        }
    }
}

/// Sample existing vanilla alpha or offset values without per-point Java
/// callbacks. Outside its captured grid vanilla calculates a new blend; this
/// prototype returns a checked miss rather than pretending that edge is flat.
pub(super) fn sample_quart_grid(grid: &[i32], v: &Volume, out: &mut [f32]) -> Option<()> {
    let [min_x, min_z, size_x, size_z, raw @ ..] = grid else {
        return None;
    };
    let (nx, nz) = (
        usize::try_from(*size_x).ok()?,
        usize::try_from(*size_z).ok()?,
    );
    let n = nx.checked_mul(nz)?;
    let raw = raw.get(..n)?;
    let mut i = 0;
    for z in 0..v.size[2] {
        let qz =
            ((v.min[2].wrapping_add(z.wrapping_mul(v.step[2]))) >> 2).wrapping_sub(*min_z) as usize;
        for x in 0..v.size[0] {
            let qx = ((v.min[0].wrapping_add(x.wrapping_mul(v.step[0]))) >> 2).wrapping_sub(*min_x)
                as usize;
            if qx >= nx || qz >= nz {
                return None;
            }
            let end = i + v.size[1] as usize;
            out.get_mut(i..end)?
                .fill(f32::from_bits(raw[qx + qz * nx] as u32));
            i = end;
        }
    }
    Some(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn rejects_truncated_snapshot_and_out_of_grid() {
        for data in [vec![], vec![-1, 0], vec![1, 0], vec![0, 0, 42]] {
            assert!(Snapshot::parse(&data).is_none());
        }
        let v = Volume {
            min: [-4, -8, 3],
            step: [4, 32, 1],
            size: [2, 2, 1],
        };
        let mut out = [123.0; 4];
        assert!(
            sample_quart_grid(&[-1, 0, 1, 1, (-0.0f32).to_bits() as i32], &v, &mut out).is_none()
        );
        let valid = [
            -1,
            0,
            2,
            1,
            (-0.0f32).to_bits() as i32,
            7.0f32.to_bits() as i32,
        ];
        assert!(sample_quart_grid(&valid, &v, &mut out).is_some());
        assert_eq!(
            out.map(f32::to_bits),
            [-0.0f32, -0.0, 7.0, 7.0].map(f32::to_bits)
        );
    }
}
