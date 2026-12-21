//! Optional fast paths for MaterialSystem.getBand and erodedBadlandsExtension.
//! Keep costs lazy: no pillar samples outside eroded badlands, no roof on misses.

use crate::noise::Stack;

#[derive(Default)]
pub(super) struct Stacks<'a> {
    clay: Option<&'a Stack>,
    // Require all three or use the original Java operation, never a partial answer.
    pillars: Option<(&'a Stack, &'a Stack, &'a Stack)>,
}

impl<'a> Stacks<'a> {
    /// # Safety
    /// Non-null entries must identify live Stack handles for this surface pass.
    pub(super) unsafe fn from_table(entries: &'a [*const Stack]) -> Self {
        let &[clay, surface, pillar, roof] = entries else { return Self::default() };
        let clay = unsafe { clay.as_ref() };
        let pillars = match unsafe { (surface.as_ref(), pillar.as_ref(), roof.as_ref()) } {
            (Some(s), Some(p), Some(r)) => Some((s, p, r)),
            _ => None,
        };
        Self { clay, pillars }
    }

    pub(super) fn band(&self, x: i32, z: i32) -> Option<f64> {
        let noise = self.clay?.get(x as f64, 0.0, z as f64);
        Some(band_offset(noise) as f64)
    }

    pub(super) fn start(&self, x: i32, z: i32) -> Option<f64> {
        let (surface, pillar, roof) = self.pillars?;
        let (x, z) = (x as f64, z as f64);
        pillar_start(surface.get(x, 0.0, z), pillar.get(x * 0.2, 0.0, z * 0.2), || {
            roof.get(x * 0.75, 0.0, z * 0.75)
        })
    }
}

/// Java Math.round(float) rounds ties towards +infinity, not away from zero.
/// Adding 0.5 in f32 would incorrectly round the predecessor of 0.5 upwards.
fn band_offset(noise: f32) -> i32 {
    ((noise * 4.0_f32) as f64 + 0.5).floor() as i32
}

