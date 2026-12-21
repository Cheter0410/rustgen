//! CaveWorldCarver.createTunnel: from a supplied tunnel seed to ordered carve
//! spans. Provider draws before that seed, world state and writes stay in Java.

use super::{Ellipsoid, MAX_HEIGHT, MAX_OUTPUT, Shape, plan};
use crate::surface::{ERR_BAD_INPUT, ERR_UNSUPPORTED};

pub(super) const SIN_ENTRIES: usize = 65_536;
const SIN_SCALE: f64 = 10_430.378_350_470_453;

pub(super) struct Legacy { state: u64, draws: u32 }

impl Legacy {
    const MULTIPLIER: u64 = 25_214_903_917;
    pub(super) const MASK: u64 = (1 << 48) - 1;

    fn new(seed: i64) -> Self {
        Self::raw((seed as u64 ^ Self::MULTIPLIER) & Self::MASK)
    }

    pub(super) fn raw(state: u64) -> Self { Self { state, draws: 0 } }

    pub(super) fn receipt(&self) -> (u64, u32) { (self.state, self.draws) }

    fn bits(&mut self, n: u32) -> i32 {
        self.state = self.state.wrapping_mul(Self::MULTIPLIER).wrapping_add(11) & Self::MASK;
        self.draws = self.draws.wrapping_add(1);
        (self.state >> (48 - n)) as i32
    }

    pub(super) fn next_long(&mut self) -> i64 {
        // BitRandomSource sign-extends BOTH halves before the addition.
        let upper = i64::from(self.bits(32));
        let lower = i64::from(self.bits(32));
        (upper << 32).wrapping_add(lower)
    }

    pub(super) fn next_int_bound(&mut self, bound: i32) -> i32 {
        if bound & (bound - 1) == 0 {
            return (i64::from(bound) * i64::from(self.bits(31)) >> 31) as i32;
        }
        loop {
            let n = self.bits(31);
            let remainder = n % bound;
            if (n - remainder).wrapping_add(bound - 1) >= 0 { return remainder; }
        }
    }

    pub(super) fn next_float(&mut self) -> f32 {
        self.bits(24) as f32 * 5.960_464_5e-8_f32
    }
}

#[derive(Clone, Copy)]
pub(super) struct Tunnel {
    pub(super) ellipsoid: Ellipsoid,
    pub(super) seed: i64,
    pub(super) horizontal_multiplier: f64,
    pub(super) vertical_multiplier: f64,
    pub(super) thickness: f32,
    pub(super) yaw: f32,
    pub(super) pitch: f32,
    pub(super) start_step: i32,
    pub(super) distance: i32,
    pub(super) y_scale: f64,
    pub(super) floor: f64,
}

fn sin(table: &[f32; SIN_ENTRIES], rotation: f32) -> f32 {
    table[((f64::from(rotation) * SIN_SCALE) as i64 & 65_535) as usize]
}

fn cos(table: &[f32; SIN_ENTRIES], rotation: f32) -> f32 {
    table[((f64::from(rotation) * SIN_SCALE + 16_384.0) as i64 & 65_535) as usize]
}

fn can_reach(e: Ellipsoid, thickness: f32, distance: i32, step: i32) -> bool {
    let dx = e.x - f64::from(e.chunk_middle_x);
    let dz = e.z - f64::from(e.chunk_middle_z);
    let remaining = f64::from(distance - step);
    let radius = f64::from((thickness + 2.0_f32) + 16.0_f32);
    (dx * dx + dz * dz) - remaining * remaining <= radius * radius
}

