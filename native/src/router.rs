//! Native evaluation of a compiled density sampler graph (MC 26.3 `DensitySampler.sampleVolume`).
//!
//! The Java side (`NativeRouter`) translates a sampler graph into a flat node list; this evaluates it over a
//! `DensityVolume` with the exact float semantics of each sampler's `sampleVolume` (same operand order, no fused
//! multiply-add), so the output buffer is bit-identical to Java's. Shared sub-graphs are evaluated once per volume.
//!
//! Node layout: 8 i32 per node, `[op, c0, c1, c2, p0, p1, p2, p3]`; `c*` are child node indices, `p*` op parameters
//! (indices into the f32 / f64 / pointer / int tables, or raw ints).

use crate::noise::{Stack, Volume};
use std::collections::HashMap;
use std::hash::{Hash, Hasher};

mod blend;
mod top;
pub(crate) use top::{ScalarExclusion, ScalarGraph};
const OP_BLEND_DENSITY: i32 = 75; // c0 = density input, p0 = snapshot offset after context slots
pub const OP_FIND_TOP: i32 = 74; // c0 = scalar density, c1 = upper bound, p0 = lower bound, p1 = cell height

pub const OP_CONST: i32 = 0; // p0 = f32 idx
pub const OP_NOISE: i32 = 1; // p0 = stack ptr idx, p1 = f64 idx xzScale, p2 = f64 idx yScale
pub const OP_NOISE_SXZ: i32 = 2; // c0 shiftX, c2 shiftZ, p0..p2 as OP_NOISE
pub const OP_NOISE_SXYZ: i32 = 3; // c0 shiftX, c1 shiftY, c2 shiftZ
pub const OP_SHIFT_B: i32 = 7; // p0 = stack ptr idx
pub const OP_GRAD_CLAMP: i32 = 4; // p0 = axis, p1 = from, p2 = min, p3 = max, c0 = f32 idx fromValue (factor at +1)
pub const OP_GRAD_REPEAT: i32 = 5; // p0 = axis, p1 = from, p2 = range, c0 = f32 idx fromValue (factor at +1)
pub const OP_GRAD_MIRROR: i32 = 6;
pub const OP_ADD: i32 = 10;
pub const OP_SUB: i32 = 11;
pub const OP_MUL: i32 = 12;
pub const OP_DIV: i32 = 13;
pub const OP_MIN: i32 = 14;
pub const OP_MAX: i32 = 15;
pub const OP_CONST_ADD: i32 = 16; // c0, p0 = f32 idx
pub const OP_CONST_MUL: i32 = 17;
pub const OP_CONST_MIN: i32 = 18;
pub const OP_CONST_MAX: i32 = 19;
pub const OP_CONST_SUB: i32 = 20; // value - x
pub const OP_CONST_DIV: i32 = 21; // value / x
pub const OP_ABS: i32 = 30;
pub const OP_SQUARE: i32 = 31;
pub const OP_CUBE: i32 = 32;
pub const OP_SQRT: i32 = 33;
pub const OP_LEAKY: i32 = 34; // p0 = f32 idx negativeFactor
pub const OP_RECIP: i32 = 35;
pub const OP_NEG: i32 = 36;
pub const OP_SQUEEZE: i32 = 37;
pub const OP_SIGN: i32 = 39;
pub const OP_CLAMP: i32 = 40; // p0, p1 = f32 idx min, max
pub const OP_RANGE: i32 = 41; // c0 input, c1 whenInRange, c2 whenOutOfRange, p0/p1 = f32 idx min/max
pub const OP_RANGE_CONST: i32 = 42; // c0 input, p0..p3 = f32 idx min, max, in, out
pub const OP_LERP: i32 = 43; // c0 alpha, c1 first, c2 second
pub const OP_LERP_CF: i32 = 44; // c0 alpha, c2 second, p0 = f32 idx first
pub const OP_LERP_CS: i32 = 45; // c0 alpha, c1 first, p0 = f32 idx second
pub const OP_ISEL1: i32 = 46; // c0 input, c1 below, c2 above, p0 = f32 idx threshold
pub const OP_ISEL: i32 = 47; // c0 input, p0 = int idx (n, thresholds f32 idx..., children...)
pub const OP_SLICE_X: i32 = 50; // c0, p0 = coordinate
pub const OP_SLICE_Y: i32 = 51;
pub const OP_SLICE_Z: i32 = 52;
pub const OP_SLICE_XZ: i32 = 53; // c0, p0 = x, p1 = z
pub const OP_CACHE: i32 = 60; // c0
pub const OP_INTERP: i32 = 61; // c0, p0 = cellSizeXz, p1 = cellSizeY, p2/p3 = f32 idx inverses
pub const OP_PASS: i32 = 62; // c0 (identity: blend with empty blender)
pub const OP_CTX: i32 = 63; // c0 = fallback, p0 = context slot
pub const OP_END_ISLANDS: i32 = 65;
pub const OP_DISTANCE: i32 = 66;
// All distance nodes store the integer origin in p0, p1, p2.
pub const OP_DISTANCE_SQUARED: i32 = 67;
pub const OP_DISTANCE_MANHATTAN: i32 = 68;
pub const OP_DISTANCE_CHEBYSHEV: i32 = 69;
// c0 = input; c1 = multiple, or -1 for the IntegerMultipleSampler.
pub const OP_FLOOR: i32 = 70;
pub const OP_ROUND: i32 = 71;
pub const OP_CEIL: i32 = 72;
pub const OP_TRUNCATE: i32 = 73;
pub const OP_SPLINE: i32 = 64; // p0 = int idx of the spline root, p1 = coordinate count, p2 = int idx of the coordinate node list

pub struct Program {
    nodes: Vec<[i32; 8]>,
    f32s: Vec<f32>,
    f64s: Vec<f64>,
    stacks: Vec<*const Stack>,
    ints: Vec<i32>,
    pub root: usize,
}

unsafe impl Send for Program {}
unsafe impl Sync for Program {}

impl Program {
    pub fn len(&self) -> usize {
        self.nodes.len()
    }

    /// Return the exact value of a clamped affine-Y range's constant outside
    /// branch when the same endpoint proof used by `Eval::slab` succeeds.
    /// Independent of horizontal coordinates and of the sampler context.
    /// A missing proof does not predict the slab's contents.
    pub fn clamped_y_slab_outside_constant(&self, root: usize, volume: &Volume) -> Option<f32> {
        let [OP_RANGE, input, _, outside, lo, hi, ..] = *self.nodes.get(root)? else {
            return None;
        };
        let [OP_GRAD_CLAMP, value, _, _, 1, from, min, max] = *self.nodes.get(input as usize)? else {
            return None;
        };
        let [OP_CONST, _, _, _, constant, ..] = *self.nodes.get(outside as usize)? else {
            return None;
        };
        let f = |index: i32| self.f32s.get(index as usize).copied();
        clamp_slab_outside(volume, [from, min, max], f(value)?, f(value.checked_add(1)?)?, f(lo)?, f(hi)?)
            .then_some(f(constant)?)
    }

