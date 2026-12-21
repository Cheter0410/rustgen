//! Stock CaveWorldCarver.carve: choose all rooms/tunnels using the supplied
//! legacy RNG snapshot. This computes a plan, not game state or block writes.

use super::recipe::room;
use super::tunnel::{Legacy, SIN_ENTRIES, Tunnel, append_tunnel};
use super::{Ellipsoid, MAX_OUTPUT};
use crate::surface::{ERR_BAD_INPUT, ERR_UNSUPPORTED};

const CONFIG_WORDS: usize = 31;

#[derive(Clone, Copy)]
pub(super) enum FloatChoice {
    Constant(f32),
    Uniform(f32, f32),
    Trapezoid(f32, f32, f32),
}

impl FloatChoice {
    pub(super) fn decode(raw: &[i32]) -> Option<Self> {
        let &[kind, a, b, c] = raw else { return None };
        let (a, b, c) = (
            f32::from_bits(a as u32),
            f32::from_bits(b as u32),
            f32::from_bits(c as u32),
        );
        if ![a, b, c].into_iter().all(f32::is_finite) {
            return None;
        }
        match kind {
            0 => Some(Self::Constant(a)),
            1 if a <= b && (b - a).is_finite() => Some(Self::Uniform(a, b)),
            2 if a <= b && c >= 0.0 && c <= b - a && (b - a).is_finite() => {
                Some(Self::Trapezoid(a, b, c))
            }
            _ => None,
        }
    }

    pub(super) fn sample(self, rng: &mut Legacy) -> f32 {
        match self {
            Self::Constant(value) => value,
            Self::Uniform(a, b) => rng.next_float() * (b - a) + a,
            Self::Trapezoid(min, max, plateau) => {
                let width = max - min;
                let ramp = (width - plateau) / 2.0_f32;
                min + rng.next_float() * (width - ramp) + rng.next_float() * ramp
            }
        }
    }
}

#[derive(Clone, Copy)]
pub(super) struct IntChoice {
    kind: i32,
    min: i32,
    max: i32,
}

impl IntChoice {
    pub(super) fn height(kind: i32, min: i32, max: i32) -> Option<Self> {
        ((0..=1).contains(&kind) && max >= min && i64::from(max) - i64::from(min) <= 4096)
            .then_some(Self { kind, min, max })
    }

    pub(super) fn sample(self, rng: &mut Legacy) -> i32 {
        if self.kind == 0 {
            return self.min;
        }
        let mut pick = rng.next_int_bound(self.max - self.min + 1);
        for _ in 1..self.kind {
            pick = rng.next_int_bound(pick + 1);
        }
        self.min + pick
    }
}

struct Config {
    count: IntChoice,
    height: IntChoice,
    weird: bool,
    thickness: FloatChoice,
    room_vertical: FloatChoice,
    horizontal: FloatChoice,
    vertical: FloatChoice,
    start_vertical: FloatChoice,
    floor: FloatChoice,
}

impl Config {
    fn parse(raw: &[i32]) -> Option<Self> {
        let &[
            ck,
            count_min,
            count_max,
            hk,
            height_min,
            height_max,
            wb,
            ref floats @ ..,
        ] = raw
        else {
            return None;
        };
        if !(0..=3).contains(&ck)
            || !(0..=1).contains(&wb)
            || count_min < 0
            || count_max < count_min
            || count_max > 64
        {
            return None;
        }
        Some(Self {
            count: IntChoice {
                kind: ck,
                min: count_min,
                max: count_max,
            },
            height: IntChoice::height(hk, height_min, height_max)?,
            weird: wb != 0,
            thickness: FloatChoice::decode(floats.get(..4)?)?,
            room_vertical: FloatChoice::decode(floats.get(4..8)?)?,
            horizontal: FloatChoice::decode(floats.get(8..12)?)?,
            vertical: FloatChoice::decode(floats.get(12..16)?)?,
            start_vertical: FloatChoice::decode(floats.get(16..20)?)?,
            floor: FloatChoice::decode(floats.get(20..24)?)?,
        })
    }
}

