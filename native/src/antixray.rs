//! Re-encode a block section for a chunk packet with a larger palette.
//!
//! With Anti-Xray installed, rustgen keeps the server's block palettes free of Anti-Xray's preset (fake ore)
//! states and only adds them while a chunk packet is written. The section data then has to be repacked from the
//! server palette's bit width to the packet palette's bit width, translating every palette index through `remap`.
//! Layout is `SimpleBitStorage`: `64 / bits` values per long, low bits first, values never span two longs.

/// Repack `count` values of `src_bits` bits from `src` into `dst` with `dst_bits` bits, mapping each value `v` to
/// `remap[v]`. `src_bits == 0` means a single-value section (every value is index 0). Returns 0, or -1 on bad input.
///
/// # Safety
/// `src` must hold `src_len` longs, `remap` `remap_len` ints and `dst` `dst_len` longs, all valid for the call.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn wg_ax_repack_v1(
    src: *const i64,
    src_len: i32,
    src_bits: i32,
    remap: *const i32,
    remap_len: i32,
    dst: *mut i64,
    dst_len: i32,
    dst_bits: i32,
    count: i32,
) -> i32 {
    if !(0..=32).contains(&src_bits) || !(1..=32).contains(&dst_bits) || count < 0 || remap_len < 1 {
        return -1;
    }
    let count = count as usize;
    let remap = unsafe { std::slice::from_raw_parts(remap, remap_len as usize) };
    let dst = unsafe { std::slice::from_raw_parts_mut(dst, dst_len as usize) };
    let dst_bits = dst_bits as u32;
    let dst_per = (64 / dst_bits) as usize;
    if dst.len() < count.div_ceil(dst_per) {
        return -1;
    }
    let dst_mask = if dst_bits == 64 { u64::MAX } else { (1u64 << dst_bits) - 1 };
    if src_bits == 0 {
        let v = remap[0] as u64 & dst_mask;
        let mut word = 0u64;
        for k in 0..dst_per {
            word |= v << (k as u32 * dst_bits);
        }
        let full = count / dst_per;
        for w in dst.iter_mut().take(full) {
            *w = word as i64;
        }
        let rest = count % dst_per;
        if rest > 0 {
            dst[full] = (word & ((1u64 << (rest as u32 * dst_bits)) - 1)) as i64;
        }
        return 0;
    }
    let src = unsafe { std::slice::from_raw_parts(src, src_len as usize) };
    let src_bits = src_bits as u32;
    let src_per = (64 / src_bits) as usize;
    if src.len() < count.div_ceil(src_per) {
        return -1;
    }
    let src_mask = (1u64 << src_bits) - 1;
    let mut out = 0u64;
    let mut out_k = 0usize;
    let mut out_w = 0usize;
    let mut i = 0usize;
    for &word in src {
        let word = word as u64;
        let n = src_per.min(count - i);
        for k in 0..n {
            let v = ((word >> (k as u32 * src_bits)) & src_mask) as usize;
            let Some(&m) = remap.get(v) else { return -1 };
            out |= (m as u64 & dst_mask) << (out_k as u32 * dst_bits);
            out_k += 1;
            if out_k == dst_per {
                dst[out_w] = out as i64;
                out_w += 1;
                out = 0;
                out_k = 0;
            }
        }
        i += n;
        if i == count {
            break;
        }
    }
    if out_k > 0 {
        dst[out_w] = out as i64;
    }
    0
}

#[cfg(test)]
mod tests {
    use super::*;

    fn pack(values: &[u32], bits: u32) -> Vec<i64> {
        let per = (64 / bits) as usize;
        let mut out = vec![0i64; values.len().div_ceil(per)];
        for (i, &v) in values.iter().enumerate() {
            out[i / per] |= ((v as u64) << ((i % per) as u32 * bits)) as i64;
        }
        out
    }

    #[test]
    fn repack_matches_simple_bit_storage() {
        let values: Vec<u32> = (0..4096u32).map(|i| (i * 7 + i / 13) % 11).collect();
        let remap: Vec<i32> = (0..11).map(|v| (v * 3 + 2) as i32).collect();
        for (sb, db) in [(4, 6), (4, 5), (5, 8), (1, 6), (6, 15)] {
            let vals: Vec<u32> = values.iter().map(|v| v % (1 << sb)).collect();
            let rm: Vec<i32> = (0..(1 << sb)).map(|v| remap[v as usize % 11] % (1 << db)).collect();
            let src = pack(&vals, sb);
            let expect = pack(&vals.iter().map(|&v| rm[v as usize] as u32).collect::<Vec<_>>(), db);
            let mut dst = vec![0i64; expect.len()];
            let rc = unsafe {
                wg_ax_repack_v1(src.as_ptr(), src.len() as i32, sb as i32, rm.as_ptr(), rm.len() as i32,
                    dst.as_mut_ptr(), dst.len() as i32, db as i32, 4096)
            };
            assert_eq!(rc, 0);
            assert_eq!(dst, expect, "{sb}->{db}");
        }
        let mut dst = vec![0i64; 4096usize.div_ceil(10)];
        let rc = unsafe { wg_ax_repack_v1(std::ptr::null(), 0, 0, [5i32].as_ptr(), 1, dst.as_mut_ptr(), dst.len() as i32, 6, 4096) };
        assert_eq!(rc, 0);
        assert_eq!(dst, pack(&[5u32; 4096], 6));
    }
}
