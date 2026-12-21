//! Native `NoiseStack.addToVolume` (net.minecraft.world.level.levelgen.synth, MC 26.3).
//!
//! A stack is a list of Perlin / smeared ("old blended") Perlin layers; `addToVolume` adds, layer by layer, the
//! layer's value at every point of a `DensityVolume` to a float buffer. Everything here mirrors the Java float /
//! double operations one to one (same operand order, no fused multiply-add), so the results are bit-identical.
//!
//! Speed comes from what the Java loop recomputes per point although it only depends on one axis: the y terms
//! (floor, relative y, smoothstep, smear fudge) are computed once per layer and volume instead of once per column,
//! and inside a column the points are processed in runs that share the same lattice cell, which makes the inner
//! loop branch-free and vectorisable.

const GRADIENT: [[i32; 3]; 16] = [
    [1, 1, 0],
    [-1, 1, 0],
    [1, -1, 0],
    [-1, -1, 0],
    [1, 0, 1],
    [-1, 0, 1],
    [1, 0, -1],
    [-1, 0, -1],
    [0, 1, 1],
    [0, -1, 1],
    [0, 1, -1],
    [0, -1, -1],
    [1, 1, 0],
    [0, -1, 1],
    [-1, 1, 0],
    [0, -1, -1],
];

/// The table's values are exactly representable. Use the same components
/// without doing three integer-to-float conversions per scalar corner.
const GRADIENT_F32: [[f32; 3]; 16] = {
    let mut out = [[0.0; 3]; 16];
    let mut i = 0;
    while i < out.len() {
        let [x, y, z] = GRADIENT[i];
        out[i] = [x as f32, y as f32, z as f32];
        i += 1;
    }
    out
};

pub struct Layer {
    pub perms: [u8; 256],
    /// perms[i] | (perms[(i+1) % 256] << 8), packed for adjacent Y and Z lookups
    perm32: [i32; 256],
    pub offset: [f64; 3],
    pub frequency: f64,
    pub amplitude: f32,
    /// `Some(fudgeYScale)` for a SmearedPerlinNoise layer
    pub smear: Option<f64>,
}

pub struct Stack {
    pub layers: Vec<Layer>,
}

#[inline(always)]
fn wrap(x: f64) -> f64 {
    // Math.nextDown(1.6777216E7)
    let half = f64::from_bits(16777216.0f64.to_bits() - 1);
    if x >= -half && x < half {
        x
    } else {
        x - (x / 3.3554432E7 + 0.5).floor() * 3.3554432E7
    }
}

/// `Mth.floor(double)`: `(int) Math.floor(v)`; Rust's saturating `as` matches Java's narrowing (NaN -> 0)
#[inline(always)]
fn floor(v: f64) -> i32 {
    v.floor() as i32
}

#[inline(always)]
fn smoothstep(x: f32) -> f32 {
    x * x * x * (x * (x * 6.0 - 15.0) + 10.0)
}

#[inline(always)]
fn lerp(a: f32, p0: f32, p1: f32) -> f32 {
    p0 + a * (p1 - p0)
}

impl Layer {
    #[inline(always)]
    fn permute(&self, x: i32) -> i32 {
        self.perms[(x & 0xFF) as usize] as i32
    }

    #[inline(always)]
    fn grad(&self, x: i32) -> [f32; 3] {
        GRADIENT_F32[(self.permute(x) & 15) as usize]
    }

    /// `smear`: SmearedPerlinNoise.computeFudgeY
    #[inline(always)]
    fn fudge_y(fudge_scale: f64, original_y: f64, relative_y: f64) -> f64 {
        let limit = if original_y >= 0.0 && original_y < relative_y { original_y } else { relative_y };
        floor(limit / fudge_scale + 1.0E-7f32 as f64) as f64 * fudge_scale
    }
}

/// Per-y values of one layer for one volume.
#[derive(Default)]
struct YTerms {
    floor: Vec<i32>,
    alpha: Vec<f32>,
    /// relative y as used in the gradient dot products (fudged for smeared layers)
    rel: Vec<f32>,
    /// rel - 1
    rel1: Vec<f32>,
    runs: Vec<(usize, i32)>,
}

thread_local! {
    static YT: std::cell::RefCell<YTerms> = std::cell::RefCell::new(YTerms::default());
}

fn avx_min_step() -> f64 {
    static V: std::sync::OnceLock<f64> = std::sync::OnceLock::new();
    *V.get_or_init(|| std::env::var("WG_AVX_STEP").ok().and_then(|s| s.parse().ok()).unwrap_or(0.5))
}
fn java_style() -> bool {
    static V: std::sync::OnceLock<bool> = std::sync::OnceLock::new();
    *V.get_or_init(|| std::env::var("WG_JAVA_STYLE").map(|s| s != "0").unwrap_or(false))
}
fn avx_runs() -> bool {
    static V: std::sync::OnceLock<bool> = std::sync::OnceLock::new();
    *V.get_or_init(|| std::env::var("WG_AVX_RUNS").map(|s| s != "0").unwrap_or(true))
}
fn avx_min_y() -> usize {
    static V: std::sync::OnceLock<usize> = std::sync::OnceLock::new();
    *V.get_or_init(|| std::env::var("WG_AVX_Y").ok().and_then(|s| s.parse().ok()).unwrap_or(0))
}

#[derive(Clone, Copy)]
pub struct Volume {
    pub size: [i32; 3],
    pub min: [i32; 3],
    pub step: [i32; 3],
}

impl Stack {
    /// `NoiseStack.addToVolume(buffer, volume, xzScale, yScale, amplitude)`
    pub fn add_to_volume(&self, buf: &mut [f32], v: &Volume, xz_scale: f64, y_scale: f64, amplitude: f32) {
        YT.with(|yt| {
            let yt = &mut *yt.borrow_mut();
            for layer in &self.layers {
                let frequency = layer.frequency;
                layer.add_to_volume(buf, v, xz_scale * frequency, y_scale * frequency, amplitude * layer.amplitude, yt);
            }
        })
    }
}

fn active_y<T: Copy + Default>(storage: &mut Vec<T>, size: usize, padded: usize) -> &mut [T] {
    if storage.len() < padded {
        storage.resize(padded, T::default());
    }
    storage[size..padded].fill(T::default());
    &mut storage[..size]
}

#[test]
fn y_scratch_reuses_storage_and_clears_only_current_padding() {
    let mut scratch = Vec::new();
    for sy in [49, 1, 0, 3, 49, 120, 7, 120] {
        let before = scratch.len();
        active_y(&mut scratch, sy, sy + 7).fill(-1.0_f32);
        assert_eq!(scratch.len(), before.max(sy + 7));
        assert!(scratch[sy..sy + 7].iter().all(|v| v.to_bits() == 0));
    }
}

