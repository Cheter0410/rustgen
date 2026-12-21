//! Feature batches. Both entry points borrow heap arrays only for one critical FFM call.

/// Direction order is DOWN, UP, NORTH, SOUTH, WEST, EAST. Each group of three
/// encodes the first-match choices for a source face and perpendicular direction.
/// Mask 64 is a non-vein source (any face is valid).
fn spread(mask: u32, out: &mut [i32; 72]) -> usize {
    let mut n = 0;
    for face in 0..6 {
        for toward in 0..6 {
            if face / 2 == toward / 2
                || (mask != 64 && (mask & (1 << face) == 0 || mask & (1 << toward) != 0))
            {
                continue;
            }
            // Low three bits: target face. Next two triples: optional offsets (one-based).
            let plane = (toward + 1) << 3;
            out[n] = toward;
            out[n + 1] = face | plane;
            out[n + 2] = (toward ^ 1) | plane | ((face + 1) << 6);
            n += 3;
        }
    }
    n
}

/// # Safety
/// Output is writable for 72 ints.
#[unsafe(no_mangle)]
unsafe extern "C" fn wg_sculk_plan(mask: u32, out: *mut [i32; 72]) -> i32 {
    if mask > 64 {
        return -1;
    }
    spread(mask, unsafe { &mut *out }) as i32
}

/// # Safety
/// Words has len entries. Positions contains count triples, output has count slots.
/// Gather only the contiguous prefix in one section. BitStorage never splits an
/// entry across words. Do not retain any pointer after returning to Java.
#[unsafe(no_mangle)]
unsafe extern "C" fn wg_palette_run(
    words: *const u64,
    len: usize,
    bits: u32,
    positions: *const [i32; 3],
    count: usize,
    output: *mut i32,
) -> i32 {
    if !(1..=32).contains(&bits) || count == 0 || count > 16384
        || words.is_null() || positions.is_null() || output.is_null()
    {
        return 0;
    }
    // Java's block-state local palettes are 4–8 bits. Its global registry
    // usually uses 14–16. Make their strides constant so the packed-word
    // lookup does not divide by the dynamic entries-per-word at every point.
    unsafe {
        match bits {
            4 => palette_prefix::<4>(words, len, positions, count, output, bits),
            5 => palette_prefix::<5>(words, len, positions, count, output, bits),
            6 => palette_prefix::<6>(words, len, positions, count, output, bits),
            7 => palette_prefix::<7>(words, len, positions, count, output, bits),
            8 => palette_prefix::<8>(words, len, positions, count, output, bits),
            14 => palette_prefix::<14>(words, len, positions, count, output, bits),
            15 => palette_prefix::<15>(words, len, positions, count, output, bits),
            16 => palette_prefix::<16>(words, len, positions, count, output, bits),
            _ => palette_prefix::<0>(words, len, positions, count, output, bits),
        }
    }
}

#[inline(always)]
unsafe fn palette_prefix<const WIDTH: u32>(
    words: *const u64,
    length: usize,
    positions: *const [i32; 3],
    count: usize,
    output: *mut i32,
    wire_bits: u32,
) -> i32 {
    let bits = (if WIDTH == 0 { wire_bits } else { WIDTH }) as usize;
    let per = 64 / bits;
    if length != 4096usize.div_ceil(per) {
        return 0;
    }
    let words = unsafe { std::slice::from_raw_parts(words, length) };
    let positions = unsafe { std::slice::from_raw_parts(positions, count) };
    let [a, b, c] = positions[0];
    let mask = (1u64 << bits) - 1;
    for (i, &[x, y, z]) in positions.iter().enumerate() {
        if ((a ^ x) | (b ^ y) | (c ^ z)) & !15 != 0 {
            return i as i32;
        }
        let index = ((x & 15) | ((z & 15) << 4) | ((y & 15) << 8)) as usize;
        let word = index / per;
        let shift = (index - word * per) * bits;
        // The section-local coordinates create exactly a 12-bit index;
        // the entry validated words.len() == ceil(4096 / per).
        let packed = unsafe { *words.get_unchecked(word) };
        unsafe { output.add(i).write(((packed >> shift) & mask) as i32) };
    }
    positions.len() as i32
}

#[test]
fn plans() {
    let mut out = [0; 72];
    assert_eq!(spread(0, &mut out), 0);
    assert_eq!(spread(63, &mut out), 0);
    assert_eq!(spread(64, &mut out), 72);
    assert_eq!(spread(1, &mut out), 12);
    assert_eq!(&out[..3], &[2, 24, 91]);
}

#[test]
fn padded_palette_and_negative_section_boundary() {
    let pos = [[-16, 0, 0], [-4, 0, 0], [-1, 15, 15], [0, 15, 15]];
    for bits in 1..=32 {
        let per = 64 / bits as usize;
        let mut words = vec![0u64; 4096usize.div_ceil(per)];
        for i in [12, 4095] {
            words[i / per] |= 1 << (i % per * bits as usize);
        }
        let mut output = [-1; 4];
        let n = unsafe {
            wg_palette_run(
                words.as_ptr(),
                words.len(),
                bits,
                pos.as_ptr(),
                4,
                output.as_mut_ptr(),
            )
        };
        assert_eq!(n, 3);
        assert_eq!(output, [0, 1, 1, -1]);
    }
}


#[test]
fn packed_read_widths_match_every_slot_and_stop_before_cross_axis_suffix() {
    const SENTINEL: i32 = -98;
    let origins: [[i32; 3]; 6] = [
        [-16, 0, -32], [0, -16, 32], [16, -32, -16],
        [i32::MIN, 0, 0], [0, i32::MAX & !15, 0], [0, -16, i32::MAX & !15],
    ];
    for bits in 1usize..=32 {
        let step = 64 / bits;
        let mask = (1u64 << bits) - 1;
        let mut words = vec![0u64; 4096usize.div_ceil(step)];
        let values: Vec<i32> = (0..4096).map(|i| ((i as u64 * 1_682_179_171 + 19) & mask) as i32).collect();
        for (i, &value) in values.iter().enumerate() {
            words[i / step] |= ((value as u64) & mask) << ((i % step) * bits);
        }
        for (axis_case, origin) in origins.iter().copied().enumerate() {
            let mut positions = Vec::with_capacity(values.len() + 2);
            let mut expected = Vec::with_capacity(values.len());
            for n in 0..4096 {
                let i = (n * 1859 + 4095) % 4096;
                positions.push([origin[0] + (i & 15), origin[1] + (i >> 8), origin[2] + ((i >> 4) & 15)]);
                expected.push(values[i as usize]);
            }
            let mut next_section = positions[0];
            let axis = axis_case % 3;
            next_section[axis] = origin[axis].wrapping_add(16);
            positions.push(next_section);
            positions.push(positions[0]);
            let mut actual = vec![SENTINEL; positions.len()];
            let n = unsafe { wg_palette_run(words.as_ptr(), words.len(), bits as u32,
                positions.as_ptr(), positions.len(), actual.as_mut_ptr()) };
            assert_eq!(n as usize, expected.len());
            assert_eq!(actual[..n as usize], expected);
            assert_eq!(actual[n as usize..], [SENTINEL, SENTINEL]);
            assert_eq!(unsafe { wg_palette_run(words.as_ptr(), words.len() - 1, bits as u32,
                positions.as_ptr(), positions.len(), actual.as_mut_ptr()) }, 0);
            assert_eq!(actual[n as usize..], [SENTINEL, SENTINEL]);
        }
    }
}
