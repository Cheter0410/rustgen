//! Original BlendingData old density samples. Ground/shape reads remain synchronous.
use crate::surface::ERR_BAD_INPUT;

const MAX_CELLS: i32 = 512;
const CALLBACK_FAILED: i32 = -10;

fn read(ground: &mut impl FnMut() -> i32) -> Result<f32, i32> {
    match ground() {
        0 => Ok(-1.0),
        1 => Ok(1.0),
        _ => Err(CALLBACK_FAILED),
    }
}

fn seven(ground: &mut impl FnMut() -> i32) -> Result<f32, i32> {
    let mut total = 0.0;
    for _ in 0..7 {
        total += read(ground)?;
    }
    Ok(total)
}

fn apply_surface(out: &mut [f32], min_cell: i32, surface: i32) {
    let offset = surface.div_euclid(8).wrapping_sub(min_cell);
    if offset < 0 || offset as usize >= out.len() - 1 {
        return;
    }
    // Java uses the signed float remainder, not floorMod, even for negative Y.
    let fraction = ((surface as f32 + 0.5) % 8.0) / 8.0;
    let ratio = (1.0 - fraction) / fraction;
    let scale = ratio.max(1.0) * 0.25;
    out[offset as usize + 1] = -ratio / scale;
    out[offset as usize] = 1.0 / scale;
}

fn visit(
    out: &mut [f32],
    min_cell: i32,
    surface: i32,
    mut ground: impl FnMut() -> i32,
) -> Result<(), i32> {
    out.fill(-1.0);
    let mut previous = seven(&mut ground)?;
    for i in (0..out.len() - 1).rev() {
        let center = read(&mut ground)?;
        let next = seven(&mut ground)?;
        out[i] = ((previous + center) + next) / 15.0;
        previous = next;
    }
    apply_surface(out, min_cell, surface);
    Ok(())
}

/// Replace only the original per-column arithmetic. The calling Java object
/// decrements its original position and tests ground on each requested sample.
/// # Safety
/// `out` must store `cells` initialized/writeable floats; the callback must run
/// synchronously on this thread and not unwind through the foreign boundary.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn wg_old_blending_density_v1(
    cells: i32,
    min_cell: i32,
    surface: i32,
    out: *mut f32,
    ground: Option<unsafe extern "C" fn() -> i32>,
) -> i32 {
    let Some(ground) = ground else {
        return ERR_BAD_INPUT;
    };
    if !(2..=MAX_CELLS).contains(&cells)
        || out.is_null()
        || !(-1_048_576..=1_048_576).contains(&surface)
    {
        return ERR_BAD_INPUT;
    }
    let mut staging = [0.0; MAX_CELLS as usize];
    let staging = &mut staging[..cells as usize];
    if let Err(failure) = visit(staging, min_cell, surface, || unsafe { ground() }) {
        return failure;
    }
    unsafe { std::ptr::copy_nonoverlapping(staging.as_ptr(), out, cells as usize) };
    0
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn averaging_reads_exactly_seven_then_eight_per_written_cell() {
        let mut count = 0;
        let mut out = [0.0; 4];
        assert_eq!(
            visit(&mut out, -3, 303, || {
                count += 1;
                i32::from(count % 3 == 0)
            }),
            Ok(())
        );
        assert_eq!(count, 31);
        assert_eq!(
            out.map(f32::to_bits),
            [-5.0_f32 / 15.0, -5.0 / 15.0, -5.0 / 15.0, -1.0].map(f32::to_bits)
        );
    }

    #[test]
    fn negative_surface_uses_java_signed_remainder_and_inclusive_cell_index() {
        let mut out = [-1.0; 4];
        apply_surface(&mut out, -3, -7);
        assert_eq!(out[0], -1.0);
        assert_eq!(out[1], -1.0);
        assert_eq!(out[2], 4.0);
        assert_eq!(
            out[3].to_bits(),
            (4.0_f32 * (1.8125_f32 / 0.8125_f32)).to_bits()
        );
    }

    #[test]
    fn failure_stops_at_the_first_original_read() {
        let mut count = 0;
        let mut out = [0.0; 5];
        assert_eq!(
            visit(&mut out, -3, -7, || {
                count += 1;
                if count == 11 { -1 } else { 1 }
            }),
            Err(CALLBACK_FAILED)
        );
        assert_eq!(count, 11);
    }
}
