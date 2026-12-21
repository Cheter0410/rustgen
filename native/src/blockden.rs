//! Block-level part of a density function (the ops above the `interpolated` nodes of `final_density`), fused.
//!
//! Java evaluates `final_density` over the 16 x H x 16 fill volume op by op: every interpolated input fills its own
//! block-resolution buffer, then each elementwise op makes another pass over 98k floats. Here the same ops run as a
//! tiny postfix program per column (stack of y-vectors that stay in L1), with the interpolated leaves expanded from
//! their cell buffers (which Java still computes) exactly like `InterpolatedFunction.Sampler.fillCell`.
//!
//! Every op mirrors the Java volume path's float operation, so the result is bit-identical.

pub const OP_LEAF: i32 = 1;
pub const OP_ADD: i32 = 2;
pub const OP_MUL: i32 = 3;
pub const OP_MIN: i32 = 4;
pub const OP_MAX: i32 = 5;
pub const OP_CONST_ADD: i32 = 6;
pub const OP_CONST_MUL: i32 = 7;
pub const OP_ABS: i32 = 8;
pub const OP_SQUEEZE: i32 = 9;
/// operands (pushed in this order): whenInRange, input, whenOutOfRange; args: const index of min, max
pub const OP_RANGE_CHOICE: i32 = 10;

pub const LEAF_CONST: i32 = 0;
pub const LEAF_INTERP: i32 = 1;
pub const LEAF_BUF: i32 = 2;

#[repr(C)]
#[derive(Clone, Copy)]
pub struct Leaf {
    pub kind: i32,
    pub _pad: i32,
    /// INTERP: cell buffer (cell volume layout); BUF: block buffer (output volume layout)
    pub ptr: *const f32,
    pub cell_size: [i32; 3],
    pub cell_min: [i32; 3],
    pub cs_xz: i32,
    pub cs_y: i32,
    pub inv_xz: f32,
    pub inv_y: f32,
    /// CONST: the value
    pub value: f32,
    pub _pad2: i32,
}

const _: () = assert!(std::mem::size_of::<Leaf>() == 64);

#[inline(always)]
fn lerp(a: f32, p0: f32, p1: f32) -> f32 {
    p0 + a * (p1 - p0)
}

#[inline(always)]
fn squeeze(x: f32) -> f32 {
    // Mth.clamp(x, -1, 1) = x < -1 ? -1 : Math.min(x, 1)  (Math.min returns NaN for NaN)
    let c = if x < -1.0 {
        -1.0
    } else if x.is_nan() {
        x
    } else if x <= 1.0 {
        x
    } else {
        1.0
    };
    c / 2.0 - c * c * c / 24.0
}

pub struct Out {
    pub size: [i32; 3],
    pub min: [i32; 3],
}

/// Interpolated column at block (bx, bz) for output y range [min_y, min_y + sy).
fn interp_column(l: &Leaf, bx: i32, bz: i32, min_y: i32, out: &mut [f32]) {
    let sy = out.len() as i32;
    let cell = unsafe { std::slice::from_raw_parts(l.ptr, (l.cell_size[0] * l.cell_size[1] * l.cell_size[2]) as usize) };
    let [csx, csy, csz] = l.cell_size;
    let idx = |x: i32, y: i32, z: i32| (y + (x + z * csx) * csy) as usize;
    let rx = bx - l.cell_min[0];
    let rz = bz - l.cell_min[2];
    let (cx, xin) = (rx.div_euclid(l.cs_xz), rx.rem_euclid(l.cs_xz));
    let (cz, zin) = (rz.div_euclid(l.cs_xz), rz.rem_euclid(l.cs_xz));
    let ncx = (cx + 1).min(csx - 1);
    let ncz = (cz + 1).min(csz - 1);
    let alpha_z = zin as f32 * l.inv_xz;
    let alpha_x = xin as f32 * l.inv_xz;
    let min_cell_y = min_y.div_euclid(l.cs_y);
    let max_cell_y = (min_y + sy - 1).div_euclid(l.cs_y);
    debug_assert_eq!(min_cell_y * l.cs_y, l.cell_min[1]);
    for cy in 0..=(max_cell_y - min_cell_y) {
        let ncy = (cy + 1).min(csy - 1);
        let v000 = cell[idx(cx, cy, cz)];
        let v100 = cell[idx(ncx, cy, cz)];
        let v001 = cell[idx(cx, cy, ncz)];
        let v101 = cell[idx(ncx, cy, ncz)];
        let v010 = cell[idx(cx, ncy, cz)];
        let v110 = cell[idx(ncx, ncy, cz)];
        let v011 = cell[idx(cx, ncy, ncz)];
        let v111 = cell[idx(ncx, ncy, ncz)];
        let v00 = lerp(alpha_z, v000, v001);
        let v01 = lerp(alpha_z, v010, v011);
        let v10 = lerp(alpha_z, v100, v101);
        let v11 = lerp(alpha_z, v110, v111);
        let v_0 = lerp(alpha_x, v00, v10);
        let v_1 = lerp(alpha_x, v01, v11);
        let step = (v_1 - v_0) * l.inv_y;
        let cell_out_y = l.cell_min[1] + cy * l.cs_y - min_y;
        let y0 = 0.max(-cell_out_y);
        let y1 = l.cs_y.min(sy - cell_out_y) - 1;
        let mut value = v_0 + step * y0 as f32;
        for y in y0..=y1 {
            out[(cell_out_y + y) as usize] = value;
            value += step;
        }
    }
}

