//! Packed local palettes in, first opaque position for six heightmap types out.
//! Java supplies current registry/tag predicate bits and commits stock heightmaps.
const NONE: i32 = i32::MIN;
const TYPES: usize = 6;
const COLS: usize = 16 * 16;

struct Section<'a> {
    bits: usize,
    flags: &'a [u8],
    data: &'a [i64],
}

impl Section<'_> {
    fn flags(&self, index: usize) -> Option<u8> {
        let slot = if self.bits == 0 {
            0
        } else {
            let per = 64 / self.bits;
            ((self.data[index / per] as u64 >> (index % per * self.bits))
                & ((1 << self.bits) - 1)) as usize
        };
        self.flags.get(slot).copied()
    }
}

fn prime(sections: &[Section<'_>], min_y: i32, top: usize, mask: u8, result: &mut [i32]) -> bool {
    result.fill(NONE);
    for x in 0..16 {
        for z in 0..16 {
            let col = x + z * 16;
            let mut pending = mask;
            for y in (0..top).rev() {
                let Some(set) = sections[y / 16].flags(col + (y & 15) * COLS) else {
                    return false;
                };
                let mut hit = set & pending;
                pending &= !hit;
                while hit != 0 {
                    let k = hit.trailing_zeros() as usize;
                    result[k * COLS + col] = min_y + 1 + y as i32;
                    hit &= hit - 1;
                }
                if pending == 0 {
                    break;
                }
            }
        }
    }
    true
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn wg_prime_heightmaps_v1(
    count: i32, min_y: i32, top: i32, mask: i32,
    bits: *const i32, palette_offsets: *const i32, palette_lengths: *const i32, data_offsets: *const i32,
    palette_masks: *const u8, n_palette: i32, packed: *const i64, n_packed: i32, out: *mut i32,
) -> i32 {
    if !(1..=64).contains(&count) || !(-4096..=4096).contains(&min_y) || top < 0 || top > count * 16
        || !(1..(1 << TYPES)).contains(&mask) || !(1..=16384).contains(&n_palette) || !(0..=262144).contains(&n_packed)
        || bits.is_null() || palette_offsets.is_null() || palette_lengths.is_null() || data_offsets.is_null()
        || palette_masks.is_null() || packed.is_null() || out.is_null()
    {
        return -1;
    }
    let masks = unsafe { std::slice::from_raw_parts(palette_masks, n_palette as usize) };
    if masks.iter().any(|p| *p >= 1 << TYPES) { return -1; }
    let words = unsafe { std::slice::from_raw_parts(packed, n_packed as usize) };
    let mut sections = Vec::with_capacity(count as usize);
    for s in 0..count as usize {
        let b = unsafe { *bits.add(s) };
        let base = unsafe { *palette_offsets.add(s) };
        let len = unsafe { *palette_lengths.add(s) };
        let d = unsafe { *data_offsets.add(s) };
        if !matches!(b, 0 | 4..=8) || base < 0 || d < 0 || !(1..=(1 << b)).contains(&len) {
            return -1;
        }
        let size = if b == 0 { 0 } else { 4096usize.div_ceil(64 / b as usize) };
        let Some(flags) = masks.get(base as usize..base as usize + len as usize) else { return -1; };
        let Some(data) = words.get(d as usize..d as usize + size) else { return -1; };
        sections.push(Section { bits: b as usize, flags, data });
    }
    let result = unsafe { std::slice::from_raw_parts_mut(out, TYPES * COLS) };
    if prime(&sections, min_y, top as usize, mask as u8, result) { 0 } else { -1 }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn same_column_may_resolve_multiple_types_at_different_levels() {
        let mut words = vec![0i64; 256];
        words[255] = 1 << 60; // x=15, z=15, y=15 only
        let sections = [Section { bits: 0, flags: &[2], data: &[] }, Section { bits: 4, flags: &[0, 1], data: &words }];
        let mut out = [0; TYPES * COLS];
        assert!(prime(&sections, -64, 32, 7, &mut out));
        assert_eq!(out[255], -32);
        assert_eq!(out[COLS + 255], -48);
        assert_eq!(out[2 * COLS + 255], NONE);
        assert_eq!(out[0], NONE);
        assert!(prime(&sections, -64, 31, 7, &mut out));
        assert_eq!(out[255], NONE);
    }

    #[test]
    fn a_bad_slot_after_partial_planning_cannot_be_committed() {
        let words = vec![2i64; 256];
        let sections = [Section { bits: 4, flags: &[0, 1], data: &words }];
        let mut out = [0; TYPES * COLS];
        assert!(!prime(&sections, 0, 16, 1, &mut out));
    }
}