impl Layer {
    fn prepare_y<const RUNS: bool>(&self, v: &Volume, size_y: usize, y_scale: f64, yt: &mut YTerms) {
        // Keep initialized storage across differently sized volumes; the
        // consumers only read the active prefix and its seven padding lanes.
        let padded = usize::try_from(v.size[1]).expect("invalid noise height") + 7;
        let alphas = active_y(&mut yt.alpha, size_y, padded);
        let rels = active_y(&mut yt.rel, size_y, padded);
        let rels1 = active_y(&mut yt.rel1, size_y, padded);
        let term = |iy: usize, dst_alpha: &mut f32, dst_rel: &mut f32, dst_rel1: &mut f32| {
            let original_y = (v.min[1] + iy as i32 * v.step[1]) as f64 * y_scale;
            let y = wrap(original_y) + self.offset[1];
            let floor_y = floor(y);
            let (alpha, rel) = match self.smear {
                None => {
                    let r = (y - floor_y as f64) as f32;
                    (smoothstep(r), r)
                }
                Some(fudge) => {
                    let r = y - floor_y as f64;
                    (smoothstep(r as f32), (r - Self::fudge_y(fudge, original_y, r)) as f32)
                }
            };
            *dst_alpha = alpha;
            *dst_rel = rel;
            *dst_rel1 = rel - 1.0;
            floor_y
        };
        if RUNS {
            // The runs carry the floor values already; the AVX2 run kernel
            // consumes only those boundaries and the three float planes.
            let mut prev_floor = 0;
            yt.runs.clear();
            for (iy, ((dst_alpha, dst_rel), dst_rel1)) in alphas.iter_mut().zip(rels).zip(rels1).enumerate() {
                let floor_y = term(iy, dst_alpha, dst_rel, dst_rel1);
                if iy != 0 && floor_y != prev_floor {
                    yt.runs.push((iy, prev_floor));
                }
                prev_floor = floor_y;
            }
            if size_y != 0 { yt.runs.push((size_y, prev_floor)); }
        } else {
            let floors = active_y(&mut yt.floor, size_y, padded);
            for (iy, (((dst_floor, dst_alpha), dst_rel), dst_rel1)) in
                floors.iter_mut().zip(alphas).zip(rels).zip(rels1).enumerate()
            {
                *dst_floor = term(iy, dst_alpha, dst_rel, dst_rel1);
            }
        }
    }

    fn add_to_volume(&self, buf: &mut [f32], v: &Volume, xz_scale: f64, y_scale: f64, amplitude: f32, yt: &mut YTerms) {
        let [size_x, size_y, size_z] = v.size.map(|s| s as usize);
        let java = java_style();
        #[cfg(target_arch = "x86_64")]
        let avx2 = std::arch::is_x86_feature_detected!("avx2");
        #[cfg(target_arch = "x86_64")]
        let gather = !java && avx2 && size_y >= avx_min_y() && (v.step[1] as f64 * y_scale).abs() >= avx_min_step();
        #[cfg(target_arch = "x86_64")]
        if !java && avx2 && !gather && avx_runs() {
            self.prepare_y::<true>(v, size_y, y_scale, yt);
            unsafe { avx2::layer_add_runs(self, buf, v, xz_scale, amplitude, yt) };
            return;
        }
        self.prepare_y::<false>(v, size_y, y_scale, yt);
        if java {
            #[cfg(target_arch = "x86_64")]
            if avx2 {
                unsafe { avx2::layer_add_java(self, buf, v, xz_scale, y_scale, amplitude) };
                return;
            }
            return self.add_java_style(buf, v, xz_scale, y_scale, amplitude);
        }
        #[cfg(target_arch = "x86_64")]
        if gather {
            static WIDE: std::sync::OnceLock<bool> = std::sync::OnceLock::new();
            if size_y >= 16 && std::arch::is_x86_feature_detected!("avx512f")
                && *WIDE.get_or_init(|| std::env::var("WG_AVX512").as_deref() != Ok("0"))
            {
                unsafe { avx2::layer_add_16(self, buf, v, xz_scale, amplitude, yt) };
                return;
            }
            unsafe { avx2::layer_add(self, buf, v, xz_scale, amplitude, yt) };
            return;
        }
        let mut index = 0usize;
        for iz in 0..size_z {
            let z = wrap((v.min[2] + iz as i32 * v.step[2]) as f64 * xz_scale) + self.offset[2];
            let floor_z = floor(z);
            let rz = (z - floor_z as f64) as f32;
            let alpha_z = smoothstep(rz);
            for ix in 0..size_x {
                let x = wrap((v.min[0] + ix as i32 * v.step[0]) as f64 * xz_scale) + self.offset[0];
                let floor_x = floor(x);
                let rx = (x - floor_x as f64) as f32;
                let x0 = self.permute(floor_x);
                let x1 = self.permute(floor_x.wrapping_add(1));
                let alpha_x = smoothstep(rx);
                let out = &mut buf[index..index + size_y];
                let mut iy = 0;
                while iy < size_y {
                    let floor_y = yt.floor[iy];
                    let mut end = iy + 1;
                    while end < size_y && yt.floor[end] == floor_y {
                        end += 1;
                    }
                    let xy00 = self.permute(x0.wrapping_add(floor_y));
                    let xy01 = self.permute(x0.wrapping_add(floor_y).wrapping_add(1));
                    let xy10 = self.permute(x1.wrapping_add(floor_y));
                    let xy11 = self.permute(x1.wrapping_add(floor_y).wrapping_add(1));
                    let g000 = self.grad(xy00.wrapping_add(floor_z));
                    let g100 = self.grad(xy10.wrapping_add(floor_z));
                    let g010 = self.grad(xy01.wrapping_add(floor_z));
                    let g110 = self.grad(xy11.wrapping_add(floor_z));
                    let g001 = self.grad(xy00.wrapping_add(floor_z).wrapping_add(1));
                    let g101 = self.grad(xy10.wrapping_add(floor_z).wrapping_add(1));
                    let g011 = self.grad(xy01.wrapping_add(floor_z).wrapping_add(1));
                    let g111 = self.grad(xy11.wrapping_add(floor_z).wrapping_add(1));
                    // Gradient.dotXz: x * gx + z * gz, in that order
                    let dxz = |g: [f32; 3], x: f32, z: f32| g[0] * x + g[2] * z;
                    let d000 = dxz(g000, rx, rz);
                    let d100 = dxz(g100, rx - 1.0, rz);
                    let d010 = dxz(g010, rx, rz);
                    let d110 = dxz(g110, rx - 1.0, rz);
                    let d001 = dxz(g001, rx, rz - 1.0);
                    let d101 = dxz(g101, rx - 1.0, rz - 1.0);
                    let d011 = dxz(g011, rx, rz - 1.0);
                    let d111 = dxz(g111, rx - 1.0, rz - 1.0);
                    let (y000, y100, y010, y110) = (g000[1], g100[1], g010[1], g110[1]);
                    let (y001, y101, y011, y111) = (g001[1], g101[1], g011[1], g111[1]);
                    let rel = &yt.rel[iy..end];
                    let rel1 = &yt.rel1[iy..end];
                    let alpha = &yt.alpha[iy..end];
                    let o = &mut out[iy..end];
                    for i in 0..o.len() {
                        let (r, r1, ay) = (rel[i], rel1[i], alpha[i]);
                        // Mth.lerp3(alphaX, alphaY, alphaZ, ...)
                        let a = lerp(ay, lerp(alpha_x, d000 + y000 * r, d100 + y100 * r), lerp(alpha_x, d010 + y010 * r1, d110 + y110 * r1));
                        let b = lerp(ay, lerp(alpha_x, d001 + y001 * r, d101 + y101 * r), lerp(alpha_x, d011 + y011 * r1, d111 + y111 * r1));
                        o[i] += amplitude * lerp(alpha_z, a, b);
                    }
                    iy = end;
                }
                index += size_y;
            }
        }
    }
}

