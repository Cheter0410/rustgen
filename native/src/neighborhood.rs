//! Sculk reads in a WorldGenRegion. Inspect only the current section. For
//! neighbours outside it the corresponding bits stay clear (ask Minecraft).
//! Bits 0..18: cannot replace. 19..37: forbidden support. 38..56: not sculk.
//! Order is the same as ChargeCursor, with the origin appended at index 18.

const fn offsets() -> [(i32, i32); 19] {
    let mut result = [(0, 0); 19];
    let mut i = 0;
    let mut n = 0;
    while n < 27 {
        let x = n % 3 - 1;
        let y = n / 3 % 3 - 1;
        let z = n / 9 - 1;
        if n != 13 && x * y * z == 0 {
            // Each coordinate occupies its own byte. Detect overflow and
            // underflow before using linear section indices.
            result[i] = (x + 16 * z + 256 * y, x + (z << 8) + (y << 16));
            i += 1;
        }
        n += 1;
    }
    result
}
const OFFSETS: [(i32, i32); 19] = offsets();
// Spread the three class bits into the target, support and movement planes.
const PLANES: [u64; 8] = [
    0,
    1,
    1 << 19,
    (1 << 19) | 1,
    1 << 38,
    (1 << 38) | 1,
    (1 << 38) | (1 << 19),
    (1 << 38) | (1 << 19) | 1,
];

#[inline(always)]
fn scan<const BITS: usize>(data: &[u64], flags: &[u8; 256], center: i32) -> u64 {
    let per = 64 / BITS;
    let xyz = (center & 15) | ((center & 240) << 4) | ((center & 3840) << 8);
    // With a one-block margin no neighbour can cross a section face.
    let interior = ((xyz + 0x010101) | (xyz - 0x010101)) & 0xf0f0f0 == 0;
    let mut result = 0;
    for (i, &(d, delta)) in OFFSETS.iter().enumerate() {
        if !interior && (xyz + delta) & 0xf0f0f0 != 0 {
            continue;
        }
        let index = (center + d) as usize;
        let id = (data[index / per] >> (index % per * BITS)) & ((1 << BITS) - 1);
        result |= PLANES[(flags[id as usize] & 7) as usize] << i;
    }
    result
}

/// # Safety
/// Caller passes len packed words and 256 flag bytes, valid only during this
/// critical FFM call. The flags of any unknown palette ids must be zero.
#[unsafe(no_mangle)]
unsafe extern "C" fn wg_sculk_neighborhood(
    words: *const u64,
    len: i32,
    bits: i32,
    center: i32,
    flags: *const [u8; 256],
) -> u64 {
    if !(0..4096).contains(&center)
        || !(4..=8).contains(&bits)
        || len as usize != 4096usize.div_ceil(64 / bits as usize)
    {
        return 0;
    }
    let data = unsafe { std::slice::from_raw_parts(words, len as usize) };
    let flags = unsafe { &*flags };
    match bits {
        4 => scan::<4>(data, flags, center),
        5 => scan::<5>(data, flags, center),
        6 => scan::<6>(data, flags, center),
        7 => scan::<7>(data, flags, center),
        8 => scan::<8>(data, flags, center),
        _ => 0,
    }
}

#[test]
fn every_center_and_width_matches_scalar_xyz() {
    let flags = std::array::from_fn(|i| (i ^ (i >> 3)) as u8 & 7);
    for bits in 4..=8 {
        let per = 64 / bits;
        let mut words = vec![0u64; 4096usize.div_ceil(per)];
        let value = |i: usize| (i * 37 + i / 16 + i / 256) & ((1 << bits) - 1);
        for i in 0..4096 {
            words[i / per] |= (value(i) as u64) << (i % per * bits);
        }
        for center in 0..4096 {
            let at = |x: i32, y: i32, z: i32| {
                if [x, y, z].iter().all(|v| (0..16).contains(v)) {
                    flags[value((y * 256 + z * 16 + x) as usize)]
                } else {
                    0
                }
            };
            let mut cells = Vec::new();
            for z in -1..=1 {
                for y in -1..=1 {
                    for x in -1..=1 {
                        if x * y * z == 0 && (x, y, z) != (0, 0, 0) {
                            cells.push(at(
                                center % 16 + x,
                                center / 256 + y,
                                (center / 16) % 16 + z,
                            ));
                        }
                    }
                }
            }
            cells.push(flags[value(center as usize)]);
            let mask = unsafe {
                wg_sculk_neighborhood(
                    words.as_ptr(),
                    words.len() as i32,
                    bits as i32,
                    center,
                    &flags,
                )
            };
            for (i, v) in cells.iter().enumerate() {
                for b in 0..3 {
                    assert_eq!((mask >> (i + b * 19)) & 1, u64::from((v >> b) & 1));
                }
            }
        }
    }
}
