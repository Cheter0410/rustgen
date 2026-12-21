//! Decode stock CarvingMask's X-major, Z-inner column bitset. This does not
//! inspect the chunk, run material rules, or call a Java visitor.

use super::MAX_HEIGHT;
use crate::surface::{ERR_BAD_INPUT, ERR_OVERFLOW};

fn next(words: &[u64], from: usize, limit: usize, set: bool) -> usize {
    if from >= limit {
        return limit;
    }
    let mut word = from / 64;
    let bits = |i| {
        let value = words.get(i).copied().unwrap_or(0);
        if set { value } else { !value }
    };
    let mut candidates = bits(word) & (u64::MAX << (from % 64));
    loop {
        if candidates != 0 {
            return (word * 64 + candidates.trailing_zeros() as usize).min(limit);
        }
        word += 1;
        if word * 64 >= limit || (set && word >= words.len()) {
            return limit;
        }
        candidates = bits(word);
    }
}

fn decode(min_y: i32, height: usize, words: &[u64], out: &mut [i32]) -> Result<usize, i32> {
    if !(1..=MAX_HEIGHT).contains(&height)
        || min_y.checked_add(height as i32 - 1).is_none()
        || out.len() % 4 != 0
    {
        return Err(ERR_BAD_INPUT);
    }
    let count = 256 * height;
    if words.len() > count / 64 {
        return Err(ERR_BAD_INPUT);
    }

    let mut from = 0;
    let mut n = 0;
    loop {
        let start = next(words, from, count, true);
        if start == count {
            return Ok(n);
        }
        let end = next(words, start, count, false);
        let mut at = start;
        while at < end {
            let column = at / height;
            let offset = column * height;
            let next_column = (offset + height).min(end);
            let low = min_y + (at - offset) as i32;
            let high = min_y + (next_column - 1 - offset) as i32;
            let span = [(column >> 4) as i32, (column & 15) as i32, low, high];
            out.get_mut(n * 4..n * 4 + 4)
                .ok_or(ERR_OVERFLOW)?
                .copy_from_slice(&span);
            n += 1;
            at = next_column;
        }
        from = end;
    }
}

/// Decode exactly the ordered inclusive spans produced by CarvingMask.visit.
/// Returns a span count, or a negative error that invalidates the whole output.
///
/// # Safety
/// Words and output must be disjoint and accessible for the provided element counts.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn wg_carving_mask_spans_v1(
    min_y: i32,
    height: i32,
    words: *const u64,
    words_len: i32,
    out: *mut i32,
    out_len: i32,
) -> i32 {
    if !(1..=MAX_HEIGHT as i32).contains(&height)
        || words_len < 0
        || out_len < 0
        || words_len as usize > (height as usize * 256).div_ceil(64)
        || out_len as usize > (height as usize).div_ceil(2) * 256 * 4
        || (words_len != 0 && words.is_null())
        || (out_len != 0 && out.is_null())
    {
        return ERR_BAD_INPUT;
    }
    let words = if words_len == 0 {
        &[]
    } else {
        unsafe { std::slice::from_raw_parts(words, words_len as usize) }
    };
    let out = if out_len == 0 {
        &mut []
    } else {
        unsafe { std::slice::from_raw_parts_mut(out, out_len as usize) }
    };
    decode(min_y, height as usize, words, out).map_or_else(|err| err, |n| n as i32)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn encode(bits: &[bool]) -> Vec<u64> {
        let mut words = vec![0; bits.len().div_ceil(64)];
        for (i, &bit) in bits.iter().enumerate() {
            if bit {
                words[i / 64] |= 1 << (i % 64);
            }
        }
        while words.last() == Some(&0) {
            words.pop();
        }
        words
    }

    #[test]
    fn split_across_word_and_xz_column_boundaries() {
        let h = 65;
        let mut bits = vec![false; 256 * h];
        bits[62..132].fill(true);
        bits[16 * h - 2..16 * h + 3].fill(true);
        let mut output = [0; 32];
        let n = decode(-64, h, &encode(&bits), &mut output).unwrap();
        assert_eq!(
            output[..4 * n],
            [
                0, 0, -2, 0, 0, 1, -64, 0, 0, 2, -64, -63, 0, 15, -1, 0, 1, 0, -64, -62,
            ]
        );
    }

    #[test]
    fn matches_naive_column_scan_for_sparse_and_dense_masks() {
        let mut state = 721_u64;
        for height in [1, 15, 31, 63, 64, 65, 127, 191, 383, 384, 385] {
            for scale in [1, 5, 127, 250, 255] {
                let mut bits = vec![false; height * 256];
                for b in &mut bits {
                    state = state.wrapping_mul(6364136223846793005).wrapping_add(1);
                    *b = (state >> 56) < scale;
                }
                let mut expected = Vec::new();
                for (c, column) in bits.chunks_exact(height).enumerate() {
                    let mut y = 0;
                    while y < height {
                        if !column[y] {
                            y += 1;
                            continue;
                        }
                        let lo = y;
                        while y < height && column[y] {
                            y += 1;
                        }
                        expected.extend([
                            (c / 16) as i32,
                            (c % 16) as i32,
                            lo as i32 - 77,
                            y as i32 - 78,
                        ]);
                    }
                }
                let mut output = vec![0; expected.len()];
                let n = decode(-77, height, &encode(&bits), &mut output).unwrap();
                assert_eq!(n * 4, expected.len());
                assert_eq!(output, expected);
            }
        }
    }

    #[test]
    fn rejects_bad_bounds_and_short_output() {
        assert_eq!(decode(0, 2, &[1], &mut []), Err(ERR_OVERFLOW));
        assert_eq!(decode(i32::MAX, 2, &[1], &mut [0; 4]), Err(ERR_BAD_INPUT));
        assert_eq!(decode(0, 1, &[0; 5], &mut [0; 4]), Err(ERR_BAD_INPUT));
        assert_eq!(decode(0, 1, &[], &mut []), Ok(0));
    }
}