    pub fn new(nodes: &[i32], f32s: &[f32], f64s: &[f64], stacks: &[u64], ints: &[i32], root: i32) -> Result<Program, String> {
        if nodes.len() % 8 != 0 {
            return Err("node array length".into());
        }
        let nodes: Vec<[i32; 8]> = nodes.chunks(8).map(|c| c.try_into().unwrap()).collect();
        if root < 0 || root as usize >= nodes.len() {
            return Err("root".into());
        }
        Ok(Program {
            nodes,
            f32s: f32s.to_vec(),
            f64s: f64s.to_vec(),
            stacks: stacks.iter().map(|&p| p as *const Stack).collect(),
            ints: ints.to_vec(),
            root: root as usize,
        })
    }
}

/// Context slot resolution: mode 0 = fallback, 1 = constant `vals[slot]`,
/// or mode >= 2 = quart grid starting at `mode[slot] - 2` in the mode array.
/// Optional blending data follows ordinary slots; the C signature is unchanged.
pub struct Ctx<'a> {
    pub mode: &'a [i32],
    pub vals: &'a [f32],
}

#[derive(Clone, Copy, PartialEq, Eq, Hash)]
struct VolKey([i32; 9]);

fn key(v: &Volume) -> VolKey {
    VolKey([v.size[0], v.size[1], v.size[2], v.min[0], v.min[1], v.min[2], v.step[0], v.step[1], v.step[2]])
}

fn vsize(v: &Volume) -> usize {
    (v.size[0] * v.size[1] * v.size[2]) as usize
}

#[inline(always)]
fn idx(v: &Volume, x: i32, y: i32, z: i32) -> usize {
    (y + (x + z * v.size[0]) * v.size[1]) as usize
}

#[inline(always)]
fn lerp(a: f32, p0: f32, p1: f32) -> f32 {
    p0 + a * (p1 - p0)
}

/// Java Math.round(float) returns an int, with ties toward positive infinity.
/// Adding 0.5 in f32 would incorrectly round the predecessor of 0.5 to 1.
/// The saturating float-to-int cast also gives the required NaN/inf behaviour.
#[inline]
fn round_integer(op: i32, x: f32) -> f32 {
    match op {
        OP_FLOOR => x.floor(),
        OP_ROUND => (x as f64 + 0.5).floor() as i32 as f32,
        OP_CEIL => x.ceil(),
        OP_TRUNCATE => x.trunc(),
        _ => unreachable!(),
    }
}

/// Subtract in wrapping Java int arithmetic *before* rounding to float.
/// Specialize the metric once per volume, not once per inner-loop point.
fn distance_volume(v: &Volume, origin: [i32; 3], out: &mut [f32], metric: impl Fn(f32, f32, f32) -> f32) {
    let delta = |a: usize, k: i32| {
        origin[a].wrapping_sub(v.min[a].wrapping_add(k.wrapping_mul(v.step[a]))) as f32
    };
    let mut values = out.iter_mut();
    for z in 0..v.size[2] {
        let dz = delta(2, z);
        for x in 0..v.size[0] {
            let dx = delta(0, x);
            for y in 0..v.size[1] {
                *values.next().unwrap() = metric(dx, delta(1, y), dz);
            }
        }
    }
}

#[inline(always)]
fn clampf(v: f32, min: f32, max: f32) -> f32 {
    // Mth.clamp(float): value < min ? min : Math.min(value, max)
    if v < min { min } else { java_min(v, max) }
}

/// Math.min(float, float): NaN if either is NaN, -0.0 < +0.0
#[inline(always)]
fn java_min(a: f32, b: f32) -> f32 {
    if a != a {
        return a;
    }
    if a == 0.0 && b == 0.0 && (a.to_bits() | b.to_bits()) & 0x8000_0000 != 0 {
        return -0.0;
    }
    if a <= b { a } else { b }
}

fn floor_div(a: i32, b: i32) -> i32 {
    a.div_euclid(b) - if b < 0 && a.rem_euclid(b) != 0 { 1 } else { 0 }
}

fn floor_mod(a: i32, b: i32) -> i32 {
    a - floor_div(a, b) * b
}

// Each sampled child overwrites its output. Retain initialized vectors of
// the common sampler sizes so recursive calls avoid both malloc and clearing.
// 48 entries of at most 4096 floats bound retained payload to 768 KiB/thread.
thread_local! {
    static SPARES: std::cell::RefCell<Vec<Vec<f32>>> = const { std::cell::RefCell::new(Vec::new()) };
}

struct Buffer(Vec<f32>);

impl Buffer {
    fn take(len: usize) -> Self {
        let v = SPARES.with_borrow_mut(|free| {
            let at = free.iter().rposition(|b| b.len() == len)?;
            Some(free.swap_remove(at))
        });
        Self(v.unwrap_or_else(|| vec![0.0; len]))
    }
}

impl std::ops::Deref for Buffer {
    type Target = [f32];
    fn deref(&self) -> &[f32] { &self.0 }
}

impl std::ops::DerefMut for Buffer {
    fn deref_mut(&mut self) -> &mut [f32] { &mut self.0 }
}

impl Drop for Buffer {
    fn drop(&mut self) {
        if self.0.capacity() <= 4096 {
            SPARES.with_borrow_mut(|free| {
                if free.len() < 48 { free.push(std::mem::take(&mut self.0)); }
            });
        }
    }
}

// Optional proof counters; the normal release path has no atomic operation here.
#[cfg(feature = "stats")]
static SPLINE_COORD_ALLOCS: [std::sync::atomic::AtomicU64; 2] = [const { std::sync::atomic::AtomicU64::new(0) }; 2];

#[cfg(feature = "stats")]
#[unsafe(no_mangle)]
pub extern "C" fn wg_router_spline_coord_allocation_witness_v1(lane: i32) -> u64 {
    SPLINE_COORD_ALLOCS.get(lane as usize).map_or(0, |n| n.load(std::sync::atomic::Ordering::Relaxed))
}

// Stock Y-gradient operation witness: volumes, scalar computations, the
// remaining replicated entries, and single-height volumes. Release default is uninstrumented.
#[cfg(feature = "stats")]
static Y_GRADIENT_COUNTS: [std::sync::atomic::AtomicU64; 4] = [const { std::sync::atomic::AtomicU64::new(0) }; 4];

#[cfg(feature = "stats")]
#[unsafe(no_mangle)]
pub extern "C" fn wg_router_y_gradient_column_witness_v1(lane: i32) -> u64 {
    Y_GRADIENT_COUNTS.get(lane as usize).map_or(0, |n| n.load(std::sync::atomic::Ordering::Relaxed))
}

#[inline]
fn fill_y_gradient(out: &mut [f32], height: usize, mut compute: impl FnMut(usize) -> f32) {
    #[cfg(feature = "stats")]
    {
        use std::sync::atomic::Ordering::Relaxed;
        Y_GRADIENT_COUNTS[0].fetch_add(1, Relaxed);
        Y_GRADIENT_COUNTS[1].fetch_add(height as u64, Relaxed);
        Y_GRADIENT_COUNTS[2].fetch_add((out.len() - height) as u64, Relaxed);
        if height == 1 { Y_GRADIENT_COUNTS[3].fetch_add(1, Relaxed); }
    }
    if height == 1 {
        out.fill(compute(0));
        return;
    }
    for (y, value) in out[..height].iter_mut().enumerate() {
        *value = compute(y);
    }
    // Java volume layout is Y-first. Repeat whole columns using disjoint slices
    // of the caller's own buffer, doubling the initialized prefix when possible.
    // No view of a parent's or a temporary child's buffer is involved.
    let mut filled = height;
    while filled < out.len() {
        let (prefix, rest) = out.split_at_mut(filled);
        let copied = rest.len().min(filled);
        rest[..copied].copy_from_slice(&prefix[..copied]);
        filled += copied;
    }
}

