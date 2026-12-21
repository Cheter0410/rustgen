//! Exercise the actual exported ABI with independently computed small volumes.
use std::ptr::{null, null_mut};
use rustgen::{router::*, *};

#[test]
fn layout_and_program_lifetime() {
    assert_eq!(wg_version(), 2);
    unsafe {
        for (layout, size) in [
            (
                wg_input_layout as unsafe extern "C" fn(*mut i32, i32) -> i32,
                size_of::<surface::SurfaceInput>(),
            ),
            (wg_fill_layout, size_of::<fill::FillInput>()),
        ] {
            let mut offsets = [-1; 100];
            let n = layout(offsets.as_mut_ptr(), 100) as usize;
            assert_eq!(offsets[n - 1], size as i32);
            assert_eq!(offsets[n], -1);
            assert!(offsets[..n].windows(2).all(|p| p[0] < p[1]));
            assert_eq!(layout(null_mut(), 0), n as i32);
        }
        let mut err = [255; 8];
        let code = [program::R_BLOCK, 1];
        let p = wg_program_new(code.as_ptr(), 2, null(), 0, err.as_mut_ptr(), 8);
        assert!(!p.is_null());
        wg_program_free(p);
        wg_program_free(null_mut());
        assert!(wg_program_new(code.as_ptr(), 1, null(), 0, err.as_mut_ptr(), 8).is_null());
        assert_eq!(err[7], 0);
        let mut stats = [255; 1024];
        let len = wg_stats(stats.as_mut_ptr(), 1024);
        assert_eq!(stats[len as usize], 0);
    }
}

#[test]
fn density_stack() {
    let mut leaf: blockden::Leaf = unsafe { std::mem::zeroed() };
    leaf.value = -1.25;
    let code = [
        blockden::OP_LEAF,
        0,
        blockden::OP_ABS,
        blockden::OP_CONST_MUL,
        0,
        blockden::OP_LEAF,
        0,
        blockden::OP_MUL,
        blockden::OP_CONST_ADD,
        0,
    ];
    let mut dst = [0.; 60];
    unsafe {
        assert_eq!(
            wg_block_density(
                code.as_ptr(),
                code.len() as i32,
                &2.,
                1,
                &leaf,
                1,
                3,
                4,
                5,
                -8,
                2,
                6,
                dst.as_mut_ptr()
            ),
            0
        );
    }
    assert_eq!(dst, [-1.125; 60]);
}

#[test]
fn router_grid() {
    let f = [0., 1., 2., -2., 0.25, 0.5];
    let mut nodes = vec![
        [OP_GRAD_CLAMP, 0, 0, 0, 1, 0, -100, 100],
        [OP_CONST, 0, 0, 0, 2, 0, 0, 0],
    ];
    let mut expected: Vec<fn(f32) -> f32> = vec![|y| y, |_| 2.];
    let mut add = |op, p, q, func: fn(f32) -> f32| {
        nodes.push([op, 0, 1, 1, p, q, 0, 0]);
        expected.push(func);
    };
    add(OP_ADD, 0, 0, |y| y + 2.);
    add(OP_SUB, 0, 0, |y| y - 2.);
    add(OP_MUL, 0, 0, |y| y * 2.);
    add(OP_DIV, 0, 0, |y| y / 2.);
    add(OP_MIN, 0, 0, |y| y.min(2.));
    add(OP_MAX, 0, 0, |y| y.max(2.));
    add(OP_CONST_ADD, 2, 0, |y| y + 2.);
    add(OP_CONST_SUB, 2, 0, |y| 2. - y);
    add(OP_CONST_MUL, 2, 0, |y| y * 2.);
    add(OP_CONST_DIV, 2, 0, |y| 2. / y);
    add(OP_CONST_MIN, 2, 0, |y| y.min(2.));
    add(OP_CONST_MAX, 2, 0, |y| y.max(2.));
    add(OP_ABS, 0, 0, f32::abs);
    add(OP_SQUARE, 0, 0, |y| y * y);
    add(OP_CUBE, 0, 0, |y| y * y * y);
    add(OP_LEAKY, 4, 0, |y| if y < 0. { y / 4. } else { y });
    add(OP_RECIP, 0, 0, |y| 1. / y);
    add(OP_NEG, 0, 0, |y| -y);
    add(OP_SIGN, 0, 0, |y| if y == 0. { 0. } else { y.signum() });
    add(OP_CLAMP, 3, 2, |y| y.clamp(-2., 2.));
    add(OP_PASS, 0, 0, |y| y);
    add(OP_CTX, 0, 0, |_| 7.);
    add(OP_SLICE_Y, 3, 0, |_| 3.);
    add(OP_SLICE_X, -8, 0, |y| y);
    add(OP_SLICE_Z, 9, 0, |y| y);
    add(OP_SLICE_XZ, 8, -9, |y| y);
    add(OP_CACHE, 0, 0, |y| y);
    add(OP_GRAD_REPEAT, 1, 0, |y| (y as i32).rem_euclid(5) as f32);
    nodes.last_mut().unwrap()[6] = 5;
    let n = nodes.len() as i32;
    unsafe {
        let p = wg_router_new(
            nodes.as_ptr().cast(),
            n,
            f.as_ptr(),
            6,
            null(),
            0,
            null(),
            0,
            null(),
            0,
            0,
        );
        assert!(!p.is_null());
        let mut dst = [f32::NAN; 3 * 33 * 5];
        let mut eval = |root: i32| {
            let ret = wg_router_eval(
                p,
                &root,
                1,
                &1,
                &7.,
                1,
                3,
                33,
                5,
                -3,
                -16,
                3,
                1,
                1,
                1,
                &dst.as_mut_ptr(),
            );
            (ret, dst)
        };
        for (i, calc) in expected.iter().enumerate() {
            let (ret, values) = eval(i as i32);
            assert_eq!(ret, 0);
            for (j, v) in values.iter().enumerate() {
                let y = (j % 33) as f32 - 16.;
                assert_eq!(v.to_bits(), calc(y).to_bits(), "node {i} y {y}");
            }
        }
        assert_eq!(eval(n).0, -2);
        drop(Box::from_raw(p));
    }
}

