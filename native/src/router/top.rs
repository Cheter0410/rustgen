//! FindTopSurface uses a volume for its upper bound but **scalar** probes for
//! density. In particular, scalar multiplication and lerp have short cuts.
//! Flatten just the supported scalar subset once per call; never approximate
//! an unknown sampleValue with sampleVolume on a singleton.

use super::*;

const LIMIT: usize = 32;

#[derive(Clone, Copy)]
enum Step<'a> {
    Constant(f32),
    Column(&'a [f32]),
    Gradient { start: i32, min: i32, max: i32, base: f32, factor: f32 },
    Add(usize, usize),
    Mul(usize, usize),
    ConstAdd(usize, f32),
    ConstMul(usize, f32),
    Leaky(usize, f32),
    Clamp(usize, f32, f32),
    LerpFirst(usize, f32, usize),
}

struct Probe<'a> {
    steps: [Step<'a>; LIMIT],
    len: usize,
}

impl<'a> Probe<'a> {
    fn append(&mut self, e: &'a Eval<'_>, v: VolKey, id: i32, depth: usize) -> Option<usize> {
        if depth == LIMIT || self.len == LIMIT {
            return None;
        }
        let &[op, a, b, c, p, q, r, s] = e.p.nodes.get(id as usize)?;
        let mut child = |id| self.append(e, v, id, depth + 1);
        let step = match op {
            OP_CONST => Step::Constant(e.f(p)),
            // Overworld offset and factor are shared with upperBound. Vanilla
            // reads the cached volume at the same X/Z with Y fixed to zero.
            // A missing cache, different slice or volume must go back to Java.
            OP_SLICE_Y if p == 0 => Step::Column(e.memo.get(&(a as usize, v))?),
            OP_GRAD_CLAMP if p == 1 && r <= s => Step::Gradient {
                start: q, min: r, max: s, base: e.f(a), factor: e.f(a + 1),
            },
            OP_ADD => Step::Add(child(a)?, child(b)?),
            OP_MUL => Step::Mul(child(a)?, child(b)?),
            OP_CONST_ADD => Step::ConstAdd(child(a)?, e.f(p)),
            OP_CONST_MUL => Step::ConstMul(child(a)?, e.f(p)),
            OP_LEAKY => Step::Leaky(child(a)?, e.f(p)),
            OP_CLAMP => Step::Clamp(child(a)?, e.f(p), e.f(q)),
            OP_LERP_CF => Step::LerpFirst(child(a)?, e.f(p), child(c)?),
            _ => return None,
        };
        let idx = self.len;
        *self.steps.get_mut(idx)? = step;
        self.len += 1;
        Some(idx)
    }

    fn density(&self, column: usize, y: i32) -> f32 {
        let mut reg = [0f32; LIMIT];
        for (i, &op) in self.steps[..self.len].iter().enumerate() {
            reg[i] = match op {
                Step::Constant(v) => v,
                Step::Column(values) => values[column],
                Step::Gradient { start, min, max, base, factor } => {
                    base + y.clamp(min, max).wrapping_sub(start) as f32 * factor
                }
                Step::Add(l, r) => reg[l] + reg[r],
                Step::Mul(l, r) => if reg[l] == 0.0 { 0.0 } else { reg[l] * reg[r] },
                Step::ConstAdd(l, c) => reg[l] + c,
                Step::ConstMul(l, c) => reg[l] * c,
                Step::Leaky(l, k) => if reg[l] > 0.0 { reg[l] } else { reg[l] * k },
                Step::Clamp(l, min, max) => clampf(reg[l], min, max),
                Step::LerpFirst(a, first, b) => {
                    let t = reg[a];
                    if t == 0.0 { first } else if t == 1.0 { reg[b] } else { lerp(t, first, reg[b]) }
                }
            };
        }
        reg[self.len - 1]
    }
}

