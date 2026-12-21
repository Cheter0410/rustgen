//! ProgramWriter.java's numeric wire format, deliberately independent of the Rust tags.
use rustgen::program::{Cond, FOLD_ALWAYS, FOLD_LAZY, FOLD_NEVER, Program, Rule};

#[test]
fn material_rules_keep_java_operand_order() {
    let conditions: &[&[i32]] = &[
        &[20, 3, 42, 4, 42],
        &[21, 0, 1, 0, 1],
        &[22, 0, -12, 7],
        &[23, 24, 0, 0],
        &[24, -2, 3, 1],
        &[25],
        &[26],
        &[27, 28],
        &[29],
        &[30, -4, 1, 6, 1],
    ];
    let mut code = vec![3, conditions.len() as i32 + 1];
    for (i, cond) in conditions.iter().enumerate() {
        code.push(4);
        code.extend_from_slice(cond);
        code.extend([1, 100 + i as i32]);
    }
    // Bandlands fallback, followed by BAD1 and ICE1 with one material noise.
    code.extend([2, 0x42414431, 1, 0x49434531, 1]);
    let p = Program::parse(&code, &[-1.25, 0.125]).unwrap();
    assert!(p.badlands && p.iceberg);
    assert_eq!((p.biome_conds, p.biome_id_bound), (1, 43));
    assert_eq!((p.noise_slots, p.random_slots, p.density_slots), (1, 1, 0));
    assert_eq!(&*p.y_breaks, &[-11, 7, 24]);
    assert_eq!(p.below_roots.len(), 4);
    let Rule::Sequence(ids) = &p.rules[p.root as usize] else {
        panic!("missing sequence")
    };
    assert_eq!(ids.len(), conditions.len() + 1);
    assert!(matches!(
        p.rules[ids[conditions.len()] as usize],
        Rule::Bandlands
    ));
    for (i, &id) in ids[..conditions.len()].iter().enumerate() {
        let Rule::Condition(c, then) = p.rules[id as usize] else {
            panic!("rule {i}")
        };
        assert!(matches!(p.rules[then as usize], Rule::Block(state) if state == 100 + i as u32));
        match (i, &p.conds[c as usize]) {
            (
                0,
                Cond::Biome {
                    biomes,
                    fold_index: 0,
                },
            ) => assert_eq!(&**biomes, &[4, 42]),
            (
                1,
                Cond::Noise {
                    slot: 0,
                    is3d: true,
                    min: -1.25,
                    max: 0.125,
                },
            ) => (),
            (
                2,
                Cond::VerticalGradient {
                    random_slot: 0,
                    true_at_and_below: -12,
                    false_at_and_above: 7,
                },
            ) => (),
            (
                3,
                Cond::YAbove {
                    anchor_y: 24,
                    surface_depth_multiplier: 0,
                    add_stone_depth: false,
                },
            ) => (),
            (
                4,
                Cond::Water {
                    offset: -2,
                    surface_depth_multiplier: 3,
                    add_stone_depth: true,
                },
            ) => (),
            (5, Cond::Temperature) | (6, Cond::Steep) | (8, Cond::AbovePreliminarySurface) => (),
            (7, Cond::Not(inner)) => assert!(matches!(p.conds[*inner as usize], Cond::Hole)),
            (
                9,
                Cond::StoneDepth {
                    offset: -4,
                    add_surface_depth: true,
                    secondary_depth_range: 6,
                    ceiling: true,
                },
            ) => (),
            other => panic!("unexpected condition {other:?}"),
        }
    }
}

#[test]
fn biome_folding_and_y_intervals_select_the_correct_ore_pair() {
    // First ore only in biome 7, second unconditional, fallback only at y >= -8.
    let code = [
        3, 3, 4, 20, 1, 7, 5, 11, 12, 13, 0x3e800000, 0, 1, 2, 0, 5, 21, 22, 23, 0x3e000000, 3, 4,
        5, 0, 4, 23, -8, 0, 0, 1, 44,
    ];
    let p = Program::parse(&code, &[]).unwrap();
    assert_ne!(p.id, Program::parse(&code, &[]).unwrap().id);
    assert_eq!((p.density_slots, p.random_slots), (6, 1));
    assert_eq!(&*p.y_breaks, &[-8]);
    for fold in [FOLD_NEVER, FOLD_LAZY] {
        let spec = p.specialize_chunk(&[fold]);
        assert!(spec.ore_pairs.iter().all(Option::is_none));
    }
    let spec = p.specialize_chunk(&[FOLD_ALWAYS]);
    assert_eq!(spec.below_roots.len(), 2);
    assert!(matches!(&spec.rules[spec.root as usize], Rule::Sequence(ids) if ids.len() == 3));
    for (i, expected_block) in [None, Some(44)].into_iter().enumerate() {
        let pair = spec.ore_pairs[i].unwrap();
        assert_eq!(pair.slots, [0, 3]);
        assert_eq!(pair.fallback, expected_block);
        let Rule::Sequence(ids) = &spec.rules[spec.below_roots[i] as usize] else {
            panic!("interval {i}")
        };
        assert_eq!(ids.len(), 2 + i);
        for (j, &id) in ids[..2].iter().enumerate() {
            let Rule::OreVein {
                ore,
                raw_ore,
                filler,
                raw_ore_chance,
                density_slot,
                richness_slot,
                filler_gap_slot,
                random_slot,
            } = spec.rules[id as usize]
            else {
                panic!("ore {j}")
            };
            let first = 11 + 10 * j as u32;
            assert_eq!([ore, raw_ore, filler], [first, first + 1, first + 2]);
            assert_eq!(raw_ore_chance, [0.25, 0.125][j]);
            let slot = 3 * j as u32;
            assert_eq!(
                [density_slot, richness_slot, filler_gap_slot, random_slot],
                [slot, slot + 1, slot + 2, 0]
            );
        }
    }
}
