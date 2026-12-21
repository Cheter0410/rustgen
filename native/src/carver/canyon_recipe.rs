//! Vanilla 26.3 outer canyon recipe. Tunnel geometry stays in the existing
//! kernel; this owns the caller-RNG draws that select a stock canyon.

use super::full_recipe::{FloatChoice, IntChoice};
use super::tunnel::{Legacy, SIN_ENTRIES, wg_canyon_tunnel_v1};
use crate::surface::{ERR_BAD_INPUT, ERR_UNSUPPORTED};

const CONFIG_WORDS: usize = 28;

/// Plan an entire canyon from the unmodified 48-bit caller RNG snapshot.
/// The two-word receipt is written only after successful tunnel planning.
///
/// # Safety
/// Config and sine must contain the given readable lengths. Out and the
/// two-element RNG receipt are writable and disjoint from the other buffers.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn wg_canyon_recipe_v1(
    seed: i64,
    target_x: i32,
    target_z: i32,
    middle_x: i32,
    middle_z: i32,
    min_y: i32,
    max_y: i32,
    source_x: i32,
    source_z: i32,
    range: i32,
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
        || rng_receipt.is_null()
        || seed < 0
        || seed as u64 > Legacy::MASK
        || !(4..=1024).contains(&range)
    {
        return ERR_BAD_INPUT;
    }
    let config = unsafe { std::slice::from_raw_parts(config, CONFIG_WORDS) };
    let Some(height) = IntChoice::height(config[0], config[1], config[2]) else {
        return ERR_UNSUPPORTED;
    };
    let (smoothness, gen_min, gen_depth) = (config[3], config[4], config[5]);
    if smoothness < 1
        || !(1..=4096).contains(&gen_depth)
        || min_y <= gen_min
        || max_y < min_y
        || i64::from(max_y) >= i64::from(gen_min) + i64::from(gen_depth)
    {
        return ERR_UNSUPPORTED;
    }
    let (vertical_default, vertical_center) = (
        f32::from_bits(config[6] as u32),
        f32::from_bits(config[7] as u32),
    );
    let Some(pitch) = FloatChoice::decode(&config[8..12]) else {
        return ERR_UNSUPPORTED;
    };
    let Some(y_scale) = FloatChoice::decode(&config[12..16]) else {
        return ERR_UNSUPPORTED;
    };
    let Some(thickness) = FloatChoice::decode(&config[16..20]) else {
        return ERR_UNSUPPORTED;
    };
    let Some(distance) = FloatChoice::decode(&config[20..24]) else {
        return ERR_UNSUPPORTED;
    };
    let horizontal = match FloatChoice::decode(&config[24..28]) {
        Some(FloatChoice::Constant(v)) => (0, v, v),
        Some(FloatChoice::Uniform(min, max)) => (1, min, max),
        _ => return ERR_UNSUPPORTED,
    };

    // Evaluation order is that of the original outer method, not that of
    // doCarve: it uses a separate RNG with the next long at the end.
    let mut random = Legacy::raw(seed as u64);
    let x = f64::from(source_x.wrapping_add(random.next_int_bound(16)));
    let y = f64::from(height.sample(&mut random));
    let z = f64::from(source_z.wrapping_add(random.next_int_bound(16)));
    let yaw = random.next_float() * std::f32::consts::TAU;
    let pitch = pitch.sample(&mut random);
    let y_scale = f64::from(y_scale.sample(&mut random));
    let thickness = thickness.sample(&mut random);
    let distance = (range as f32 * distance.sample(&mut random)) as i32;
    let tunnel_seed = random.next_long();
    let result = unsafe {
        wg_canyon_tunnel_v1(
            tunnel_seed,
            target_x,
            target_z,
            middle_x,
            middle_z,
            min_y,
            max_y,
            x,
            y,
            z,
            thickness,
            yaw,
            pitch,
            0,
            distance,
            y_scale,
            gen_min,
            gen_depth,
            smoothness,
            horizontal.0,
            horizontal.1,
            horizontal.2,
            vertical_default,
            vertical_center,
            sine,
            sine_len,
            out,
            out_len,
        )
    };
    if result >= 0 {
        let (state, draws) = random.receipt();
        unsafe {
            rng_receipt.copy_from_nonoverlapping([state as i64, i64::from(draws)].as_ptr(), 2)
        };
    }
    result
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn invalid_config_does_not_publish_rng_receipt() {
        let input = [0; CONFIG_WORDS];
        let sine = [0.0; SIN_ENTRIES];
        let mut out = [73; 4];
        let mut receipt = [3, 5];
        let result = unsafe {
            wg_canyon_recipe_v1(
                123,
                0,
                0,
                8,
                8,
                -63,
                318,
                0,
                0,
                112,
                input.as_ptr(),
                input.len() as i32,
                sine.as_ptr(),
                sine.len() as i32,
                out.as_mut_ptr(),
                out.len() as i32,
                receipt.as_mut_ptr(),
            )
        };
        assert_eq!(result, ERR_UNSUPPORTED);
        assert_eq!(out, [73; 4]);
        assert_eq!(receipt, [3, 5]);
    }
}
