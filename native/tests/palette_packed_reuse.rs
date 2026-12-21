use std::ptr::null_mut;
use rustgen::{palette::build_sections, surface::*};

const CELLS: usize = 4096;
const SENTINEL: i32 = -9912;
const WORD_SENTINEL: i64 = -77;
const END: i32 = 4096;

#[derive(Clone)]
struct Section {
    bits: usize,
    palette: Vec<i32>,
    words: Vec<i64>,
    changes: Vec<(usize, i32)>,
}

fn per_word(bits: usize) -> usize {
    64 / bits
}

fn write_int(proof: &mut Vec<u8>, value: i32) {
    proof.extend(value.to_le_bytes());
}

fn make_words(bits: usize, ids: impl Fn(usize) -> i32) -> Vec<i64> {
    if bits == 0 {
        return vec![];
    }
    let per = per_word(bits);
    let mask = (1u64 << bits) - 1;
    let mut words = vec![u64::MAX; CELLS.div_ceil(per)];
    // Set deliberately nonzero ignored padding as an older exported store may
    // contain; the old packer clears it for all touched non-four-bit sections.
    for i in 0..CELLS {
        let word = &mut words[i / per];
        let shift = (i % per) * bits;
        *word = (*word & !(mask << shift)) | ((ids(i) as u64 & mask) << shift);
    }
    words.into_iter().map(|w| w as i64).collect()
}

fn existing(bits: usize, flavor: usize) -> Section {
    let cap = 1usize << bits;
    let len = match flavor {
        0 => cap,
        1 => cap / 2,
        2 => cap,
        _ => cap / 2,
    };
    let mut palette: Vec<_> = (0..len)
        .map(|x| ((x * 17 + bits * 51) & 2047) as i32)
        .collect();
    if flavor == 3 {
        palette[8] = palette[1]; // Old representation may encode repeated states.
    }
    let per = per_word(bits);
    let words = make_words(bits, |i| {
        if i < 16 * per {
            ((i / per + 7) % len) as i32
        } else {
            ((i * 103 + i / 11) % len) as i32
        }
    });
    let mut changes = vec![
        (0, palette[1]),
        (per - 1, spare(bits)),
        (per, palette[4]),
        (per + 1, palette[5]),
        (CELLS - 1, palette[len - 1]),
        (0, palette[3]),
    ];
    if flavor == 0 || flavor == 3 {
        changes[1].1 = palette[7];
    }
    for j in 0..339 {
        let at = (j * 7919 + bits * 39) & (CELLS - 1);
        let replace = if flavor == 1 && j % 17 == 0 {
            spare(bits) + (j % 3) as i32
        } else {
            palette[(j * 39 + j / 16) % len]
        };
        changes.push((at, replace));
    }
    Section {
        bits,
        palette,
        words,
        changes,
    }
}

fn spare(bits: usize) -> i32 {
    3000 + bits as i32 * 3
}

fn global(bits: usize, flavor: usize) -> Section {
    let per = per_word(bits);
    let limit = ((1u64 << bits) - 1).min(4095) as usize;
    let words = make_words(bits, |i| ((i * 103 + i / 27 + flavor) & limit) as i32);
    let mut changes = vec![
        (0, 7),
        (per - 1, limit as i32),
        (per, 23),
        (CELLS - 1, 0),
        (0, 99),
    ];
    for j in 0..287 {
        changes.push(((j * 337 + flavor) & (CELLS - 1), ((j * 17 + j / 9) & limit) as i32));
    }
    Section {
        bits,
        palette: vec![],
        words,
        changes,
    }
}

fn singleton(value: i32, changes: Vec<(usize, i32)>) -> Section {
    Section {
        bits: 0,
        palette: vec![value],
        words: vec![],
        changes,
    }
}

fn block_table(global_bits: u32) -> BlockTable {
    let mut flags: Vec<u8> = (0..4096)
        .map(|v| {
            match v % 9 {
                0 => F_AIR | F_TICK_BLOCK,
                1 => F_TICK_BLOCK,
                2 => F_FLUID,
                3 => F_FLUID | F_TICK_FLUID,
                4 => F_TICK_BLOCK | F_FLUID | F_TICK_FLUID,
                _ => 0,
            }
        })
        .collect();
    flags[0] = F_AIR | F_AIR_BLOCK;
    BlockTable {
        flags,
        block_of: vec![],
        hm_flags: vec![],
        global_bits,
    }
}