impl Layer {
    /// Straight port of PerlinNoise/SmearedPerlinNoise.addToVolume (per point, gradients refreshed when floorY changes).
    #[inline(always)]
    pub(crate) fn add_java_style(&self, buf: &mut [f32], v: &Volume, xz_scale: f64, y_scale: f64, amplitude: f32) {
        let [size_x, size_y, size_z] = v.size.map(|s| s as usize);
        let buf = &mut buf[..size_x * size_y * size_z];
        let mut index = 0usize;
        let (mut d000, mut d100, mut d010, mut d110, mut d001, mut d101, mut d011, mut d111) = (0f32, 0f32, 0f32, 0f32, 0f32, 0f32, 0f32, 0f32);
        let (mut y000, mut y100, mut y010, mut y110, mut y001, mut y101, mut y011, mut y111) = (0f32, 0f32, 0f32, 0f32, 0f32, 0f32, 0f32, 0f32);
        for iz in 0..size_z {
            let z = wrap((v.min[2] + iz as i32 * v.step[2]) as f64 * xz_scale) + self.offset[2];
            let floor_z = floor(z);
            let rz = (z - floor_z as f64) as f32;
            let alpha_z = smoothstep(rz);
            for ix in 0..size_x {
                let x = wrap((v.min[0] + ix as i32 * v.step[0]) as f64 * xz_scale) + self.offset[0];
                let floor_x = floor(x);
                let rx = (x - floor_x as f64) as f32;
                let x0 = self.permute(floor_x);
                let x1 = self.permute(floor_x.wrapping_add(1));
                let alpha_x = smoothstep(rx);
                let mut last = i32::MIN;
                for iy in 0..size_y {
                    let original_y = (v.min[1] + iy as i32 * v.step[1]) as f64 * y_scale;
                    let y = wrap(original_y) + self.offset[1];
                    let floor_y = floor(y);
                    let (alpha_y, r) = match self.smear {
                        None => {
                            let r = (y - floor_y as f64) as f32;
                            (smoothstep(r), r)
                        }
                        Some(fudge) => {
                            let r = y - floor_y as f64;
                            (smoothstep(r as f32), (r - Self::fudge_y(fudge, original_y, r)) as f32)
                        }
                    };
                    if last != floor_y {
                        let xy00 = self.permute(x0.wrapping_add(floor_y));
                        let xy01 = self.permute(x0.wrapping_add(floor_y).wrapping_add(1));
                        let xy10 = self.permute(x1.wrapping_add(floor_y));
                        let xy11 = self.permute(x1.wrapping_add(floor_y).wrapping_add(1));
                        let dxz = |g: [f32; 3], x: f32, z: f32| g[0] * x + g[2] * z;
                        let g = self.grad(xy00.wrapping_add(floor_z));
                        (d000, y000) = (dxz(g, rx, rz), g[1]);
                        let g = self.grad(xy10.wrapping_add(floor_z));
                        (d100, y100) = (dxz(g, rx - 1.0, rz), g[1]);
                        let g = self.grad(xy01.wrapping_add(floor_z));
                        (d010, y010) = (dxz(g, rx, rz), g[1]);
                        let g = self.grad(xy11.wrapping_add(floor_z));
                        (d110, y110) = (dxz(g, rx - 1.0, rz), g[1]);
                        let g = self.grad(xy00.wrapping_add(floor_z).wrapping_add(1));
                        (d001, y001) = (dxz(g, rx, rz - 1.0), g[1]);
                        let g = self.grad(xy10.wrapping_add(floor_z).wrapping_add(1));
                        (d101, y101) = (dxz(g, rx - 1.0, rz - 1.0), g[1]);
                        let g = self.grad(xy01.wrapping_add(floor_z).wrapping_add(1));
                        (d011, y011) = (dxz(g, rx, rz - 1.0), g[1]);
                        let g = self.grad(xy11.wrapping_add(floor_z).wrapping_add(1));
                        (d111, y111) = (dxz(g, rx - 1.0, rz - 1.0), g[1]);
                        last = floor_y;
                    }
                    let r1 = r - 1.0;
                    let a = lerp(alpha_y, lerp(alpha_x, d000 + y000 * r, d100 + y100 * r), lerp(alpha_x, d010 + y010 * r1, d110 + y110 * r1));
                    let b = lerp(alpha_y, lerp(alpha_x, d001 + y001 * r, d101 + y101 * r), lerp(alpha_x, d011 + y011 * r1, d111 + y111 * r1));
                    buf[index] += amplitude * lerp(alpha_z, a, b);
                    index += 1;
                }
            }
        }
    }
}

impl Layer {
    /// `PerlinNoise.get(x, y, z)` / `SmearedPerlinNoise.get(x, y, z)`
    pub fn get(&self, x0: f64, y0: f64, z0: f64) -> f32 {
        let x = wrap(x0) + self.offset[0];
        let y = wrap(y0) + self.offset[1];
        let z = wrap(z0) + self.offset[2];
        let (fx, fy, fz) = (floor(x), floor(y), floor(z));
        let rx = (x - fx as f64) as f32;
        let rz = (z - fz as f64) as f32;
        let (ry, ory) = match self.smear {
            None => {
                let r = (y - fy as f64) as f32;
                (r, r)
            }
            Some(s) => {
                let r = y - fy as f64;
                ((r - Self::fudge_y(s, y0, r)) as f32, r as f32)
            }
        };
        self.sample_and_lerp(fx, fy, fz, rx, ry, rz, ory)
    }

    #[allow(clippy::too_many_arguments)]
    fn sample_and_lerp(&self, x: i32, y: i32, z: i32, rx: f32, ry: f32, rz: f32, ory: f32) -> f32 {
        let dot = |h: i32, a: f32, b: f32, c: f32| {
            let [gx, gy, gz] = GRADIENT_F32[(h & 15) as usize];
            gx * a + gy * b + gz * c
        };
        let x0 = self.permute(x);
        let x1 = self.permute(x.wrapping_add(1));
        let xy00 = self.permute(x0.wrapping_add(y));
        let xy01 = self.permute(x0.wrapping_add(y).wrapping_add(1));
        let xy10 = self.permute(x1.wrapping_add(y));
        let xy11 = self.permute(x1.wrapping_add(y).wrapping_add(1));
        let d000 = dot(self.permute(xy00.wrapping_add(z)), rx, ry, rz);
        let d100 = dot(self.permute(xy10.wrapping_add(z)), rx - 1.0, ry, rz);
        let d010 = dot(self.permute(xy01.wrapping_add(z)), rx, ry - 1.0, rz);
        let d110 = dot(self.permute(xy11.wrapping_add(z)), rx - 1.0, ry - 1.0, rz);
        let d001 = dot(self.permute(xy00.wrapping_add(z).wrapping_add(1)), rx, ry, rz - 1.0);
        let d101 = dot(self.permute(xy10.wrapping_add(z).wrapping_add(1)), rx - 1.0, ry, rz - 1.0);
        let d011 = dot(self.permute(xy01.wrapping_add(z).wrapping_add(1)), rx, ry - 1.0, rz - 1.0);
        let d111 = dot(self.permute(xy11.wrapping_add(z).wrapping_add(1)), rx - 1.0, ry - 1.0, rz - 1.0);
        let (ax, ay, az) = (smoothstep(rx), smoothstep(ory), smoothstep(rz));
        lerp(az, lerp(ay, lerp(ax, d000, d100), lerp(ax, d010, d110)), lerp(ay, lerp(ax, d001, d101), lerp(ax, d011, d111)))
    }
}

