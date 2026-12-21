// Minecraft 26.3 FixedPlacement compares x/z chunk coordinates, not the packed
// BlockPos representation (which is narrower than Java's int coordinates).
fn mask(x: i32, z: i32, candidates: &[[i32; 2]]) -> u64 {
    let (cx, cz) = (x >> 4, z >> 4);
    candidates.iter().enumerate().fold(0, |out, (i, &[px, pz])| {
        if cx == px >> 4 && cz == pz >> 4 { out | (1 << i) } else { out }
    })
}

/// A bit for each original candidate, in list order. The high bit is reserved
/// for the invalid-call sentinel. Nonempty input must point to `count` valid
/// aligned pairs, readable for this synchronous call.
#[unsafe(no_mangle)]
unsafe extern "C" fn wg_stock_fixed_placement_mask_v1(
    x: i32, z: i32, candidates: *const [i32; 2], count: i32,
) -> u64 {
    if !(0..=63).contains(&count) || (count != 0 && candidates.is_null()) {
        return u64::MAX;
    }
    if count == 0 { return 0; }
    mask(x, z, unsafe { std::slice::from_raw_parts(candidates, count as usize) })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn fixed_placement_signed_borders_and_full_i32_domain() {
        let pos = [[-16,-1],[-1,-16],[0,-1],[-1,0],[-17,-16],[i32::MAX,i32::MIN]];
        assert_eq!(mask(-1,-1,&pos), 0b000011);
        assert_eq!(mask(-17,-1,&pos), 0b010000);
        assert_eq!(mask(i32::MAX-1,i32::MIN+15,&pos), 0b100000);
        assert_eq!(mask(0,0,&pos), 0);
    }

    #[test]
    fn fixed_placement_keeps_duplicates_and_the_last_valid_bit() {
        let mut pos = [[0,0];63];
        pos[0] = [16,16];
        pos[62] = [16,16];
        assert_eq!(mask(17,31,&pos), 1 | (1 << 62));
        assert_eq!(unsafe { wg_stock_fixed_placement_mask_v1(0,0,std::ptr::null(),0) },0);
        assert_eq!(unsafe { wg_stock_fixed_placement_mask_v1(0,0,pos.as_ptr(),64) },u64::MAX);
    }
}
