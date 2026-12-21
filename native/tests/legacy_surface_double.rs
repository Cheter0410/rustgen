use rustgen::{noise, random::PositionalFactory};

// Captured from the pinned 26.3 server JAR by LegacySurfaceDoubleMinecraft.java.
// The ICE cases draw nextInt(4) and nextInt(10) before the tested double.
const CASES: &str = include_str!("fixtures/legacy_surface_double.txt");

#[test]
fn legacy_surface_doubles_match_mojang_bits_and_successor() {
    for case in CASES.lines() {
        let v: Vec<_> = case.split_ascii_whitespace().collect();
        let name = v[0];
        let factory = PositionalFactory {
            seed_lo: v[1].parse().unwrap(),
            seed_hi: 0,
        };
        let mut rng = factory.surface(v[2].parse().unwrap(), 0, v[3].parse().unwrap(), true);
        if name.starts_with("ice-") {
            assert_eq!(rng.next_int_bound(4), v[4].parse().unwrap(), "{name}");
            assert_eq!(rng.next_int_bound(10), v[5].parse().unwrap(), "{name}");
        }
        let expected = u64::from_str_radix(v[6], 16).unwrap();
        let sampled = rng.next_double();
        assert_eq!(sampled.to_bits(), expected, "{name}");
        assert_eq!(
            rng.next_float().to_bits(),
            u32::from_str_radix(v[7], 16).unwrap(),
            "{name}: next draw"
        );
        match name {
            "ice-air-above" => assert!(sampled > 0.01 && f64::from(sampled as f32) <= 0.01),
            "ice-air-below" => assert!(sampled < 0.01),
            "ice-water-above" => assert!(sampled > 0.15),
            "ice-water-below" => assert!(sampled < 0.15 && f64::from(sampled as f32) > 0.15),
            "near-one" => assert!(sampled < 1.0 && sampled as f32 == 1.0),
            _ => {}
        }
    }
}

unsafe extern "C" {
    fn wg_surface_depth(
        stack: *const std::ffi::c_void,
        x: i32,
        z: i32,
        lo: i64,
        hi: i64,
        legacy: i32,
        out: *mut [i32; 256],
    );
}

#[test]
fn legacy_surface_depth_uses_the_full_draw_before_truncating() {
    let perms: [u8; 256] = std::array::from_fn(|i| i as u8);
    let params = [0.5, 0., 0., 1., 0.];
    // Ordinary Perlin with an identity permutation: at (0,0,0) both X
    // endpoints give 0.5. Scaling it by 0.625 makes the depth threshold 0.5625.
    let stack = unsafe { noise::new_stack(1, perms.as_ptr(), params.as_ptr(), &0.625, &0) };
    assert_eq!(stack.get(0., 0., 0.), 0.3125);

    for (name, expected_depth) in [("depth-below", 3), ("depth-above", 4)] {
        let entry = CASES.lines().find(|line| line.starts_with(name)).unwrap();
        let v: Vec<_> = entry.split_ascii_whitespace().collect();
        let draw = f64::from_bits(u64::from_str_radix(v[6], 16).unwrap());
        // Match the exact operand order in 26.3 MaterialSystem.getSurfaceDepth.
        assert_eq!((0.3125 * 2.75 + 3.0 + draw * 0.25) as i32, expected_depth);
        let mut out = [i32::MIN; 256];
        // SAFETY: the live stack and the disjoint 256-element output have the
        // layout required by the production surface ABI.
        unsafe {
            wg_surface_depth(
                std::ptr::from_ref(&stack).cast(),
                0,
                0,
                v[1].parse().unwrap(),
                0,
                1,
                &mut out,
            )
        };
        assert_eq!(out[0], expected_depth, "{name}");
    }
}