/// A finite clamped affine Y axis is monotonic, including f32 rounding.
/// The old scan must decide any ambiguous, wrapping or degenerate case.
fn clamp_slab_outside(
    v: &Volume, coordinates: [i32; 3], value: f32, factor: f32, lo: f32, hi: f32,
) -> bool {
    let [from, min, max] = coordinates;
    if !(2..=16).contains(&v.size[1]) || v.step[1] != 1 || min > max
        || !value.is_finite() || !factor.is_finite() || factor == 0.0
        || !lo.is_finite() || !hi.is_finite() || lo >= hi
    {
        return false;
    }
    let first = v.min[1];
    let Some(last) = first.checked_add(v.size[1] - 1) else { return false };
    let Some(a) = first.clamp(min, max).checked_sub(from) else { return false };
    let Some(b) = last.clamp(min, max).checked_sub(from) else { return false };
    // Match sample's separate multiply/add, not a fused multiply-add.
    let endpoint = |relative: i32| value + relative as f32 * factor;
    let (a, b) = (endpoint(a), endpoint(b));
    a.is_finite() && b.is_finite() && ((a < lo && b < lo) || (a >= hi && b >= hi))
}

// Keep one table. Its original 64-bit payload size already had four bytes
// of tail padding, which now carry the compact volume tag.
#[repr(C)]
#[derive(Clone, Copy)]
struct MemoKey {
    node: usize,
    volume: VolKey,
    tag: u32,
}

impl PartialEq for MemoKey {
    fn eq(&self, other: &Self) -> bool {
        self.node == other.node && self.tag == other.tag
            && (self.tag != 0 || self.volume == other.volume)
    }
}
impl Eq for MemoKey {}
impl Hash for MemoKey {
    fn hash<H: Hasher>(&self, state: &mut H) {
        self.node.hash(state);
        if self.tag == 0 {
            self.volume.hash(state);
        } else {
            self.tag.hash(state);
        }
    }
}

#[derive(Default)]
struct Memo {
    volumes: [Option<VolKey>; 2],
    entries: HashMap<MemoKey, Buffer>,
}

impl Memo {
    fn tag(&self, vol: VolKey) -> u32 {
        if self.volumes[0] == Some(vol) { 1 }
        else if self.volumes[1] == Some(vol) { 2 }
        else { 0 }
    }

    fn remember(&mut self, node: usize, vol: VolKey) -> MemoKey {
        let mut tag = self.tag(vol);
        if tag == 0 {
            for (idx, slot) in self.volumes.iter_mut().enumerate() {
                if slot.is_none() {
                    *slot = Some(vol);
                    tag = idx as u32 + 1;
                    break;
                }
            }
        }
        MemoKey { node, volume: vol, tag }
    }

    // Read-only probes must neither claim new slots nor alias their third key
    // with a previously interned volume.
    fn get(&self, &(node, volume): &(usize, VolKey)) -> Option<&Buffer> {
        self.entries.get(&MemoKey { node, volume, tag: self.tag(volume) })
    }
}

pub struct Eval<'a> {
    p: &'a Program,
    ctx: &'a Ctx<'a>,
    memo: Memo,
    blend: Option<blend::Snapshot<'a>>,
    pub error: i32,
}

pub const ERR_BAD_NODE: i32 = -1;
const ERR_CONTEXT_MISS: i32 = -3; // Java may safely resample the whole volume

impl<'a> Eval<'a> {
    pub fn new(p: &'a Program, ctx: &'a Ctx<'a>) -> Self {
        Eval { p, ctx, memo: Memo::default(), blend: None, error: 0 }
    }

    fn f(&self, i: i32) -> f32 {
        self.p.f32s[i as usize]
    }

    /// Sample a slab at unit spacing. A vertical range predicate with a
    /// constant outside value only needs a single column to reject a slab.
    pub fn slab(&mut self, root: usize, v: &Volume, out: &mut [f32]) -> bool {
        let [op, input, _, outside, min, max, _, _] = self.p.nodes[root];
        if op == OP_RANGE && v.size[1] <= 16 {
            let axis = self.p.nodes[input as usize];
            let constant = self.p.nodes[outside as usize];
            if matches!(axis[0], OP_GRAD_CLAMP | OP_GRAD_REPEAT | OP_GRAD_MIRROR)
                && axis[4] == 1 && constant[0] == OP_CONST
            {
                if axis[0] == OP_GRAD_CLAMP && clamp_slab_outside(
                    v, [axis[5], axis[6], axis[7]], self.f(axis[1]), self.f(axis[1] + 1),
                    self.f(min), self.f(max),
                ) {
                    out.fill(self.f(constant[4]));
                    return false;
                }
                let col = Volume { min: v.min, step: v.step, size: [1, v.size[1], 1] };
                let mut values = [0.0; 16];
                self.sample(input as usize, &col, &mut values);
                if !values[..col.size[1] as usize].iter().any(|&y| y >= self.f(min) && y < self.f(max)) {
                    out.fill(self.f(constant[4]));
                    return false;
                }
            }
        }
        self.sample(root, v, out);
        true
    }

