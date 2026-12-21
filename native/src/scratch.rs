//! Per-thread reusable buffers for the large per-chunk arrays. Allocating them fresh for every chunk makes glibc
//! hand out new mmap'ed memory (hundreds of KB) and every page is faulted in again. Buffers are taken out and put back,
//! so a nested call on the same thread simply gets an empty buffer.

use std::cell::Cell;

thread_local! {
    pub static BLOCKS: Cell<Vec<u32>> = const { Cell::new(Vec::new()) };
    pub static NON_EMPTY: Cell<Vec<i32>> = const { Cell::new(Vec::new()) };
    pub static CHANGES: Cell<Vec<i32>> = const { Cell::new(Vec::new()) };
    pub static FLAT: Cell<Vec<(u32, u32)>> = const { Cell::new(Vec::new()) };
}
