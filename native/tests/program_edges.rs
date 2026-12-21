use rustgen::{
    noise::Volume,
    program::*,
    router::{self, *},
};

#[test]
fn truncated_rules_do_not_compile() {
    let mut programs = vec![
        vec![R_SEQUENCE, 2, R_BLOCK, 2, R_BLOCK, 3],
        vec![R_ORE_VEIN, 1, 2, 3, 0, 0, 1, 2, 0],
    ];
    for cond in [
        vec![C_BIOME, 2, 0, 1],
        vec![C_NOISE, 0, 1, 0, 1],
        vec![C_VERTICAL_GRADIENT, 0, -12, 8],
        vec![C_Y_ABOVE, 8, 1, 1],
        vec![C_WATER, 3, 2, 0],
        vec![C_STONE_DEPTH, 1, 1, 2, 0],
        vec![C_NOT, C_TEMPERATURE],
    ] {
        let mut code = vec![R_CONDITION];
        code.extend(cond);
        code.extend([R_BLOCK, 2]);
        programs.push(code);
    }
    for code in programs {
        for n in 0..code.len() {
            assert!(
                rustgen::program::Program::parse(&code[..n], &[0., 1.]).is_err(),
                "{code:?} at {n}"
            );
        }
        assert!(rustgen::program::Program::parse(&code, &[0., 1.]).is_ok());
    }
    let mut code = vec![R_SEQUENCE, 2, R_ORE_VEIN, 1, 2, 3, 0, 0, 1, 2, 0];
    code.extend([R_BLOCK, 3]);
    let spec = rustgen::program::Program::parse(&code, &[])
        .unwrap()
        .specialize_chunk(&[]);
    assert!(spec.ore_pairs.iter().all(Option::is_none));
}

fn eval(nodes: &[[i32; 8]], f: &[f32], ints: &[i32], v: Volume) -> (i32, Vec<f32>) {
    let root = nodes.len() - 1;
    let p = router::Program::new(nodes.as_flattened(), f, &[], &[], ints, root as i32).unwrap();
    let ctx = Ctx {
        mode: &[],
        vals: &[],
    };
    let mut eval = Eval::new(&p, &ctx);
    let mut dst = vec![f32::NAN; v.size.iter().product::<i32>() as usize];
    eval.sample(root, &v, &mut dst);
    (eval.error, dst)
}
const ONE: Volume = Volume {
    size: [1; 3],
    min: [0; 3],
    step: [1; 3],
};
const CONST: [i32; 8] = [OP_CONST, 0, 0, 0, 0, 0, 0, 0];
#[test]
fn spline_has_linear_tails() {
    let nodes = [
        [OP_GRAD_CLAMP, 0, 0, 0, 1, 0, -16, 16],
        [OP_SPLINE, 0, 0, 0, 0, 1, 13, 0],
    ];
    let ints = [1, 0, 2, 0, 2, 9, 1, 2, 11, 0, 3, 0, 4, 0];
    let v = Volume {
        min: [0, -4, 0],
        size: [1, 10, 1],
        ..ONE
    };
    let (err, values) = eval(&nodes, &[0., 1., 2., 3., 5.], &ints, v);
    assert_eq!(err, 0);
    assert_eq!(
        values,
        (-4..6).map(|i| (2 * i + 3) as f32).collect::<Vec<_>>()
    );
}
#[test]
fn scalar_upper_bound_and_unsupported_children() {
    for t in [0., 0.25, 1.] {
        let nodes = [
            CONST,
            [OP_CONST, 0, 0, 0, 1, 0, 0, 0],
            [OP_CONST, 0, 0, 0, 2, 0, 0, 0],
            [OP_LERP_CF, 0, 0, 1, 3, 0, 0, 0],
            [OP_CONST_MUL, 3, 0, 0, 4, 0, 0, 0],
            [OP_FIND_TOP, 4, 2, 0, -16, 4, 0, 0],
        ];
        assert_eq!(
            eval(&nodes, &[t, 5., 15., -1., -2.], &[], ONE),
            (0, vec![if t == 0. { 12. } else { -16. }])
        );
    }
    for op in [
        OP_ADD,
        OP_MUL,
        OP_CONST_ADD,
        OP_CONST_MUL,
        OP_LEAKY,
        OP_CLAMP,
        OP_LERP_CF,
    ] {
        for child in [[2, 0, 0], [0, 2, 2]] {
            let nodes = [
                CONST,
                [op, child[0], child[1], child[2], 0, 0, 0, 0],
                [999, 0, 0, 0, 0, 0, 0, 0],
                [OP_FIND_TOP, 1, 0, 0, -8, 4, 0, 0],
            ];
            let bad = child[0] == 2 || matches!(op, OP_ADD | OP_MUL | OP_LERP_CF);
            assert_eq!(
                eval(&nodes, &[1.], &[], ONE).0,
                if bad { ERR_BAD_NODE } else { 0 }
            );
        }
    }
}
#[test]
fn volume_special_cases() {
    let v = Volume {
        size: [1, 1, 1],
        step: [7, 7, 7],
        ..ONE
    };
    let nodes = [CONST, [OP_INTERP, 0, 0, 0, 4, 8, 1, 2]];
    assert_eq!(eval(&nodes, &[5., 0.25, 0.125], &[], v), (0, vec![5.]));
    let nodes = [
        CONST,
        [OP_CONST, 0, 0, 0, 1, 0, 0, 0],
        [OP_LERP_CS, 0, 1, 0, 2, 0, 0, 0],
    ];
    assert_eq!(eval(&nodes, &[0.25, 2., 10.], &[], v), (0, vec![4.]));
    let v = Volume {
        min: [0, -8, 0],
        size: [1, 17, 1],
        ..ONE
    };
    let nodes = [[OP_GRAD_REPEAT, 0, 0, 0, 1, 0, -3, 0]];
    let want = (-8..=8)
        .map(|i| (i + 3 * ((i as f32 / -3.).floor() as i32)) as f32)
        .collect();
    assert_eq!(eval(&nodes, &[0., 1.], &[], v), (0, want));
}
