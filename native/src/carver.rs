//! Standalone vanilla 26.3 carver geometry. This plans writes; it does not
//! touch a chunk or apply material/aquifer rules.

use crate::surface::{ERR_BAD_INPUT, ERR_OVERFLOW, ERR_UNSUPPORTED};

mod canyon_recipe;
mod border_ticks;
mod old_blending_columns;
mod old_blending_density;
mod full_recipe;
mod mask_spans;
mod material;
mod neighbors;
mod old_chunk_distance;
mod old_biome;
mod recipe;
mod tunnel;
mod source_seed;
pub use source_seed::{wg_carver_source_seed_v1, wg_carver_start_v1};
pub use full_recipe::wg_cave_recipe_v1;
pub use canyon_recipe::wg_canyon_recipe_v1;

const MAX_HEIGHT: usize = 4096;
const MAX_OUTPUT: usize = 256 * MAX_HEIGHT * 4;

#[derive(Clone, Copy)]
struct Ellipsoid {
    chunk_min_x: i32,
    chunk_min_z: i32,
    chunk_middle_x: i32,
    chunk_middle_z: i32,
    output_min_y: i32,
    output_max_y: i32,
    x: f64,
    y: f64,
    z: f64,
    horizontal_radius: f64,
    vertical_radius: f64,
}

#[derive(Clone, Copy)]
enum Shape<'a> {
    Cave { floor: f64 },
    Canyon { min_gen_y: i32, width_by_height: &'a [f32] },
}

fn floor_to_int(x: f64) -> Result<i32, i32> {
    // Outside this range Java's narrowing and subsequent integer arithmetic
    // can wrap. Keep that case on the Java path instead of approximating it.
    if !x.is_finite() || x < i32::MIN as f64 || x > i32::MAX as f64 {
        return Err(ERR_UNSUPPORTED);
    }
    Ok(x.floor() as i32)
}

fn axis_bounds(center: f64, radius: f64, chunk_min: i32) -> Result<(i32, i32), i32> {
    let low = floor_to_int(center - radius)?.checked_sub(chunk_min).and_then(|x| x.checked_sub(1));
    let high = floor_to_int(center + radius)?.checked_sub(chunk_min);
    Ok((low.ok_or(ERR_UNSUPPORTED)?.max(0), high.ok_or(ERR_UNSUPPORTED)?.min(15)))
}

fn push_run(out: &mut [i32], n: &mut usize, x: i32, z: i32, bottom: i32, top: i32) -> Result<(), i32> {
    let start = *n * 4;
    out.get_mut(start..start + 4).ok_or(ERR_OVERFLOW)?.copy_from_slice(&[x, z, bottom, top]);
    *n += 1;
    Ok(())
}

