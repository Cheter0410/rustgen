//! Large-feature seed used by the stock carver neighbour loop.
const MULTIPLIER: u64 = 25_214_903_917;
const MASK: u64 = (1 << 48) - 1;

fn initial(seed: i64) -> u64 {
    ((seed as u64) ^ MULTIPLIER) & MASK
}

fn next32(state: &mut u64) -> i32 {
    *state = state.wrapping_mul(MULTIPLIER).wrapping_add(11) & MASK;
    (*state >> 16) as i32
}

fn next_long(state: &mut u64) -> i64 {
    // Java BitRandomSource widens *both* signed i32 values. An unsigned
    // concatenation differs by 2^32 whenever the lower result is negative.
    ((next32(state) as i64) << 32).wrapping_add(next32(state) as i64)
}

fn seed_factors(world: i64) -> [i64; 2] {
    let mut draws = initial(world);
    [next_long(&mut draws), next_long(&mut draws)]
}

/// Returns the mixed seed which Java then installs in its own WorldgenRandom.
/// No callbacks or state changes occur until Java has committed to the result.
#[unsafe(no_mangle)]
pub extern "C" fn wg_carver_source_seed_v1(world: i64, x: i32, z: i32) -> i64 {
    let [first, second] = seed_factors(world);
    first.wrapping_mul(x as i64) ^ second.wrapping_mul(z as i64) ^ world
}

/// The two legacy draws depend only on the supplied seed, not the source position.
/// # Safety
/// `out` must point to two writable, aligned i64s when it is non-null.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn wg_carver_seed_factors_v1(world: i64, out: *mut i64) -> i32 {
    if out.is_null() {
        return -1;
    }
    let [first, second] = seed_factors(world);
    unsafe {
        out.write(first);
        out.add(1).write(second);
    }
    0
}

/// Decide the original Cave/Canyon start, and carry the exact post-draw
/// 48-bit state so the Java owner can validate before advancing its RNG.
/// A nonnegative result stores the decision in bit 48.
#[unsafe(no_mangle)]
pub extern "C" fn wg_carver_start_v1(before: i64, probability: f32) -> i64 {
    let mut state = before as u64;
    if state > MASK {
        return -1;
    }
    next32(&mut state);
    let draw = ((state >> 24) as u32) as f32 / 16_777_216.0_f32;
    (state | (u64::from(draw <= probability) << 48)) as i64
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn start_is_inclusive_and_preserves_zero_nan_and_the_raw_state() {
        const INVERSE: u64 = 246_154_705_703_781;
        for (upper, accept) in [
            (0_u64, [false, true, true, true]),
            (1, [false, true, true, false]),
            (0xFF_FFFF, [false, true, true, false]),
        ] {
            let after = upper << 24;
            let before = after.wrapping_sub(11).wrapping_mul(INVERSE) & MASK;
            let exact = upper as f32 / 16_777_216.0;
            for (probability, want) in [exact.next_down(), exact, exact.next_up(), -0.0]
                .into_iter()
                .zip(accept)
            {
                assert_eq!(
                    wg_carver_start_v1(before as i64, probability),
                    (after | (u64::from(want) << 48)) as i64
                );
            }
            assert_eq!(wg_carver_start_v1(before as i64, f32::NAN), after as i64);
        }
        assert_eq!(wg_carver_start_v1(-1, 1.0), -1);
    }

    #[test]
    fn factor_pair_reconstructs_scalar_seed_including_signed_coordinate_overflow() {
        for world in [
            i64::MIN,
            -51,
            -1,
            0,
            4_096,
            (1_i64 << 48) - 1,
            1_i64 << 48,
            i64::MAX,
        ] {
            let mut factors = [0_i64; 2];
            assert_eq!(
                unsafe { wg_carver_seed_factors_v1(world, factors.as_mut_ptr()) },
                0
            );
            for (x, z) in [(0, 0), (1, -1), (i32::MIN, i32::MAX), (i32::MAX, i32::MIN)] {
                let from_factors = factors[0].wrapping_mul(i64::from(x))
                    ^ factors[1].wrapping_mul(i64::from(z))
                    ^ world;
                assert_eq!(from_factors, wg_carver_source_seed_v1(world, x, z));
            }
        }
        assert_eq!(
            unsafe { wg_carver_seed_factors_v1(0, std::ptr::null_mut()) },
            -1
        );
    }

    #[test]
    fn large_feature_seed_java_boundaries() {
        // java.util.Random is the independent legacy generator; see the live
        // neighbour oracle for Minecraft's WorldgenRandom and its draw count.
        for (seed, x, z, mixed) in [
            (0, 0, 0, 0),
            (0, 1, 0, -4962768465676381896),
            (0, 0, 1, 4437113781045784766),
            (0, -1, 0, 4962768465676381896),
            (0, 1, 1, -8740502649270427258),
        ] {
            assert_eq!(wg_carver_source_seed_v1(seed, x, z), mixed);
        }
    }
}