impl Stack {
    /// `NoiseStack.get(x, y, z)`
    pub fn get(&self, x: f64, y: f64, z: f64) -> f32 {
        let mut value = 0.0f32;
        for l in &self.layers {
            let f = l.frequency;
            value += l.amplitude * l.get(x * f, y * f, z * f);
        }
        value
    }
}

/// Builds a stack. `perms`: n * 256 bytes; `doubles`: n * 5 (offsetX, offsetY, offsetZ, frequency, fudgeYScale);
/// `amps`: n floats; `kinds`: n bytes (0 = PerlinNoise, 1 = SmearedPerlinNoise).
pub unsafe fn new_stack(n: usize, perms: *const u8, doubles: *const f64, amps: *const f32, kinds: *const u8) -> Stack {
    let perms = unsafe { std::slice::from_raw_parts(perms, n * 256) };
    let d = unsafe { std::slice::from_raw_parts(doubles, n * 5) };
    let amps = unsafe { std::slice::from_raw_parts(amps, n) };
    let kinds = unsafe { std::slice::from_raw_parts(kinds, n) };
    let layers = (0..n)
        .map(|i| {
            let mut p = [0u8; 256];
            p.copy_from_slice(&perms[i * 256..i * 256 + 256]);
            Layer {
                perms: p,
                perm32: std::array::from_fn(|i| p[i] as i32 | ((p[(i + 1) & 255] as i32) << 8)),
                offset: [d[i * 5], d[i * 5 + 1], d[i * 5 + 2]],
                frequency: d[i * 5 + 3],
                amplitude: amps[i],
                smear: if kinds[i] == 1 { Some(d[i * 5 + 4]) } else { None },
            }
        })
        .collect();
    Stack { layers }
}

/// 8 y points per step: hashes by gather, gradient terms by permutes from per-column 16-entry tables.
/// Every float op is the scalar path's op on the same operands, so the result is bit-identical.
#[cfg(target_arch = "x86_64")]
mod avx2 {
    use super::{floor, smoothstep, wrap, Layer, Volume, YTerms, GRADIENT, GRADIENT_F32};
    use std::arch::x86_64::*;

    const fn comp(c: usize) -> [f32; 16] {
        let mut out = [0f32; 16];
        let mut i = 0;
        while i < 16 {
            out[i] = GRADIENT[i][c] as f32;
            i += 1;
        }
        out
    }
    const GX: [f32; 16] = comp(0);
    const GY: [f32; 16] = comp(1);
    const GZ: [f32; 16] = comp(2);

    /// table[h] for h in 0..16, split into (h & 7) halves selected by bit 3
    #[inline]
    #[target_feature(enable = "avx2")]
    fn sel(t: (__m256, __m256), h: __m256i) -> __m256 {
        _mm256_blendv_ps(_mm256_permutevar8x32_ps(t.0, h), _mm256_permutevar8x32_ps(t.1, h), _mm256_castsi256_ps(_mm256_slli_epi32::<28>(h)))
    }

    #[inline]
    #[target_feature(enable = "avx2")]
    fn lerp(a: __m256, p0: __m256, p1: __m256) -> __m256 {
        _mm256_add_ps(p0, _mm256_mul_ps(a, _mm256_sub_ps(p1, p0)))
    }

    #[inline]
    #[target_feature(enable = "avx2")]
    unsafe fn load16(t: &[f32; 16]) -> (__m256, __m256) {
        unsafe { (_mm256_loadu_ps(t.as_ptr()), _mm256_loadu_ps(t.as_ptr().add(8))) }
    }

    /// dotXz table for one corner: GX[h] * x + GZ[h] * z
    #[inline]
    #[target_feature(enable = "avx2")]
    fn dxz(gx: (__m256, __m256), gz: (__m256, __m256), x: f32, z: f32) -> (__m256, __m256) {
        let (xv, zv) = (_mm256_set1_ps(x), _mm256_set1_ps(z));
        (
            _mm256_add_ps(_mm256_mul_ps(gx.0, xv), _mm256_mul_ps(gz.0, zv)),
            _mm256_add_ps(_mm256_mul_ps(gx.1, xv), _mm256_mul_ps(gz.1, zv)),
        )
    }

    #[target_feature(enable = "avx2")]
    pub unsafe fn layer_add_java(l: &Layer, buf: &mut [f32], v: &Volume, xz_scale: f64, y_scale: f64, amplitude: f32) {
        l.add_java_style(buf, v, xz_scale, y_scale, amplitude)
    }

    const LANE: [i32; 16] = [-1, -1, -1, -1, -1, -1, -1, -1, 0, 0, 0, 0, 0, 0, 0, 0];

    #[inline(always)]
    fn live_run_perm_pair(perms: &[u8; 256], wrap: &[u8; 2], hash: i32) -> u16 {
        let i = (hash & 255) as usize;
        let live = perms.as_ptr().wrapping_add(i);
        let pair = if i == 255 { wrap.as_ptr() } else { live };
        // The selected pointer has two initialized bytes: at index 255
        // only the explicit, current wrap pair is read.
        u16::from_le(unsafe { pair.cast::<u16>().read_unaligned() })
    }

    #[inline(always)]
    fn run_gradient(hash: u16) -> [f32; 3] {
        GRADIENT_F32[(hash & 15) as usize]
    }

    const RUN_X_LIMIT: usize = 16;
    const XY_RUN_LIMIT: usize = 32;

    #[derive(Clone, Copy, Default)]
    struct RunXTerms {
        rx: f32,
        alpha: f32,
        x0: i32,
        x1: i32,
    }

    #[inline(always)]
    fn run_x_terms(l: &Layer, v: &Volume, scale: f64, ix: usize) -> RunXTerms {
        let x = wrap((v.min[0] + ix as i32 * v.step[0]) as f64 * scale) + l.offset[0];
        let floor_x = floor(x);
        let rx = (x - floor_x as f64) as f32;
        let x0 = l.permute(floor_x);
        let x1 = l.permute(floor_x.wrapping_add(1));
        RunXTerms { rx, alpha: smoothstep(rx), x0, x1 }
    }

    #[inline]
    fn cache_run_x(v: &Volume, scale: f64, offset: f64) -> bool {
        let [sx, sy, sz] = v.size;
        let [tx, _, tz] = v.step;
        (2..=RUN_X_LIMIT as i32).contains(&sx) && sy > 0 && sz >= 2
            && tx > 0 && tz > 0 && scale.is_normal()
            // Leave unusual numeric inputs on the original loop as well.
            && scale.abs() <= f64::MAX / 4_294_967_296.0 && offset.abs() < 16_777_216.0
            // Do not move an out-of-range block coordinate ahead of the original loop.
            && tx.checked_mul(sx - 1).and_then(|end| v.min[0].checked_add(end)).is_some()
    }

