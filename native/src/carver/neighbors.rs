//! Stock 26.3 carver neighborhood, in ascending X then Z and iterator order.
use crate::surface::ERR_BAD_INPUT;

const SOURCE: i32 = 0;
const CANDIDATE: i32 = 1;
const CALLBACK_FAILED: i32 = -10;

fn traverse(cx: i32, cz: i32, mut callback: impl FnMut(i32, i32, i32, i32) -> i32) -> i32 {
    for dx in -8..=8 {
        let x = cx.wrapping_add(dx);
        for dz in -8..=8 {
            let z = cz.wrapping_add(dz);
            if callback(SOURCE, x, z, 0) != 0 {
                return CALLBACK_FAILED;
            }
            let mut i = 0_i32;
            loop {
                match callback(CANDIDATE, x, z, i) {
                    0 => break,
                    1 => i = i.wrapping_add(1),
                    _ => return CALLBACK_FAILED,
                }
            }
        }
    }
    0
}

/// Opens one source's vanilla iterator; never asks for the next source until
/// the current iterator is exhausted. A callback failure terminates the scan.
/// # Safety
/// The supplied callback must stay valid on this thread, and cannot unwind across FFI.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn wg_carver_neighbors_v1(
    cx: i32,
    cz: i32,
    callback: Option<unsafe extern "C" fn(i32, i32, i32, i32) -> i32>,
) -> i32 {
    let Some(callback) = callback else {
        return ERR_BAD_INPUT;
    };
    traverse(cx, cz, |op, x, z, i| unsafe { callback(op, x, z, i) })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn source_walk_wraps_like_java_and_exhausts_each_iterator_first() {
        let (cx, cz) = (i32::MAX - 1, i32::MIN + 2);
        let mut position = None;
        let mut calls = 0;
        let mut cell = 0;
        let result = traverse(cx, cz, |op, x, z, i| {
            if op == SOURCE {
                assert!(position.is_none());
                assert_eq!(x, cx.wrapping_add(calls / 17 - 8));
                assert_eq!(z, cz.wrapping_add(calls % 17 - 8));
                position = Some((x, z));
                calls += 1;
                cell = 0;
                0
            } else {
                assert_eq!(position, Some((x, z)));
                assert_eq!(cell, i);
                if cell == calls % 5 {
                    position = None;
                    0
                } else {
                    cell += 1;
                    1
                }
            }
        });
        assert_eq!(result, 0);
        assert_eq!(calls, 289);
        assert!(position.is_none());
    }

    #[test]
    fn callback_fault_does_not_prefetch_a_new_source() {
        let mut order = Vec::new();
        let result = traverse(4, 9, |op, x, z, i| {
            order.push((op, x, z, i));
            match (op, i) {
                (SOURCE, 0) => 0,
                (CANDIDATE, 0) => 1,
                (CANDIDATE, 1) => -1,
                _ => unreachable!(),
            }
        });
        assert_eq!(result, CALLBACK_FAILED);
        assert_eq!(
            order,
            [
                (SOURCE, -4, 1, 0),
                (CANDIDATE, -4, 1, 0),
                (CANDIDATE, -4, 1, 1)
            ]
        );
    }
}
