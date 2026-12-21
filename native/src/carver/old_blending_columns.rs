//! Original BlendingData.calculateData perimeter: immutable direction bits only.
const WORDS: usize = 3;
const CAP: usize = 16 * WORDS;
const NORTH: u32 = 1;
const NORTH_EAST: u32 = 2;
const EAST: u32 = 4;
const SOUTH_EAST: u32 = 8;
const SOUTH: u32 = 16;
const WEST: u32 = 64;
const NORTH_WEST: u32 = 128;

fn visit(mask: u32, mut push: impl FnMut(i32, i32, i32)) {
    // Inside 0..3, outside quart edge 4 samples at block 15, not 16.
    if mask & (NORTH | WEST | NORTH_WEST) != 0 {
        push(3, 0, 0);
    }
    if mask & NORTH != 0 {
        for x in 1..4 {
            push(3 - x, 4 * x, 0);
        }
    }
    if mask & WEST != 0 {
        for z in 1..4 {
            push(3 + z, 0, 4 * z);
        }
    }
    if mask & EAST != 0 {
        for z in 1..4 {
            push(15 - z, 15, 4 * z);
        }
    }
    if mask & SOUTH != 0 {
        for x in 0..4 {
            push(7 + x, 4 * x, 15);
        }
    }
    if (mask & (EAST | NORTH_EAST)) == (EAST | NORTH_EAST) {
        push(15, 15, 0);
    }
    if (mask & (EAST | SOUTH | SOUTH_EAST)) == (EAST | SOUTH | SOUTH_EAST) {
        push(11, 15, 15);
    }
}

/// Output original (cache slot, local block x, local block z) tuples in order.
/// On error no output is written; the Java owner can leave the original alone.
/// # Safety
/// A non-null output must point to `words` writable aligned non-aliased ints.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn wg_old_blending_columns_v1(
    mask: u32,
    output: *mut i32,
    words: i32,
) -> i32 {
    if mask > 255 || words < 0 {
        return -1;
    }
    let mut plan = [0_i32; CAP];
    let mut size = 0;
    visit(mask, |index, x, z| {
        plan[size..size + WORDS].copy_from_slice(&[index, x, z]);
        size += WORDS;
    });
    if size == 0 {
        return 0;
    }
    if size > words as usize || output.is_null() {
        return -1;
    }
    unsafe { std::ptr::copy_nonoverlapping(plan.as_ptr(), output, size) };
    (size / WORDS) as i32
}

#[cfg(test)]
mod tests {
    use super::*;

    fn collect(mask: u32) -> Vec<(i32, i32, i32)> {
        let mut steps = Vec::new();
        visit(mask, |slot, x, z| steps.push((slot, x, z)));
        steps
    }

    #[test]
    fn all_directions_keep_the_original_slot_and_block_order() {
        assert_eq!(
            collect(255),
            [
                (3, 0, 0),
                (2, 4, 0),
                (1, 8, 0),
                (0, 12, 0),
                (4, 0, 4),
                (5, 0, 8),
                (6, 0, 12),
                (14, 15, 4),
                (13, 15, 8),
                (12, 15, 12),
                (7, 0, 15),
                (8, 4, 15),
                (9, 8, 15),
                (10, 12, 15),
                (15, 15, 0),
                (11, 15, 15),
            ]
        );
        assert!(collect(SOUTH_EAST | NORTH_EAST | 32).is_empty());
        assert_eq!(collect(NORTH_WEST), [(3, 0, 0)]);
    }

    #[test]
    fn flags_never_duplicate_a_slot_or_publish_a_partial_plan() {
        for mask in 0..256 {
            let mut seen = 0_u32;
            for (slot, x, z) in collect(mask) {
                assert!(slot < 16 && x < 16 && z < 16);
                assert_eq!(seen & (1 << slot), 0);
                seen |= 1 << slot;
            }
        }
        let mut untouched = [-99_i32; CAP];
        assert_eq!(
            unsafe { wg_old_blending_columns_v1(255, untouched.as_mut_ptr(), 47) },
            -1
        );
        assert_eq!(untouched, [-99_i32; CAP]);
    }
}
