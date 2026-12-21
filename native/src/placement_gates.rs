const HEIGHTMAP: i32 = 1;
const RARITY: i32 = 2;

#[unsafe(no_mangle)]
extern "C" fn wg_stock_placement_gate_v1(op: i32, first: i32, min_y: i32, draw: f32) -> i32 {
    let pass = match op {
        HEIGHTMAP => first > min_y,
        // Minecraft converts the signed chance to float before division.
        // Keep this f32, including NaN/zero and ties-to-even conversion.
        RARITY => draw < 1.0_f32 / first as f32,
        _ => return -1,
    };
    pass as i32
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn stock_heightmap_uses_a_strict_comparison_without_overflow() {
        for (height, min, expected) in [
            (-64, -64, 0), (-63, -64, 1), (-65, -64, 0),
            (i32::MAX, i32::MIN, 1), (i32::MIN, i32::MAX, 0),
        ] {
            assert_eq!(wg_stock_placement_gate_v1(HEIGHTMAP, height, min, 0.0), expected);
        }
        assert_eq!(wg_stock_placement_gate_v1(0, 0, 0, 0.0), -1);
    }

    #[test]
    fn stock_rarity_uses_f32_strict_cutoff_and_nan_semantics() {
        let draw = |chance, f| wg_stock_placement_gate_v1(RARITY, chance, 0, f);
        let cutoff = 1.0_f32 / 3.0;
        assert_eq!(draw(3, f32::from_bits(cutoff.to_bits() - 1)), 1);
        assert_eq!(draw(3, cutoff), 0);
        assert_eq!(draw(3, f32::from_bits(cutoff.to_bits() + 1)), 0);
        assert_eq!(draw(0, 1.0), 1);
        assert_eq!(draw(0, f32::INFINITY), 0);
        assert_eq!(draw(0, f32::NAN), 0);
        assert_eq!(draw(-2, 0.0), 0);
        assert_eq!(draw(1, 1.0), 0);
        assert_eq!(draw(i32::MAX, 0.0), 1);
        assert_eq!(draw(i32::MAX, 1.0_f32 / (i32::MAX as f32)), 0);
    }
}
