//! Geometry only. Leave temperature and its per-thread cache on the JVM and
//! keep all RNG consumption in the original frozen_ocean_extension loop.
use crate::noise::Stack;

pub(super) struct Stacks<'a>(&'a Stack, &'a Stack, &'a Stack);

impl<'a> Stacks<'a> {
    /// # Safety
    /// All non-null handles must stay live for the current surface pass.
    pub(super) unsafe fn from_table(entries: &'a [*const Stack]) -> Option<Self> {
        let &[s, p, r] = entries else { return None };
        unsafe { Some(Self(s.as_ref()?, p.as_ref()?, r.as_ref()?)) }
    }

    pub(super) fn sample(&self, x: i32, z: i32) -> Option<f64> {
        let (x, z) = (x as f64, z as f64);
        top(self.0.get(x, 0.0, z), self.1.get(x * 1.28, 0.0, z * 1.28), || {
            self.2.get(x * 1.17, 0.0, z * 1.17)
        })
    }
}

/// None means unsupported; zero means neither roof nor temperature may be sampled.
fn top(surface: f32, pillar: f32, roof: impl FnOnce() -> f32) -> Option<f64> {
    let a = (surface as f64 * 8.25).abs();
    let b = (pillar * 15.0_f32) as f64;
    if !a.is_finite() || !b.is_finite() { return None; }
    let ice = a.min(b);
    if ice <= 1.8 { return Some(0.0); }
    let roof = (roof() as f64 * 1.5).abs();
    if !roof.is_finite() { return None; }
    Some((ice * ice * 1.2).min((roof * 40.0).ceil() + 14.0))
}

pub(super) fn bounds(top: f64, sea: i32, melts: bool) -> Option<(f64, f64)> {
    let top = if melts { top - 2.0 } else { top };
    if top <= 2.0 { return None; }
    Some((top + sea as f64, sea as f64 - top - 7.0))
}

#[test]
fn iceberg_preserves_thresholds_and_ceiling_order() {
    assert_eq!(top(1.0, 0.12, || panic!("roof before threshold")), Some(0.0));
    assert_eq!(top(0.0, 1.0, || panic!("roof before threshold")), Some(0.0));
    assert_eq!(top(-1.0, 1.0, || -0.5), Some(44.0));
    assert_eq!(top(1.0, 1.0, || 0.0), Some(14.0));
    assert_eq!(top(f32::NAN, 1.0, || 1.0), None);
    assert_eq!(top(1.0, 1.0, || f32::NAN), None);
    assert_eq!(bounds(4.0, 63, true), None);
    assert_eq!(bounds(4.0, 63, false), Some((67.0, 52.0)));
    assert_eq!(bounds(14.0, -5, true), Some((7.0, -24.0)));
}
