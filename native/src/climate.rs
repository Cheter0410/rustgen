//! Horizontal R-tree lookup. The Java bridge serializes the actual DFS order,
//! so strict comparisons preserve first-leaf precedence inside each depth group.
//! A branch stores the index just past its subtree for stack-free pruning.

#[repr(C)]
struct Node {
    lo: [i32; 6],
    hi: [i32; 6],
    groups: u32,
    end: u32,
    leaf: i32,
}
const _: () = assert!(size_of::<Node>() == 60);

#[inline(always)]
fn distance(n: &Node, point: &[i32; 6]) -> i64 {
    let mut d = 0;
    for i in 0..6 {
        let v = (n.lo[i] - point[i]).max(point[i] - n.hi[i]).max(0) as i64;
        d += v * v;
    }
    d
}

// First eight outputs hold distances, the next eight hold Java leaf indices.
fn search(nodes: &[Node], point: &[i32; 6], out: &mut [i64; 16]) {
    out[..8].fill(i64::MAX);
    out[8..].fill(-1);
    let mut i = 0;
    while i < nodes.len() {
        let n = &nodes[i];
        let d = distance(n, point);
        let mut groups = n.groups & 255;
        let mut next = n.end as usize;
        while groups != 0 {
            let g = groups.trailing_zeros() as usize;
            if d < out[g] {
                if n.leaf < 0 {
                    next = i + 1;
                } else {
                    out[g] = d;
                    out[8 + g] = n.leaf as i64;
                }
                break;
            }
            groups &= groups - 1;
        }
        i = next.max(i + 1);
    }
}

/// # Safety
/// Caller provides count nodes, coordinates/bounds in ±500 million and
/// a disjoint writable buffer of 16 longs. Neither pointer escapes the call.
#[unsafe(no_mangle)]
unsafe extern "C" fn wg_climate_column(nodes: *const Node, count: i32, t: i32, h: i32, c: i32,
                                      e: i32, w: i32, out: *mut [i64; 16]) {
    unsafe {
        search(std::slice::from_raw_parts(nodes, count as usize), &[t, h, c, e, w, 0], &mut *out);
    }
}

#[test]
fn climate_prunes_only_when_all_groups_are_bounded() {
    let node = |v, groups, end, leaf| Node { lo: [v; 6], hi: [v; 6], groups, end, leaf };
    let nodes = [
        node(1, 1, 1, 0), Node { hi: [2; 6], ..node(1, 3, 4, -1) }, node(1, 1, 3, 1), node(2, 2, 4, 2),
        node(3, 3, 6, -1), node(3, 1, 6, 3),
    ];
    let mut out = [0; 16];
    for x in [-500_000_000, -10, 0, 1, 2, 3, 4, 500_000_000] {
        let p = [x; 6];
        search(&nodes, &p, &mut out);
        for g in 0..2 {
            let min = nodes.iter().filter(|n| n.leaf >= 0 && n.groups == 1 << g)
                .map(|n| (distance(n, &p), n.leaf as i64)).min().unwrap();
            assert_eq!((out[g], out[8+g]), min);
        }
    }
}
