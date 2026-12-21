//! Vanilla 26.3 carver recipes before ellipsoid generation.

use super::{Ellipsoid, MAX_OUTPUT, Shape, plan};
use crate::surface::{ERR_BAD_INPUT, ERR_UNSUPPORTED};

pub(super) fn room(
    e: Ellipsoid,
    thickness: f32,
    vertical_multiplier: f64,
    floor: f64,
    out: &mut [i32],
) -> Result<usize, i32> {
    if !thickness.is_finite()
        || thickness < 0.0
        || !vertical_multiplier.is_finite()
        || vertical_multiplier <= 0.0
    {
        return Err(ERR_UNSUPPORTED);
    }
    // Mth.sin(1.5707963705062866D) is exactly +1.0F in the stock 26.3 table.
    let horizontal_radius = 1.5 + f64::from(thickness);
    plan(
        Ellipsoid {
            x: e.x + 1.0,
            horizontal_radius,
            vertical_radius: horizontal_radius * vertical_multiplier,
            ..e
        },
        Shape::Cave { floor },
        out,
    )
}

/// Plans the room branch of `CaveWorldCarver.carve`. Coordinates, thickness and
/// vertical multiplier are those already drawn by the caller; no RNG is touched.
/// The output uses the same ordered span format as `wg_carve_ellipsoid_v1`.
///
/// # Safety
/// `out` must be writable and contain `out_len` elements.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn wg_cave_room_v1(
    chunk_min_x: i32,
    chunk_min_z: i32,
    chunk_middle_x: i32,
    chunk_middle_z: i32,
    output_min_y: i32,
    output_max_y: i32,
    x: f64,
    y: f64,
    z: f64,
    thickness: f32,
    vertical_multiplier: f64,
    floor: f64,
    out: *mut i32,
    out_len: i32,
) -> i32 {
    if out.is_null() || out_len < 0 || out_len as usize > MAX_OUTPUT || out_len % 4 != 0 {
        return ERR_BAD_INPUT;
    }
    let output = unsafe { std::slice::from_raw_parts_mut(out, out_len as usize) };
    let e = Ellipsoid {
        chunk_min_x,
        chunk_min_z,
        chunk_middle_x,
        chunk_middle_z,
        output_min_y,
        output_max_y,
        x,
        y,
        z,
        horizontal_radius: 0.0,
        vertical_radius: 0.0,
    };
    room(e, thickness, vertical_multiplier, floor, output).map_or_else(|err| err, |n| n as i32)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn room_uses_shifted_center_and_gates_bad_provider_values() {
        let e = Ellipsoid {
            chunk_min_x: -16,
            chunk_min_z: 32,
            chunk_middle_x: -8,
            chunk_middle_z: 40,
            output_min_y: -20,
            output_max_y: 40,
            x: -8.5,
            y: 2.0,
            z: 40.5,
            horizontal_radius: 0.0,
            vertical_radius: 0.0,
        };
        let mut output = [0; 2048];
        let n = room(e, 2.0, 0.5, -0.7, &mut output).unwrap();
        assert!(
            output[..4 * n]
                .chunks_exact(4)
                .any(|r| r[0] == 11 && r[1] == 8)
        );
        assert!(!output[..4 * n].chunks_exact(4).any(|r| r[0] == 4));
        output.fill(79);
        assert_eq!(
            room(e, 2.0, f64::NAN, -1.0, &mut output),
            Err(ERR_UNSUPPORTED)
        );
        assert!(output.iter().all(|&v| v == 79));
    }
}