    const DOT_TABLE_MIN_RUNS: usize = 8;

    fn cache_run_dots(l: &Layer, v: &Volume, scale: f64, yt: &YTerms) -> bool {
        // Most layers run only one or two lattice cells; keep those on the
        // original kernel. Limit precomputed components to finite f32 inputs.
        yt.runs.len() >= DOT_TABLE_MIN_RUNS && scale.abs() <= 1.0e6
            && cache_run_x(v, scale, l.offset[0]) && l.offset[2].abs() < 16_777_216.0
            && v.step[2].checked_mul(v.size[2] - 1)
                .and_then(|z| v.min[2].checked_add(z)).is_some()
    }

    #[inline]
    #[target_feature(enable = "avx2")]
    unsafe fn dot_row(gx: (__m256, __m256), gz: (__m256, __m256), x: f32, z: f32) -> [f32; 16] {
        let (a, b) = dxz(gx, gz, x, z);
        let mut row = std::mem::MaybeUninit::<[f32; 16]>::uninit();
        let dst = row.as_mut_ptr().cast::<f32>();
        // Both stores fully initialize the row. They compute the original
        // f32 product + product independently (no FMA or signed-zero trick).
        unsafe {
            _mm256_storeu_ps(dst, a);
            _mm256_storeu_ps(dst.add(8), b);
            row.assume_init()
        }
    }

    /// Same as the scalar run path (one gradient lookup per run of equal floorY), with the run's points 8 at a time.
    #[target_feature(enable = "avx2")]
    pub unsafe fn layer_add_runs(l: &Layer, buf: &mut [f32], v: &Volume, xz_scale: f64, amplitude: f32, yt: &YTerms) {
        if cache_run_dots(l, v, xz_scale, yt) {
            unsafe { layer_add_runs_inner::<true>(l, buf, v, xz_scale, amplitude, yt) }
        } else {
            unsafe { layer_add_runs_inner::<false>(l, buf, v, xz_scale, amplitude, yt) }
        }
    }

    #[inline(never)]
    #[target_feature(enable = "avx2")]
    unsafe fn layer_add_runs_inner<const DOT_TABLE: bool>(
        l: &Layer, buf: &mut [f32], v: &Volume, xz_scale: f64, amplitude: f32, yt: &YTerms,
    ) {
        let [size_x, size_y, size_z] = v.size.map(|s| s as usize);
        assert!(buf.len() >= size_x * size_y * size_z);
        debug_assert!(yt.alpha.len() >= size_y + 7 && yt.rel.len() >= size_y + 7 && yt.rel1.len() >= size_y + 7);
        // X terms only depend on the layer and ix, not on iz or the Y run.
        let mut cached;
        let xs = if cache_run_x(v, xz_scale, l.offset[0]) {
            cached = [RunXTerms::default(); RUN_X_LIMIT];
            for (ix, entry) in cached[..size_x].iter_mut().enumerate() {
                *entry = run_x_terms(l, v, xz_scale, ix);
            }
            &cached[..size_x]
        } else {
            &[]
        };
        // Borrowed permutation cannot change during this call. Read the one
        // noncontiguous pair from it anew, including after public Rust edits.
        let wrap_pair = [l.perms[255], l.perms[0]];
        let runs_per_x = yt.runs.len();
        let mut xy_storage;
        let xy_cache: &mut [u32] =
            if !xs.is_empty() && size_z >= 4 && (1..=XY_RUN_LIMIT).contains(&runs_per_x) {
                xy_storage = [0; RUN_X_LIMIT * XY_RUN_LIMIT];
                &mut xy_storage[..size_x * runs_per_x]
            } else {
                &mut []
            };
        let ampv = _mm256_set1_ps(amplitude);
        let gradient_xz = if DOT_TABLE {
            Some(unsafe { (load16(&GX), load16(&GZ)) })
        } else {
            None
        };
        let mut index = 0usize;
        for iz in 0..size_z {
            let z = wrap((v.min[2] + iz as i32 * v.step[2]) as f64 * xz_scale) + l.offset[2];
            let floor_z = floor(z);
            let rz = (z - floor_z as f64) as f32;
            let azv = _mm256_set1_ps(smoothstep(rz));
            for ix in 0..size_x {
                let RunXTerms { rx, alpha, x0, x1 } =
                    xs.get(ix).copied().unwrap_or_else(|| run_x_terms(l, v, xz_scale, ix));
                let dots = gradient_xz.map(|(gx, gz)| unsafe {
                    [dot_row(gx, gz, rx, rz), dot_row(gx, gz, rx - 1.0, rz),
                     dot_row(gx, gz, rx, rz - 1.0), dot_row(gx, gz, rx - 1.0, rz - 1.0)]
                });
                let dot = |hash, corner: usize, x: f32, z: f32| {
                    if DOT_TABLE {
                        let i = (hash & 15) as usize;
                        let d = dots.as_ref().unwrap()[corner][i];
                        (_mm256_set1_ps(d), _mm256_set1_ps(GY[i]))
                    } else {
                        let [gx, gy, gz] = run_gradient(hash);
                        (_mm256_set1_ps(gx * x + gz * z), _mm256_set1_ps(gy))
                    }
                };
                let axv = _mm256_set1_ps(alpha);
                let out = unsafe { buf.as_mut_ptr().add(index) };
                let mut iy = 0;
                let mut pairs = if xy_cache.is_empty() {
                    [].iter_mut()
                } else {
                    let at = ix * runs_per_x;
                    xy_cache[at..at + runs_per_x].iter_mut()
                };
                for &(end, floor_y) in &yt.runs {
                    let slot = pairs.next();
                    let packed = match slot {
                        Some(entry) if iz != 0 => *entry,
                        _ => {
                            let left = live_run_perm_pair(&l.perms, &wrap_pair, x0.wrapping_add(floor_y));
                            let right = live_run_perm_pair(&l.perms, &wrap_pair, x1.wrapping_add(floor_y));
                            let packed = u32::from(left) | (u32::from(right) << 16);
                            // Populate only at the original first Z visit of this X/run.
                            if let Some(entry) = slot { *entry = packed; }
                            packed
                        }
                    };
                    let (xy0, xy1) = (packed as u16, (packed >> 16) as u16);
                    let h00 = live_run_perm_pair(&l.perms, &wrap_pair, i32::from(xy0 as u8).wrapping_add(floor_z));
                    let h10 = live_run_perm_pair(&l.perms, &wrap_pair, i32::from(xy1 as u8).wrapping_add(floor_z));
                    let h01 = live_run_perm_pair(&l.perms, &wrap_pair, i32::from(xy0 >> 8).wrapping_add(floor_z));
                    let h11 = live_run_perm_pair(&l.perms, &wrap_pair, i32::from(xy1 >> 8).wrapping_add(floor_z));
                    let (d000, y000) = dot(h00, 0, rx, rz);
                    let (d100, y100) = dot(h10, 1, rx - 1.0, rz);
                    let (d010, y010) = dot(h01, 0, rx, rz);
                    let (d110, y110) = dot(h11, 1, rx - 1.0, rz);
                    let (d001, y001) = dot(h00 >> 8, 2, rx, rz - 1.0);
                    let (d101, y101) = dot(h10 >> 8, 3, rx - 1.0, rz - 1.0);
                    let (d011, y011) = dot(h01 >> 8, 2, rx, rz - 1.0);
                    let (d111, y111) = dot(h11 >> 8, 3, rx - 1.0, rz - 1.0);
                    let c = |d: __m256, g: __m256, r: __m256| _mm256_add_ps(d, _mm256_mul_ps(g, r));
                    let mut i = iy;
                    while i < end {
                        let n = (end - i).min(8);
                        // y terms have seven trailing entries, so full loads stay in bounds
                        let r = unsafe { _mm256_loadu_ps(yt.rel.as_ptr().add(i)) };
                        let r1 = unsafe { _mm256_loadu_ps(yt.rel1.as_ptr().add(i)) };
                        let ay = unsafe { _mm256_loadu_ps(yt.alpha.as_ptr().add(i)) };
                        let a = lerp(ay, lerp(axv, c(d000, y000, r), c(d100, y100, r)), lerp(axv, c(d010, y010, r1), c(d110, y110, r1)));
                        let b = lerp(ay, lerp(axv, c(d001, y001, r), c(d101, y101, r)), lerp(axv, c(d011, y011, r1), c(d111, y111, r1)));
                        let delta = _mm256_mul_ps(ampv, lerp(azv, a, b));
                        unsafe {
                            let dst = out.add(i);
                            if n == 8 {
                                // A full vector lies inside the current Y run, so it never touches the next run or column.
                                _mm256_storeu_ps(dst, _mm256_add_ps(_mm256_loadu_ps(dst), delta));
                            } else {
                                let mask = _mm256_loadu_si256(LANE.as_ptr().add(8 - n) as *const __m256i);
                                _mm256_maskstore_ps(dst, mask, _mm256_add_ps(_mm256_maskload_ps(dst, mask), delta));
                            }
                        }
                        i += n;
                    }
                    iy = end;
                }
                index += size_y;
            }
        }
    }

