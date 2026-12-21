//! Stock 26.3 base-height / base-column scan, descending and short-circuiting.
use crate::surface::ERR_BAD_INPUT;

const MAX_HEIGHT: i32 = 4096;
const DEFAULT: u8 = 0;
const AIR: u8 = 1;
const LAVA: u8 = 2;
const SEA: u8 = 3;
const LIVE_AQUIFER: i32 = -1;
const CALLBACK_FAILED: i32 = -10;

fn fixed_material(y: i32, density: f32, sea: i32) -> u8 {
    if density > 0.0 {
        DEFAULT
    } else if y < sea.min(-54) {
        LAVA
    } else if y < sea {
        SEA
    } else {
        AIR
    }
}

fn scan(start: i32, size: i32, mut at: impl FnMut(i32, i32) -> i32) -> i32 {
    for i in (0..size).rev() {
        match at(i, start.wrapping_add(i)) {
            0 => {}
            1 => return i + 1,
            _ => return CALLBACK_FAILED,
        }
    }
    0
}

/// Returns 0 for no hit, or the winning one-based column index. For the live
/// aquifer, only the next examined cell crosses the callback and gets sampled.
/// A verified fixed aquifer can supply either a callback or a material array.
/// # Safety
/// Non-null arrays must span `size` elements, be aligned and not alias. Any
/// callback must remain valid on this thread for the call and cannot unwind.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn wg_noise_column_scan_v1(
    start: i32,
    size: i32,
    sea: i32,
    densities: *const f32,
    output: *mut u8,
    callback: Option<unsafe extern "C" fn(i32, i32, i32) -> i32>,
) -> i32 {
    if !(1..=MAX_HEIGHT).contains(&size) {
        return ERR_BAD_INPUT;
    }
    if densities.is_null() {
        let Some(callback) = callback else {
            return ERR_BAD_INPUT;
        };
        if !output.is_null() {
            return ERR_BAD_INPUT;
        }
        return scan(start, size, |i, y| unsafe { callback(i, y, LIVE_AQUIFER) });
    }
    let values = unsafe { std::slice::from_raw_parts(densities, size as usize) };
    match (output.is_null(), callback) {
        (true, Some(callback)) => scan(start, size, |i, y| unsafe {
            callback(i, y, fixed_material(y, values[i as usize], sea) as i32)
        }),
        (false, None) => {
            let output = unsafe { std::slice::from_raw_parts_mut(output, size as usize) };
            scan(start, size, |i, y| {
                output[i as usize] = fixed_material(y, values[i as usize], sea);
                0
            })
        }
        _ => ERR_BAD_INPUT,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn fixed_picker_preserves_java_thresholds_zeros_nan_and_negative_sea() {
        assert_eq!(fixed_material(-55, 0.0, 63), LAVA);
        assert_eq!(fixed_material(-54, -0.0, 63), SEA);
        assert_eq!(fixed_material(62, f32::NAN, 63), SEA);
        assert_eq!(fixed_material(63, f32::NAN, 63), AIR);
        assert_eq!(fixed_material(-130, f32::INFINITY, -100), DEFAULT);
        assert_eq!(fixed_material(-101, f32::NEG_INFINITY, -100), LAVA);
        assert_eq!(fixed_material(-100, 0.0, -100), AIR);
    }

    #[test]
    fn original_first_hit_and_failure_never_look_at_the_next_cell() {
        for (terminal, expected) in [(1, 5), (-1, CALLBACK_FAILED)] {
            let mut calls = Vec::new();
            let result = scan(-64, 8, |i, y| {
                calls.push((i, y));
                if i == 4 { terminal } else { 0 }
            });
            assert_eq!(result, expected);
            assert_eq!(calls, [(7, -57), (6, -58), (5, -59), (4, -60)]);
        }
    }

    #[test]
    fn output_covers_every_cell_or_rejects_before_writing() {
        let densities = [1.0, -1.0, 0.0, -1.0];
        let mut output = [255; 4];
        assert_eq!(
            unsafe {
                wg_noise_column_scan_v1(-55, 0, -52, densities.as_ptr(), output.as_mut_ptr(), None)
            },
            ERR_BAD_INPUT,
        );
        assert_eq!(output, [255; 4]);
        assert_eq!(
            unsafe {
                wg_noise_column_scan_v1(-55, 4, -52, densities.as_ptr(), output.as_mut_ptr(), None)
            },
            0,
        );
        assert_eq!(output, [DEFAULT, SEA, SEA, AIR]);
    }
}