fn plan(
    base: Ellipsoid,
    source_x: i32,
    source_z: i32,
    distance: i32,
    config: &Config,
    random: &mut Legacy,
    sine: &[f32; SIN_ENTRIES],
    spans: &mut [i32],
) -> Result<usize, i32> {
    let count = config.count.sample(random);
    let mut n = 0;
    for _ in 0..count {
        let x = f64::from(source_x.wrapping_add(random.next_int_bound(16)));
        let y = f64::from(config.height.sample(random));
        let z = f64::from(source_z.wrapping_add(random.next_int_bound(16)));
        let hr = f64::from(config.horizontal.sample(random));
        let vr = f64::from(config.vertical.sample(random));
        let scale = f64::from(config.start_vertical.sample(random));
        let floor = f64::from(config.floor.sample(random));
        let e = Ellipsoid { x, y, z, ..base };
        if hr <= 0.0 || vr <= 0.0 || scale <= 0.0 {
            return Err(ERR_UNSUPPORTED);
        }
        let mut tunnels = 1;
        if random.next_int_bound(4) == 0 {
            let vertical = f64::from(config.room_vertical.sample(random));
            let thickness = 1.0_f32 + random.next_float() * 6.0_f32;
            n += room(e, thickness, vertical, floor, &mut spans[n * 4..])?;
            tunnels += random.next_int_bound(4);
        }
        for _ in 0..tunnels {
            let yaw = random.next_float() * std::f32::consts::TAU;
            let pitch = (random.next_float() - 0.5_f32) / 4.0_f32;
            let mut thickness = config.thickness.sample(random);
            if config.weird && random.next_int_bound(10) == 0 {
                thickness *= random.next_float() * random.next_float() * 3.0_f32 + 1.0_f32;
            }
            if !thickness.is_finite() || thickness < 0.0 {
                return Err(ERR_UNSUPPORTED);
            }
            let tunnel_len = distance - random.next_int_bound(distance / 4);
            let seed = random.next_long();
            append_tunnel(
                Tunnel {
                    ellipsoid: e,
                    seed,
                    horizontal_multiplier: hr,
                    vertical_multiplier: vr,
                    thickness,
                    yaw,
                    pitch,
                    start_step: 0,
                    distance: tunnel_len,
                    y_scale: scale,
                    floor,
                },
                sine,
                spans,
                &mut n,
            )?;
        }
    }
    Ok(n)
}

/// Writes the final 48-bit state and draw count only after every room/tunnel
/// has fit in the private plan. A negative result permits fallback without
/// replaying any draws or applying any spans.
///
/// # Safety
/// Config and sine are disjoint readable arrays with the given lengths.
/// Output and the RNG receipt are disjoint writable arrays of out_len ints and two longs.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn wg_cave_recipe_v1(
    raw_seed: i64,
    target_x: i32,
    target_z: i32,
    middle_x: i32,
    middle_z: i32,
    min_y: i32,
    max_y: i32,
    source_x: i32,
    source_z: i32,
    distance: i32,
    config: *const i32,
    config_len: i32,
    sine: *const f32,
    sine_len: i32,
    out: *mut i32,
    out_len: i32,
    rng_receipt: *mut i64,
) -> i32 {
    if config.is_null()
        || config_len != CONFIG_WORDS as i32
        || sine.is_null()
        || sine_len != SIN_ENTRIES as i32
        || out.is_null()
        || out_len < 0
        || out_len as usize > MAX_OUTPUT
        || out_len % 4 != 0
        || rng_receipt.is_null()
        || !(4..=1024).contains(&distance)
        || raw_seed < 0
        || raw_seed as u64 > Legacy::MASK
        || !(1..=4096).contains(&(i64::from(max_y) - i64::from(min_y) + 1))
    {
        return ERR_BAD_INPUT;
    }
    let Some(cfg) = Config::parse(unsafe { std::slice::from_raw_parts(config, CONFIG_WORDS) })
    else {
        return ERR_UNSUPPORTED;
    };
    let sine = unsafe { &*sine.cast::<[f32; SIN_ENTRIES]>() };
    let spans = unsafe { std::slice::from_raw_parts_mut(out, out_len as usize) };
    let base = Ellipsoid {
        chunk_min_x: target_x,
        chunk_min_z: target_z,
        chunk_middle_x: middle_x,
        chunk_middle_z: middle_z,
        output_min_y: min_y,
        output_max_y: max_y,
        x: 0.0,
        y: 0.0,
        z: 0.0,
        horizontal_radius: 0.0,
        vertical_radius: 0.0,
    };
    let mut random = Legacy::raw(raw_seed as u64);
    match plan(
        base,
        source_x,
        source_z,
        distance,
        &cfg,
        &mut random,
        sine,
        spans,
    ) {
        Ok(n) => {
            let (state, draws) = random.receipt();
            unsafe {
                rng_receipt.copy_from_nonoverlapping([state as i64, i64::from(draws)].as_ptr(), 2)
            };
            n as i32
        }
        Err(err) => err,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn degenerate_uniform_choices_still_consume_java_draws() {
        let mut rng = Legacy::raw(42);
        assert_eq!(
            IntChoice {
                kind: 0,
                min: 7,
                max: 7
            }
            .sample(&mut rng),
            7
        );
        assert_eq!(rng.receipt().1, 0);
        assert_eq!(
            IntChoice {
                kind: 1,
                min: 7,
                max: 7
            }
            .sample(&mut rng),
            7
        );
        assert_eq!(rng.receipt().1, 1);
        assert_eq!(
            IntChoice {
                kind: 3,
                min: 0,
                max: 0
            }
            .sample(&mut rng),
            0
        );
        assert_eq!(rng.receipt().1, 4);
        assert_eq!(FloatChoice::Uniform(2.0, 2.0).sample(&mut rng), 2.0);
        assert_eq!(FloatChoice::Trapezoid(2.0, 2.0, 0.0).sample(&mut rng), 2.0);
        assert_eq!(rng.receipt().1, 7);
    }
}