    #[test]
    fn high_run_dot_tables_match_raw_scalar_lanes_and_existing_kernel() {
        if !std::arch::is_x86_feature_detected!("avx2") { return; }
        let (gx, gz) = unsafe { (load16(&GX), load16(&GZ)) };
        for x in [0.0f32, -0.0, -1.0, 0.25, -0.46875] {
            for z in [0.0f32, -0.0, -1.0, 0.375, -0.9375] {
                let d = unsafe { dot_row(gx, gz, x, z) };
                for (h, d) in d.into_iter().enumerate() {
                    let [gx, _, gz] = run_gradient(h as u16);
                    assert_eq!(d.to_bits(), (gx * x + gz * z).to_bits(), "{x:?}/{z:?}/{h}");
                }
            }
        }
        let p: [u8; 256] = std::array::from_fn(|i| (i as u8).wrapping_mul(173).wrapping_add(37));
        for kind in [0u8, 1] {
            let d = [0.125, 0.375, 0.625, 1.0, 0.2];
            let mut stack = unsafe { super::new_stack(1, p.as_ptr(), d.as_ptr(), &1.0, &kind) };
            // Match the live cache even when a caller of the Rust API changed the permutation.
            let l = &mut stack.layers[0];
            l.perms[255] = 255;
            l.perms[0] = 91;
            for ys in [0.3125, -0.4375] {
                let v = Volume { size: [5, 33, 3], min: [-258, -49, 254], step: [1, 1, 1] };
                let n = (5 * 33 * 3) as usize;
                let mut y = YTerms::default();
                l.prepare_y::<true>(&v, 33, ys, &mut y);
                assert!(cache_run_dots(l, &v, 1.0, &y));
                assert!(!cache_run_dots(l, &v, f64::NAN, &y));
                assert!(!cache_run_dots(l, &Volume { min: [-258, -49, i32::MAX], ..v }, 1.0, &y));
                let mut before = vec![-0.0f32; n + 8];
                let mut after = before.clone();
                unsafe {
                    layer_add_runs_inner::<false>(l, &mut before[..n], &v, 1.0, 0.25, &y);
                    layer_add_runs_inner::<true>(l, &mut after[..n], &v, 1.0, 0.25, &y);
                }
                assert!(before.iter().map(|x| x.to_bits()).eq(after.iter().map(|x| x.to_bits())));
            }
        }
    }

    #[test]
    fn run_gradient_table_preserves_all_component_bits() {
        for hash in 0..=u16::MAX {
            let original = GRADIENT[(hash & 15) as usize].map(|n| (n as f32).to_bits());
            assert_eq!(run_gradient(hash).map(f32::to_bits), original, "hash {hash}");
        }
    }

    #[test]
    fn run_perm_pairs_read_live_bytes_and_wrap_at_255() {
        let p: [u8; 256] = std::array::from_fn(|i| (i as u8).wrapping_mul(173).wrapping_add(37));
        let mut stack = unsafe {
            super::new_stack(1, p.as_ptr(), [0.125, 0.25, 0.375, 1.0, 0.0].as_ptr(), &1.0, &0)
        };
        let l = &mut stack.layers[0];
        l.perms[0] = 91;
        l.perms[255] = 255;
        let wrap = [l.perms[255], l.perms[0]];
        assert_ne!(l.perm32[255] as u16, live_run_perm_pair(&l.perms, &wrap, 255));
        for i in (-513..=513).chain([i32::MIN, i32::MAX]) {
            let pair = live_run_perm_pair(&l.perms, &wrap, i);
            assert_eq!(pair as u8, l.permute(i) as u8, "first byte at {i}");
            assert_eq!((pair >> 8) as u8, l.permute(i.wrapping_add(1)) as u8, "next byte at {i}");
        }
    }

    #[test]
    fn run_x_cache_only_precomputes_bounded_regular_columns() {
        let mut v = Volume { size: [16, 33, 2], min: [-16_777_219, -64, 30], step: [4, 1, 4] };
        assert!(cache_run_x(&v, 1.0, 0.5));
        assert!(cache_run_x(&v, -0.125, 0.5));
        assert!(!cache_run_x(&v, -0.0, 0.5));
        assert!(!cache_run_x(&v, f64::MAX, 0.5));
        assert!(!cache_run_x(&v, 1.0, 16_777_216.0));
        assert!(!cache_run_x(&v, 1.0, f64::NAN));
        for size in [[0, 33, 2], [1, 33, 2], [17, 33, 2], [5, 0, 2], [5, 33, 1]] {
            assert!(!cache_run_x(&Volume { size, ..v }, 1.0, 0.5));
        }
        v.step[0] = 0;
        assert!(!cache_run_x(&v, 1.0, 0.5));
        v.step[0] = 1;
        v.min[0] = i32::MAX - 14;
        assert!(!cache_run_x(&v, 1.0, 0.5));
        v.min[0] -= 1;
        assert!(cache_run_x(&v, 1.0, 0.5));
    }

    // Counts only the changed kernel's tuples in an offline captured-call test.
    #[cfg(test)]
    pub(super) fn recorded_x_work(l: &Layer, v: &Volume, scale: f64) -> usize {
        if cache_run_x(v, scale, l.offset[0]) {
            v.size[0] as usize
        } else {
            (v.size[0] * v.size[2]) as usize
        }
    }

