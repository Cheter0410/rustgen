//! Minecraft 26.3 biome temperature on a JVM cache miss. The caller owns
//! the original Biome cache, snow/ice cutoffs, and cache-hit behavior.
use crate::random::SurfaceRandom;
use std::sync::OnceLock;

struct Simplex2([u8; 256]);

impl Simplex2 {
    fn seeded(random: &mut SurfaceRandom) -> Self {
        // GradientNoise consumes three offsets even for zero-offset SimplexNoise.
        for _ in 0..3 {
            random.next_double();
        }
        let mut p = std::array::from_fn(|i| i as u8);
        for i in 0..256 {
            p.swap(i, i + random.next_int_bound(256 - i as i32) as usize);
        }
        Self(p)
    }

    fn perm(&self, i: i32) -> i32 {
        self.0[(i & 255) as usize] as i32
    }

    fn corner(&self, i: i32, j: i32, x: f64, y: f64) -> f64 {
        const GRADIENTS: [(f64, f64, f64); 12] = [
            (1.0, 1.0, 0.0),
            (-1.0, 1.0, 0.0),
            (1.0, -1.0, 0.0),
            (-1.0, -1.0, 0.0),
            (1.0, 0.0, 1.0),
            (-1.0, 0.0, 1.0),
            (1.0, 0.0, -1.0),
            (-1.0, 0.0, -1.0),
            (0.0, 1.0, 1.0),
            (0.0, -1.0, 1.0),
            (0.0, 1.0, -1.0),
            (0.0, -1.0, -1.0),
        ];
        let t = 0.5 - x * x - y * y;
        if t < 0.0 {
            return 0.0;
        }
        let t2 = t * t;
        let (gx, gy, gz) = GRADIENTS[(self.perm(i + self.perm(j)) % 12) as usize];
        t2 * t2 * (gx * x + gy * y + gz * 0.0)
    }

    fn at(&self, x: f64, y: f64) -> f32 {
        // Exact results of the original 0.5 * (sqrt(3) - 1) and (3 - sqrt(3)) / 6.
        const F2: f64 = 0.3660254037844386;
        const G2: f64 = 0.21132486540518713;
        let skew = (x + y) * F2;
        let i = (x + skew).floor() as i32;
        let j = (y + skew).floor() as i32;
        let unskew = i.wrapping_add(j) as f64 * G2;
        let x0 = x - (i as f64 - unskew);
        let y0 = y - (j as f64 - unskew);
        let (di, dj) = if x0 > y0 { (1, 0) } else { (0, 1) };
        let (i, j) = (i & 255, j & 255);
        let a = self.corner(i, j, x0, y0);
        let b = self.corner(i + di, j + dj, x0 - di as f64 + G2, y0 - dj as f64 + G2);
        let c = self.corner(i + 1, j + 1, x0 - 1.0 + 2.0 * G2, y0 - 1.0 + 2.0 * G2);
        (70.0 * (a + b + c)) as f32
    }
}

struct TemperatureNoises {
    altitude: Simplex2,
    info: Simplex2,
    frozen: [Simplex2; 3],
}

static NOISES: OnceLock<TemperatureNoises> = OnceLock::new();

fn legacy(seed: u64) -> SurfaceRandom {
    SurfaceRandom::Legacy((seed ^ 25214903917) & ((1 << 48) - 1))
}

impl TemperatureNoises {
    fn stock() -> &'static Self {
        NOISES.get_or_init(|| {
            let mut frozen_rng = legacy(3456);
            Self {
                altitude: Simplex2::seeded(&mut legacy(1234)),
                info: Simplex2::seeded(&mut legacy(2345)),
                frozen: std::array::from_fn(|_| Simplex2::seeded(&mut frozen_rng)),
            }
        })
    }

    fn frozen_at(&self, x: f64, z: f64) -> f32 {
        let mut value = 0.0_f32;
        for (i, (frequency, amplitude)) in
            [(1.0, 0.14285715_f32), (0.5, 0.2857143), (0.25, 0.5714286)]
                .into_iter()
                .enumerate()
        {
            value += amplitude * self.frozen[i].at(x * frequency, z * frequency);
        }
        value
    }
}

/// 26.3 `Biome.getHeightAdjustedTemperature` at the original int position.
/// Modifier codes 0/1 mean NONE/FROZEN; unsupported values use Java.
#[unsafe(no_mangle)]
pub extern "C" fn wg_biome_temperature_v1(
    base: f32,
    modifier: i32,
    x: i32,
    y: i32,
    z: i32,
    sea: i32,
) -> f32 {
    if !base.is_finite() || !matches!(modifier, 0 | 1) {
        return f32::NAN;
    }
    let altitude_start = sea.wrapping_add(17);
    if modifier == 0 && y <= altitude_start {
        return base;
    }
    let noises = TemperatureNoises::stock();
    let mut value = base;
    if modifier == 1 {
        let (x, z) = (x as f64, z as f64);
        let a = (noises.frozen_at(x * 0.05, z * 0.05) * 7.0_f32) as f64;
        let b = noises.info.at(x * 0.2, z * 0.2) as f64;
        if a + b < 0.3 && (noises.info.at(x * 0.09, z * 0.09) as f64) < 0.8 {
            value = 0.2;
        }
    }
    if y > altitude_start {
        // Unlike the modifier, altitude converts int coordinates to float *before* division.
        let nx = (x as f32 / 8.0_f32) as f64;
        let nz = (z as f32 / 8.0_f32) as f64;
        let elevation = noises.altitude.at(nx, nz) * 8.0_f32;
        value -= (elevation + y as f32 - altitude_start as f32) * 0.05_f32 / 40.0_f32;
    }
    value
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn untouched_altitudes_and_unknown_climates_have_exact_fallback() {
        assert_eq!(
            wg_biome_temperature_v1(-0.0, 0, -2048, 80, 2048, 63).to_bits(),
            (-0.0f32).to_bits()
        );
        assert_eq!(
            wg_biome_temperature_v1(0.15, 0, 0, 88, 0, 71).to_bits(),
            0.15f32.to_bits()
        );
        assert_eq!(wg_biome_temperature_v1(-0.5, 1, 0, 63, 0, 63), 0.2);
        assert!(wg_biome_temperature_v1(0.15, 2, 0, 81, 0, 63).is_nan());
        assert!(wg_biome_temperature_v1(f32::NAN, 1, 0, 81, 0, 63).is_nan());
    }
}