    /// `sampler.sampleVolume(context, out, v)` for node `n`.
    pub fn sample(&mut self, n: usize, v: &Volume, out: &mut [f32]) {
        let node = self.p.nodes[n];
        let [op, c0, c1, c2, p0, p1, p2, p3] = node;
        let len = vsize(v);
        let out = &mut out[..len];
        match op {
            OP_CONST => out.fill(self.f(p0)),
            OP_NOISE => {
                out.fill(0.0);
                let stack = unsafe { &*self.p.stacks[p0 as usize] };
                stack.add_to_volume(out, v, self.p.f64s[p1 as usize], self.p.f64s[p2 as usize], 1.0);
            }
            OP_NOISE_SXZ | OP_NOISE_SXYZ => {
                let stack = unsafe { &*self.p.stacks[p0 as usize] };
                let (xzs, ys) = (self.p.f64s[p1 as usize], self.p.f64s[p2 as usize]);
                self.sample(c0 as usize, v, out);
                let sy = if op == OP_NOISE_SXYZ { Some(self.child(c1 as usize, v)) } else { None };
                let sz = self.child(c2 as usize, v);
                if op == OP_NOISE_SXZ && v.size[1] == 1 {
                    // When y=0, retain the original multiply, including
                    // the sign of zero and any non-finite scale.
                    let ny = v.min[1] as f64 * ys;
                    let mut i = 0;
                    for z in 0..v.size[2] {
                        let bz = (v.min[2] + z * v.step[2]) as f64 * xzs;
                        for x in 0..v.size[0] {
                            let bx = (v.min[0] + x * v.step[0]) as f64 * xzs;
                            let nx = bx + out[i] as f64;
                            let nz = bz + sz[i] as f64;
                            out[i] = stack.get(nx, ny, nz);
                            i += 1;
                        }
                    }
                    return;
                }
                let mut i = 0;
                for z in 0..v.size[2] {
                    let bz = (v.min[2] + z * v.step[2]) as f64 * xzs;
                    for x in 0..v.size[0] {
                        let bx = (v.min[0] + x * v.step[0]) as f64 * xzs;
                        for y in 0..v.size[1] {
                            let nx = bx + out[i] as f64;
                            let mut ny = (v.min[1] + y * v.step[1]) as f64 * ys;
                            if let Some(b) = &sy {
                                ny += b[i] as f64;
                            }
                            let nz = bz + sz[i] as f64;
                            out[i] = stack.get(nx, ny, nz);
                            i += 1;
                        }
                    }
                }
            }
            OP_SHIFT_B => {
                let stack = unsafe { &*self.p.stacks[p0 as usize] };
                let tv = Volume { size: [v.size[2], v.size[0], 1], min: [v.min[2], v.min[0], 0], step: [v.step[2], v.step[0], 1] };
                let mut tb = Buffer::take(vsize(&tv));
                tb.fill(0.0);
                stack.add_to_volume(&mut tb, &tv, 0.25, 0.25, 4.0);
                for z in 0..v.size[2] {
                    for x in 0..v.size[0] {
                        let val = tb[idx(&tv, z, x, 0)];
                        let i = idx(v, x, 0, z);
                        out[i..i + v.size[1] as usize].fill(val);
                    }
                }
            }
            OP_GRAD_CLAMP | OP_GRAD_REPEAT | OP_GRAD_MIRROR => {
                let from_value = self.f(c0);
                let factor = self.f(c0 + 1);
                let compute = |c: i32| -> f32 {
                    match op {
                        OP_GRAD_CLAMP => {
                            let rel = c.clamp(p2, p3) - p1;
                            from_value + rel as f32 * factor
                        }
                        OP_GRAD_REPEAT => from_value + floor_mod(c - p1, p2) as f32 * factor,
                        _ => {
                            let rel = c - p1;
                            let tile = floor_div(rel, p2);
                            let local = rel - tile * p2;
                            if tile & 1 == 0 { from_value + local as f32 * factor } else { from_value + (p2 - local) as f32 * factor }
                        }
                    }
                };
                match p0 {
                    0 => {
                        for x in 0..v.size[0] {
                            let val = compute(v.min[0] + x * v.step[0]);
                            for z in 0..v.size[2] {
                                let i = idx(v, x, 0, z);
                                out[i..i + v.size[1] as usize].fill(val);
                            }
                        }
                    }
                    1 if v.size[1] > 0 && v.size[1] as usize <= out.len() => {
                        fill_y_gradient(out, v.size[1] as usize, |y| compute(v.min[1] + y as i32 * v.step[1]));
                    }
                    1 => {
                        // Degenerate/internal empty shapes keep the old dispatch semantics.
                        for y in 0..v.size[1] {
                            let val = compute(v.min[1] + y * v.step[1]);
                            for z in 0..v.size[2] {
                                for x in 0..v.size[0] {
                                    out[idx(v, x, y, z)] = val;
                                }
                            }
                        }
                    }
                    _ => {
                        let plane = (v.size[0] * v.size[1]) as usize;
                        for z in 0..v.size[2] {
                            let val = compute(v.min[2] + z * v.step[2]);
                            let i = idx(v, 0, 0, z);
                            out[i..i + plane].fill(val);
                        }
                    }
                }
            }
            OP_ADD | OP_SUB | OP_MUL | OP_DIV | OP_MIN | OP_MAX => {
                self.sample(c0 as usize, v, out);
                let r = self.child(c1 as usize, v);
                for i in 0..len {
                    let (a, b) = (out[i], r[i]);
                    out[i] = match op {
                        OP_ADD => a + b,
                        OP_SUB => a + -b,
                        OP_MUL => a * b,
                        OP_DIV => a / b,
                        OP_MIN => if b < a { b } else { a },
                        _ => if b > a { b } else { a },
                    };
                }
            }
            OP_CONST_ADD | OP_CONST_MUL | OP_CONST_MIN | OP_CONST_MAX | OP_CONST_SUB | OP_CONST_DIV => {
                self.sample(c0 as usize, v, out);
                let k = self.f(p0);
                for x in out.iter_mut() {
                    *x = match op {
                        OP_CONST_ADD => *x + k,
                        OP_CONST_MUL => *x * k,
                        OP_CONST_MIN => if k < *x { k } else { *x },
                        OP_CONST_MAX => if k > *x { k } else { *x },
                        OP_CONST_SUB => k - *x,
                        _ => k / *x,
                    };
                }
            }
            OP_ABS | OP_SQUARE | OP_CUBE | OP_SQRT | OP_LEAKY | OP_RECIP | OP_NEG | OP_SQUEEZE | OP_SIGN | OP_CLAMP => {
                self.sample(c0 as usize, v, out);
                let (k0, k1) = (if p0 >= 0 { self.f(p0) } else { 0.0 }, if p1 >= 0 { self.f(p1) } else { 0.0 });
                for x in out.iter_mut() {
                    let a = *x;
                    *x = match op {
                        OP_ABS => f32::from_bits(a.to_bits() & 0x7fff_ffff),
                        OP_SQUARE => a * a,
                        OP_CUBE => a * a * a,
                        OP_SQRT => (a as f64).sqrt() as f32,
                        OP_LEAKY => if a > 0.0 { a } else { a * k0 },
                        OP_RECIP => 1.0 / a,
                        OP_NEG => -a,
                        OP_SQUEEZE => {
                            let c = clampf(a, -1.0, 1.0);
                            c / 2.0 - c * c * c / 24.0
                        }
                        OP_SIGN => if a != a || a == 0.0 { a } else if a > 0.0 { 1.0 } else { -1.0 },
                        _ => clampf(a, k0, k1),
                    };
                }
            }
            OP_RANGE => {
                let (min, max) = (self.f(p0), self.f(p1));
                // A whole slab often falls on one side of the ore mask. Samplers
                // have no side effects and memo entries are filled on demand.
                let input = self.child(c0 as usize, v);
                let inside = |x: f32| x >= min && x < max;
                if !input.iter().any(|&x| inside(x)) {
                    return self.sample(c2 as usize, v, out);
                }
                self.sample(c1 as usize, v, out);
                if input.iter().all(|&x| inside(x)) {
                    return;
                }
                let oor = self.child(c2 as usize, v);
                for i in 0..len {
                    if !inside(input[i]) {
                        out[i] = oor[i];
                    }
                }
            }
            OP_RANGE_CONST => {
                let (min, max, win, wout) = (self.f(p0), self.f(p1), self.f(p2), self.f(p3));
                self.sample(c0 as usize, v, out);
                for x in out.iter_mut() {
                    *x = if *x >= min && *x < max { win } else { wout };
                }
            }
            OP_LERP | OP_LERP_CF | OP_LERP_CS => {
                self.sample(c0 as usize, v, out);
                let first = if op == OP_LERP_CF { None } else { Some(self.child(c1 as usize, v)) };
                let second = if op == OP_LERP_CS { None } else { Some(self.child(c2 as usize, v)) };
                let k = if op == OP_LERP { 0.0 } else { self.f(p0) };
                for i in 0..len {
                    let alpha = out[i];
                    let f = first.as_ref().map_or(k, |b| b[i]);
                    let s = second.as_ref().map_or(k, |b| b[i]);
                    out[i] = if alpha == 0.0 { f } else if alpha == 1.0 { s } else { lerp(alpha, f, s) };
                }
            }
            OP_ISEL1 => {
                let t = self.f(p0);
                self.sample(c0 as usize, v, out);
                let below = self.child(c1 as usize, v);
                let above = self.child(c2 as usize, v);
                for i in 0..len {
                    out[i] = if out[i] < t { below[i] } else { above[i] };
                }
            }
            OP_ISEL => {
                let base = p0 as usize;
                let n_t = self.p.ints[base] as usize;
                let thresholds: Vec<f32> = (0..n_t).map(|k| self.f(self.p.ints[base + 1 + k])).collect();
                let children: Vec<usize> = (0..n_t + 1).map(|k| self.p.ints[base + 1 + n_t + k] as usize).collect();
                self.sample(c0 as usize, v, out);
                let bufs: Vec<Buffer> = children.iter().map(|&c| self.child(c, v)).collect();
                for i in 0..len {
                    let x = out[i];
                    let mut s = children.len() - 1;
                    for (k, &t) in thresholds.iter().enumerate() {
                        if x < t {
                            s = k;
                            break;
                        }
                    }
                    out[i] = bufs[s][i];
                }
            }
            OP_SLICE_X | OP_SLICE_Y | OP_SLICE_Z | OP_SLICE_XZ => self.slice(op, c0 as usize, p0, p1, v, out),
            OP_CACHE => {
                let k = self.memo.remember(n, key(v));
                if let Some(b) = self.memo.entries.get(&k) {
                    out.copy_from_slice(b);
                } else {
                    self.sample(c0 as usize, v, out);
                    let mut cached = Buffer::take(len);
                    cached.copy_from_slice(out);
                    self.memo.entries.insert(k, cached);
                }
            }
            OP_FIND_TOP => {
                if self.find_top(c0, c1, p0, p1, v, out).is_none() {
                    self.error = ERR_BAD_NODE;
                    out.fill(0.0);
                }
            }
            OP_INTERP => self.interp(c0 as usize, p0, p1, self.f(p2), self.f(p3), v, out),
            OP_PASS => self.sample(c0 as usize, v, out),
            OP_BLEND_DENSITY => {
                self.sample(c0 as usize, v, out);
                if self.error != 0 {
                    return;
                }
                if self.blend.is_none() {
                    let start = p0 as usize;
                    let header = self.ctx.mode.get(start).copied().unwrap_or(0);
                    if header == 0 {
                        return;
                    }
                    self.blend = usize::try_from(header).ok()
                        .and_then(|size| self.ctx.mode.get(start + 1..start + 1 + size))
                        .and_then(blend::Snapshot::parse);
                }
                if let Some(blender) = &self.blend {
                    blender.apply(v, out);
                } else {
                    self.error = ERR_CONTEXT_MISS;
                }
            }
            OP_CTX => {
                let slot = p0 as usize;
                match self.ctx.mode.get(slot).copied().unwrap_or(0) {
                    0 => self.sample(c0 as usize, v, out),
                    1 => out.fill(self.ctx.vals[slot]),
                    encoded if encoded >= 2 => {
                        if self.ctx.mode.get((encoded - 2) as usize..)
                            .and_then(|grid| blend::sample_quart_grid(grid, v, out)).is_none() {
                            self.error = ERR_CONTEXT_MISS;
                            out.fill(0.0);
                        }
                    }
                    _ => self.error = ERR_BAD_NODE,
                }
            }
            OP_END_ISLANDS => {
                let base = p0 as usize;
                crate::end::sample(&self.p.ints[base..base + 256], v, out);
            }
            OP_DISTANCE => {
                let delta = |origin: i32, a: usize, k: i32| {
                    origin.wrapping_sub(v.min[a].wrapping_add(k.wrapping_mul(v.step[a]))) as f32
                };
                let mut values = out.iter_mut();
                for z in 0..v.size[2] {
                    let dz = delta(p2, 2, z);
                    for x in 0..v.size[0] {
                        let dx = delta(p0, 0, x);
                        for y in 0..v.size[1] {
                            let dy = delta(p1, 1, y);
                            *values.next().unwrap() = ((dx * dx + dy * dy + dz * dz) as f64).sqrt() as f32;
                        }
                    }
                }
            }
            OP_DISTANCE_SQUARED => distance_volume(v, [p0, p1, p2], out,
                |x, y, z| x * x + y * y + z * z),
            OP_DISTANCE_MANHATTAN => distance_volume(v, [p0, p1, p2], out,
                |x, y, z| x.abs() + y.abs() + z.abs()),
            OP_DISTANCE_CHEBYSHEV => distance_volume(v, [p0, p1, p2], out,
                |x, y, z| x.abs().max(y.abs()).max(z.abs())),
            OP_FLOOR | OP_ROUND | OP_CEIL | OP_TRUNCATE => {
                self.sample(c0 as usize, v, out);
                if c1 == -1 {
                    for x in out {
                        *x = round_integer(op, *x);
                    }
                } else {
                    let multiples = self.child(c1 as usize, v);
                    for (x, &m) in out.iter_mut().zip(multiples.iter()) {
                        if m != 0.0 {
                            *x = round_integer(op, *x / m) * m;
                        }
                    }
                }
            }
            OP_SPLINE => self.sample_spline(p0 as usize, p1 as usize, p2 as usize, v, out),
            _ => {
                self.error = ERR_BAD_NODE;
                out.fill(0.0);
            }
        }
    }