impl Eval<'_> {
    pub(super) fn find_top(&mut self, density: i32, upper: i32, lower: i32, cell: i32,
                           v: &Volume, out: &mut [f32]) -> Option<()> {
        if cell <= 0 || v.size[1] != 1 || v.min[1] != 0 {
            return None;
        }
        self.sample(upper as usize, v, out);
        if self.error != 0 {
            return None;
        }
        let mut plan = Probe { steps: [Step::Constant(0.0); LIMIT], len: 0 };
        plan.append(self, key(v), density, 0)?;
        for (col, value) in out.iter_mut().enumerate() {
            let mut y = ((*value / cell as f32).floor() as i32).wrapping_mul(cell);
            *value = lower as f32;
            // Bound pathological datapacks and reject integer underflow. The
            // vanilla 26.3 overworld needs at most 49 steps (320 to -64).
            let mut remaining = 4096;
            while y > lower {
                if remaining == 0 {
                    return None;
                }
                if plan.density(col, y) > 0.0 {
                    *value = y as f32;
                    break;
                }
                remaining -= 1;
                y = y.checked_sub(cell)?;
            }
        }
        Some(())
    }
}

/// Original scalar semantics, not sampleVolume on a singleton. The caller
/// validates context modes against an empty Blender before exporting the plan.
pub(crate) struct ScalarGraph<'a> {
    prog: &'a Program,
    root: usize,
    ctx: Ctx<'a>,
    memo: HashMap<(usize, [i32; 3]), f32>,
    remaining: usize,
}

pub(crate) struct ScalarExclusion<'a> {
    graph: ScalarGraph<'a>,
    depth: usize,
}

pub(crate) struct ExclusionSample {
    pub(crate) value: f32,
    pub(crate) erosion: f32,
    pub(crate) depth: Option<f32>,
}

impl<'a> ScalarExclusion<'a> {
    pub(crate) fn new(prog: &'a Program, erosion: usize, depth: usize, ctx: Ctx<'a>) -> Option<Self> {
        if depth >= prog.len() { return None; }
        Some(Self { graph: ScalarGraph::new(prog, erosion, ctx, false)?, depth })
    }

    pub(crate) fn sample(&mut self, x: i32, y: i32, z: i32) -> Option<ExclusionSample> {
        let at = [x, y, z];
        self.graph.reset();
        // The stock compiler wraps the original left ConstSub in YSampler(0). Depth still receives the actual requested Y.
        let erosion = self.graph.eval(self.graph.root, [x, 0, z], 0)?;
        let left = -0.225f32 - erosion;
        // Original MinSampler returns before evaluating Depth if left <= its
        // rightMinValue (positive zero). ConstAdd's constant is -0.9f32.
        if left <= 0.0 {
            return Some(ExclusionSample { value: left, erosion, depth: None });
        }
        let depth = self.graph.eval(self.depth, at, 0)?;
        let right = -java_min(-(depth + -0.9f32), -0.0);
        Some(ExclusionSample { value: java_min(left, right), erosion, depth: Some(depth) })
    }
}

impl<'a> ScalarGraph<'a> {
    pub(crate) fn find_top(prog: &'a Program, root: usize, ctx: Ctx<'a>) -> Option<Self> {
        Self::new(prog, root, ctx, true)
    }

    fn new(prog: &'a Program, root: usize, ctx: Ctx<'a>, find_top: bool) -> Option<Self> {
        if root >= prog.len() || prog.len() > 256 || ctx.mode.len() != ctx.vals.len()
            || ctx.mode.iter().any(|&mode| !matches!(mode, 0 | 1))
            || (find_top && !prog.nodes.iter().any(|n| n[0] == OP_FIND_TOP))
        {
            return None;
        }
        // Reject graphs containing an unsupported operation even when this point might omit it.
        for &[op, _, _, _, _, _, _, scalar_bounds] in &prog.nodes {
            match op {
                OP_FIND_TOP if find_top => {}
                OP_CONST | OP_NOISE | OP_NOISE_SXZ | OP_NOISE_SXYZ | OP_SHIFT_B
                | OP_GRAD_CLAMP | OP_ADD | OP_SUB | OP_MUL | OP_DIV | OP_CONST_ADD | OP_CONST_MUL
                | OP_CONST_MIN | OP_CONST_MAX | OP_CONST_SUB | OP_CONST_DIV | OP_ABS | OP_SQUARE
                | OP_CUBE | OP_SQRT | OP_LEAKY | OP_RECIP | OP_NEG | OP_SQUEEZE | OP_CLAMP
                | OP_RANGE | OP_RANGE_CONST | OP_LERP | OP_LERP_CF | OP_LERP_CS | OP_SLICE_X
                | OP_SLICE_Y | OP_SLICE_Z | OP_SLICE_XZ | OP_CACHE | OP_PASS | OP_CTX | OP_SPLINE
                | OP_BLEND_DENSITY => {}
                OP_MIN | OP_MAX if scalar_bounds == 1 => {}
                _ => return None,
            }
        }
        Some(Self { prog, root, ctx, memo: HashMap::new(), remaining: 0 })
    }

