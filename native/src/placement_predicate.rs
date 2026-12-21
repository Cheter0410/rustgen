// Exact 26.3 BlockPredicate combinators. Leaves are live engine calls; their
// effects and returned booleans must not be prefetched or replayed.
const LEAF: i32 = 0;
const ALL: i32 = 1;
const ANY: i32 = 2;
const NOT: i32 = 3;
const INVALID: i32 = -2;
const MAX_NODES: i32 = 256;
const MAX_DEPTH: usize = 48;
type Node = [i32; 3]; // opcode, leaf index/child count, exclusive subtree end

fn evaluate(
    tree: &[Node], at: usize, depth: usize, leaf: &mut impl FnMut(i32) -> i32,
) -> i32 {
    if depth > MAX_DEPTH { return INVALID; }
    let Some(&[op, arg, end]) = tree.get(at) else { return INVALID; };
    let Ok(end) = usize::try_from(end) else { return INVALID; };
    if end <= at || end > tree.len() { return INVALID; }
    match op {
        LEAF if arg >= 0 && end == at + 1 => match leaf(arg) {
            code @ -1..=1 => code, // -1 = captured Java exception; propagate without another leaf
            _ => INVALID,
        },
        NOT if arg == 1 && at + 1 < end && tree[at + 1][2] == end as i32 => {
            let code = evaluate(tree, at + 1, depth + 1, leaf);
            if code < 0 { code } else { 1 - code }
        }
        ALL | ANY if arg >= 0 && arg as usize <= end - at - 1 => {
            let stop = i32::from(op == ANY);
            let mut next = at + 1;
            for _ in 0..arg {
                if next >= end { return INVALID; }
                let Ok(child_end) = usize::try_from(tree[next][2]) else { return INVALID; };
                if child_end <= next || child_end > end { return INVALID; }
                let code = evaluate(tree, next, depth + 1, leaf);
                if code < 0 || code == stop { return code; }
                next = child_end;
            }
            if next != end { INVALID } else { 1 - stop }
        }
        _ => INVALID,
    }
}

type Leaf = extern "C" fn(index: i32) -> i32;

/// A synchronous ordered evaluator: 0/1 normal, -1 original leaf exception,
/// -2 malformed program. The Java-owned node array is valid for this call only.
#[unsafe(no_mangle)]
unsafe extern "C" fn wg_stock_placement_predicate_v1(
    nodes: *const Node, count: i32, leaf: Option<Leaf>,
) -> i32 {
    let Some(leaf) = leaf else { return INVALID; };
    if nodes.is_null() || !(1..=MAX_NODES).contains(&count) { return INVALID; }
    let tree = unsafe { std::slice::from_raw_parts(nodes, count as usize) };
    if tree[0][2] != count { return INVALID; }
    evaluate(tree, 0, 0, &mut |index| leaf(index))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn placement_predicate_preserves_all_any_not_and_leaf_order() {
        let tree = [[ALL,3,8], [LEAF,0,2], [ANY,3,6], [LEAF,1,4],
            [LEAF,2,5], [LEAF,3,6], [NOT,1,8], [LEAF,4,8]];
        for (values, expected, order) in [
            ([0,1,1,1,1], 0, &[0][..]),
            ([1,1,1,1,0], 1, &[0,1,4][..]),
            ([1,0,1,1,1], 0, &[0,1,2,4][..]),
            ([1,0,0,0,0], 0, &[0,1,2,3][..]),
            ([1,-1,1,1,1], -1, &[0,1][..]),
        ] {
            let mut seen = Vec::new();
            assert_eq!(evaluate(&tree,0,0,&mut |i| { seen.push(i); values[i as usize] }),expected);
            assert_eq!(seen,order);
        }
    }

    #[test]
    fn placement_predicate_empty_and_bad_programs_do_not_call_java() {
        let mut forbidden = |_| panic!("unexpected leaf");
        assert_eq!(evaluate(&[[ALL,0,1]],0,0,&mut forbidden),1);
        assert_eq!(evaluate(&[[ANY,0,1]],0,0,&mut forbidden),0);
        assert_eq!(evaluate(&[[NOT,1,1]],0,0,&mut forbidden),INVALID);
        assert_eq!(evaluate(&[[ALL,1,2],[LEAF,0,3]],0,0,&mut forbidden),INVALID);
        assert_eq!(evaluate(&[[LEAF,-1,1]],0,0,&mut forbidden),INVALID);
    }
}