    fn child(&mut self, n: usize, v: &Volume) -> Buffer {
        let mut b = Buffer::take(vsize(v));
        self.sample(n, v, &mut b);
        b
    }

    // Keep the small stack arrays off the general evaluator's stack frame.
    #[inline(never)]
    fn sample_spline(&mut self, spline: usize, n_coord: usize, list: usize, v: &Volume, out: &mut [f32]) {
        let child = |e: &mut Self, k| e.child(e.p.ints[list + k] as usize, v);
        macro_rules! inline_coords {
            ($($i:literal),+) => {{
                #[cfg(feature = "stats")]
                SPLINE_COORD_ALLOCS[0].fetch_add(1, std::sync::atomic::Ordering::Relaxed);
                // Arrays and the old Vec both sample, and drop, buffers in slot order.
                let coords = [$(child(self, $i)),+];
                self.write_spline(spline, &coords, out);
            }};
        }
        match n_coord {
            0 => self.write_spline(spline, &[], out),
            1 => inline_coords!(0),
            2 => inline_coords!(0, 1),
            3 => inline_coords!(0, 1, 2),
            4 => inline_coords!(0, 1, 2, 3),
            _ => {
                #[cfg(feature = "stats")]
                SPLINE_COORD_ALLOCS[1].fetch_add(1, std::sync::atomic::Ordering::Relaxed);
                let coords: Vec<Buffer> = (0..n_coord).map(|k| child(self, k)).collect();
                self.write_spline(spline, &coords, out);
            }
        }
    }