/// Java returns Double.NaN as the no-pillar sentinel. A non-finite *input*,
/// on the other hand, falls back to Java rather than using Rust's NaN-ignoring min.
fn pillar_start(surface: f32, pillar: f32, roof: impl FnOnce() -> f32) -> Option<f64> {
    let a = (surface as f64 * 8.25).abs();
    let b = (pillar * 15.0_f32) as f64;
    if !a.is_finite() || !b.is_finite() {
        return None;
    }
    let buffer = a.min(b);
    if buffer <= 0.0 {
        return Some(f64::NAN);
    }
    let roof = roof();
    if !roof.is_finite() {
        return None;
    }
    let floor = (roof as f64 * 1.5).abs();
    let top = 64.0 + (buffer * buffer * 2.5).min((floor * 50.0).ceil() + 24.0);
    Some((top.floor() as i32) as f64)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::ptr::null;

    #[test]
    fn band_rounds_float_ties_like_java() {
        let below = f32::from_bits(0.125_f32.to_bits() - 1);
        let above = f32::from_bits(0.125_f32.to_bits() + 1);
        for (noise, expected) in [(below, 0), (0.125, 1), (above, 1), (-below, 0),
                                  (-0.125, 0), (-above, -1), (-0.375, -1), (0.375, 2),
                                  (f32::NAN, 0), (f32::INFINITY, i32::MAX),
                                  (f32::NEG_INFINITY, i32::MIN)] {
            assert_eq!(band_offset(noise), expected, "{noise}");
        }
    }

    #[test]
    fn pillar_sentinel_is_lazy_and_floor_is_after_the_cap() {
        for (a, b) in [(0.0, 1.0), (1.0, -0.0), (-0.75, -1.0)] {
            let value = pillar_start(a, b, || panic!("roof read on a miss")).unwrap();
            assert_eq!(value.to_bits(), f64::NAN.to_bits());
        }
        assert_eq!(pillar_start(1.0, 1.0, || 0.0), Some(88.0));
        assert_eq!(pillar_start(1.0, 1.0, || 0.5), Some(126.0));
        assert_eq!(pillar_start(-0.25, 1.0, || -0.5), Some(74.0));
        assert_eq!(pillar_start(f32::NAN, 1.0, || 0.5), None);
        assert_eq!(pillar_start(1.0, f32::INFINITY, || 0.5), None);
        assert_eq!(pillar_start(1.0, 1.0, || f32::NAN), None);
    }

    #[test]
    fn incomplete_tables_fall_back_per_operation() {
        let stack = Stack { layers: vec![] };
        let ptr = &stack as *const Stack;
        let short = [ptr; 3];
        let stacks = unsafe { Stacks::from_table(&short) };
        assert_eq!(stacks.band(0, 0), None);
        assert_eq!(stacks.start(0, 0), None);
        for mask in 0..16 {
            let slots: [_; 4] = std::array::from_fn(|i| if mask & (1 << i) != 0 { ptr } else { null() });
            let stacks = unsafe { Stacks::from_table(&slots) };
            assert_eq!(stacks.band(-10, 1), (mask & 1 != 0).then_some(0.0));
            assert_eq!(stacks.start(-10, 1).map(f64::to_bits), (mask & 14 == 14).then_some(f64::NAN.to_bits()));
        }
    }

    #[test]
    fn tables_preserve_stack_order_and_coordinate_scales() {
        let perms: [u8; 256] = std::array::from_fn(|i| (i as u8).wrapping_mul(173).wrapping_add(37));
        let stack = |frequency| {
            let d = [0.125, 0.375, 0.625, frequency, 0.0];
            unsafe { crate::noise::new_stack(1, perms.as_ptr(), d.as_ptr(), &1.0, &0) }
        };
        let (clay, surface, pillar, roof) = (stack(0.75), stack(0.13), stack(0.2), stack(0.019));
        let slots: [*const Stack; 4] = [&clay, &surface, &pillar, &roof];
        let stacks = unsafe { Stacks::from_table(&slots) };
        let mut hits = 0;
        for x in [-29_999_984, -257, -31, -1, 0, 257, 29_999_983] {
            for z in -32..32 {
                let (u, v) = (x as f64, z as f64);
                let band = band_offset(clay.get(u, 0.0, v));
                let start = pillar_start(surface.get(u, 0.0, v), pillar.get(u * 0.2, 0.0, v * 0.2), || {
                    roof.get(u * 0.75, 0.0, v * 0.75)
                }).unwrap();
                hits += usize::from(!start.is_nan());
                assert_eq!(stacks.band(x, z), Some(band as f64));
                assert_eq!(stacks.start(x, z).unwrap().to_bits(), start.to_bits(), "at {x}, {z}");
            }
        }
        assert!(hits > 0 && hits < 7 * 64);
    }

    #[test]
    #[ignore = "independent arithmetic oracle; requires a JDK with Java source-file mode"]
    fn java_oracle() {
        let out = std::process::Command::new("java")
            .arg(concat!(env!("CARGO_MANIFEST_DIR"), "/tests/BadlandsOracle.java"))
            .output().expect("launch Java arithmetic oracle");
        assert!(out.status.success(), "{}", String::from_utf8_lossy(&out.stderr));
        assert_eq!(out.stdout.len() % 24, 0);
        let rows = out.stdout.chunks_exact(24);
        assert_eq!(rows.len(), 16 * 16 * 16 + 32_768);
        eprintln!("checking {} Java badlands vectors", rows.len());
        for row in rows {
            let surface = f32::from_be_bytes(row[0..4].try_into().unwrap());
            let pillar = f32::from_be_bytes(row[4..8].try_into().unwrap());
            let roof = f32::from_be_bytes(row[8..12].try_into().unwrap());
            let band = i32::from_be_bytes(row[12..16].try_into().unwrap());
            let start = f64::from_be_bytes(row[16..24].try_into().unwrap());
            assert_eq!(band_offset(surface), band, "surface={surface}");
            let actual = pillar_start(surface, pillar, || roof).unwrap();
            assert_eq!(actual.to_bits(), start.to_bits(), "surface={surface}, pillar={pillar}, roof={roof}");
        }
    }
}