    fn reset(&mut self) {
        self.memo.clear();
        self.remaining = 32_768;
    }

    pub(crate) fn sample_top(&mut self, x: i32, z: i32) -> Option<f32> {
        self.reset();
        self.eval(self.root, [x, 0, z], 0)
    }

    fn eval(&mut self, id: usize, at: [i32; 3], depth: usize) -> Option<f32> {
        if depth >= 64 || self.remaining == 0 {
            return None;
        }
        self.remaining -= 1;
        let prog = self.prog;
        let &[op, a, b, c, p, q, r, s] = prog.nodes.get(id)?;
        let [x, y, z] = at;
        let f = |i: i32| prog.f32s.get(i as usize).copied();
        let d = |i: i32| prog.f64s.get(i as usize).copied();
        let stack = |i: i32| unsafe { prog.stacks.get(i as usize)?.as_ref() };
        let mut sub = |child: i32| self.eval(child as usize, at, depth + 1);
        let value = match op {
            OP_FIND_TOP => {
                if q <= 0 { return None; }
                let top = sub(b)?;
                let mut py = ((top / q as f32).floor() as i32).wrapping_mul(q);
                if py <= p { return Some(p as f32); }
                for _ in 0..4096 {
                    if self.eval(a as usize, [x, py, z], depth + 1)? > 0.0 { return Some(py as f32); }
                    py = py.checked_sub(q)?;
                    if py < p { return Some(p as f32); }
                }
                return None;
            }
            OP_CONST => f(p)?,
            OP_NOISE => stack(p)?.get(x as f64 * d(q)?, y as f64 * d(r)?, z as f64 * d(q)?),
            OP_NOISE_SXZ | OP_NOISE_SXYZ => {
                let sx = d(q)?;
                let nx = x as f64 * sx + sub(a)? as f64;
                let mut ny = y as f64 * d(r)?;
                if op == OP_NOISE_SXYZ { ny += sub(b)? as f64; }
                let nz = z as f64 * sx + sub(c)? as f64;
                stack(p)?.get(nx, ny, nz)
            }
            OP_SHIFT_B => 4.0 * stack(p)?.get(z as f64 * 0.25, x as f64 * 0.25, 0.0),
            OP_GRAD_CLAMP if r <= s => f(a)? + at.get(p as usize)?.clamp(&r, &s).wrapping_sub(q) as f32 * f(a + 1)?,
            OP_ADD => sub(a)? + sub(b)?,
            OP_SUB => sub(a)? - sub(b)?,
            OP_MUL => {
                let left = sub(a)?;
                if left == 0.0 { 0.0 } else { left * sub(b)? }
            }
            OP_DIV => sub(a)? / sub(b)?,
            OP_MIN => {
                let left = sub(a)?;
                if left <= f(p)? { left } else { java_min(left, sub(b)?) }
            }
            OP_MAX => {
                let left = sub(a)?;
                if left >= f(p)? { left } else { -java_min(-left, -sub(b)?) }
            }
            OP_CONST_ADD => sub(a)? + f(p)?,
            OP_CONST_MUL => sub(a)? * f(p)?,
            OP_CONST_MIN => java_min(sub(a)?, f(p)?),
            OP_CONST_MAX => -java_min(-sub(a)?, -f(p)?),
            OP_CONST_SUB => f(p)? - sub(a)?,
            OP_CONST_DIV => f(p)? / sub(a)?,
            OP_ABS => sub(a)?.abs(),
            OP_SQUARE => { let n = sub(a)?; n * n }
            OP_CUBE => { let n = sub(a)?; n * n * n }
            OP_SQRT => (sub(a)? as f64).sqrt() as f32,
            OP_LEAKY => { let n = sub(a)?; if n > 0.0 { n } else { n * f(p)? } }
            OP_RECIP => 1.0 / sub(a)?,
            OP_NEG => -sub(a)?,
            OP_SQUEEZE => { let n = clampf(sub(a)?, -1.0, 1.0); n / 2.0 - n * n * n / 24.0 }
            OP_CLAMP => clampf(sub(a)?, f(p)?, f(q)?),
            OP_RANGE | OP_RANGE_CONST => {
                let n = sub(a)?;
                let inside = n >= f(p)? && n < f(q)?;
                if op == OP_RANGE { sub(if inside { b } else { c })? } else { f(if inside { r } else { s })? }
            }
            OP_LERP | OP_LERP_CF | OP_LERP_CS => {
                let t = sub(a)?;
                let first = |sub: &mut dyn FnMut(i32) -> Option<f32>| if op == OP_LERP_CF { f(p) } else { sub(b) };
                let second = |sub: &mut dyn FnMut(i32) -> Option<f32>| if op == OP_LERP_CS { f(p) } else { sub(c) };
                if t == 0.0 { first(&mut sub)? } else if t == 1.0 { second(&mut sub)? }
                else { lerp(t, first(&mut sub)?, second(&mut sub)?) }
            }
            OP_SLICE_X | OP_SLICE_Y | OP_SLICE_Z | OP_SLICE_XZ => {
                let pos = match op {
                    OP_SLICE_X => [p, y, z],
                    OP_SLICE_Y => [x, p, z],
                    OP_SLICE_Z => [x, y, p],
                    _ => [p, y, q],
                };
                self.cached(a as usize, pos, depth + 1)?
            }
            OP_CACHE => self.cached(a as usize, at, depth + 1)?,
            OP_PASS | OP_BLEND_DENSITY => sub(a)?, // exact identity under the empty-Blender guard
            OP_CTX => match self.ctx.mode.get(p as usize).copied()? {
                0 => self.eval(a as usize, at, depth + 1)?,
                1 => *self.ctx.vals.get(p as usize)?,
                _ => return None,
            },
            OP_SPLINE if (1..=16).contains(&q) => {
                let mut coords = [0.0; 16];
                for (i, coord) in coords[..q as usize].iter_mut().enumerate() {
                    *coord = sub(*prog.ints.get((r as usize).checked_add(i)?)?)?;
                }
                self.spline(p as usize, &coords[..q as usize], depth + 1)?
            }
            _ => return None,
        };
        value.is_finite().then_some(value)
    }