    fn write_spline(&self, spline: usize, coords: &[Buffer], out: &mut [f32]) {
        for (i, value) in out.iter_mut().enumerate() {
            *value = self.spline(spline, coords, i);
        }
    }

    /// CubicSpline.Multipoint.sample / Constant; spline node in `ints`: kind 0 = constant (f32 idx), 1 = multipoint
    /// (coord, count, then per point: f32 idx location, f32 idx derivative, value spline idx)
    fn spline(&self, s: usize, coords: &[Buffer], i: usize) -> f32 {
        let ints = &self.p.ints;
        if ints[s] == 0 {
            return self.f(ints[s + 1]);
        }
        let coord = ints[s + 1] as usize;
        let count = ints[s + 2] as usize;
        let loc = |k: usize| self.f(ints[s + 3 + 3 * k]);
        let der = |k: usize| self.f(ints[s + 4 + 3 * k]);
        let val = |k: usize| ints[s + 5 + 3 * k] as usize;
        let input = coords[coord][i];
        // Mth.binarySearch(0, count, k -> input < locations[k]) - 1
        let mut from = 0i32;
        let mut len = count as i32;
        while len > 0 {
            let half = len / 2;
            let middle = from + half;
            if input < loc(middle as usize) {
                len = half;
            } else {
                from = middle + 1;
                len -= half + 1;
            }
        }
        let start = from - 1;
        let last = count - 1;
        let linear_extend = |value: f32, k: usize| -> f32 {
            let d = der(k);
            if d == 0.0 { value } else { value + d * (input - loc(k)) }
        };
        if start < 0 {
            linear_extend(self.spline(val(0), coords, i), 0)
        } else if start as usize == last {
            linear_extend(self.spline(val(last), coords, i), last)
        } else {
            let st = start as usize;
            let (x1, x2) = (loc(st), loc(st + 1));
            let t = (input - x1) / (x2 - x1);
            let (d1, d2) = (der(st), der(st + 1));
            let y1 = self.spline(val(st), coords, i);
            let y2 = self.spline(val(st + 1), coords, i);
            let a = d1 * (x2 - x1) - (y2 - y1);
            let b = -d2 * (x2 - x1) + (y2 - y1);
            lerp(t, y1, y2) + t * (1.0 - t) * lerp(t, a, b)
        }
    }

    fn slice(&mut self, op: i32, c: usize, p0: i32, p1: i32, v: &Volume, out: &mut [f32]) {
        let (sx, sy, sz) = (v.size[0], v.size[1], v.size[2]);
        match op {
            OP_SLICE_X => {
                if sx == 1 && v.min[0] == p0 {
                    return self.sample(c, v, out);
                }
                let iv = Volume { size: [1, sy, sz], min: [p0, v.min[1], v.min[2]], step: v.step };
                let b = self.child(c, &iv);
                let mut i = 0;
                for z in 0..sz {
                    for _x in 0..sx {
                        for y in 0..sy {
                            out[i] = b[idx(&iv, 0, y, z)];
                            i += 1;
                        }
                    }
                }
            }
            OP_SLICE_Y => {
                if sy == 1 && v.min[1] == p0 {
                    return self.sample(c, v, out);
                }
                let iv = Volume { size: [sx, 1, sz], min: [v.min[0], p0, v.min[2]], step: v.step };
                let b = self.child(c, &iv);
                for z in 0..sz {
                    for x in 0..sx {
                        let val = b[idx(&iv, x, 0, z)];
                        let i = idx(v, x, 0, z);
                        out[i..i + sy as usize].fill(val);
                    }
                }
            }
            OP_SLICE_Z => {
                if sz == 1 && v.min[2] == p0 {
                    return self.sample(c, v, out);
                }
                let iv = Volume { size: [sx, sy, 1], min: [v.min[0], v.min[1], p0], step: v.step };
                let b = self.child(c, &iv);
                let mut i = 0;
                for _z in 0..sz {
                    for x in 0..sx {
                        for y in 0..sy {
                            out[i] = b[idx(&iv, x, y, 0)];
                            i += 1;
                        }
                    }
                }
            }
            _ => {
                if sx == 1 && sz == 1 && v.min[0] == p0 && v.min[2] == p1 {
                    return self.sample(c, v, out);
                }
                let iv = Volume { size: [1, sy, 1], min: [p0, v.min[1], p1], step: v.step };
                let b = self.child(c, &iv);
                for y in 0..sy {
                    let val = b[idx(&iv, 0, y, 0)];
                    let mut i = idx(v, 0, y, 0);
                    for _z in 0..sz {
                        for _x in 0..sx {
                            out[i] = val;
                            i += sy as usize;
                        }
                    }
                }
            }
        }
    }

    #[allow(clippy::too_many_arguments)]
    fn interp(&mut self, c: usize, csxz: i32, csy: i32, inv_xz: f32, inv_y: f32, v: &Volume, out: &mut [f32]) {
        let [sx, sy, sz] = v.size;
        let [tx, ty, tz] = v.step;
        if (tx == csxz || sx == 1) && (ty == csy || sy == 1) && (tz == csxz || sz == 1)
            && floor_mod(v.min[0], csxz) == 0 && floor_mod(v.min[1], csy) == 0 && floor_mod(v.min[2], csxz) == 0
        {
            return self.sample(c, v, out);
        }
        if tx == 1 && ty == 1 && tz == 1 {
            return self.interp_block(c, csxz, csy, inv_xz, inv_y, v, out);
        }
        let bv = Volume { size: [sx * tx, sy * ty, sz * tz], min: v.min, step: [1, 1, 1] };
        let mut bb = Buffer::take(vsize(&bv));
        self.interp_block(c, csxz, csy, inv_xz, inv_y, &bv, &mut bb);
        for z in 0..sz {
            for x in 0..sx {
                for y in 0..sy {
                    out[idx(v, x, y, z)] = bb[idx(&bv, x * tx, y * ty, z * tz)];
                }
            }
        }
    }