/// Postfix shape of the 26.3 overworld. All parameters, including the range
/// boundaries, are read from the translated plan, never assumed from a seed.
const TERRAIN: [i32; 26] = [
    OP_LEAF, 0, OP_SQUEEZE,
    OP_LEAF, 1, OP_LEAF, 2, OP_LEAF, 3,
    OP_LEAF, 4, OP_ABS, OP_LEAF, 5, OP_ABS, OP_MAX, OP_CONST_MUL, 0, OP_ADD,
    OP_RANGE_CHOICE, 1, 2, OP_MIN, OP_LEAF, 6, OP_ADD,
];

/// Evaluate the recognized overworld graph directly from Rust-owned cell grids.
pub fn overworld(cells: &[f32], params: [f32; 5], dst: &mut [f32]) {
    assert_eq!(cells.len(), 5 * 1225);
    assert_eq!(dst.len(), 16 * 384 * 16);
    let mut leaves = [Leaf {
        kind: LEAF_CONST, _pad: 0, ptr: std::ptr::null(), cell_size: [5, 49, 5],
        cell_min: [0; 3], cs_xz: 4, cs_y: 8, inv_xz: 0.25, inv_y: 0.125,
        value: 0.0, _pad2: 0,
    }; 7];
    for (i, grid) in [0, 2, 3, 4, 5].into_iter().zip(cells.chunks_exact(1225)) {
        leaves[i].kind = LEAF_INTERP;
        leaves[i].ptr = grid.as_ptr();
    }
    leaves[1].value = params[3];
    leaves[6].value = params[4];
    let out = Out { size: [16, 384, 16], min: [0; 3] };
    assert_eq!(eval(&TERRAIN, &params[..3], &leaves, &out, dst), 0);
}

fn terrain_matches(code: &[i32], params: &[f32], leaves: &[Leaf], o: &Out) -> bool {
    code == TERRAIN && params.len() == 3 && leaves.len() == 7 && o.size == [16, 384, 16]
        && leaves[1].kind == LEAF_CONST && matches!(leaves[6].kind, LEAF_CONST | LEAF_BUF)
        && [0, 2, 3, 4, 5].into_iter().all(|i| {
            let l = &leaves[i];
            l.kind == LEAF_INTERP && l.cell_size == [5, 49, 5] && l.cell_min == o.min
                && l.cs_xz == 4 && l.cs_y == 8 && l.inv_xz == 0.25 && l.inv_y == 0.125
        })
}

const ROWS: usize = 48;

/// Each lane advances through its own vertical cell. In particular we keep
/// the initial step * 0 (signed zero), then seven rounded additions, in order.
struct Vertical {
    value: [f32; ROWS],
    step: [f32; ROWS],
}

impl Vertical {
    #[inline(always)]
    fn column(cells: &[f32; 1225], x: usize, z: usize) -> Self {
        let start = (x / 4 + z / 4 * 5) * 49;
        let ax = (x % 4) as f32 * 0.25;
        let az = (z % 4) as f32 * 0.25;
        let mut ends = [0.0; ROWS + 1];
        for i in 0..=ROWS {
            let p = start + i;
            let left = lerp(az, cells[p], cells[p + 245]);
            let right = lerp(az, cells[p + 49], cells[p + 294]);
            ends[i] = lerp(ax, left, right);
        }
        let mut result = Vertical { value: [0.0; ROWS], step: [0.0; ROWS] };
        for i in 0..ROWS {
            let step = (ends[i + 1] - ends[i]) * 0.125;
            result.step[i] = step;
            result.value[i] = ends[i] + step * 0.0;
        }
        result
    }

    #[inline(always)]
    fn next(&mut self, i: usize) -> f32 {
        let v = self.value[i];
        self.value[i] += self.step[i];
        v
    }
}

