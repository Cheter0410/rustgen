use rustgen::{palette::build_sections, surface::*};
#[test]
fn existing_hash_and_global_sections() {
    let tab = BlockTable {
        flags: vec![0; 512],
        block_of: (0..512).collect(),
        hm_flags: vec![0; 512],
        global_bits: 9,
    };
    let ids: Vec<i32> = (0..512).collect();
    let words = [0i64; 1024];
    let base = SecIn {
        count: 1,
        height: 16,
        bits: &5,
        pal_off: &0,
        pal_len: &1,
        data_off: &0,
        pal_ids: ids.as_ptr(),
        data: words.as_ptr(),
    };
    for (bits, len, pos, want) in [
        (5, 1, 1, Ok(())),
        (8, 1, 1, Ok(())),
        (9, 0, 1, Ok(())),
        (3, 1, 1, Err(ERR_BAD_INPUT)),
        (0, 2, 1, Err(ERR_BAD_INPUT)),
        (4, 1, -1, Err(ERR_BAD_INPUT)),
        (4, 1, 4096, Err(ERR_BAD_INPUT)),
    ] {
        let sec = SecIn {
            bits: &bits,
            pal_len: &len,
            ..base
        };
        let (mut kind, mut n, mut po, mut offset) = (0, 0, 0, 0);
        let mut counts = [0; 8];
        let mut pal = [-1; 256];
        let mut data = [0i64; 1024];
        let out = SecOut {
            kind: &mut kind,
            pal_off: &mut po,
            pal_len: &mut n,
            data_off: &mut offset,
            pal: pal.as_mut_ptr(),
            pal_cap: 256,
            data: data.as_mut_ptr(),
            data_cap: 1024,
            counts: counts.as_mut_ptr(),
        };
        assert_eq!(
            unsafe { build_sections(&sec, &out, &tab, &[pos, 37]) },
            want
        );
        if want.is_ok() {
            assert_eq!(kind >> 16, bits);
            assert_eq!(data[0], (if len == 0 { 37 } else { 1 }) << bits);
            if len == 0 {
                assert_eq!(n, 0);
                assert_eq!(counts[4], -1)
            } else {
                assert_eq!(n, 2);
                assert_eq!(&pal[..2], &[0, 37])
            }
        }
    }
    let invalid = [511i64; 1024];
    let input = SecIn {
        bits: &9,
        pal_len: &0,
        data: invalid.as_ptr(),
        ..base
    };
    assert_eq!(
        unsafe { decode_sections(&input, &tab.flags[..511], &mut vec![], &mut vec![]) },
        Err(ERR_BAD_INPUT)
    );
}