    fn cached(&mut self, id: usize, at: [i32; 3], depth: usize) -> Option<f32> {
        let key = (id, at);
        if let Some(&value) = self.memo.get(&key) {
            return Some(value);
        }
        let value = self.eval(id, at, depth)?;
        self.memo.insert(key, value);
        Some(value)
    }

    fn spline(&mut self, s: usize, coords: &[f32], depth: usize) -> Option<f32> {
        if depth >= 64 || self.remaining == 0 { return None; }
        self.remaining -= 1;
        let p = self.prog;
        let ints = p.ints.get(s..)?;
        let f = |i: i32| p.f32s.get(i as usize).copied();
        if *ints.first()? == 0 {
            return f(*ints.get(1)?);
        }
        if ints[0] != 1 { return None; }
        let &input = coords.get(*ints.get(1)? as usize)?;
        let count = *ints.get(2)?;
        if !(1..=256).contains(&count) { return None; }
        let (points, count) = (ints.get(3..3 + 3 * count as usize)?, count as usize);
        let loc = |i: usize| f(points[3 * i]);
        let der = |i: usize| f(points[3 * i + 1]);
        let val = |i: usize| points[3 * i + 2] as usize;

        let mut from = 0;
        let mut len = count;
        while len > 0 {
            let mid = from + len / 2;
            if input < loc(mid)? { len /= 2; } else { from = mid + 1; len -= len / 2 + 1; }
        }
        if from == 0 || from == count {
            let i = if from == 0 { 0 } else { count - 1 };
            let v = self.spline(val(i), coords, depth + 1)?;
            let d = der(i)?;
            return Some(if d == 0.0 { v } else { v + d * (input - loc(i)?) });
        }
        let i = from - 1;
        let (x1, x2) = (loc(i)?, loc(i + 1)?);
        let t = (input - x1) / (x2 - x1);
        let y1 = self.spline(val(i), coords, depth + 1)?;
        let y2 = self.spline(val(i + 1), coords, depth + 1)?;
        let a = der(i)? * (x2 - x1) - (y2 - y1);
        let b = -der(i + 1)? * (x2 - x1) + (y2 - y1);
        Some(lerp(t, y1, y2) + t * (1.0 - t) * lerp(t, a, b))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn run(nodes: &[[i32; 8]], constants: &[f32], size: [i32; 3]) -> Result<Vec<u32>, i32> {
        let v = Volume { min: [0; 3], step: [1; 3], size };
        let p = Program::new(nodes.as_flattened(), constants, &[], &[], &[], nodes.len() as i32 - 1).unwrap();
        let ctx = Ctx { mode: &[], vals: &[] };
        let mut e = Eval::new(&p, &ctx);
        let mut out = vec![f32::NAN; vsize(&v)];
        e.sample(p.root, &v, &mut out);
        if e.error != 0 { return Err(e.error); }
        Ok(out.into_iter().map(f32::to_bits).collect())
    }

    fn run_scalar(nodes: &[[i32; 8]], constants: &[f32]) -> Option<f32> {
        let p = Program::new(nodes.as_flattened(), constants, &[], &[], &[], nodes.len() as i32 - 1).ok()?;
        let ctx = Ctx { mode: &[], vals: &[] };
        ScalarGraph::find_top(&p, p.root, ctx)?.sample_top(-47, 71)
    }

    #[test]
    fn scalar_exclusion_is_lazy_and_matches_java_threshold_bits() {
        let mut nodes = [
            [OP_CONST, -1, -1, -1, 0, 0, 0, 0],
            [OP_CONST, -1, -1, -1, 1, 0, 0, 0],
        ];
        let sample = |nodes: &[[i32; 8]; 2], erosion: f32, depth: f32| {
            let constants = [erosion, depth];
            let program = Program::new(nodes.as_flattened(), &constants, &[], &[], &[], 1).unwrap();
            let ctx = Ctx { mode: &[], vals: &[] };
            ScalarExclusion::new(&program, 0, 1, ctx)?.sample(-1, -37, 415)
        };
        let at_edge = sample(&nodes, -0.225f32, f32::INFINITY).unwrap();
        assert_eq!(at_edge.value.to_bits(), 0);
        assert!(at_edge.depth.is_none());
        assert_eq!(at_edge.erosion.to_bits(), (-0.225f32).to_bits());
        assert!(sample(&nodes, -0.7, f32::INFINITY).is_none());
        for (erosion, depth, expected) in [(-0.7f32, 0.9f32, 0.0f32), (-0.7, 1.0, 1.0f32 + -0.9), (-0.7, 4.3, -0.225f32 - -0.7f32)] {
            let actual = sample(&nodes, erosion, depth).unwrap();
            assert_eq!(actual.value.to_bits(), expected.to_bits());
            assert_eq!(actual.erosion.to_bits(), erosion.to_bits());
            assert_eq!(actual.depth.unwrap().to_bits(), depth.to_bits());
        }
        nodes[1][0] = OP_END_ISLANDS;
        assert!(sample(&nodes, 0.5, f32::INFINITY).is_none());
    }

    #[test]
    fn only_erosion_is_sliced_to_zero_y() {
        let nodes = [
            [OP_GRAD_CLAMP, 0, -1, -1, 1, 0, -50, 50],
            [OP_GRAD_CLAMP, 2, -1, -1, 1, 0, -50, 50],
        ];
        let constants = [-0.7f32, 0.025, 0.9, 0.015625];
        let program = Program::new(nodes.as_flattened(), &constants, &[], &[], &[], 1).unwrap();
        let ctx = Ctx { mode: &[], vals: &[] };
        let mut actual = ScalarExclusion::new(&program, 0, 1, ctx).unwrap();
        for y in [-20, 20] {
            let result = actual.sample(-209, y, 431).unwrap();
            assert_eq!(result.erosion.to_bits(), constants[0].to_bits());
            assert_eq!(result.depth.unwrap().to_bits(), (constants[2] + y as f32 * constants[3]).to_bits());
        }
    }

    #[test]
    fn scalar_find_top_matches_negative_alignment_and_skips_zero_multiply() {
        let g = [
            [OP_GRAD_CLAMP, 0, -1, -1, 1, 0, -100, 100], // 8 - y
            [OP_CONST, -1, -1, -1, 2, 0, 0, 0],
            [OP_FIND_TOP, 0, 1, -1, -17, 8, 0, 0],
        ];
        for (bound, result) in [(17.9, 0f32), (-0.1, -8.), (-8.01, -16.), (-17., -17.), (-99., -17.)] {
            assert_eq!(run_scalar(&g, &[8., -1., bound]).map(f32::to_bits), Some(result.to_bits()));
        }
        let lazy = [
            [OP_CONST, -1, -1, -1, 0, 0, 0, 0],
            [OP_CONST, -1, -1, -1, 1, 0, 0, 0],
            [OP_MUL, 0, 1, -1, 0, 0, 0, 0],
            [OP_CONST_ADD, 2, -1, -1, 2, 0, 0, 0],
            [OP_CONST, -1, -1, -1, 3, 0, 0, 0],
            [OP_FIND_TOP, 3, 4, -1, -64, 8, 0, 0],
        ];
        assert_eq!(run_scalar(&lazy, &[-0.0, f32::INFINITY, 1.0, 16.25]), Some(16.0));
    }

    #[test]
    fn scalar_find_top_uses_the_original_min_bound_and_rejects_unknown_ops() {
        let mut g = [
            [OP_CONST, -1, -1, -1, 0, 0, 0, 0],
            [OP_CONST, -1, -1, -1, 1, 0, 0, 0],
            [OP_MIN, 0, 1, -1, 2, 0, 0, 1],
            [OP_FIND_TOP, 1, 2, -1, -64, 8, 0, 0],
        ];
        assert_eq!(run_scalar(&g, &[16., 32., 32.]), Some(16.));
        g[2][7] = 0;
        assert_eq!(run_scalar(&g, &[16., 32., 32.]), None);
        g[2][0] = OP_INTERP;
        assert_eq!(run_scalar(&g, &[16., 32., 32.]), None);
    }

    #[test]
    fn floor_negative_bound_strict_positive_and_non_aligned_lower() {
        let graph = [
            [OP_GRAD_CLAMP, 0, -1, -1, 1, 0, -100, 100], // 8 - y
            [OP_CONST, -1, -1, -1, 2, 0, 0, 0],
            [OP_FIND_TOP, 0, 1, -1, -17, 8, 0, 0],
        ];
        for (bound, result) in [(17.9, 0f32), (-0.1, -8.), (-8.01, -16.), (-17., -17.), (-99., -17.)] {
            assert_eq!(run(&graph, &[8., -1., bound], [1; 3]).unwrap(), [result.to_bits()]);
        }
    }

    #[test]
    fn scalar_mul_and_lerp_endpoints_are_not_volume_arithmetic() {
        let graph = [
            [OP_CONST, -1, -1, -1, 0, 0, 0, 0],
            [OP_CONST, -1, -1, -1, 1, 0, 0, 0],
            [OP_CONST, -1, -1, -1, 2, 0, 0, 0],
            [OP_MUL, 0, 1, -1, 0, 0, 0, 0],      // 0 * infinity -> 0 for sampleValue
            [OP_CONST_ADD, 3, -1, -1, 2, 0, 0, 0],
            [OP_LERP_CF, 2, -1, 4, 3, 0, 0, 0],  // alpha = 1: take second without cancellation
            [OP_FIND_TOP, 5, 2, -1, -64, 1, 0, 0],
        ];
        assert_eq!(run(&graph, &[0., f32::INFINITY, 1., 33_554_432.], [1; 3]).unwrap(), [1f32.to_bits()]);
    }

    #[test]
    fn shared_overworld_columns_at_the_exact_density_threshold() {
        // Overworld's upper bound and interior density. With factor=4 and
        // offset=0.068359375 both terms cancel exactly at y=128. Moving one
        // column increases offset by 1/16, raising the first hit by 8.
        let graph = [
            [OP_GRAD_CLAMP, 0, -1, -1, 0, 0, 0, 1], // offset(x)
            [OP_CACHE, 0, -1, -1, 0, 0, 0, 0],
            [OP_CONST, -1, -1, -1, 2, 0, 0, 0],     // factor
            [OP_CACHE, 2, -1, -1, 1, 0, 0, 0],
            [OP_CONST_DIV, 3, -1, -1, 3, 0, 0, 0],
            [OP_SUB, 4, 1, -1, 0, 0, 0, 0],
            [OP_CONST_MUL, 5, -1, -1, 4, 0, 0, 0],
            [OP_CONST_ADD, 6, -1, -1, 5, 0, 0, 0],  // upper
            [OP_SLICE_Y, 1, -1, -1, 0, 0, 0, 0],
            [OP_SLICE_Y, 3, -1, -1, 0, 0, 0, 0],
            [OP_GRAD_CLAMP, 6, -1, -1, 1, -64, -64, 320],
            [OP_ADD, 10, 8, -1, 0, 0, 0, 0],
            [OP_MUL, 11, 9, -1, 0, 0, 0, 0],
            [OP_LEAKY, 12, -1, -1, 8, 0, 0, 0],
            [OP_CONST_MUL, 13, -1, -1, 2, 0, 0, 0],
            [OP_CONST_ADD, 14, -1, -1, 9, 0, 0, 0],
            [OP_CLAMP, 15, -1, -1, 10, 11, 0, 0],
            [OP_CONST_ADD, 16, -1, -1, 12, 0, 0, 0],
            [OP_FIND_TOP, 17, 7, -1, -64, 8, 0, 0],
        ];
        let f = [0.068359375, 0.0625, 4., 0.2734375, -128., 128., 1.5, -0.0078125,
                 0.25, -0.703125, -64., 64., -0.390625];
        assert_eq!(run(&graph, &f, [2, 1, 2]).unwrap(), [120., 128., 120., 128.].map(f32::to_bits));
    }

    #[test]
    fn refuses_uncached_slices_invalid_volumes_and_unbounded_scans() {
        let mut graph = [
            [OP_CONST, -1, -1, -1, 0, 0, 0, 0],
            [OP_SLICE_Y, 0, -1, -1, 0, 0, 0, 0],
            [OP_CONST, -1, -1, -1, 1, 0, 0, 0],
            [OP_FIND_TOP, 1, 2, -1, -64, 1, 0, 0],
        ];
        assert_eq!(run(&graph, &[0., 8.], [1; 3]), Err(ERR_BAD_NODE));
        graph[3][1] = 0;
        assert_eq!(run(&graph, &[0., 8.], [1, 2, 1]), Err(ERR_BAD_NODE));
        assert_eq!(run(&graph, &[0., 1e9], [1; 3]), Err(ERR_BAD_NODE));
        graph[3][5] = 0;
        assert_eq!(run(&graph, &[0., 8.], [1; 3]), Err(ERR_BAD_NODE));
    }
}