pub(super) fn append_tunnel(mut t: Tunnel, sine: &[f32; SIN_ENTRIES], out: &mut [i32], n: &mut usize) -> Result<(), i32> {
    let mut random = Legacy::new(t.seed);
    let branch = random.next_int_bound(t.distance / 2) + t.distance / 4;
    let steep = random.next_int_bound(6) == 0;
    let mut yaw_turn = 0.0_f32;
    let mut pitch_turn = 0.0_f32;
    for step in t.start_step..t.distance {
        let phase = (std::f32::consts::PI * step as f32) / t.distance as f32;
        let hr = 1.5 + f64::from(sin(sine, phase) * t.thickness);
        let vr = hr * t.y_scale;
        let pitch_cos = cos(sine, t.pitch);
        t.ellipsoid.x += f64::from(cos(sine, t.yaw) * pitch_cos);
        t.ellipsoid.y += f64::from(sin(sine, t.pitch));
        t.ellipsoid.z += f64::from(sin(sine, t.yaw) * pitch_cos);
        t.pitch *= if steep { 0.92_f32 } else { 0.7_f32 };
        t.pitch += pitch_turn * 0.1_f32;
        t.yaw += yaw_turn * 0.1_f32;
        pitch_turn *= 0.9_f32;
        yaw_turn *= 0.75_f32;
        pitch_turn += (random.next_float() - random.next_float()) * random.next_float() * 2.0_f32;
        yaw_turn += (random.next_float() - random.next_float()) * random.next_float() * 4.0_f32;

        if step == branch && t.thickness > 1.0 {
            // Each branch gets a fully independent RNG, in call order, and
            // thickness < 1, so it cannot recurse again.
            for clockwise in [false, true] {
                let seed = random.next_long();
                let thickness = random.next_float() * 0.5_f32 + 0.5_f32;
                let yaw = if clockwise { t.yaw + std::f32::consts::FRAC_PI_2 }
                    else { t.yaw - std::f32::consts::FRAC_PI_2 };
                let child = Tunnel { seed, thickness, yaw, pitch: t.pitch / 3.0_f32,
                    start_step: step, y_scale: 1.0, ..t };
                append_tunnel(child, sine, out, n)?;
            }
            return Ok(());
        }

        if random.next_int_bound(4) != 0 {
            if !can_reach(t.ellipsoid, t.thickness, t.distance, step) { return Ok(()); }
            let e = Ellipsoid { horizontal_radius: hr * t.horizontal_multiplier,
                vertical_radius: vr * t.vertical_multiplier, ..t.ellipsoid };
            *n += plan(e, Shape::Cave { floor: t.floor }, &mut out[*n * 4..])?;
        }
    }
    Ok(())
}

/// Plan one vanilla cave tunnel, including split branches. Output format and
/// error protocol are the same as `wg_carve_ellipsoid_v1`; duplicate spans from
/// separate ellipsoids are kept to preserve Vanilla's complete emission order.
///
/// # Safety
/// `sine` contains the exact 65,536 floats from Java's Mth table. `out` has
/// `out_len` writable `i32` elements and does not overlap `sine`.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn wg_cave_tunnel_v1(
    seed: i64, chunk_min_x: i32, chunk_min_z: i32, chunk_middle_x: i32, chunk_middle_z: i32,
    output_min_y: i32, output_max_y: i32, x: f64, y: f64, z: f64,
    horizontal_multiplier: f64, vertical_multiplier: f64, thickness: f32, yaw: f32, pitch: f32,
    start_step: i32, distance: i32, y_scale: f64, floor: f64,
    sine: *const f32, sine_len: i32, out: *mut i32, out_len: i32,
) -> i32 {
    if sine.is_null() || sine_len != SIN_ENTRIES as i32 || out.is_null() || out_len < 0
        || out_len as usize > MAX_OUTPUT || out_len % 4 != 0 {
        return ERR_BAD_INPUT;
    }
    if !(2..=1024).contains(&distance) || !(0..=distance).contains(&start_step)
        || ![x, y, z, horizontal_multiplier, vertical_multiplier, y_scale, floor].iter().all(|v| v.is_finite())
        || horizontal_multiplier <= 0.0 || vertical_multiplier <= 0.0 || y_scale <= 0.0
        || !thickness.is_finite() || thickness < 0.0 || !yaw.is_finite() || !pitch.is_finite() {
        return ERR_UNSUPPORTED;
    }
    let ellipsoid = Ellipsoid { chunk_min_x, chunk_min_z, chunk_middle_x, chunk_middle_z,
        output_min_y, output_max_y, x, y, z, horizontal_radius: 0.0, vertical_radius: 0.0 };
    let t = Tunnel { ellipsoid, seed, horizontal_multiplier, vertical_multiplier, thickness,
        yaw, pitch, start_step, distance, y_scale, floor };
    let mut n = 0;
    let sine = unsafe { &*sine.cast::<[f32; SIN_ENTRIES]>() };
    let out = unsafe { std::slice::from_raw_parts_mut(out, out_len as usize) };
    append_tunnel(t, sine, out, &mut n).map_or_else(|err| err, |()| n as i32)
}

#[derive(Clone, Copy)]
enum HorizontalFactor {
    Constant(f32),
    Uniform { min: f32, max: f32 },
}