#[cfg_attr(target_arch = "x86_64", target_feature(enable = "avx2"))]
unsafe fn terrain(params: &[f32], leaves: &[Leaf], dst: &mut [f32]) {
    let (scale, min, max) = (params[0], params[1], params[2]);
    let inside = leaves[1].value;
    // Same FFM input lifetimes as interp_column. Dimensions checked in terrain_matches.
    let cells = [0, 2, 3, 4, 5].map(|i| unsafe { &*leaves[i].ptr.cast::<[f32; 1225]>() });
    for (col, out) in dst[..16 * 384 * 16].chunks_exact_mut(384).enumerate() {
        // Keep the five column states separate. Collecting an array first
        // forces a stack copy of all ten 48-lane vectors on this hot path.
        let mut base = Vertical::column(cells[0], col % 16, col / 16);
        let mut gate = Vertical::column(cells[1], col % 16, col / 16);
        let mut thickness = Vertical::column(cells[2], col % 16, col / 16);
        let mut ridge_a = Vertical::column(cells[3], col % 16, col / 16);
        let mut ridge_b = Vertical::column(cells[4], col % 16, col / 16);
        let mut rows = [[0.0; ROWS]; 8];
        for row in &mut rows {
            for i in 0..ROWS {
                let left = squeeze(base.next(i));
                let input = gate.next(i);
                let a = ridge_a.next(i).abs();
                let b = ridge_b.next(i).abs();
                let ridge = if b > a { b } else { a };
                let outside = thickness.next(i) + ridge * scale;
                let right = if input >= min && input < max { inside } else { outside };
                row[i] = if right < left { right } else { left };
            }
        }
        for (i, cell) in out.chunks_exact_mut(8).enumerate() {
            for j in 0..8 {
                cell[j] = rows[j][i];
            }
        }
        if leaves[6].kind == LEAF_CONST {
            for v in out { *v += leaves[6].value; }
        } else {
            let beard = unsafe { std::slice::from_raw_parts(leaves[6].ptr.add(col * 384), 384) };
            for (v, value) in out.iter_mut().zip(beard) { *v += *value; }
        }
    }
}

thread_local! {
    static STACK: std::cell::Cell<Vec<f32>> = const { std::cell::Cell::new(Vec::new()) };
}

pub const ERR_BAD_PROGRAM: i32 = -1;

