//! Guard the decision to replace an entire ore slab with a single value.
use rustgen::{noise::Volume, program, router::*, wg_program_new};

#[test]
fn range_skip_needs_a_vertical_input_and_a_constant_outside() {
    // At x=-1 the horizontal gradient would reject the first column but not x=0.
    let x = [OP_GRAD_CLAMP, 0, 0, 0, 0, 0, -100, 100];
    let y = [OP_GRAD_CLAMP, 0, 0, 0, 1, 0, -100, 100];
    let constant = [OP_CONST, 0, 0, 0, 3, 0, 0, 0];
    let ctx = Ctx {
        mode: &[],
        vals: &[],
    };
    for (input, outside, min_y, height, expect_sample) in [
        (x, constant, 0, 1, true),
        (constant, constant, 0, 1, true),
        (y, x, 1, 16, true),
        (y, constant, 1, 16, false),
        (y, constant, 1, 17, true),
        (y, constant, -15, 16, true),
    ] {
        let nodes = [
            input,
            [OP_CONST, 0, 0, 0, 2, 0, 0, 0],
            outside,
            [OP_RANGE, 0, 1, 2, 0, 1, 0, 0],
        ];
        let p = Program::new(nodes.as_flattened(), &[0., 1., 7., -4.], &[], &[], &[], 3).unwrap();
        let mut ev = Eval::new(&p, &ctx);
        let volume = Volume {
            size: [3, height, 1],
            min: [-1, min_y, 0],
            step: [1; 3],
        };
        let mut out = vec![f32::NAN; 3 * height as usize];
        assert_eq!(ev.slab(3, &volume, &mut out), expect_sample);
        assert_eq!(ev.error, 0);
        let mut want = Vec::new();
        for bx in -1..=1 {
            for by in min_y..min_y + height {
                let coord = if input == x {
                    bx
                } else if input == y {
                    by
                } else {
                    -4
                };
                want.push(if coord == 0 {
                    7.
                } else if outside == x {
                    bx as f32
                } else {
                    -4.
                });
            }
        }
        assert_eq!(out, want);
    }
}

#[test]
fn truncated_program_allows_omitted_and_tiny_error_buffers() {
    let code = [program::R_BLOCK]; // missing the block operand
    for (cap, provide) in [(0, true), (8, false), (1, true), (8, true)] {
        let mut guard = [0xffu8; 9];
        let ptr = if provide {
            guard.as_mut_ptr()
        } else {
            std::ptr::null_mut()
        };
        // SAFETY: the parser accepts a missing error sink and no constants.
        let result = unsafe { wg_program_new(code.as_ptr(), 1, std::ptr::null(), 0, ptr, cap) };
        assert!(result.is_null());
        let written = if provide { cap as usize } else { 0 };
        assert!(guard[written..].iter().all(|&b| b == 0xff));
        if written > 0 {
            assert_eq!(guard[written - 1], 0);
            assert_eq!(&guard[..written - 1], &b"unexpected end"[..written - 1]);
        }
    }
}

#[test]
fn trailer_count_must_not_wrap_into_a_negative_slot_count() {
    use program::{C_NOISE, R_BLOCK, R_CONDITION};
    // Parsing only: no allocation or dereference of a table of this size.
    let mut code = vec![R_CONDITION, C_NOISE, i32::MAX, 0, 0, 1, R_BLOCK, 1];
    let p = program::Program::parse(&code, &[-1., 1.]).unwrap();
    assert_eq!(p.noise_slots, 1u32 << 31);
    assert!(!p.badlands && !p.iceberg);
    for marker in [i32::from_be_bytes(*b"BAD1"), i32::from_be_bytes(*b"ICE1")] {
        code.extend([marker, i32::MIN]);
        assert!(program::Program::parse(&code, &[-1., 1.]).is_err());
        code.truncate(8);
    }
}