    #[target_feature(enable = "avx2")]
    pub unsafe fn layer_add(l: &Layer, buf: &mut [f32], v: &Volume, xz_scale: f64, amplitude: f32, yt: &YTerms) {
        let [size_x, size_y, size_z] = v.size.map(|s| s as usize);
        assert!(buf.len() >= size_x * size_y * size_z && yt.floor.len() >= size_y);
        let (gx, gy, gz) = unsafe { (load16(&GX), load16(&GY), load16(&GZ)) };
        let p = l.perm32.as_ptr();
        let m255 = _mm256_set1_epi32(255);
        // Each perm32 word packs p[i] and p[(i+1) & 255]. Both gather
        // indices and gradient lookups ignore the high byte.
        let next = |pair| _mm256_srli_epi32::<8>(pair);
        let ampv = _mm256_set1_ps(amplitude);
        let gather = |i: __m256i| unsafe { _mm256_i32gather_epi32::<4>(p, _mm256_and_si256(i, m255)) };
        let corner = |t: (__m256, __m256), h: __m256i, r: __m256| _mm256_add_ps(sel(t, h), _mm256_mul_ps(sel(gy, h), r));
        let mut index = 0usize;
        for iz in 0..size_z {
            let z = wrap((v.min[2] + iz as i32 * v.step[2]) as f64 * xz_scale) + l.offset[2];
            let floor_z = floor(z);
            let rz = (z - floor_z as f64) as f32;
            let azv = _mm256_set1_ps(smoothstep(rz));
            let fz0 = _mm256_set1_epi32(floor_z);
            let hashes = |xy| gather(_mm256_add_epi32(xy, fz0));
            for ix in 0..size_x {
                let x = wrap((v.min[0] + ix as i32 * v.step[0]) as f64 * xz_scale) + l.offset[0];
                let floor_x = floor(x);
                let rx = (x - floor_x as f64) as f32;
                let x0 = _mm256_set1_epi32(l.permute(floor_x));
                let x1 = _mm256_set1_epi32(l.permute(floor_x.wrapping_add(1)));
                let axv = _mm256_set1_ps(smoothstep(rx));
                let t00 = dxz(gx, gz, rx, rz);
                let t10 = dxz(gx, gz, rx - 1.0, rz);
                let t01 = dxz(gx, gz, rx, rz - 1.0);
                let t11 = dxz(gx, gz, rx - 1.0, rz - 1.0);
                let out = unsafe { buf.as_mut_ptr().add(index) };
                let mut iy = 0usize;
                while iy < size_y {
                    let n = (size_y - iy).min(8);
                    let op = unsafe { out.add(iy) };
                    // y terms have seven trailing entries
                    let fy = unsafe { _mm256_loadu_si256(yt.floor.as_ptr().add(iy) as *const __m256i) };
                    let r = unsafe { _mm256_loadu_ps(yt.rel.as_ptr().add(iy)) };
                    let r1 = unsafe { _mm256_loadu_ps(yt.rel1.as_ptr().add(iy)) };
                    let ay = unsafe { _mm256_loadu_ps(yt.alpha.as_ptr().add(iy)) };
                    let a0 = _mm256_add_epi32(x0, fy);
                    let b0 = _mm256_add_epi32(x1, fy);
                    let (left, right) = (gather(a0), gather(b0));
                    let (h00, h10) = (hashes(left), hashes(right));
                    let (h01, h11) = (hashes(next(left)), hashes(next(right)));
                    let v000 = corner(t00, h00, r);
                    let v100 = corner(t10, h10, r);
                    let v010 = corner(t00, h01, r1);
                    let v110 = corner(t10, h11, r1);
                    let v001 = corner(t01, next(h00), r);
                    let v101 = corner(t11, next(h10), r);
                    let v011 = corner(t01, next(h01), r1);
                    let v111 = corner(t11, next(h11), r1);
                    let a = lerp(ay, lerp(axv, v000, v100), lerp(axv, v010, v110));
                    let b = lerp(ay, lerp(axv, v001, v101), lerp(axv, v011, v111));
                    unsafe {
                        let delta = _mm256_mul_ps(ampv, lerp(azv, a, b));
                        if n == 8 {
                            _mm256_storeu_ps(op, _mm256_add_ps(_mm256_loadu_ps(op), delta));
                        } else {
                            let mask = _mm256_cmpgt_epi32(_mm256_set1_epi32(n as i32),
                                _mm256_setr_epi32(0, 1, 2, 3, 4, 5, 6, 7));
                            let o = _mm256_maskload_ps(op, mask);
                            _mm256_maskstore_ps(op, mask, _mm256_add_ps(o, delta));
                        }
                    }
                    iy += 8;
                }
                index += size_y;
            }
        }
    }

    /// Each gather returns the neighboring hashes in the next byte too.
    /// This reduces twelve dependent gathers to six per 16 samples. Keep
    /// arithmetic separate: FMA would change low bits of the terrain.
    #[target_feature(enable = "avx512f")]
    pub unsafe fn layer_add_16(l: &Layer, buf: &mut [f32], v: &Volume, scale: f64, amplitude: f32, yt: &YTerms) {
        let [sx, sy, sz] = v.size.map(|s| s as usize);
        assert!(buf.len() >= sx * sy * sz && yt.floor.len() >= sy);
        let (gx, gy, gz) = unsafe {
            (_mm512_loadu_ps(GX.as_ptr()), _mm512_loadu_ps(GY.as_ptr()), _mm512_loadu_ps(GZ.as_ptr()))
        };
        let perm = |i| unsafe {
            _mm512_i32gather_epi32::<4>(_mm512_and_si512(i, _mm512_set1_epi32(255)), l.perm32.as_ptr())
        };
        let next = |i| _mm512_srli_epi32::<8>(i);
        let dot = |x, z| _mm512_add_ps(_mm512_mul_ps(gx, _mm512_set1_ps(x)), _mm512_mul_ps(gz, _mm512_set1_ps(z)));
        let corner = |t, h, r| _mm512_add_ps(_mm512_permutexvar_ps(h, t), _mm512_mul_ps(_mm512_permutexvar_ps(h, gy), r));
        let lerp = |a, b, c| _mm512_add_ps(b, _mm512_mul_ps(a, _mm512_sub_ps(c, b)));
        let amp = _mm512_set1_ps(amplitude);
        for z in 0..sz {
            let wz = wrap((v.min[2] + z as i32 * v.step[2]) as f64 * scale) + l.offset[2];
            let fz = floor(wz);
            let rz = (wz - fz as f64) as f32;
            let az = _mm512_set1_ps(smoothstep(rz));
            let hashes = |i| perm(_mm512_add_epi32(i, _mm512_set1_epi32(fz)));
            for x in 0..sx {
                let wx = wrap((v.min[0] + x as i32 * v.step[0]) as f64 * scale) + l.offset[0];
                let fx = floor(wx);
                let rx = (wx - fx as f64) as f32;
                let ax = _mm512_set1_ps(smoothstep(rx));
                let px = _mm512_set1_epi32(l.permute(fx));
                let qx = _mm512_set1_epi32(l.permute(fx.wrapping_add(1)));
                let t00 = dot(rx, rz);
                let t10 = dot(rx - 1.0, rz);
                let t01 = dot(rx, rz - 1.0);
                let t11 = dot(rx - 1.0, rz - 1.0);
                for y in (0..sy).step_by(16) {
                    let mask = (0xffffu32 >> (16 - (sy - y).min(16))) as u16;
                    unsafe {
                        let fy = _mm512_maskz_loadu_epi32(mask, yt.floor.as_ptr().add(y));
                        let a = perm(_mm512_add_epi32(fy, px));
                        let b = perm(_mm512_add_epi32(fy, qx));
                        let (h00, h10) = (hashes(a), hashes(b));
                        let (h01, h11) = (hashes(next(a)), hashes(next(b)));
                        let r = _mm512_maskz_loadu_ps(mask, yt.rel.as_ptr().add(y));
                        let s = _mm512_maskz_loadu_ps(mask, yt.rel1.as_ptr().add(y));
                        let ay = _mm512_maskz_loadu_ps(mask, yt.alpha.as_ptr().add(y));
                        let low = lerp(ay, lerp(ax, corner(t00, h00, r), corner(t10, h10, r)),
                                           lerp(ax, corner(t00, h01, s), corner(t10, h11, s)));
                        let high = lerp(ay, lerp(ax, corner(t01, next(h00), r), corner(t11, next(h10), r)),
                                            lerp(ax, corner(t01, next(h01), s), corner(t11, next(h11), s)));
                        let dst = buf.as_mut_ptr().add((z * sx + x) * sy + y);
                        let old = _mm512_maskz_loadu_ps(mask, dst);
                        _mm512_mask_storeu_ps(dst, mask, _mm512_add_ps(old, _mm512_mul_ps(amp, lerp(az, low, high))));
                    }
                }
            }
        }
    }
}