impl HorizontalFactor {
    fn sample(self, random: &mut Legacy) -> f32 {
        match self {
            Self::Constant(value) => value,
            Self::Uniform { min, max } => random.next_float() * (max - min) + min,
        }
    }
}

struct Canyon {
    ellipsoid: Ellipsoid,
    seed: i64,
    thickness: f32,
    yaw: f32,
    pitch: f32,
    start_step: i32,
    distance: i32,
    y_scale: f64,
    min_gen_y: i32,
    gen_depth: usize,
    width_smoothness: i32,
    horizontal: HorizontalFactor,
    vertical_default: f32,
    vertical_center: f32,
}

fn plan_canyon(mut c: Canyon, sine: &[f32; SIN_ENTRIES], out: &mut [i32]) -> Result<usize, i32> {
    let mut random = Legacy::new(c.seed);
    let mut widths = Vec::with_capacity(c.gen_depth);
    let mut factor = 1.0_f32;
    for i in 0..c.gen_depth {
        if i == 0 || random.next_int_bound(c.width_smoothness) == 0 {
            factor = 1.0_f32 + random.next_float() * random.next_float();
        }
        widths.push(factor * factor);
    }
    let mut yaw_turn = 0.0_f32;
    let mut pitch_turn = 0.0_f32;
    let mut n = 0;
    for step in c.start_step..c.distance {
        let phase = (step as f32 * std::f32::consts::PI) / c.distance as f32;
        let hr = 1.5 + f64::from(sin(sine, phase) * c.thickness);
        let vr = hr * c.y_scale;
        c.ellipsoid.horizontal_radius = hr * f64::from(c.horizontal.sample(&mut random));
        let middle = 1.0_f32 - (0.5_f32 - step as f32 / c.distance as f32).abs() * 2.0_f32;
        let vertical = c.vertical_default + c.vertical_center * middle;
        let scale = random.next_float() * (1.0_f32 - 0.75_f32) + 0.75_f32;
        c.ellipsoid.vertical_radius = (f64::from(vertical) * vr) * f64::from(scale);
        let pitch_cos = cos(sine, c.pitch);
        c.ellipsoid.x += f64::from(cos(sine, c.yaw) * pitch_cos);
        c.ellipsoid.y += f64::from(sin(sine, c.pitch));
        c.ellipsoid.z += f64::from(sin(sine, c.yaw) * pitch_cos);
        c.pitch *= 0.7_f32;
        c.pitch += pitch_turn * 0.05_f32;
        c.yaw += yaw_turn * 0.05_f32;
        pitch_turn *= 0.8_f32;
        yaw_turn *= 0.5_f32;
        pitch_turn += (random.next_float() - random.next_float()) * random.next_float() * 2.0_f32;
        yaw_turn += (random.next_float() - random.next_float()) * random.next_float() * 4.0_f32;
        if random.next_int_bound(4) != 0 {
            if !can_reach(c.ellipsoid, c.thickness, c.distance, step) { return Ok(n); }
            let shape = Shape::Canyon { min_gen_y: c.min_gen_y, width_by_height: &widths };
            n += plan(c.ellipsoid, shape, &mut out[n * 4..])?;
        }
    }
    Ok(n)
}

