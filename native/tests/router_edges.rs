use rustgen::{
    noise::{self, Volume},
    router::*,
};

fn grid(nodes: &[[i32; 8]], f: &[f32], v: Volume, stacks: &[u64]) -> (i32, Vec<f32>) {
    let root = nodes.len() - 1;
    let p = Program::new(
        nodes.as_flattened(),
        f,
        &[0.125, 0.25],
        stacks,
        &[],
        root as i32,
    )
    .unwrap();
    let ctx = Ctx {
        mode: &[],
        vals: &[],
    };
    let mut eval = Eval::new(&p, &ctx);
    let mut dst = vec![f32::NAN; v.size.iter().product::<i32>() as usize];
    eval.sample(root, &v, &mut dst);
    (eval.error, dst)
}
const ZERO: [i32; 8] = [OP_CONST, 0, 0, 0, 0, 0, 0, 0];
const ONE: Volume = Volume {
    size: [1; 3],
    min: [0; 3],
    step: [1; 3],
};

#[test]
fn mirrored_gradient_and_strided_interpolation() {
    for axis in 0..3 {
        for step in [[1; 3], [4, 8, 4], [2, 3, 5]] {
            for min in [[-8, -16, -4], [-7, -13, 1]] {
                let v = Volume {
                    size: [5, 9, 7],
                    min,
                    step,
                };
                for mirror in [true, false] {
                    let nodes = if mirror {
                        vec![[OP_GRAD_MIRROR, 0, 0, 0, axis, 0, 4, 0]]
                    } else {
                        vec![
                            [OP_GRAD_CLAMP, 0, 0, 0, axis, 0, -200, 200],
                            [OP_INTERP, 0, 0, 0, 4, 8, 2, 3],
                        ]
                    };
                    let (err, values) = grid(&nodes, &[0., 1., 0.25, 0.125], v, &[]);
                    assert_eq!(err, 0);
                    for (i, y) in values.iter().enumerate() {
                        let a = axis as usize;
                        let c = min[a] + step[a] * [(i / 9) % 5, i % 9, i / 45][a] as i32;
                        let want = if mirror {
                            4 - (c.rem_euclid(8) - 4).abs()
                        } else {
                            c
                        };
                        assert_eq!(*y, want as f32, "axis {a} index {i}");
                    }
                }
            }
        }
    }
    for op in [OP_SLICE_X, OP_SLICE_Y, OP_SLICE_Z, OP_SLICE_XZ] {
        assert_eq!(
            grid(&[ZERO, [op, 0, 0, 0, 0, 0, 0, 0]], &[7.], ONE, &[]),
            (0, vec![7.])
        );
    }
}

#[test]
fn scalar_edges_and_selection() {
    for a in [-4f32, -1., -0., 0., 0.25, 1., 4., f32::NAN] {
        let k = a.clamp(-1., 1.);
        for (op, want) in [
            (OP_SQRT, a.sqrt()),
            (OP_SQUEEZE, k / 2. - k * k * k / 24.),
            (OP_ISEL1, if a < 0. { -1. } else { 1. }),
            (OP_CLAMP, if a.is_nan() { a } else { a.clamp(-1., -0.) }),
        ] {
            let nodes = [
                ZERO,
                [OP_CONST, 0, 0, 0, 1, 0, 0, 0],
                [OP_CONST, 0, 0, 0, 2, 0, 0, 0],
                [op, 0, 1, 2, if op == OP_ISEL1 { 3 } else { 1 }, 3, 0, 0],
            ];
            let (err, out) = grid(&nodes, &[a, -1., 1., -0.], ONE, &[]);
            assert_eq!(err, 0);
            if want.is_nan() {
                assert!(out[0].is_nan());
            } else {
                let want = if op == OP_CLAMP && a == 0. { -0. } else { want };
                assert_eq!(out[0].to_bits(), want.to_bits(), "op {op} a {a}");
            }
        }
    }
}

#[test]
fn invalid_top_graphs_fall_back() {
    for (op, n, upper) in [(OP_ABS, 1, 0), (OP_CONST_ADD, 36, 0), (999, 1, 1)] {
        let mut nodes = vec![ZERO];
        for i in 0..n {
            nodes.push([op, i, 0, 0, 0, 0, 0, 0]);
        }
        nodes.push([OP_FIND_TOP, n, upper, 0, -64, 8, 0, 0]);
        assert_eq!(grid(&nodes, &[1.], ONE, &[]).0, ERR_BAD_NODE);
    }
}

#[test]
fn shifted_smeared_noise_matches_vector_volume() {
    let perm: [u8; 256] = std::array::from_fn(|i| (i * 137 + 13) as u8);
    let stack = unsafe {
        noise::new_stack(
            1,
            perm.as_ptr(),
            [1.25, 2.5, 4.75, 1., 0.125].as_ptr(),
            &1.,
            &1,
        )
    };
    let nodes = [
        ZERO,
        [OP_CONST, 0, 0, 0, 1, 0, 0, 0],
        [OP_CONST, 0, 0, 0, 2, 0, 0, 0],
        [OP_NOISE_SXYZ, 0, 1, 2, 0, 0, 1, 0],
    ];
    for y in [-100, -1, 0, 20] {
        let v = Volume {
            size: [5, 49, 5],
            step: [1; 3],
            min: [-57, y, 3],
        };
        let (err, values) = grid(
            &nodes,
            &[0.25, -0.5, 0.125],
            v,
            &[std::ptr::from_ref(&stack) as u64],
        );
        assert_eq!(err, 0);
        let mut expected = vec![0.; values.len()];
        stack.add_to_volume(
            &mut expected,
            &Volume {
                min: [-55, y - 2, 4],
                ..v
            },
            0.125,
            0.25,
            1.,
        );
        for (a, b) in values.iter().zip(expected) {
            assert_eq!(a.to_bits(), b.to_bits());
        }
    }
}