fn plan(e: Ellipsoid, shape: Shape<'_>, out: &mut [i32]) -> Result<usize, i32> {
    let Ellipsoid { chunk_min_x, chunk_min_z, chunk_middle_x, chunk_middle_z, output_min_y,
        output_max_y, x, y, z, horizontal_radius: hr, vertical_radius: vr } = e;
    if ![x, y, z, hr, vr].iter().all(|v| v.is_finite()) || hr <= 0.0 || vr <= 0.0
        || chunk_min_x.checked_add(15).is_none() || chunk_min_z.checked_add(15).is_none() {
        return Err(ERR_UNSUPPORTED);
    }
    let max_delta = 16.0 + hr * 2.0;
    if (x - f64::from(chunk_middle_x)).abs() > max_delta || (z - f64::from(chunk_middle_z)).abs() > max_delta {
        return Ok(0);
    }
    let (xmin, xmax) = axis_bounds(x, hr, chunk_min_x)?;
    let (zmin, zmax) = axis_bounds(z, hr, chunk_min_z)?;
    let ymin = floor_to_int(y - vr)?.checked_sub(1).ok_or(ERR_UNSUPPORTED)?.max(output_min_y);
    let ymax = floor_to_int(y + vr)?.checked_add(1).ok_or(ERR_UNSUPPORTED)?.min(output_max_y);
    if xmin > xmax || zmin > zmax || ymin >= ymax {
        return Ok(0);
    }
    let height = (i64::from(ymax) - i64::from(ymin)) as usize;
    if height > MAX_HEIGHT {
        return Err(ERR_UNSUPPORTED);
    }

    // A cave floor rejects a suffix of the descending Y loop. Cache the
    // exact Y term once; its arithmetic is independent of X and Z.
    let mut small = [0.0; 128];
    let mut large = Vec::new();
    let y_term = if height <= small.len() { &mut small[..height] } else {
        large.resize(height, 0.0);
        &mut large[..]
    };
    let widths = match shape {
        Shape::Cave { floor } => {
            if !floor.is_finite() { return Err(ERR_UNSUPPORTED); }
            for (i, dst) in y_term.iter_mut().enumerate() {
                let dy = (f64::from(ymax - i as i32) - 0.5 - y) / vr;
                *dst = if dy <= floor { f64::INFINITY } else { dy * dy };
            }
            None
        }
        Shape::Canyon { min_gen_y, width_by_height } => {
            // Java's checker indexes widths[y - minGenY - 1].
            let first = i64::from(ymin) - i64::from(min_gen_y);
            let first = usize::try_from(first).map_err(|_| ERR_UNSUPPORTED)?;
            let widths = width_by_height.get(first..first.checked_add(height).ok_or(ERR_UNSUPPORTED)?)
                .ok_or(ERR_UNSUPPORTED)?;
            if !widths.iter().all(|v| v.is_finite() && *v >= 1.0) { return Err(ERR_UNSUPPORTED); }
            for (i, dst) in y_term.iter_mut().enumerate() {
                let dy = (f64::from(ymax - i as i32) - 0.5 - y) / vr;
                *dst = dy * dy / 6.0;
            }
            Some(widths)
        }
    };

    let mut n = 0;
    for xi in xmin..=xmax {
        let xd = (f64::from(chunk_min_x + xi) + 0.5 - x) / hr;
        let xx = xd * xd;
        for zi in zmin..=zmax {
            let zd = (f64::from(chunk_min_z + zi) + 0.5 - z) / hr;
            let zz = zd * zd;
            let horizontal = xx + zz;
            if horizontal >= 1.0 { continue; }
            let mut top = None;
            for (i, &yy) in y_term.iter().enumerate() {
                // Do not reassociate: cave's Java formula is (X² + Y²) + Z²,
                // while canyon uses (X² + Z²)*width + Y²/6.
                let d = if let Some(w) = widths { horizontal * f64::from(w[height - 1 - i]) + yy }
                    else { (xx + yy) + zz };
                let world_y = ymax - i as i32;
                if d < 1.0 {
                    if top.is_none() { top = Some(world_y); }
                } else if let Some(high) = top.take() {
                    push_run(out, &mut n, xi, zi, world_y + 1, high)?;
                }
            }
            if let Some(high) = top {
                push_run(out, &mut n, xi, zi, ymin + 1, high)?;
            }
        }
    }
    Ok(n)
}