fn exercise(
    sections: &[Section],
    table: &BlockTable,
    count_enabled: bool,
    cap_override: Option<(i32, i32)>,
    expected: Result<(), i32>,
    proof: &mut Vec<u8>,
) -> (usize, usize) {
    let n = sections.len();
    let mut bits = vec![];
    let mut pal_offsets = vec![];
    let mut lengths = vec![];
    let mut data_offsets = vec![];
    let mut palettes = vec![];
    let mut old_words = vec![];
    let mut all_changes = vec![];
    let source_limit = n * CELLS;
    for section in sections {
        bits.push(section.bits as i32);
        pal_offsets.push(palettes.len() as i32);
        lengths.push(section.palette.len() as i32);
        data_offsets.push(old_words.len() as i32);
        palettes.extend(section.palette.iter().copied());
        old_words.extend(section.words.iter().copied());
    }
    // Interleave different sections, rather than supplying an already bucketed
    // change list. For an individual section the original relative order stays.
    for i in 0..sections.iter().map(|s| s.changes.len()).max().unwrap_or(0) {
        for (s, section) in sections.iter().enumerate().rev() {
            if let Some(&(position, value)) = section.changes.get(i) {
                all_changes.extend([((s * CELLS + position).min(source_limit)) as i32, value]);
            }
        }
    }
    let reference_palettes = palettes.clone();
    let reference_words = old_words.clone();
    let inp = SecIn {
        count: n as i32,
        height: (n * 16) as i32,
        bits: bits.as_ptr(),
        pal_off: pal_offsets.as_ptr(),
        pal_len: lengths.as_ptr(),
        data_off: data_offsets.as_ptr(),
        pal_ids: palettes.as_ptr(),
        data: old_words.as_ptr(),
    };
    let (mut kind, mut po, mut pl, mut datao) = (
        vec![SENTINEL; n],
        vec![SENTINEL; n],
        vec![SENTINEL; n],
        vec![SENTINEL; n],
    );
    let mut counts = vec![SENTINEL; 4 + 4 * n];
    let mut pal = vec![SENTINEL; n * 256];
    let mut data = vec![WORD_SENTINEL; n * 2048];
    let out = SecOut {
        counts: if count_enabled { counts.as_mut_ptr() } else { null_mut() },
        kind: kind.as_mut_ptr(),
        pal_off: po.as_mut_ptr(),
        pal_len: pl.as_mut_ptr(),
        data_off: datao.as_mut_ptr(),
        pal: pal.as_mut_ptr(),
        pal_cap: cap_override.map_or(pal.len() as i32, |(p, _)| p),
        data: data.as_mut_ptr(),
        data_cap: cap_override.map_or(data.len() as i32, |(_, d)| d),
    };
    let result = unsafe { build_sections(&inp, &out, table, &all_changes) };
    assert_eq!(result, expected);
    assert_eq!(palettes, reference_palettes, "input palette must be untouched");
    assert_eq!(old_words, reference_words, "input storage must be untouched");
    write_int(proof, result.err().unwrap_or(0));
    if result.is_err() {
        return (0, 0);
    }
    assert_eq!(&counts[..4], &[SENTINEL; 4]);
    let mut used_p = 0;
    let mut used_w = 0;
    for s in 0..n {
        if sections[s].changes.is_empty() {
            assert_eq!((kind[s], po[s], pl[s], datao[s]), (SEC_UNCHANGED, SENTINEL, SENTINEL, SENTINEL));
        } else {
            let bits = (kind[s] >> 16) as usize;
            let per = if bits == 0 { usize::MAX } else { per_word(bits) };
            let num_words = if bits == 0 { 0 } else { CELLS.div_ceil(per) };
            assert_eq!((po[s], datao[s]), (used_p as i32, used_w as i32));
            used_p += pl[s] as usize;
            if num_words != 0 {
                for (i, word) in data[used_w..used_w + num_words].iter().enumerate() {
                    let used = per.min(CELLS - i * per) * bits;
                    let mask = u64::MAX >> (64 - used);
                    assert_eq!((*word as u64) & !mask, 0, "storage/tail padding was not canonical");
                }
            }
            if count_enabled && pl[s] == 0 {
                assert_eq!(&counts[4 + 4 * s..8 + 4 * s], &[-1, 0, 0, 0], "global Java recount sentinel changed");
            }
            used_w += num_words;
        }
        for item in [kind[s], po[s], pl[s], datao[s]] {
            write_int(proof, item);
        }
        for &count in &counts[4 + 4 * s..8 + 4 * s] {
            write_int(proof, count);
        }
    }
    for &id in &pal[..used_p] {
        write_int(proof, id);
    }
    for &word in &data[..used_w] {
        proof.extend(word.to_le_bytes());
    }
    (used_p, used_w)
}

#[test]
fn exact_ordered_section_storage_and_counts_match_the_benchmark_base() {
    let mut proof = vec![];
    let mut sections = vec![
        Section {
            changes: Vec::new(),
            ..existing(5, 0)
        },
        singleton(14, vec![(0, 14), (CELLS - 1, 14)]),
        singleton(14, vec![(0, 32), (CELLS - 1, 45), (0, 14)]),
        existing(4, 0),
        existing(4, 2),
    ];
    for bits in 5..=8 {
        for variant in 0..4 {
            sections.push(existing(bits, variant));
        }
    }
    sections.push(global(15, 0));
    sections.push(global(9, 5)); // Source/global output width can differ.
    let tab = block_table(15);
    let both = exercise(&sections, &tab, true, None, Ok(()), &mut proof);
    assert_eq!(both, exercise(&sections, &tab, false, None, Ok(()), &mut proof));
    for bits in [9, 10, 11, 12, 13, 14, 15, 16, 17, 19, 21, 30, 31, 32] {
        let tab = block_table(bits as u32);
        exercise(&[global(bits, bits)], &tab, true, None, Ok(()), &mut proof);
    }
    exercise(&[existing(7, 0)], &tab, true, Some((1, 2048)), Err(ERR_OVERFLOW), &mut proof);
    exercise(&[existing(6, 0)], &tab, true, Some((256, 1)), Err(ERR_OVERFLOW), &mut proof);
    exercise(&[global(15, 0)], &tab, true, Some((256, 1)), Err(ERR_OVERFLOW), &mut proof);
    exercise(
        &[singleton(5, vec![(END as usize, 6)])],
        &tab,
        true,
        None,
        Err(ERR_BAD_INPUT),
        &mut proof,
    );
    if let Some(path) = std::env::var_os("WG_PALETTE_PROOF_FILE") {
        std::fs::write(path, &proof).unwrap();
    }
    println!("WG_PALETTE_PROOF mixed_sections={} checked_global_widths=14 bytes={}", sections.len(), proof.len());
}