/// Plan vanilla `CanyonWorldCarver.doCarve`, after its tunnel seed is drawn.
/// The horizontal provider is `0 = ConstantFloat(min)` or `1 = UniformFloat`
/// with `min < max`; other providers must take the Java path. As for caves,
/// ordered inclusive spans can repeat; on error the entire prefix is ignored.
///
/// # Safety
/// `sine` contains the exact 65,536 Java Mth sine values. `out` has `out_len`
/// writable `i32` elements and does not overlap `sine`.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn wg_canyon_tunnel_v1(
    seed: i64, chunk_min_x: i32, chunk_min_z: i32, chunk_middle_x: i32, chunk_middle_z: i32,
    output_min_y: i32, output_max_y: i32, x: f64, y: f64, z: f64,
    thickness: f32, yaw: f32, pitch: f32, start_step: i32, distance: i32, y_scale: f64,
    min_gen_y: i32, gen_depth: i32, width_smoothness: i32, horizontal_provider: i32,
    horizontal_min: f32, horizontal_max: f32, vertical_default: f32, vertical_center: f32,
    sine: *const f32, sine_len: i32, out: *mut i32, out_len: i32,
) -> i32 {
    if sine.is_null() || sine_len != SIN_ENTRIES as i32 || out.is_null() || out_len < 0
        || out_len as usize > MAX_OUTPUT || out_len % 4 != 0 {
        return ERR_BAD_INPUT;
    }
    if !(1..=1024).contains(&distance) || !(0..=distance).contains(&start_step)
        || gen_depth <= 0 || gen_depth as usize > MAX_HEIGHT || width_smoothness <= 0
        || ![x, y, z, y_scale].iter().all(|v| v.is_finite()) || y_scale <= 0.0
        || ![thickness, yaw, pitch, vertical_default, vertical_center].iter().all(|v| v.is_finite())
        || thickness < 0.0 || !horizontal_min.is_finite() || horizontal_min <= 0.0 {
        return ERR_UNSUPPORTED;
    }
    let horizontal = match horizontal_provider {
        0 => HorizontalFactor::Constant(horizontal_min),
        1 if horizontal_max.is_finite() && horizontal_max > horizontal_min => HorizontalFactor::Uniform {
            min: horizontal_min, max: horizontal_max,
        },
        _ => return ERR_UNSUPPORTED,
    };
    let ellipsoid = Ellipsoid { chunk_min_x, chunk_min_z, chunk_middle_x, chunk_middle_z,
        output_min_y, output_max_y, x, y, z, horizontal_radius: 0.0, vertical_radius: 0.0 };
    let c = Canyon { ellipsoid, seed, thickness, yaw, pitch, start_step, distance, y_scale,
        min_gen_y, gen_depth: gen_depth as usize, width_smoothness, horizontal, vertical_default, vertical_center };
    let sine = unsafe { &*sine.cast::<[f32; SIN_ENTRIES]>() };
    let out = unsafe { std::slice::from_raw_parts_mut(out, out_len as usize) };
    plan_canyon(c, sine, out).map_or_else(|err| err, |n| n as i32)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn legacy_rng_matches_known_java_signed_long_and_float_sequence() {
        assert_eq!(Legacy::new(0).next_long(), -4_962_768_465_676_381_896);
        let mut random = Legacy::new(0);
        assert_eq!(random.next_float(), 0.730_967_76);
        assert_eq!(random.next_int_bound(4), 3);
        assert_eq!(random.next_int_bound(10), 9);
    }

    #[test]
    fn constant_canyon_factor_does_not_consume_a_uniform_draw() {
        let mut a = Legacy::new(-17);
        let mut b = Legacy::new(-17);
        assert_eq!(HorizontalFactor::Constant(0.75).sample(&mut a), 0.75);
        assert_eq!(a.next_float().to_bits(), b.next_float().to_bits());
        let sampled = HorizontalFactor::Uniform { min: 0.75, max: 1.75 }.sample(&mut a);
        assert_eq!(sampled.to_bits(), (b.next_float() + 0.75).to_bits());
        assert_eq!(a.next_long(), b.next_long());
    }

    #[test]
    fn cave_tunnel_retains_order_and_rejects_small_output() {
        let sine: Box<[f32; SIN_ENTRIES]> = (0..SIN_ENTRIES)
            .map(|i| (i as f64 / SIN_SCALE).sin() as f32).collect::<Vec<_>>().into_boxed_slice().try_into().unwrap();
        let e = Ellipsoid { chunk_min_x: -16, chunk_min_z: 0, chunk_middle_x: -8, chunk_middle_z: 8,
            output_min_y: -64, output_max_y: 319, x: -9.0, y: 7.0, z: 6.0,
            horizontal_radius: 0.0, vertical_radius: 0.0 };
        let t = Tunnel { ellipsoid: e, seed: -435, horizontal_multiplier: 1.2, vertical_multiplier: 1.1,
            thickness: 2.4, yaw: 0.6, pitch: 0.04, start_step: 0, distance: 93, y_scale: 0.75, floor: -0.75 };
        let mut out = vec![0; 65_536];
        let mut n = 0;
        append_tunnel(t, &sine, &mut out, &mut n).unwrap();
        assert!(n > 0);
        let mut again = vec![0; out.len()];
        let mut n_again = 0;
        append_tunnel(t, &sine, &mut again, &mut n_again).unwrap();
        assert_eq!(out[..n * 4], again[..n_again * 4]);
        assert_eq!(append_tunnel(t, &sine, &mut [], &mut 0), Err(crate::surface::ERR_OVERFLOW));
    }
}