    #[allow(clippy::too_many_arguments)]
    fn interp_block(&mut self, c: usize, csxz: i32, csy: i32, inv_xz: f32, inv_y: f32, v: &Volume, out: &mut [f32]) {
        let max = [v.min[0] + v.size[0] - 1, v.min[1] + v.size[1] - 1, v.min[2] + v.size[2] - 1];
        let (mcx, mcy, mcz) = (floor_div(v.min[0], csxz), floor_div(v.min[1], csy), floor_div(v.min[2], csxz));
        let (xcx, xcy, xcz) = (floor_div(max[0], csxz), floor_div(max[1], csy), floor_div(max[2], csxz));
        let (ccx, ccy, ccz) = (xcx - mcx + 1, xcy - mcy + 1, xcz - mcz + 1);
        let cv = Volume {
            size: [
                if floor_mod(max[0], csxz) == 0 { ccx } else { ccx + 1 },
                if floor_mod(max[1], csy) == 0 { ccy } else { ccy + 1 },
                if floor_mod(max[2], csxz) == 0 { ccz } else { ccz + 1 },
            ],
            min: [mcx * csxz, mcy * csy, mcz * csxz],
            step: [csxz, csy, csxz],
        };
        let cb = self.child(c, &cv);
        let g = |x: i32, y: i32, z: i32| cb[idx(&cv, x, y, z)];
        for cz in 0..ccz {
            let nz = (cz + 1).min(cv.size[2] - 1);
            for cx in 0..ccx {
                let nx = (cx + 1).min(cv.size[0] - 1);
                let (mut v000, mut v100, mut v001, mut v101) = (g(cx, 0, cz), g(nx, 0, cz), g(cx, 0, nz), g(nx, 0, nz));
                for cy in 0..ccy {
                    let ny = (cy + 1).min(cv.size[1] - 1);
                    let (v010, v110, v011, v111) = (g(cx, ny, cz), g(nx, ny, cz), g(cx, ny, nz), g(nx, ny, nz));
                    // fillCell
                    let cox = cv.min[0] + cx * csxz - v.min[0];
                    let coy = cv.min[1] + cy * csy - v.min[1];
                    let coz = cv.min[2] + cz * csxz - v.min[2];
                    let (x0, y0, z0) = (0.max(-cox), 0.max(-coy), 0.max(-coz));
                    let x1 = csxz.min(v.size[0] - cox) - 1;
                    let y1 = csy.min(v.size[1] - coy) - 1;
                    let z1 = csxz.min(v.size[2] - coz) - 1;
                    for z in z0..=z1 {
                        let az = z as f32 * inv_xz;
                        let v00 = lerp(az, v000, v001);
                        let v01 = lerp(az, v010, v011);
                        let v10 = lerp(az, v100, v101);
                        let v11 = lerp(az, v110, v111);
                        for x in x0..=x1 {
                            let ax = x as f32 * inv_xz;
                            let a0 = lerp(ax, v00, v10);
                            let a1 = lerp(ax, v01, v11);
                            let step = (a1 - a0) * inv_y;
                            let mut value = a0 + step * y0 as f32;
                            let mut oi = idx(v, cox + x, coy + y0, coz + z);
                            for _y in y0..=y1 {
                                out[oi] = value;
                                oi += 1;
                                value += step;
                            }
                        }
                    }
                    v000 = v010;
                    v100 = v110;
                    v001 = v011;
                    v101 = v111;
                }
            }
        }
    }
}

#[cfg(test)]
mod math_tests {
    use super::*;

    fn run(nodes: &[[i32; 8]], constants: &[f32], v: &Volume) -> Vec<f32> {
        let graph = Program::new(nodes.as_flattened(), constants, &[], &[], &[], nodes.len() as i32 - 1).unwrap();
        let ctx = Ctx { mode: &[], vals: &[] };
        let mut eval = Eval::new(&graph, &ctx);
        let mut out = vec![f32::NAN; vsize(v)];
        eval.sample(graph.root, v, &mut out);
        assert_eq!(eval.error, 0);
        out
    }

    #[test]
    fn y_gradient_column_copy_writes_only_the_borrowed_subslice_in_original_order() {
        let sentinel = f32::from_bits(0x7fc0_036a);
        for height in [1, 2, 3, 5, 9, 64] {
            for columns in [1, 2, 3, 7, 16, 19] {
                let count = height * columns;
                let mut target = vec![sentinel; count + 7];
                let mut visited = Vec::new();
                let out = &mut target[3..3 + count];
                fill_y_gradient(out, height, |i| {
                    visited.push(i);
                    if i % 3 == 0 { -0.0 } else { f32::from_bits(0x3b00_0000 + i as u32) }
                });
                assert_eq!(visited, (0..height).collect::<Vec<_>>());
                let first = &out[..height];
                for col in out.chunks_exact(height) {
                    assert!(col.iter().zip(first).all(|(got, expected)| got.to_bits() == expected.to_bits()));
                }
                assert!(target[..3].iter().chain(&target[3 + count..]).all(|&v| v.to_bits() == sentinel.to_bits()));
            }
        }
        let empty = Volume { min: [-5, -61, -11], step: [2, 3, 4], size: [3, 0, 2] };
        assert!(run(&[[OP_GRAD_CLAMP, 0, -1, -1, 1, 0, -80, 320]], &[0.75, -0.0625], &empty).is_empty());
    }

    #[test]
    fn y_gradient_bit_order_is_stable_for_nonunit_and_internal_reversed_strides() {
        let node = [[OP_GRAD_CLAMP, 0, -1, -1, 1, -7, -13, 6]];
        for step in [-3, 1, 4] {
            let v = Volume { min: [12, -8, -16], step: [1, step, 2], size: [3, 9, 4] };
            let out = run(&node, &[-0.3125, 0.010_025], &v);
            for column in out.chunks_exact(v.size[1] as usize) {
                for (y, sample) in column.iter().enumerate() {
                    let rel = (-8 + y as i32 * step).clamp(-13, 6) - -7;
                    let expected = -0.3125f32 + rel as f32 * 0.010_025f32;
                    assert_eq!(sample.to_bits(), expected.to_bits());
                }
            }
        }
    }

    #[test]
    fn cubic_spline_uses_small_ordered_coordinate_arrays_and_keeps_wide_plans() {
        let vol = Volume { min: [-8, -2, 12], step: [1, 1, 1], size: [2, 5, 2] };
        for coords in 1..=6 {
            // Constant leaves at ints 0 and 2; a two-knot spline at ints 4.
            let mut ints = vec![0, 0, 0, 1, 1, coords - 1, 2, 2, 4, 0, 3, 4, 2];
            ints.extend(0..coords);
            let mut nodes = vec![[OP_CONST, -1, -1, -1, 5, 0, 0, 0]; coords as usize + 1];
            nodes[(coords - 1) as usize] = [OP_GRAD_CLAMP, 4, -1, -1, 1, 0, -16, 16];
            nodes[coords as usize] = [OP_SPLINE, -1, -1, -1, 4, coords, 13, 0];
            let p = Program::new(nodes.as_flattened(), &[-0.75, 1.25, -0.5, 0.5, 0.0, 0.25], &[], &[], &ints, coords).unwrap();
            let mut out = vec![f32::NAN; vsize(&vol)];
            let ctx = Ctx { mode: &[], vals: &[] };
            let mut eval = Eval::new(&p, &ctx);
            eval.sample(p.root, &vol, &mut out);
            assert_eq!(eval.error, 0);
            for column in out.chunks_exact(5) {
                assert!(column.iter().zip([-0.75f32, -0.4375, 0.25, 0.9375, 1.25])
                    .all(|(actual, expected)| actual.to_bits() == expected.to_bits()), "{coords}: {column:?}");
            }
        }
    }

    fn rounded(op: i32, input: f32, multiple: Option<f32>) -> u32 {
        let v = Volume { min: [0; 3], step: [1; 3], size: [1; 3] };
        let nodes = [
            [OP_CONST, -1, -1, -1, 0, 0, 0, 0],
            [OP_CONST, -1, -1, -1, 1, 0, 0, 0],
            [op, 0, if multiple.is_some() { 1 } else { -1 }, -1, 0, 0, 0, 0],
        ];
        run(&nodes, &[input, multiple.unwrap_or(f32::NAN)], &v)[0].to_bits()
    }

