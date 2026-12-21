//! Ordered 26.3 BlockColumn placement. Java owns every provider, predicate
//! and write. Rust chooses directions, examines obstructions before any write
//! and trims layer heights in the same direction as Vanilla.
type Position = [i32; 3];
type ColumnIo = extern "C" fn(op: i32, layer: i32, x: i32, y: i32, z: i32) -> i32;
const ALLOWED: i32 = 0;
const WRITE: i32 = 1;
const LAYER_LIMIT: usize = 64;
const BLOCK_LIMIT: i32 = 4096;

fn place(
    samples: &[i32], start: Position, delta: Position, tip: bool,
    mut io: impl FnMut(i32, i32, Position) -> Option<i32>,
) -> Option<bool> {
    let count = samples.len();
    if count > LAYER_LIMIT || !matches!(delta, [1 | -1, 0, 0] | [0, 1 | -1, 0] | [0, 0, 1 | -1]) {
        return None;
    }
    let mut heights = [0; LAYER_LIMIT];
    let heights = &mut heights[..count];
    let mut total = 0i32;
    heights.copy_from_slice(samples);
    for h in &*heights {
        if !(0..=BLOCK_LIMIT).contains(h) {
            return None;
        }
        total += *h;
        if total > BLOCK_LIMIT {
            return None;
        }
    }
    if total == 0 {
        return Some(false);
    }
    let step = |mut pos: Position| {
        for i in 0..3 {
            pos[i] = pos[i].wrapping_add(delta[i]);
        }
        pos
    };
    let mut checked = step(start); // The original checks the block after the start first.
    let mut cut = 0;
    for i in 0..total {
        match io(ALLOWED, 0, checked)? {
            0 => {
                cut = total - i;
                break;
            }
            1 => checked = step(checked),
            _ => return None,
        }
    }
    for other in 0..count {
        if cut == 0 {
            break;
        }
        let i = if tip { other } else { count - 1 - other };
        let remove = cut.min(heights[i]);
        heights[i] -= remove;
        cut -= remove;
    }
    let mut cursor = start;
    for (i, &height) in heights.iter().enumerate() {
        for _ in 0..height {
            if io(WRITE, i as i32, cursor)? != 0 {
                return None;
            }
            cursor = step(cursor);
        }
    }
    Some(true) // Vanilla reports true even if truncation/writer accepted nothing.
}

/// I/O is synchronous. Return 0/1 matching Java, -1 on any terminal failure.
/// If count is positive, samples must point to count aligned i32 values
/// readable for the entire call. Java samples all layer heights before the
/// first predicate or write, and hands off that independent array once.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn wg_block_column_v1(
    samples: *const i32, count: i32, x: i32, y: i32, z: i32, dx: i32, dy: i32, dz: i32, tip: i32, io: Option<ColumnIo>,
) -> i32 {
    let (Ok(count), 0..=1, Some(io)) = (usize::try_from(count), tip, io) else { return -1 };
    if count > LAYER_LIMIT || (count != 0 && samples.is_null()) { return -1; }
    let samples = if count == 0 { &[] } else { unsafe { std::slice::from_raw_parts(samples, count) } };
    place(samples, [x, y, z], [dx, dy, dz], tip == 1, |op, layer, [x, y, z]| {
        let value = io(op, layer, x, y, z);
        (value >= 0).then_some(value)
    }).map_or(-1, i32::from)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn obstruction_happens_after_first_offset_and_tip_picks_opposite_layers() {
        for tip in [false, true] {
            let mut reads = Vec::new();
            let mut writes = Vec::new();
            assert_eq!(place(&[2, 0, 2], [-17, 63, 0], [-1, 0, 0], tip, |op, layer, pos| match op {
                ALLOWED => { reads.push(pos); Some(i32::from(pos[0] > -20)) }
                WRITE => { writes.push((layer, pos)); Some(0) }
                _ => unreachable!(),
            }), Some(true));
            assert_eq!(reads, [[-18, 63, 0], [-19, 63, 0], [-20, 63, 0]]);
            let i = if tip { 2 } else { 0 };
            assert_eq!(writes, [(i, [-17, 63, 0]), (i, [-18, 63, 0])]);
        }
    }

    #[test]
    fn no_height_and_full_obstruction_return_differently() {
        assert_eq!(place(&[0], [0; 3], [0, 1, 0], false, |_, _, _| panic!("zero-height column visits the world")), Some(false));
        assert_eq!(place(&[4], [0; 3], [0, 1, 0], false, |op, _, _| match op {
            ALLOWED => Some(0),
            _ => panic!("fully obstructed column writes"),
        }), Some(true));
    }
}