/// Return a count of inclusive `(x,z,bottomY,topY)` runs, in vanilla emission
/// order (X, Z, descending Y). Negative status means ignore the output and
/// use Java. `kind=0` is cave; `kind=1` is canyon. Caller owns all buffers.
///
/// # Safety
/// For canyon, `width` points to `width_len` readable floats. `out` points to
/// `out_len` writable ints, disjoint from `width`; they are not retained.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn wg_carve_ellipsoid_v1(
    kind: i32, chunk_min_x: i32, chunk_min_z: i32, chunk_middle_x: i32, chunk_middle_z: i32,
    output_min_y: i32, output_max_y: i32, x: f64, y: f64, z: f64,
    horizontal_radius: f64, vertical_radius: f64, floor: f64, min_gen_y: i32,
    width: *const f32, width_len: i32, out: *mut i32, out_len: i32,
) -> i32 {
    if out.is_null() || out_len < 0 || out_len as usize > MAX_OUTPUT || out_len % 4 != 0 {
        return ERR_BAD_INPUT;
    }
    let shape = match kind {
        0 => Shape::Cave { floor },
        1 if !width.is_null() && width_len > 0 && width_len as usize <= MAX_HEIGHT => Shape::Canyon {
            min_gen_y,
            width_by_height: unsafe { std::slice::from_raw_parts(width, width_len as usize) },
        },
        _ => return ERR_UNSUPPORTED,
    };
    let out = unsafe { std::slice::from_raw_parts_mut(out, out_len as usize) };
    let e = Ellipsoid { chunk_min_x, chunk_min_z, chunk_middle_x, chunk_middle_z, output_min_y,
        output_max_y, x, y, z, horizontal_radius, vertical_radius };
    plan(e, shape, out).map_or_else(|err| err, |n| n as i32)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn example() -> Ellipsoid {
        Ellipsoid { chunk_min_x: 0, chunk_min_z: 0, chunk_middle_x: 8, chunk_middle_z: 8,
            output_min_y: -3, output_max_y: 4, x: 8.5, y: 0.5, z: 8.5,
            horizontal_radius: 2.0, vertical_radius: 2.0 }
    }

    fn expand(out: &[i32], len: usize) -> Vec<(i32, i32, i32)> {
        out[..4 * len].chunks_exact(4).flat_map(|run| (run[2]..=run[3]).rev()
            .map(|y| (run[0], y, run[1]))).collect()
    }

    #[test]
    fn cave_floors_limits_and_exact_radius_are_strict() {
        let mut out = [0; 1024];
        let len = plan(example(), Shape::Cave { floor: 0.0 }, &mut out).unwrap();
        let points = expand(&out, len);
        assert!(points.contains(&(8, 2, 8)));
        assert!(!points.contains(&(8, 1, 8)), "equal to cave floor");
        assert!(!points.contains(&(8, 3, 8)), "equal to vertical radius");
        assert!(!points.contains(&(10, 2, 8)), "equal to horizontal radius");
        let clipped = Ellipsoid { output_min_y: 2, ..example() };
        assert_eq!(plan(clipped, Shape::Cave { floor: 0.0 }, &mut out), Ok(0));
    }

    #[test]
    fn canyon_holes_preserve_descending_order() {
        let mut out = [0; 1024];
        let widths = [1.0, 4.0, 1.0, 4.0, 1.0, 4.0, 1.0, 4.0];
        let shape = Shape::Canyon { min_gen_y: -4, width_by_height: &widths };
        let len = plan(example(), shape, &mut out).unwrap();
        let points = expand(&out, len);
        let ys: Vec<_> = points.iter().filter(|&&(x, _, z)| x == 9 && z == 8).map(|p| p.1).collect();
        assert_eq!(ys, [3, 1, -1]);
    }

    #[test]
    fn rejects_bad_storage_or_non_vanilla_numbers() {
        let mut out = [0; 1024];
        assert_eq!(plan(example(), Shape::Cave { floor: -1.0 }, &mut []), Err(ERR_OVERFLOW));
        let bad = Ellipsoid { vertical_radius: f64::NAN, ..example() };
        assert_eq!(plan(bad, Shape::Cave { floor: 0.0 }, &mut out), Err(ERR_UNSUPPORTED));
        let shape = Shape::Canyon { min_gen_y: -4, width_by_height: &[1.0; 2] };
        assert_eq!(plan(example(), shape, &mut out), Err(ERR_UNSUPPORTED));
        let far = Ellipsoid { x: 10_000.0, ..example() };
        assert_eq!(plan(far, Shape::Cave { floor: -1.0 }, &mut out), Ok(0));
    }
}