    #[test]
    fn round_float_is_not_rust_round_or_add_half_in_float() {
        for (x, expected) in [
            (f32::from_bits(0x3eff_ffff), 0.0f32),
            (0.5, 1.0), (-0.5, 0.0), (-1.5, -1.0), (-0.0, 0.0),
            (f32::from_bits(0xbf00_0001), -1.0),
            (8_388_609.0, 8_388_609.0), (f32::NAN, 0.0),
            (f32::INFINITY, 2_147_483_648.0), (f32::NEG_INFINITY, -2_147_483_648.0),
        ] {
            assert_eq!(rounded(OP_ROUND, x, None), expected.to_bits(), "{x:?}");
        }
    }

    #[test]
    fn rounding_distinguishes_signed_zero_and_negative_multiples() {
        for (op, x, m, expected) in [
            (OP_FLOOR, -0.25, None, -1.0f32),
            (OP_FLOOR, -0.0, None, -0.0),
            (OP_CEIL, -0.25, None, -0.0),
            (OP_TRUNCATE, -0.25, None, -0.0),
            (OP_TRUNCATE, 0.75, None, 0.0),
            (OP_FLOOR, -0.25, Some(0.5), -0.5),
            (OP_CEIL, 3.75, Some(-2.0), 2.0),
            (OP_ROUND, 1.0, Some(-2.0), -0.0),
            (OP_ROUND, -3.0, Some(2.0), -2.0),
            (OP_TRUNCATE, -3.75, Some(0.5), -3.5),
        ] {
            assert_eq!(rounded(op, x, m), expected.to_bits(), "{op} {x} {m:?}");
            for zero in [0.0, -0.0] {
                assert_eq!(rounded(op, x, Some(zero)), x.to_bits());
            }
        }
    }

    #[test]
    fn distance_uses_java_int_overflow_and_y_first_layout() {
        let v = Volume { min: [i32::MAX, -4, i32::MAX - 12], step: [1, 4, 12], size: [2; 3] };
        // Deltas per axis after wrapping: (1, 0), (4, 0), (12, 0).
        for (op, expected) in [
            (OP_DISTANCE_SQUARED, [161f32, 145., 160., 144., 17., 1., 16., 0.]),
            (OP_DISTANCE_MANHATTAN, [17., 13., 16., 12., 5., 1., 4., 0.]),
            (OP_DISTANCE_CHEBYSHEV, [12., 12., 12., 12., 4., 1., 4., 0.]),
        ] {
            let d = [op, -1, -1, -1, i32::MIN, 0, i32::MAX, 0];
            let actual = run(&[d], &[], &v);
            assert_eq!(actual.iter().map(|x| x.to_bits()).collect::<Vec<_>>(), expected.map(f32::to_bits));
        }
    }

    #[test]
    fn distance_rounds_each_float_operation_in_axis_order() {
        let v = Volume { min: [0; 3], step: [1; 3], size: [1; 3] };
        for (op, x, y, z, expected) in [
            (OP_DISTANCE, -3, 4, 12, 13f32),
            (OP_DISTANCE_SQUARED, 4096, 1, 1, 16_777_216.0),
            (OP_DISTANCE_MANHATTAN, 16_777_216, -1, 1, 16_777_216.0),
            (OP_DISTANCE_CHEBYSHEV, 0, i32::MIN, 1, 2_147_483_648.0),
        ] {
            let d = [op, -1, -1, -1, x, y, z, 0];
            assert_eq!(run(&[d], &[], &v)[0].to_bits(), expected.to_bits());
        }
    }
}

#[test]
fn clamp_slab_endpoints_preserve_old_discrete_range_rejections() {
    for (value, factor) in [(-4064.0f32, 1.0f32), (4062.0, -1.0), (-0.0, 0.125)] {
        for y in [-4070, -4064, -65, -60, -23, -16, -8, -1, 0, 35, 49, 50, 4059, 4062] {
            for height in 1..=16 {
                let v = Volume { min: [0, y, 0], step: [1; 3], size: [16, height, 16] };
                for (lo, hi) in [(0.0, 50.0), (-60.0, -8.0), (0.1, 0.2)] {
                    let fast = clamp_slab_outside(&v, [-4064, -4064, 4062], value, factor, lo, hi);
                    let old_outside = (0..height).all(|i| {
                        let mapped = value + ((y + i).clamp(-4064, 4062) + 4064) as f32 * factor;
                        !(mapped >= lo && mapped < hi)
                    });
                    assert!(!fast || old_outside, "{y}/{height} {lo}/{hi}");
                }
            }
        }
    }
    let mut v = Volume { min: [0, -64, 0], step: [1; 3], size: [16, 16, 16] };
    assert!(clamp_slab_outside(&v, [-4064, -4064, 4062], -4064.0, 1.0, 0.0, 50.0));
    assert!(!clamp_slab_outside(&v, [-4064, -4064, 4062], -4064.0, 1.0, -60.0, -8.0));
    assert!(!clamp_slab_outside(&v, [0, -4064, 4062], 0.0, 0.0, 0.0, 50.0));
    assert!(!clamp_slab_outside(&v, [0, -4064, 4062], f32::NAN, 1.0, 0.0, 50.0));
    v.min[1] = i32::MAX;
    assert!(!clamp_slab_outside(&v, [0, -4064, 4062], 0.0, 1.0, 0.0, 50.0));
}


#[test]
fn memo_interning_keeps_distinct_exact_volumes_and_read_only_probes() {
    let mut memo = Memo::default();
    let a = VolKey([4, 8, 4, -12, -32, -9, 1, 1, 1]);
    let b = VolKey([4, 8, 4, -12, -32, -9, 1, 2, 1]);
    let c = VolKey([4, 8, 4, -12, -32, -9, 1, 1, 2]);
    let d = VolKey([4, 8, 4, -12, -32, -8, 1, 1, 2]);
    assert!(memo.get(&(6, d)).is_none());
    for (i, vol) in [a,b,c,d].into_iter().enumerate() {
        let key = memo.remember(6, vol);
        assert_eq!(key.tag, if i < 2 { i as u32 + 1 } else { 0 });
        let mut value = Buffer::take(1);
        value[0] = i as f32;
        memo.entries.insert(key,value);
    }
    let k = memo.remember(7, a);
    let mut value = Buffer::take(1);
    value[0] = -0.0;
    memo.entries.insert(k,value);
    for (i, vol) in [a,b,c,d].into_iter().enumerate() {
        assert_eq!(memo.get(&(6,vol)).unwrap()[0].to_bits(),(i as f32).to_bits());
    }
    assert_eq!(memo.get(&(7,a)).unwrap()[0].to_bits(),(-0.0_f32).to_bits());
    assert!(memo.get(&(7,b)).is_none());
    #[cfg(target_pointer_width = "64")]
    assert_eq!(std::mem::size_of::<MemoKey>(),std::mem::size_of::<(usize,VolKey)>());
}
