//! The 26.3 MaterialSystem clay band construction, including the order and
//! shape of calls to the caller's RNG. Values are Java-mapped palette slots.

const COUNT: usize = 192;
const TERRACOTTA: u8 = 0;
const ORANGE: u8 = 1;
const YELLOW: u8 = 2;
const BROWN: u8 = 3;
const RED: u8 = 4;
const WHITE: u8 = 5;
const LIGHT_GRAY: u8 = 6;
const INT: i32 = 0;
const INCLUSIVE: i32 = 1;
const BOOLEAN: i32 = 2;

type Draw = extern "C" fn(kind: i32, a: i32, b: i32) -> i32;

fn generated(mut draw: impl FnMut(i32, i32, i32) -> i32) -> Option<[u8; COUNT]> {
    let mut request = |kind, a, b| {
        let value = draw(kind, a, b);
        let valid = match kind {
            INT => (0..a).contains(&value),
            INCLUSIVE => (a..=b).contains(&value),
            BOOLEAN => (0..=1).contains(&value),
            _ => false,
        };
        valid.then_some(value as usize)
    };
    let mut bands = [TERRACOTTA; COUNT];
    let mut k = 0;
    while k < COUNT {
        k += request(INT, 5, 0)? + 1;
        if k < COUNT {
            bands[k] = ORANGE;
        }
        k += 1;
    }
    for (min_width, color) in [(1, YELLOW), (2, BROWN), (1, RED)] {
        let stripes = request(INCLUSIVE, 6, 15)?;
        for _ in 0..stripes {
            let width = min_width + request(INT, 3, 0)?;
            let y = request(INT, COUNT as i32, 0)?;
            bands[y..(y + width).min(COUNT)].fill(color);
        }
    }
    let white_bands = request(INCLUSIVE, 9, 15)?;
    k = 0;
    for _ in 0..white_bands {
        if k >= COUNT {
            break;
        }
        bands[k] = WHITE;
        // Java checks k - 1 > 0, not >= 0; the RNG is not called when false.
        if k > 1 && request(BOOLEAN, 0, 0)? != 0 {
            bands[k - 1] = LIGHT_GRAY;
        }
        if k + 1 < COUNT && request(BOOLEAN, 0, 0)? != 0 {
            bands[k + 1] = LIGHT_GRAY;
        }
        // The terminal step draws as well, even when the loop cannot run again.
        k += request(INT, 16, 0)? + 4;
    }
    Some(bands)
}

/// Restores no RNG state on failure. The callback already owns any draws.
/// No palette output is published unless all 192 entries were built.
///
/// # Safety
/// `out` points to a writable buffer of exactly `len` bytes for this invocation.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn wg_clay_bands_v1(draw: Option<Draw>, out: *mut u8, len: i32) -> i32 {
    let Some(draw) = draw else { return -1 };
    if out.is_null() || len != COUNT as i32 {
        return -1;
    }
    let Some(bands) = generated(|op, a, b| draw(op, a, b)) else {
        return -2;
    };
    unsafe { out.copy_from_nonoverlapping(bands.as_ptr(), COUNT) };
    COUNT as i32
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn refuses_partial_arrays_without_consuming_rng() {
        extern "C" fn any(_op: i32, _a: i32, _b: i32) -> i32 {
            -1
        }
        let mut out = [42; COUNT];
        assert_eq!(
            unsafe { wg_clay_bands_v1(None, out.as_mut_ptr(), COUNT as i32) },
            -1
        );
        assert_eq!(
            unsafe { wg_clay_bands_v1(Some(any), out.as_mut_ptr(), 191) },
            -1
        );
        assert_eq!(
            unsafe { wg_clay_bands_v1(Some(any), out.as_mut_ptr(), COUNT as i32) },
            -2
        );
        assert_eq!(out, [42; COUNT]);
    }

    #[test]
    fn clips_stripes_before_the_end_and_preserves_edge_draw_order() {
        let mut draws = Vec::new();
        let bands = generated(|op, a, b| {
            draws.push((op, a, b));
            match (op, a) {
                (INT, 192) => 191,
                (INT, 16) => 15,
                (INT, _) => a - 1,
                (INCLUSIVE, _) => b,
                (BOOLEAN, _) => 1,
                _ => unreachable!(),
            }
        })
        .unwrap();
        assert_eq!(bands[0], WHITE);
        assert_eq!(bands[1], LIGHT_GRAY);
        assert_eq!(bands[190], WHITE);
        assert_eq!(bands[191], LIGHT_GRAY);
        let i = draws.iter().position(|p| *p == (INCLUSIVE, 9, 15)).unwrap();
        assert_eq!(draws[i + 1], (BOOLEAN, 0, 0)); // no nonexistent left neighbor
        assert_eq!(draws[i + 2], (INT, 16, 0));
        assert_eq!(draws.last(), Some(&(INT, 16, 0)));
    }
}