#[test]
fn scratch_buffers_are_thread_local_and_reentrant() {
    fn check() {
        use scratch::*;
        BLOCKS.set(vec![41]);
        NON_EMPTY.set(vec![42]);
        CHANGES.set(vec![43]);
        FLAT.set(vec![(44, 45)]);
        std::thread::spawn(|| {
            assert!(BLOCKS.take().is_empty());
            assert!(NON_EMPTY.take().is_empty());
            assert!(CHANGES.take().is_empty());
            assert!(FLAT.take().is_empty());
        })
        .join()
        .unwrap();
        assert_eq!(BLOCKS.take(), [41]);
        assert_eq!(NON_EMPTY.take(), [42]);
        assert_eq!(CHANGES.take(), [43]);
        assert_eq!(FLAT.take(), [(44, 45)]);
        assert!(BLOCKS.take().is_empty());
    }
    check();
}

#[test]
fn invalid_rule_and_missing_interval() {
    use program::*;
    assert!(Program::parse(&[R_CONDITION, C_NOISE, 0, 0, 1, 1, R_BLOCK, 2], &[0.]).is_err());
    let p = Program::parse(&[R_CONDITION, C_Y_ABOVE, 8, 0, 0, R_BLOCK, 2], &[]).unwrap();
    assert_eq!(&*p.y_breaks, &[8]);
    assert_eq!(p.below_roots.len(), 2);
}

#[test]
fn block_table_registration() {
    let flags = [0; 2];
    let ids = [0, 1];
    let register = |n| unsafe { wg_init_blocks(flags.as_ptr(), ids.as_ptr(), flags.as_ptr(), n) };
    assert_eq!(register(2), 0);
    assert_eq!(register(2), 0);
    assert_eq!(register(1), 1);
}

#[test]
fn palette_resize_preserves_repeated_values() {
    use surface::{BlockTable, SecIn, SecOut};
    let ids: Vec<i32> = (0..16).collect();
    let data = [0x7654321076543210_i64; 256];
    let input = SecIn {
        count: 1,
        height: 16,
        bits: &4,
        pal_off: &0,
        pal_len: &16,
        data_off: &0,
        pal_ids: ids.as_ptr(),
        data: data.as_ptr(),
    };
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
    let tab = BlockTable {
        flags: vec![0; 32],
        block_of: (0..32).collect(),
        hm_flags: vec![0; 32],
        global_bits: 5,
    };
    unsafe { palette::build_sections(&input, &out, &tab, &[0, 16, 4095, 17]).unwrap() };
    assert_eq!((po, offset, len), (0, 0, 10));
    assert_eq!(&palette[..10], &[0, 1, 2, 3, 4, 5, 6, 7, 16, 17]);
    let bits = kind >> 16;
    assert_eq!(bits, 5);
    for i in 0..4096 {
        let id = (packed[i / 12] >> (5 * (i % 12))) & 31;
        let expected = match i {
            0 => 16,
            4095 => 17,
            _ => (i % 8) as i32,
        };
        assert_eq!(palette[id as usize], expected);
    }
}