/// Evaluates `code` over the output volume (step 1) into `dst` (layout y + (x + z * sx) * sy).
pub fn eval(code: &[i32], consts: &[f32], leaves: &[Leaf], o: &Out, dst: &mut [f32]) -> i32 {
    let [sx, sy, sz] = o.size;
    let sy = sy as usize;
    if terrain_matches(code, consts, leaves, o) && dst.len() >= 16 * 384 * 16 {
        #[cfg(target_arch = "x86_64")]
        if is_x86_feature_detected!("avx2") {
            unsafe { terrain(consts, leaves, dst) };
            return 0;
        }
    }
    // validate once: stack depth and indices
    let mut depth = 0usize;
    let mut max_depth = 0usize;
    let mut pc = 0;
    while pc < code.len() {
        let (pops, pushes, args) = match code[pc] {
            OP_LEAF => (0, 1, 1),
            OP_ADD | OP_MUL | OP_MIN | OP_MAX => (2, 1, 0),
            OP_CONST_ADD | OP_CONST_MUL => (1, 1, 1),
            OP_ABS | OP_SQUEEZE => (1, 1, 0),
            OP_RANGE_CHOICE => (3, 1, 2),
            _ => return ERR_BAD_PROGRAM,
        };
        if pc + args >= code.len() {
            return ERR_BAD_PROGRAM;
        }
        for a in 0..args {
            let v = code[pc + 1 + a] as usize;
            let ok = if code[pc] == OP_LEAF { v < leaves.len() } else { v < consts.len() };
            if !ok {
                return ERR_BAD_PROGRAM;
            }
        }
        if depth < pops {
            return ERR_BAD_PROGRAM;
        }
        depth = depth - pops + pushes;
        max_depth = max_depth.max(depth);
        pc += 1 + args;
    }
    if depth != 1 || dst.len() < (sx * sz) as usize * sy {
        return ERR_BAD_PROGRAM;
    }
    let mut stack = STACK.take();
    stack.clear();
    stack.resize(max_depth * sy, 0.0);
    for z in 0..sz {
        for x in 0..sx {
            let (bx, bz) = (o.min[0] + x, o.min[2] + z);
            let col = (x + z * sx) as usize * sy;
            let mut sp = 0usize;
            let mut pc = 0;
            while pc < code.len() {
                match code[pc] {
                    OP_LEAF => {
                        let l = &leaves[code[pc + 1] as usize];
                        let out = &mut stack[sp * sy..sp * sy + sy];
                        match l.kind {
                            LEAF_CONST => out.fill(l.value),
                            LEAF_INTERP => interp_column(l, bx, bz, o.min[1], out),
                            _ => out.copy_from_slice(unsafe { std::slice::from_raw_parts(l.ptr.add(col), sy) }),
                        }
                        sp += 1;
                        pc += 2;
                    }
                    op @ (OP_ADD | OP_MUL | OP_MIN | OP_MAX) => {
                        let (lo, hi) = stack.split_at_mut((sp - 1) * sy);
                        let a = &mut lo[(sp - 2) * sy..];
                        let b = &hi[..sy];
                        match op {
                            OP_ADD => a.iter_mut().zip(b).for_each(|(l, &r)| *l += r),
                            OP_MUL => a.iter_mut().zip(b).for_each(|(l, &r)| *l *= r),
                            // MinSampler: right < left ? right : left
                            OP_MIN => a.iter_mut().zip(b).for_each(|(l, &r)| {
                                if r < *l {
                                    *l = r
                                }
                            }),
                            _ => a.iter_mut().zip(b).for_each(|(l, &r)| {
                                if r > *l {
                                    *l = r
                                }
                            }),
                        }
                        sp -= 1;
                        pc += 1;
                    }
                    op @ (OP_CONST_ADD | OP_CONST_MUL) => {
                        let c = consts[code[pc + 1] as usize];
                        let a = &mut stack[(sp - 1) * sy..sp * sy];
                        if op == OP_CONST_ADD {
                            a.iter_mut().for_each(|v| *v += c);
                        } else {
                            a.iter_mut().for_each(|v| *v *= c);
                        }
                        pc += 2;
                    }
                    OP_ABS => {
                        stack[(sp - 1) * sy..sp * sy].iter_mut().for_each(|v| *v = v.abs());
                        pc += 1;
                    }
                    OP_SQUEEZE => {
                        stack[(sp - 1) * sy..sp * sy].iter_mut().for_each(|v| *v = squeeze(*v));
                        pc += 1;
                    }
                    _ => {
                        // RANGE_CHOICE: [whenInRange, input, whenOutOfRange]
                        let (min, max) = (consts[code[pc + 1] as usize], consts[code[pc + 2] as usize]);
                        let base = (sp - 3) * sy;
                        for i in 0..sy {
                            let input = stack[base + sy + i];
                            if !(input >= min) || !(input < max) {
                                stack[base + i] = stack[base + 2 * sy + i];
                            }
                        }
                        sp -= 2;
                        pc += 3;
                    }
                }
            }
            dst[col..col + sy].copy_from_slice(&stack[..sy]);
        }
    }
    STACK.set(stack);
    0
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn terrain_matches_interpreter_bit_for_bit() {
        let volume = Out { min: [-32, -64, 48], size: [16, 384, 16] };
        let mut seed = 42u32;
        let mut random = || {
            seed = seed.wrapping_mul(1664525).wrapping_add(1013904223);
            (seed as i32 as f32) / 1073741824.0
        };
        let mut actual = vec![0.0; 16 * 384 * 16];
        let mut expected = actual.clone();
        let beard: Vec<_> = (0..actual.len()).map(|_| random()).collect();
        let mut cells: Vec<_> = (0..7 * 1225).map(|_| random()).collect();
        for (i, v) in cells.iter_mut().enumerate().step_by(13) {
            *v = [-0.0, 0.0, 1.0, -1.0, f32::from_bits(1)][i % 5];
        }
        let mut leaves = std::array::from_fn::<_, 7, _>(|i| Leaf {
            kind: LEAF_INTERP, _pad: 0, ptr: cells[i * 1225..].as_ptr(),
            cell_size: [5, 49, 5], cell_min: volume.min,
            cs_xz: 4, cs_y: 8, inv_xz: 0.25, inv_y: 0.125, value: 0.0, _pad2: 0,
        });
        leaves[1].kind = LEAF_CONST;
        leaves[1].value = 64.0;
        leaves[6].ptr = beard.as_ptr();
        for kind in [LEAF_CONST, LEAF_BUF] {
            leaves[6].kind = kind;
            // An unused constant selects the generic interpreter without changing the graph.
            let args = [1.5, -1_000_000.0, 0.0, 123.0];
            assert!(terrain_matches(&TERRAIN, &args[..3], &leaves, &volume));
            assert_eq!(eval(&TERRAIN, &args, &leaves, &volume, &mut expected), 0);
            assert_eq!(eval(&TERRAIN, &args[..3], &leaves, &volume, &mut actual), 0);
            for (i, (&a, &e)) in actual.iter().zip(&expected).enumerate() {
                assert_eq!(a.to_bits(), e.to_bits(), "block {i}, context kind {kind}");
            }
        }
        leaves[4].cell_min[1] += 8;
        assert!(!terrain_matches(&TERRAIN, &[1.5, -1_000_000.0, 0.0], &leaves, &volume));
    }
}