#[cfg(all(test, target_arch = "x86_64"))]
#[allow(dead_code)]
pub(super) fn recorded_run_x_work(stack: &Stack, v: &Volume, xz_scale: f64, y_scale: f64) -> (usize, usize) {
    if !avx_runs() || java_style() || !std::arch::is_x86_feature_detected!("avx2") {
        return (0, 0);
    }
    let (mut before, mut after) = (0, 0);
    for l in &stack.layers {
        if v.size[1] as usize >= avx_min_y() && (v.step[1] as f64 * (y_scale * l.frequency)).abs() >= avx_min_step() {
            continue;
        }
        before += (v.size[0] * v.size[2]) as usize;
        after += avx2::recorded_x_work(l, v, xz_scale * l.frequency);
    }
    (before, after)
}

#[test]
fn packed_hashes_and_partial_columns_match_java_loop() {
    let p: [u8; 256] = std::array::from_fn(|i| (i as u8).wrapping_mul(173).wrapping_add(37));
    for kind in [0u8, 1] {
        let d = [0.125, 0.375, 0.625, 1.0, 0.2];
        let stack = unsafe { new_stack(1, p.as_ptr(), d.as_ptr(), &1.0, &kind) };
        for height in 1..=33 {
            // Cross permutation index 255, including short, unaligned columns.
            for scale in [0.75, 0.125, 0.0, -0.375] {
                let v = Volume { size: [5, height, 3], min: [-258, -39, 254], step: [1, 1, 1] };
                let n = (15 * height) as usize;
                let mut actual = vec![0.3125f32; n + 8];
                let mut expected = actual.clone();
                stack.layers[0].add_java_style(&mut expected[..n], &v, 1.0, scale, -0.8125);
                stack.add_to_volume(&mut actual[..n], &v, 1.0, scale, -0.8125);
                for (i, (a, b)) in actual.iter().zip(expected).enumerate() {
                    assert_eq!(a.to_bits(), b.to_bits(), "kind {kind}, height {height}, scale {scale}, index {i}");
                }
            }
        }
    }
}

#[test]
fn runs_from_y_fill_match_the_original_partition_and_skip_other_modes() {
    let p = [0u8; 256];
    for kind in [0, 1] {
        let stack = unsafe {
            new_stack(1, p.as_ptr(), [0.0, 0.375, 0.0, 1.0, 0.2].as_ptr(), &1.0, &kind)
        };
        let layer = &stack.layers[0];
        let mut yt = YTerms::default();
        for (sy, ty, scale) in [(49, 1, 0.0), (0, 1, 0.0), (1, 1, 0.5), (33, -1, 0.25), (17, 2, -0.5)] {
            let v = Volume { size: [5, sy, 5], min: [-258, -16_777_218, 254], step: [4, ty, 4] };
            let n = sy as usize;
            yt.runs.clear();
            yt.runs.push((88, -17));
            layer.prepare_y::<false>(&v, n, scale, &mut yt);
            assert_eq!(yt.runs, [(88, -17)]);
            let mut expected = Vec::new();
            let mut start = 0;
            while start < n {
                let fy = yt.floor[start];
                let mut end = start + 1;
                while end < n && yt.floor[end] == fy { end += 1; }
                expected.push((end, fy));
                start = end;
            }
            let planes = [&yt.alpha, &yt.rel, &yt.rel1]
                .map(|p| p[..n+7].iter().map(|v| v.to_bits()).collect::<Vec<_>>());
            let mut first = YTerms::default();
            layer.prepare_y::<true>(&v, n, scale, &mut first);
            assert!(first.floor.is_empty() && first.floor.capacity() == 0);
            assert_eq!(first.runs, expected);
            yt.floor.fill(i32::MIN);
            layer.prepare_y::<true>(&v, n, scale, &mut yt);
            assert_eq!(yt.runs, expected);
            assert!(yt.floor.iter().all(|&v| v == i32::MIN));
            for (p, raw) in [&yt.alpha, &yt.rel, &yt.rel1].into_iter().zip(planes) {
                assert!(p[..n+7].iter().map(|v| v.to_bits()).eq(raw));
            }
        }
    }
}

#[test]
fn xy_pairs_follow_public_permutation_across_volume_changes() {
    let p: [u8; 256] = std::array::from_fn(|i| (i as u8).wrapping_mul(173).wrapping_add(37));
    let d = [0.125, 0.25, 0.375, 1.0, 0.2];
    let mut stack = unsafe { new_stack(1, p.as_ptr(), d.as_ptr(), &1.0, &1) };
    for (sx, sy, sz) in [(5, 33, 4), (16, 128, 4), (17, 132, 4), (5, 129, 3), (2, 9, 5)] {
        stack.layers[0].perms[255] = 255;
        stack.layers[0].perms[0] = sy as u8;
        let v = Volume { size: [sx, sy, sz], min: [-1, 0, -1], step: [1, 1, 1] };
        let n = (sx * sy * sz) as usize;
        let mut expected = vec![-0.25; n + 8];
        let mut actual = expected.clone();
        stack.layers[0].add_java_style(&mut expected[..n], &v, 1.0, 0.25, 1.0);
        stack.add_to_volume(&mut actual[..n], &v, 1.0, 0.25, 1.0);
        assert!(expected.iter().zip(actual).all(|(a,b)| a.to_bits() == b.to_bits()),
            "mismatch at {sx}×{sy}×{sz}");
    }
}
