//! Selection (not placement) for the four 26.3 feature-selector records.
//! The selected Java child is invoked separately, exactly once. All RNG
//! requests use the original source and distribution, including boolean draws.
const ITEM: i32 = 0;
const FLOAT: i32 = 1;
const INT: i32 = 2;
const BOOLEAN: i32 = 3;
const MAX_ITEMS: i32 = 4096;

fn choose(mode: i32, count: i32, mut io: impl FnMut(i32, i32) -> Option<u32>) -> Option<i32> {
    if !(0..=MAX_ITEMS).contains(&count) {
        return None;
    }
    match mode {
        0 => {
            for i in 0..count {
                let roll = f32::from_bits(io(FLOAT, 0)?);
                let chance = f32::from_bits(io(ITEM, i)?);
                if roll < chance {
                    return Some(i); // false from the chosen child must not try the default
                }
            }
            Some(count) // unselected: use the explicit default child
        }
        1 => {
            let mut cutoffs = [0i32; 4096];
            let mut total = 0i32;
            for (i, cutoff) in cutoffs[..count as usize].iter_mut().enumerate() {
                total = total.checked_add(i32::try_from(io(ITEM, i as i32)?).ok()?)?;
                *cutoff = total;
            }
            if total == 0 {
                return Some(count); // no RNG call and no child
            }
            let roll = i32::try_from(io(INT, total)?).ok()?;
            (0..total).contains(&roll).then(|| cutoffs[..count as usize].partition_point(|&n| n <= roll) as i32)
        }
        2 if count != 0 => {
            let pick = i32::try_from(io(INT, count)?).ok()?;
            (0..count).contains(&pick).then_some(pick)
        }
        3 if count == 2 => match io(BOOLEAN, 0)? {
            0 => Some(1),
            1 => Some(0),
            _ => None,
        },
        _ => None,
    }
}

type SelectIo = extern "C" fn(op: i32, argument: i32) -> i64;

/// 0..count selects that child; count means no selection; -1 signals a terminal error.
#[unsafe(no_mangle)]
pub extern "C" fn wg_feature_select_v1(mode: i32, count: i32, io: Option<SelectIo>) -> i32 {
    let Some(io) = io else { return -1 };
    choose(mode, count, |op, arg| u32::try_from(io(op, arg)).ok()).unwrap_or(-1)
}

/// Same result as v1, with one immutable buffer of raw float chance bits or
/// unsigned integer weights. There are no metadata callbacks in this ABI;
/// draws use the original source and are made only as the selection needs them.
///
/// Safety: for sequential/weighted modes with positive count, `items` must
/// point at `count` aligned, readable, native-endian u32 values until return.
/// It is ignored for uniform/boolean modes and empty lists.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn wg_feature_select_v2(mode: i32, count: i32, items: *const u32, io: Option<SelectIo>) -> i32 {
    let Some(io) = io else { return -1 };
    if !(0..=MAX_ITEMS).contains(&count) || !(0..=3).contains(&mode) {
        return -1;
    }
    let packed = if mode < 2 && count > 0 {
        if items.is_null() || !items.is_aligned() { return -1; }
        unsafe { std::slice::from_raw_parts(items, count as usize) }
    } else {
        &[]
    };
    choose(mode, count, |op, arg| {
        if op == ITEM { packed.get(arg as usize).copied() }
        else { u32::try_from(io(op, arg)).ok() }
    }).unwrap_or(-1)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn sequential_draws_are_strict_short_circuit_and_not_weighted() {
        let mut calls = Vec::new();
        let pick = choose(0, 4, |op, i| {
            calls.push((op, i));
            Some(match op {
                FLOAT => 0.5f32.to_bits(),
                ITEM => [0.5f32, f32::NAN, 0.75][i as usize].to_bits(),
                _ => unreachable!(),
            })
        });
        assert_eq!(pick, Some(2));
        assert_eq!(calls, [(FLOAT, 0), (ITEM, 0), (FLOAT, 0), (ITEM, 1), (FLOAT, 0), (ITEM, 2)]);
    }

    #[test]
    fn weighted_uses_one_original_bound_and_skips_zero_or_empty_buckets() {
        for roll in 0..104 {
            let mut calls = 0;
            assert_eq!(choose(1, 4, |op, i| Some(match op {
                ITEM => [0, 3, 0, 101][i as usize],
                INT => { assert_eq!(i, 104); calls += 1; roll }
                _ => unreachable!(),
            })), Some(if roll < 3 { 1 } else { 3 }));
            assert_eq!(calls, 1);
        }
        assert_eq!(choose(1, 2, |op, _| { assert_eq!(op, ITEM); Some(0) }), Some(2));
        assert_eq!(choose(1, 0, |_, _| panic!("empty list drew")), Some(0));
    }

    #[test]
    fn uniform_and_boolean_keep_different_rng_operations() {
        assert_eq!(choose(2, 3, |op, i| { assert_eq!((op, i), (INT, 3)); Some(2) }), Some(2));
        assert_eq!(choose(3, 2, |op, i| { assert_eq!((op, i), (BOOLEAN, 0)); Some(1) }), Some(0));
        assert_eq!(choose(2, 0, |_, _| panic!("invalid empty list drew")), None);
    }

    #[test]
    fn packed_path_never_uses_a_metadata_callback() {
        extern "C" fn draw_only(op: i32, arg: i32) -> i64 {
            match (op, arg) {
                (FLOAT, 0) => 0.5f32.to_bits() as i64,
                (INT, 13) => 3,
                (BOOLEAN, 0) => 1,
                _ => -1,
            }
        }
        let chances = [0.5f32.to_bits(), f32::NAN.to_bits(), 0.75f32.to_bits()];
        let weights = [0, 3, 10];
        unsafe {
            assert_eq!(wg_feature_select_v2(0, 3, chances.as_ptr(), Some(draw_only)), 2);
            assert_eq!(wg_feature_select_v2(1, 3, weights.as_ptr(), Some(draw_only)), 2);
            assert_eq!(wg_feature_select_v2(3, 2, std::ptr::null(), Some(draw_only)), 0);
            assert_eq!(wg_feature_select_v2(1, 0, std::ptr::null(), Some(draw_only)), 0);
            assert_eq!(wg_feature_select_v2(0, 1, std::ptr::null(), Some(draw_only)), -1);
            assert_eq!(wg_feature_select_v2(0, MAX_ITEMS + 1, chances.as_ptr(), Some(draw_only)), -1);
        }
    }
}
