//! LegacyRandomSource must retry rejected values, not just take the remainder.
use rustgen::random::PositionalFactory;

// The external seed on the right starts exactly one LCG step later. The first
// 31 bits on the left are i32::MAX, so nextInt(3) must discard that draw.
const REJECT: i64 = 186_643_064_605_892;
const AFTER_REJECT: i64 = 281_449_761_793_645;

#[test]
fn legacy_surface_retries_and_preserves_the_next_draw() {
    // java.util.Random(seed).nextInt(bound), then nextFloat() * 2^24.
    // Seed 0 with bound 2^30+1 rejects *two* consecutive draws.
    for (seed, bound, expected, next) in [
        (REJECT, 3, 2, 9_928_831),
        (AFTER_REJECT, 3, 2, 9_928_831),
        (0, 1_073_741_825, 516_548_029, 10_172_784),
        (8, 1_073_741_825, 32_431_021, 3_352_034),
    ] {
        let mut rng = PositionalFactory {
            seed_lo: seed,
            seed_hi: 0,
        }
        .surface(0, 0, 0, true);
        assert_eq!(rng.next_int_bound(bound), expected, "seed {seed}");
        assert_eq!(rng.next_float(), next as f32 / 16_777_216.0, "seed {seed}");
    }
}

// Exercise the actual exported planner, not a second copy of its RNG.
unsafe extern "C" {
    fn wg_cave_tunnel_v1(
        seed: i64,
        min_x: i32,
        min_z: i32,
        middle_x: i32,
        middle_z: i32,
        min_y: i32,
        max_y: i32,
        x: f64,
        y: f64,
        z: f64,
        horizontal: f64,
        vertical: f64,
        thickness: f32,
        yaw: f32,
        pitch: f32,
        start: i32,
        distance: i32,
        y_scale: f64,
        floor: f64,
        sine: *const f32,
        sine_len: i32,
        out: *mut i32,
        out_len: i32,
    ) -> i32;
}

#[test]
fn legacy_cave_split_retries_before_sampling_the_path() {
    let sine: Vec<_> = (0..65_536)
        .map(|i| (f64::from(i) * std::f64::consts::TAU / 65_536.).sin() as f32)
        .collect();
    let spans = |seed| {
        let mut out = vec![i32::MIN; 65_536];
        // distance / 2 == 3. A thick tunnel actually uses the sampled split.
        // SAFETY: disjoint, live buffers and their actual element counts.
        let n = unsafe {
            wg_cave_tunnel_v1(
                seed,
                -16,
                0,
                -8,
                8,
                -64,
                319,
                -9.,
                7.,
                6.,
                1.2,
                1.1,
                2.4,
                0.6,
                0.04,
                0,
                6,
                0.75,
                -0.75,
                sine.as_ptr(),
                sine.len() as i32,
                out.as_mut_ptr(),
                out.len() as i32,
            )
        };
        assert!(n > 0 && n as usize * 4 < out.len());
        assert_eq!(out[n as usize * 4], i32::MIN);
        out.truncate(n as usize * 4);
        out
    };
    let expected = spans(AFTER_REJECT);
    assert_ne!(spans(0), expected, "negative control: the seed must matter");
    assert_eq!(spans(REJECT), expected);
}
