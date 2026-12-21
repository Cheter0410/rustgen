use rustgen::{noise::Volume, router::*};

fn top(mut nodes: Vec<[i32; 8]>, density: i32, lower: i32, cell: i32) -> (i32, f32) {
    let idx = nodes.len();
    nodes.push([OP_FIND_TOP, density, 0, 0, lower, cell, 0, 0]);
    let program = Program::new(
        nodes.as_flattened(),
        &[-2_000_000_000., -1., 0.5],
        &[],
        &[],
        &[],
        idx as i32,
    )
    .unwrap();
    let ctx = Ctx {
        mode: &[],
        vals: &[],
    };
    let mut ev = Eval::new(&program, &ctx);
    let mut value = [f32::NAN];
    ev.sample(
        idx,
        &Volume {
            size: [1; 3],
            min: [0; 3],
            step: [1; 3],
        },
        &mut value,
    );
    (ev.error, value[0])
}
#[test]
fn negative_probe_and_underflow() {
    let nodes = vec![
        [OP_CONST, 0, 0, 0, 0, 0, 0, 0],
        [OP_CONST, 0, 0, 0, 1, 0, 0, 0],
        [OP_LEAKY, 1, 0, 0, 2, 0, 0, 0],
    ];
    assert_eq!(
        top(nodes.clone(), 2, i32::MIN, 1_000_000_000),
        (ERR_BAD_NODE, 0.)
    );
    assert_eq!(
        top(nodes.clone(), 2, -2_000_000_128, 64),
        (0, -2_000_000_128.)
    );
    assert_eq!(top(nodes, 42, 0, 8), (ERR_BAD_NODE, 0.));
}
#[test]
fn plan_capacity_includes_parent() {
    let mut nodes = vec![[OP_CONST, 0, 0, 0, 1, 0, 0, 0]];
    for i in 0..30 {
        nodes.push([OP_CONST_ADD, i, 0, 0, 1, 0, 0, 0]);
    }
    nodes.push([OP_ADD, 30, 0, 0, 0, 0, 0, 0]);
    assert_eq!(top(nodes, 31, -16, 8), (ERR_BAD_NODE, 0.));
}
