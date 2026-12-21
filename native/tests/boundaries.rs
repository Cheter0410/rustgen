use rustgen::{blockden, palette, program, random, router, surface};

#[test]
fn bounded_rng_matches_rejection_sampling() {
    for (lo, hi) in [(0, 0), (1, -1), (i64::MIN, i64::MAX)] {
        let mut actual = random::Xoroshiro::new(lo, hi);
        let mut raw = if (lo, hi) == (0, 0) {
            random::Xoroshiro::new(0x9e3779b97f4a7c15u64 as i64, 0x6a09e667f3bcc909)
        } else {
            random::Xoroshiro::new(lo, hi)
        };
        for bound in [1, 2, 3, 17, 1073741825, i32::MAX] {
            for _ in 0..1024 {
                let b = bound as u64;
                let expected = loop {
                    let p = raw.next_long() as u32 as u64 * b;
                    if p % (1 << 32) >= (1u64 << 32) % b {
                        break (p >> 32) as i32;
                    }
                };
                assert_eq!(actual.next_int_bound(bound), expected);
            }
        }
        assert_eq!(actual.next_long(), raw.next_long());
    }
}

#[test]
fn invalid_programs_rejected_before_output() {
    let out = blockden::Out {
        size: [1; 3],
        min: [0; 3],
    };
    for code in [
        &[][..],
        &[-1],
        &[blockden::OP_ADD],
        &[blockden::OP_LEAF],
        &[blockden::OP_LEAF, 0],
    ] {
        let mut dst = [7.];
        assert_ne!(blockden::eval(code, &[], &[], &out, &mut dst), 0);
        assert_eq!(dst, [7.]);
    }
    for nodes in [&[0; 7][..], &[0; 8]] {
        assert!(router::Program::new(nodes, &[], &[], &[], &[], 1).is_err());
    }
    use program::*;
    for code in [
        &[-1][..],
        &[R_BLOCK, -1],
        &[R_CONDITION, -1],
        &[R_BLOCK, 1, 1],
    ] {
        assert!(Program::parse(code, &[]).is_err());
    }
    assert!(Program::parse(&[R_SEQUENCE, 1, R_BLOCK, 2], &[]).is_ok());
}

#[test]
fn round_trip_across_palette_widths() {
    use surface::*;
    let mut tab = BlockTable {
        flags: vec![0; 512],
        block_of: (0..512).collect(),
        hm_flags: vec![0; 512],
        global_bits: 9,
    };
    tab.flags[0] = F_AIR;
    let input = SecIn {
        count: 1,
        height: 16,
        bits: &0,
        pal_off: &0,
        pal_len: &1,
        data_off: &0,
        pal_ids: &0,
        data: &0,
    };
    let (mut flat, mut count) = (Vec::new(), Vec::new());
    for states in [1, 2, 16, 17, 33, 65, 129, 257, 511] {
        let changes: Vec<i32> = (0..4096).flat_map(|i| [i, i % states]).collect();
        let mut counts = [0; 8];
        let (mut kind, mut len, mut po, mut offset) = (0, 0, 0, 0);
        let mut palette = [-1; 256];
        let mut packed = [0i64; 1024];
        let out = SecOut {
            counts: counts.as_mut_ptr(),
            kind: &mut kind,
            pal_off: &mut po,
            pal_len: &mut len,
            data_off: &mut offset,
            pal: palette.as_mut_ptr(),
            pal_cap: 256,
            data: packed.as_mut_ptr(),
            data_cap: 1024,
        };
        unsafe { palette::build_sections(&input, &out, &tab, &changes).unwrap() };
        let bits = kind >> 16;
        let expected = match states {
            1 => 0,
            2..=16 => 4,
            _ => 32 - (states - 1).leading_zeros() as i32,
        };
        assert_eq!(bits, expected);
        let back = SecIn {
            bits: &bits,
            pal_len: &len,
            pal_ids: palette.as_ptr(),
            data: packed.as_ptr(),
            ..input
        };
        unsafe { decode_sections(&back, &tab.flags, &mut flat, &mut count).unwrap() };
        for i in 0..4096usize {
            assert_eq!(flat[(i % 256) * 16 + i / 256], (i % states as usize) as u32);
        }
        assert_eq!(count, [4096 - (4095 / states + 1)]);
        assert_eq!(counts[4], if states > 256 { -1 } else { count[0] });
        if states > 1 {
            assert_eq!(
                unsafe {
                    palette::build_sections(&input, &SecOut { data_cap: 0, ..out }, &tab, &changes)
                },
                Err(ERR_OVERFLOW)
            );
        }
    }
    for bad in [
        SecIn {
            height: 15,
            ..input
        },
        SecIn {
            pal_ids: &512,
            ..input
        },
    ] {
        assert_eq!(
            unsafe { decode_sections(&bad, &tab.flags, &mut flat, &mut count) },
            Err(ERR_BAD_INPUT)
        );
    }
}
