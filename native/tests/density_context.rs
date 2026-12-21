//! BlockDensity.java exports 64-byte leaves. The last leaf of an otherwise
//! ordinary terrain plan may itself require cell interpolation.
use std::mem::{offset_of, size_of};
use rustgen::{blockden::*, wg_block_density};

#[test]
fn java_leaf_wire_layout() {
    assert_eq!([LEAF_CONST, LEAF_INTERP, LEAF_BUF], [0, 1, 2]);
    assert_eq!(size_of::<Leaf>(), 64);
    assert_eq!(
        [
            offset_of!(Leaf, kind),
            offset_of!(Leaf, _pad),
            offset_of!(Leaf, ptr),
            offset_of!(Leaf, cell_size),
            offset_of!(Leaf, cell_min),
            offset_of!(Leaf, cs_xz),
            offset_of!(Leaf, cs_y),
            offset_of!(Leaf, inv_xz),
            offset_of!(Leaf, inv_y),
            offset_of!(Leaf, value),
            offset_of!(Leaf, _pad2),
        ],
        [0, 4, 8, 16, 28, 40, 44, 48, 52, 56, 60]
    );
}

#[test]
fn interpolated_context_must_not_be_treated_as_a_flat_beard_buffer() {
    const OUT: usize = 16 * 384 * 16;
    let code = [
        OP_LEAF,
        0,
        OP_SQUEEZE,
        OP_LEAF,
        1,
        OP_LEAF,
        2,
        OP_LEAF,
        3,
        OP_LEAF,
        4,
        OP_ABS,
        OP_LEAF,
        5,
        OP_ABS,
        OP_MAX,
        OP_CONST_MUL,
        0,
        OP_ADD,
        OP_RANGE_CHOICE,
        1,
        2,
        OP_MIN,
        OP_LEAF,
        6,
        OP_ADD,
    ];
    let params = [1.5, -1.0, 1.0];
    let zeros = [0.0; 5 * 49 * 5];
    // Enough padding for a faulty fast-path dispatch to be observable, not UB.
    let mut context = vec![f32::NAN; OUT];
    for z in 0..5 {
        for x in 0..5 {
            for y in 0..49 {
                context[(z * 5 + x) * 49 + y] = (3 * x + 2 * y) as f32 - z as f32;
            }
        }
    }
    let flat: Vec<_> = (0..OUT).map(|i| (i % 5) as f32 + 0.5).collect();
    let mut leaves = [Leaf {
        kind: LEAF_INTERP,
        _pad: 0,
        ptr: zeros.as_ptr(),
        cell_size: [5, 49, 5],
        cell_min: [-16, -64, 32],
        cs_xz: 4,
        cs_y: 8,
        inv_xz: 0.25,
        inv_y: 0.125,
        value: 0.,
        _pad2: 0,
    }; 7];
    leaves[1].kind = LEAF_CONST;
    leaves[1].value = 64.;
    leaves[6].value = -3.;
    for kind in [LEAF_CONST, LEAF_INTERP, LEAF_BUF, LEAF_INTERP] {
        leaves[6].kind = kind;
        leaves[6].ptr = if kind == LEAF_BUF {
            flat.as_ptr()
        } else {
            context.as_ptr()
        };
        let mut out = vec![f32::NAN; OUT + 1];
        // SAFETY: all inputs point into the live, disjoint storage above.
        let rc = unsafe {
            wg_block_density(
                code.as_ptr(),
                code.len() as i32,
                params.as_ptr(),
                3,
                leaves.as_ptr(),
                7,
                16,
                384,
                16,
                -16,
                -64,
                32,
                out.as_mut_ptr(),
            )
        };
        assert_eq!(rc, 0);
        assert!(out[OUT].is_nan());
        for (i, &value) in out[..OUT].iter().enumerate() {
            let (x, y, z) = ((i / 384) % 16, i % 384, i / (16 * 384));
            let expected = match kind {
                LEAF_CONST => -3.,
                LEAF_BUF => flat[i],
                _ => ((3 * x + y) as f32 - z as f32) * 0.25,
            };
            assert_eq!(
                value.to_bits(),
                expected.to_bits(),
                "kind {kind} at {x},{y},{z}"
            );
        }
    }
}
