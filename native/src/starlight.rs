//! Initial chunk lighting, bit-exact with ScalableLux/Starlight `StarLightEngine.lightChunk(.., true)`.
//!
//! Java runs the engine's own `setupCaches`, `handleEmptySectionChanges` and (sky) `rewriteNibbleCacheForSkylight`,
//! then exports the 5x5 cache (sections, nibbles, emptiness maps) here. This module replays `lightChunk` on a model
//! of the cached `SWMRNibbleArray`s and reports, per cache slot, the resulting updating state. Java writes that back
//! into the very same nibble objects and finishes with the engine's own `updateVisible`.
//!
//! Coordinates are cache coordinates: x,z in 0..80 (center chunk = 2), y in 0..16*rows where row 1 is
//! minLightSection, rows 2..=S+1 are block sections and row S+2 is maxLightSection.
use std::sync::atomic::{AtomicU8, Ordering};
use std::sync::RwLock;

const SIDED: u64 = 1 << 63; // FLAG_HAS_SIDED_TRANSPARENT_BLOCKS
const RECHECK: u64 = 1 << 62; // FLAG_RECHECK_LEVEL
const WRITE: u64 = 1 << 61; // FLAG_WRITE_LEVEL
const ALL_DIRS: u64 = 63;

// AxisDirection order: +X -X +Z -Z +Y -Y
const DX: [i32; 6] = [1, -1, 0, 0, 0, 0];
const DY: [i32; 6] = [0, 0, 0, 0, 1, -1];
const DZ: [i32; 6] = [0, 0, 1, -1, 0, 0];
const POS_Y: usize = 4;
const NEG_Y: usize = 5;

/// nibble slot word: bits 0-7 state+1 (0 = no nibble object), 8 dirty, 9 has data, 10 touched, 11 created
pub const N_DIRTY: u32 = 1 << 8;
pub const N_DATA: u32 = 1 << 9;
pub const N_TOUCHED: u32 = 1 << 10;
pub const N_CREATED: u32 = 1 << 11;

struct Tables {
    /// per block state id: dampening | emission << 4 | conditionallyFullOpaque << 8
    props: Vec<u16>,
    /// per block state id, per AxisDirection: face occlusion shape id (0 = Shapes.empty())
    faces: Vec<u16>,
    face_count: usize,
    /// faceShapeOccludes(a, b): 0 unknown, 1 false, 2 true
    occludes: Vec<AtomicU8>,
}

static TABLES: RwLock<Option<Tables>> = RwLock::new(None);

pub type Occludes = extern "C" fn(a: i32, b: i32) -> i32;

#[derive(Clone, Copy)]
struct Section<'a> {
    bits: u32,
    per: u32,
    /// ceil(2^32 / per): index / per == (index * magic) >> 32 for every index < 4096
    magic: u64,
    mask: u64,
    ids: &'a [i32],
    words: &'a [i64],
}

impl<'a> Section<'a> {
    fn new(bits: u32, ids: &'a [i32], words: &'a [i64]) -> Self {
        let per = if bits == 0 { 1 } else { 64 / bits };
        let mask = if bits == 0 { 0 } else if bits >= 64 { u64::MAX } else { (1u64 << bits) - 1 };
        Section { bits, per, magic: ((1u64 << 32) + per as u64 - 1) / per as u64, mask, ids, words }
    }
    #[inline]
    fn get(&self, index: usize) -> i32 {
        if self.bits == 0 {
            return self.ids[0];
        }
        let q = ((index as u64 * self.magic) >> 32) as usize;
        let r = index - q * self.per as usize;
        let raw = ((self.words[q] as u64) >> (r * self.bits as usize)) & self.mask;
        if self.ids.is_empty() { raw as i32 } else { self.ids.get(raw as usize).copied().unwrap_or(-1) }
    }
}

struct Engine<'a> {
    sky: bool,
    s: i32,
    air: i32,
    props: &'a [u16],
    faces: &'a [u16],
    face_count: usize,
    occ_table: &'a [AtomicU8],
    occ_cb: Occludes,
    failed: std::cell::Cell<bool>,
    chunk_present: &'a [u8],
    empt_present: &'a [u8],
    empt: &'a [u8],
    sections: Vec<Option<Section<'a>>>,
    nib: &'a mut [u32],
    data: &'a mut [u8],
    null_check: Vec<bool>,
    inc: Vec<u64>,
    inc_len: usize,
    dec: Vec<u64>,
    dec_len: usize,
    delayed_center: [u32; 256],
    delayed_neighbour: [u32; 256],
}

#[inline]
fn encode(x: i32, y: i32, z: i32) -> u64 {
    (x as u64) | (z as u64) << 7 | (y as u64) << 14
}

impl Engine<'_> {
    // ---------- block state access ----------
    #[inline]
    fn slot(&self, cx: i32, row: i32, cz: i32) -> usize {
        (cx + 5 * cz + 25 * row) as usize
    }
    #[inline]
    fn state(&self, x: i32, y: i32, z: i32) -> i32 {
        let slot = self.slot(x >> 4, y >> 4, z >> 4);
        match self.sections[slot] {
            Some(sec) => sec.get(((x & 15) | (z & 15) << 4 | (y & 15) << 8) as usize),
            None => self.air,
        }
    }
    #[inline]
    fn state_at(&self, slot: usize, local: usize) -> i32 {
        match self.sections[slot] {
            Some(sec) => sec.get(local),
            None => self.air,
        }
    }
    #[inline]
    fn prop(&self, state: i32) -> u16 {
        match self.props.get(state as usize) {
            Some(p) => *p,
            None => {
                // Java would fail on an invalid palette entry; give up and let it run
                self.failed.set(true);
                0
            }
        }
    }
    #[inline]
    fn face(&self, state: i32, dir: usize) -> u16 {
        self.faces[state as usize * 6 + dir]
    }
    fn occludes(&mut self, a: u16, b: u16) -> bool {
        if a == 0 && b == 0 {
            return false;
        }
        let i = a as usize * self.face_count + b as usize;
        match self.occ_table[i].load(Ordering::Relaxed) {
            1 => false,
            2 => true,
            _ => match (self.occ_cb)(a as i32, b as i32) {
                0 => {
                    self.occ_table[i].store(1, Ordering::Relaxed);
                    false
                }
                1 => {
                    self.occ_table[i].store(2, Ordering::Relaxed);
                    true
                }
                _ => {
                    self.failed.set(true);
                    true
                }
            },
        }
    }

    // ---------- SWMRNibbleArray model ----------
    #[inline]
    fn present(&self, slot: usize) -> bool {
        self.nib[slot] & 0xFF != 0
    }
    #[inline]
    fn nstate(&self, slot: usize) -> u32 {
        (self.nib[slot] & 0xFF).wrapping_sub(1)
    }
    #[inline]
    fn set_nstate(&mut self, slot: usize, st: u32) {
        self.nib[slot] = (self.nib[slot] & !0xFF) | (st + 1) | N_TOUCHED;
    }
    #[inline]
    fn get_updating(&self, slot: usize, local: usize) -> i32 {
        if self.nib[slot] & N_DATA == 0 {
            return 0;
        }
        let b = self.data[slot * 2048 + (local >> 1)];
        ((b >> ((local & 1) << 2)) & 15) as i32
    }
    fn swap_updating(&mut self, slot: usize) {
        // swapUpdatingAndMarkDirty (data buffer is already private: copying is a no-op)
        if self.nib[slot] & N_DIRTY == 0 {
            if self.nib[slot] & N_DATA == 0 {
                self.data[slot * 2048..slot * 2048 + 2048].fill(0);
                self.nib[slot] |= N_DATA;
            }
            if self.nstate(slot) != 3 {
                self.set_nstate(slot, 2);
            }
            self.nib[slot] |= N_DIRTY | N_TOUCHED;
        }
    }
    #[inline]
    fn nset(&mut self, slot: usize, local: usize, value: i32) {
        if self.nib[slot] & N_DIRTY == 0 {
            self.swap_updating(slot);
        }
        let shift = (local & 1) << 2;
        let p = &mut self.data[slot * 2048 + (local >> 1)];
        *p = (*p & (0xF0u8 >> shift)) | ((value as u8) << shift);
    }
    fn set_non_null(&mut self, slot: usize) {
        match self.nstate(slot) {
            3 => self.set_nstate(slot, 2),
            0 => self.set_nstate(slot, 1),
            _ => {}
        }
    }
    fn set_full(&mut self, slot: usize) {
        if self.nstate(slot) != 3 {
            self.set_nstate(slot, 2);
        }
        self.data[slot * 2048..slot * 2048 + 2048].fill(0xFF);
        self.nib[slot] |= N_DATA | N_DIRTY | N_TOUCHED;
    }
    fn set_uninitialised(&mut self, slot: usize) {
        self.set_nstate(slot, 1);
        self.nib[slot] &= !(N_DATA | N_DIRTY);
    }
    fn extrude_lower(&mut self, slot: usize, other: usize) {
        if self.nstate(other) == 0 {
            self.failed.set(true); // Java throws IllegalArgumentException
            return;
        }
        if self.nib[other] & N_DATA == 0 {
            self.set_uninitialised(slot);
            return;
        }
        if self.nib[slot] & N_DIRTY == 0 {
            if self.nib[slot] & N_DATA == 0 {
                self.set_nstate(slot, 2);
            }
            self.nib[slot] |= N_DATA | N_DIRTY | N_TOUCHED;
        }
        let mut layer = [0u8; 128];
        layer.copy_from_slice(&self.data[other * 2048..other * 2048 + 128]);
        for y in 0..16 {
            let o = slot * 2048 + y * 128;
            self.data[o..o + 128].copy_from_slice(&layer);
        }
    }

    // ---------- StarLightEngine light access ----------
    #[inline]
    fn level(&self, x: i32, y: i32, z: i32) -> i32 {
        let slot = self.slot(x >> 4, y >> 4, z >> 4);
        if !self.present(slot) {
            return 0;
        }
        self.get_updating(slot, ((x & 15) | (z & 15) << 4 | (y & 15) << 8) as usize)
    }
    #[inline]
    fn set_level(&mut self, x: i32, y: i32, z: i32, v: i32) {
        let slot = self.slot(x >> 4, y >> 4, z >> 4);
        if self.present(slot) {
            self.nset(slot, ((x & 15) | (z & 15) << 4 | (y & 15) << 8) as usize, v);
        }
    }
    fn push_inc(&mut self, v: u64) {
        if self.inc_len >= self.inc.len() {
            self.inc.resize(self.inc.len() * 2, 0);
        }
        self.inc[self.inc_len] = v;
        self.inc_len += 1;
    }
    fn push_dec(&mut self, v: u64) {
        if self.dec_len >= self.dec.len() {
            self.dec.resize(self.dec.len() * 2, 0);
        }
        self.dec[self.dec_len] = v;
        self.dec_len += 1;
    }

    fn perform_increase(&mut self) {
        let mut read = 0usize;
        let mut len = self.inc_len;
        self.inc_len = 0;
        while read < len {
            let q = self.inc[read];
            read += 1;
            let x = (q & 127) as i32;
            let z = (q >> 7 & 127) as i32;
            let y = (q >> 14 & 0x3_FFFF) as i32;
            let level = (q >> 32 & 15) as i32;
            let dirs = (q >> 36 & 63) as u32;
            if q & RECHECK != 0 {
                if self.level(x, y, z) != level {
                    continue;
                }
            } else if q & WRITE != 0 {
                let cur = self.level(x, y, z);
                if cur < level {
                    self.set_level(x, y, z, level);
                } else if cur > level {
                    continue;
                }
            }
            let sided = q & SIDED != 0;
            let from = if sided { self.state(x, y, z) } else { 0 };
            let mut bits = dirs;
            while bits != 0 {
                let d = bits.trailing_zeros() as usize;
                bits &= bits - 1;
                let from_shape = if sided && self.prop(from) & 0x100 != 0 { self.face(from, d) } else { 0 };
                if sided && from_shape != 0 && self.occludes(0, from_shape) {
                    continue;
                }
                let ox = x + DX[d];
                let oy = y + DY[d];
                let oz = z + DZ[d];
                let slot = self.slot(ox >> 4, oy >> 4, oz >> 4);
                let local = ((ox & 15) | (oz & 15) << 4 | (oy & 15) << 8) as usize;
                if !self.present(slot) {
                    continue;
                }
                let cur = self.get_updating(slot, local);
                if cur >= level - 1 {
                    continue;
                }
                let st = self.state_at(slot, local);
                let p = self.prop(st);
                let mut flags = 0;
                if p & 0x100 != 0 {
                    let culling = self.face(st, d ^ 1);
                    if self.occludes(from_shape, culling) {
                        continue;
                    }
                    flags = SIDED;
                }
                let opacity = (p & 15) as i32;
                let target = level - opacity.max(1);
                if target > cur {
                    self.nset(slot, local, target);
                    if target > 1 {
                        if len >= self.inc.len() {
                            self.inc.resize(self.inc.len() * 2, 0);
                        }
                        self.inc[len] = encode(ox, oy, oz) | (target as u64) << 32 | (ALL_DIRS ^ 1 << (d ^ 1)) << 36 | flags;
                        len += 1;
                    }
                }
            }
        }
    }

    fn perform_decrease(&mut self) {
        let mut read = 0usize;
        let mut len = self.dec_len;
        self.dec_len = 0;
        let mut inc_len = self.inc_len;
        let emitted_mask = if self.sky { 0 } else { 15 };
        while read < len {
            let q = self.dec[read];
            read += 1;
            let x = (q & 127) as i32;
            let z = (q >> 7 & 127) as i32;
            let y = (q >> 14 & 0x3_FFFF) as i32;
            let level = (q >> 32 & 15) as i32;
            let mut bits = (q >> 36 & 63) as u32;
            while bits != 0 {
                let d = bits.trailing_zeros() as usize;
                bits &= bits - 1;
                let ox = x + DX[d];
                let oy = y + DY[d];
                let oz = z + DZ[d];
                let slot = self.slot(ox >> 4, oy >> 4, oz >> 4);
                let local = ((ox & 15) | (oz & 15) << 4 | (oy & 15) << 8) as usize;
                if !self.present(slot) {
                    continue;
                }
                let light = self.get_updating(slot, local);
                if light == 0 {
                    continue;
                }
                let st = self.state_at(slot, local);
                let p = self.prop(st);
                let flags = if p & 0x100 != 0 { SIDED } else { 0 };
                let target = (level - ((p & 15) as i32).max(1)).max(0);
                if light > target {
                    if inc_len >= self.inc.len() {
                        self.inc.resize(self.inc.len() * 2, 0);
                    }
                    self.inc[inc_len] = encode(ox, oy, oz) | (light as u64) << 32 | ALL_DIRS << 36 | RECHECK | flags;
                    inc_len += 1;
                } else {
                    let emitted = (p >> 4 & 15) as i32 & emitted_mask;
                    if emitted != 0 {
                        if inc_len >= self.inc.len() {
                            self.inc.resize(self.inc.len() * 2, 0);
                        }
                        self.inc[inc_len] = encode(ox, oy, oz) | (emitted as u64) << 32 | ALL_DIRS << 36 | flags | WRITE;
                        inc_len += 1;
                    }
                    self.nset(slot, local, 0);
                    if target > 0 {
                        if len >= self.dec.len() {
                            self.dec.resize(self.dec.len() * 2, 0);
                        }
                        self.dec[len] = encode(ox, oy, oz) | (target as u64) << 32 | (ALL_DIRS ^ 1 << (d ^ 1)) << 36 | flags;
                        len += 1;
                    }
                }
            }
        }
        self.inc_len = inc_len;
        self.perform_increase();
    }

    // ---------- edges ----------
    fn calculate_light_value(&mut self, x: i32, y: i32, z: i32, expect: i32) -> i32 {
        let center = self.state(x, y, z);
        let cp = self.prop(center);
        let mut level;
        let opacity;
        if self.sky {
            if expect == 15 {
                return expect;
            }
            opacity = ((cp & 15) as i32).max(1);
            level = 0;
        } else {
            level = (cp >> 4 & 15) as i32;
            if !(level < 14 && level <= expect) {
                return level;
            }
            opacity = ((cp & 15) as i32).max(1);
            if opacity >= 15 {
                return level;
            }
        }
        let center_cfo = cp & 0x100 != 0;
        for d in 0..6 {
            let ox = x + DX[d];
            let oy = y + DY[d];
            let oz = z + DZ[d];
            let nl = self.level(ox, oy, oz);
            if nl - 1 > level {
                let ns = self.state(ox, oy, oz);
                if self.prop(ns) & 0x100 != 0 {
                    let nf = self.face(ns, d ^ 1);
                    let tf = if center_cfo { self.face(center, d) } else { 0 };
                    if self.occludes(tf, nf) {
                        continue;
                    }
                }
                level = level.max(nl - opacity);
                if level > expect {
                    return level;
                }
            }
        }
        level
    }

    fn check_block(&mut self, x: i32, y: i32, z: i32) {
        let pos = encode(x, y, z);
        let current = self.level(x, y, z);
        if self.sky {
            if current == 15 {
                self.push_inc(pos | 15 << 32 | ALL_DIRS << 36 | SIDED);
            } else {
                self.set_level(x, y, z, 0);
            }
        } else {
            let st = self.state(x, y, z);
            let p = self.prop(st);
            let emitted = (p >> 4 & 15) as i32;
            self.set_level(x, y, z, emitted);
            if emitted != 0 {
                self.push_inc(pos | (emitted as u64) << 32 | ALL_DIRS << 36 | if p & 0x100 != 0 { SIDED } else { 0 });
            }
        }
        self.push_dec(pos | (current as u64) << 32 | ALL_DIRS << 36);
    }

    fn check_chunk_edge(&mut self, row: i32) {
        let cur = self.slot(2, row, 2);
        if !self.present(cur) {
            return;
        }
        for d in 0..4 {
            let nx = DX[d];
            let nz = DZ[d];
            let nb = self.slot(2 + nx, row, 2 + nz);
            if !self.present(nb) || !(self.nstate(cur) == 2 || self.nstate(nb) == 2) {
                continue;
            }
            let (inc_x, inc_z, start_x, start_z) = if nx != 0 {
                (0, 1, if nx < 0 { 32 } else { 47 }, 32)
            } else {
                (1, 0, 32, if nz < 0 { 32 } else { 47 })
            };
            let mut nc = 0usize;
            let mut nn = 0usize;
            for y in row << 4..=(row << 4 | 15) {
                let mut cx = start_x;
                let mut cz = start_z;
                for _ in 0..16 {
                    let ox = cx + nx;
                    let oz = cz + nz;
                    let ci = ((cx & 15) | (cz & 15) << 4 | (y & 15) << 8) as usize;
                    let cl = self.get_updating(cur, ci);
                    let ni = ((ox & 15) | (oz & 15) << 4 | (y & 15) << 8) as usize;
                    let nl = self.get_updating(nb, ni);
                    if self.calculate_light_value(cx, y, cz, cl) != cl {
                        self.delayed_center[nc] = ci as u32;
                        nc += 1;
                    }
                    if self.calculate_light_value(ox, y, oz, nl) != nl {
                        self.delayed_neighbour[nn] = ni as u32;
                        nn += 1;
                    }
                    cx += inc_x;
                    cz += inc_z;
                }
            }
            let off_y = row << 4;
            let nbx = (2 + nx) << 4;
            let nbz = (2 + nz) << 4;
            for i in 0..nc.max(nn) {
                if i < nc {
                    let v = self.delayed_center[i] as i32;
                    self.check_block(32 | (v & 15), off_y | v >> 8, 32 | (v >> 4 & 15));
                }
                if i < nn {
                    let v = self.delayed_neighbour[i] as i32;
                    self.check_block(nbx | (v & 15), off_y | v >> 8, nbz | (v >> 4 & 15));
                }
            }
        }
    }

    fn check_chunk_edges(&mut self, from_row: i32, to_row: i32) {
        let mut r = to_row;
        while r >= from_row {
            self.check_chunk_edge(r);
            r -= 1;
        }
        self.perform_decrease();
    }

    // ---------- sky ----------
    fn empty_map(&self, cx: i32, cz: i32) -> Option<&[u8]> {
        let c = (cx + 5 * cz) as usize;
        if self.empt_present[c] == 0 {
            None
        } else {
            let s = self.s as usize;
            Some(&self.empt[c * s..c * s + s])
        }
    }

    fn init_nibble_obj(&mut self, slot: usize, cx: i32, row: i32, cz: i32, extrude: bool) {
        if self.nstate(slot) != 0 {
            return;
        }
        let mut lowest = 0; // minLightSection - 1
        let mut cur = self.s + 1; // maxSection
        while cur >= 2 {
            let nonempty = match self.empty_map(cx, cz) {
                None => self.sections[self.slot(cx, cur, cz)].is_some(),
                Some(map) => map[(cur - 2) as usize] == 0,
            };
            if nonempty {
                lowest = cur;
                break;
            }
            cur -= 1;
        }
        if row > lowest {
            self.set_non_null(slot);
            self.set_full(slot);
        } else if extrude {
            for y in row + 1..=self.s + 2 {
                let other = self.slot(cx, y, cz);
                if self.present(other) && self.nstate(other) != 0 {
                    self.set_non_null(slot);
                    self.extrude_lower(slot, other);
                    break;
                }
            }
        } else {
            self.set_non_null(slot);
        }
    }

    fn init_nibble(&mut self, cx: i32, row: i32, cz: i32, extrude: bool) {
        // called only with initRemovedNibbles = true
        if row < 1 || row > self.s + 2 || self.chunk_present[(cx + 5 * cz) as usize] == 0 {
            return;
        }
        let slot = self.slot(cx, row, cz);
        if !self.present(slot) {
            // new SWMRNibbleArray(null, true): a fresh object in the cache only
            self.nib[slot] = 1 | N_TOUCHED | N_CREATED;
        }
        self.init_nibble_obj(slot, cx, row, cz, extrude);
    }

    fn check_null_section(&mut self, cx: i32, row: i32, cz: i32, extrude_init: bool) -> bool {
        if row < 1 || row > self.s + 2 || self.null_check[(row - 1) as usize] {
            return false;
        }
        self.null_check[(row - 1) as usize] = true;
        let mut need = false;
        'outer: for dz in -1..=1 {
            for dx in -1..=1 {
                let slot = self.slot(cx + dx, row, cz + dz);
                if self.present(slot) && self.nstate(slot) != 0 {
                    need = true;
                    break 'outer;
                }
            }
        }
        if need {
            for dz in -1..=1 {
                for dx in -1..=1 {
                    let extrude = if (dx | dz) == 0 { extrude_init } else { true };
                    self.init_nibble(cx + dx, row, cz + dz, extrude);
                }
            }
        }
        need
    }

    fn level_extruded(&self, x: i32, y: i32, z: i32) -> i32 {
        let cx = x >> 4;
        let mut row = y >> 4;
        let cz = z >> 4;
        let slot = self.slot(cx, row, cz);
        if self.present(slot) {
            return self.get_updating(slot, ((x & 15) | (z & 15) << 4 | (y & 15) << 8) as usize);
        }
        loop {
            row += 1;
            if row > self.s + 2 {
                return 15;
            }
            let slot = self.slot(cx, row, cz);
            if self.present(slot) {
                return self.get_updating(slot, ((x & 15) | (z & 15) << 4) as usize);
            }
        }
    }

    fn try_propagate_skylight(&mut self, x: i32, mut start_y: i32, z: i32) -> i32 {
        // extrudeInitialised = false, delayLightSet = false
        let dirs = ALL_DIRS ^ 1 << POS_Y;
        if self.level_extruded(x, start_y + 1, z) != 15 {
            return start_y;
        }
        self.check_null_section(x >> 4, start_y >> 4, z >> 4, false);
        let mut above = self.state(x, start_y + 1, z);
        while start_y >= 16 {
            if start_y & 15 == 15 {
                self.check_null_section(x >> 4, start_y >> 4, z >> 4, false);
            }
            let current = self.state(x, start_y, z);
            let from_shape = if self.prop(above) & 0x100 != 0 {
                let f = self.face(above, NEG_Y);
                if self.occludes(0, f) {
                    break;
                }
                f
            } else {
                0
            };
            let cp = self.prop(current);
            let mut flags = 0;
            if cp & 0x100 != 0 {
                let culling = self.face(current, POS_Y);
                if self.occludes(from_shape, culling) {
                    break;
                }
                flags = SIDED;
            }
            if cp & 15 > 0 {
                break;
            }
            self.push_inc(encode(x, start_y, z) | 15 << 32 | dirs << 36 | flags);
            above = current;
            let slot = self.slot(x >> 4, start_y >> 4, z >> 4);
            if !self.present(slot) {
                self.inc_len -= 1;
                start_y &= -16;
                above = self.air;
            } else {
                self.set_level(x, start_y, z, 15);
            }
            start_y -= 1;
        }
        start_y
    }

    fn light_sky(&mut self) {
        // rewriteNibbleCacheForSkylight already ran in Java
        self.null_check.iter_mut().for_each(|v| *v = false);
        let mut h = self.s + 1;
        loop {
            let empty = h == 1 || self.sections[self.slot(2, h, 2)].is_none();
            if !empty {
                break;
            }
            self.check_null_section(2, h, 2, false);
            for d in 0..4 {
                let nb = self.slot(2 + DX[d], h, 2 + DZ[d]);
                if !self.present(nb) {
                    continue;
                }
                let (inc_x, inc_z, start_x, start_z) = if DX[d] != 0 {
                    (0, 1, if DX[d] < 0 { 32 } else { 47 }, 32)
                } else {
                    (1, 0, 32, if DZ[d] < 0 { 32 } else { 47 })
                };
                let dir = 1u64 << d;
                for y in h << 4..=(h << 4 | 15) {
                    let mut cx = start_x;
                    let mut cz = start_z;
                    for _ in 0..16 {
                        self.push_inc(encode(cx, y, cz) | 15 << 32 | dir << 36);
                        cx += inc_x;
                        cz += inc_z;
                    }
                }
            }
            let was = h;
            h -= 1;
            if was == 1 {
                break;
            }
        }
        if h >= 2 {
            let start_y = h << 4 | 15;
            for z in 32..48 {
                for x in 32..48 {
                    self.try_propagate_skylight(x, start_y + 1, z);
                }
            }
        }
        self.perform_increase();
        let mut y = h;
        while y >= 1 {
            self.check_null_section(2, y, 2, false);
            y -= 1;
        }
        self.check_chunk_edges(1, h);
    }

    // ---------- block ----------
    fn light_block(&mut self) {
        for row in 2..=self.s + 1 {
            let slot = self.slot(2, row, 2);
            let Some(sec) = self.sections[slot] else { continue };
            // LevelChunkSection.maybeHas(emission > 0): palette entries, always true for the global palette
            if !sec.ids.is_empty() && !sec.ids.iter().any(|id| self.prop(*id) >> 4 & 15 != 0) {
                continue;
            }
            for index in 0..4096usize {
                let st = sec.get(index);
                let p = self.prop(st);
                let emitted = (p >> 4 & 15) as i32;
                if emitted == 0 {
                    continue;
                }
                let x = 32 | (index & 15) as i32;
                let y = row << 4 | (index >> 8) as i32;
                let z = 32 | (index >> 4 & 15) as i32;
                if emitted > self.level(x, y, z) {
                    self.push_inc(encode(x, y, z) | (emitted as u64) << 32 | ALL_DIRS << 36 | if p & 0x100 != 0 { SIDED } else { 0 });
                    self.set_level(x, y, z, emitted);
                }
            }
        }
        self.perform_increase();
        self.check_chunk_edges(1, self.s + 2);
    }
}

/// Install the per-state light tables. `props[i]` = dampening | emission << 4 | conditionallyFullOpaque << 8,
/// `faces[6 * i + axisDirection]` = interned face-occlusion shape id (0 = Shapes.empty()).
#[unsafe(no_mangle)]
pub unsafe extern "C" fn wg_starlight_tables_v1(states: i32, props: *const u16, faces: *const u16, face_count: i32) -> i32 {
    if states <= 0 || face_count <= 0 || face_count > 1 << 14 || props.is_null() || faces.is_null() {
        return -1;
    }
    let n = states as usize;
    let props = unsafe { std::slice::from_raw_parts(props, n) }.to_vec();
    let faces = unsafe { std::slice::from_raw_parts(faces, n * 6) }.to_vec();
    let fc = face_count as usize;
    if faces.iter().any(|f| *f as usize >= fc) {
        return -1;
    }
    let occludes = (0..fc * fc).map(|_| AtomicU8::new(0)).collect();
    *TABLES.write().unwrap() = Some(Tables { props, faces, face_count: fc, occludes });
    0
}

thread_local! {
    static QUEUES: std::cell::RefCell<(Vec<u64>, Vec<u64>, Vec<bool>)> =
        std::cell::RefCell::new((vec![0; 4096], vec![0; 4096], Vec::new()));
}

/// Replay `lightChunk(lightAccess, chunk, true)` for the center chunk of a 5x5 cache.
///
/// Slot index = x + 5 z + 25 row, rows = S + 4. `sec_bits[slot]` < 0 means null or only air.
/// `nib[slot]` / `nib_data[slot * 2048..]` are in/out (see N_* flags). Returns 0 on success.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn wg_starlight_light_v1(
    sky: i32, sections: i32, air: i32,
    chunk_present: *const u8, empt_present: *const u8, empt: *const u8,
    sec_bits: *const i32, sec_pal_off: *const i32, sec_pal_len: *const i32, sec_data_off: *const i32,
    palette: *const i32, palette_len: i32, data: *const i64, data_len: i32,
    nib: *mut u32, nib_data: *mut u8, occludes: Option<Occludes>,
) -> i32 {
    let Some(occ_cb) = occludes else { return -1 };
    if !(1..=256).contains(&sections) || air < 0 || palette_len < 0 || data_len < 0
        || [chunk_present, empt_present, empt, nib_data.cast_const()].iter().any(|p| p.is_null())
        || [sec_bits, sec_pal_off, sec_pal_len, sec_data_off, palette].iter().any(|p| p.is_null())
        || data.is_null() || nib.is_null()
    {
        return -1;
    }
    let guard = TABLES.read().unwrap();
    let Some(t) = guard.as_ref() else { return -2 };
    if air as usize >= t.props.len() {
        return -1;
    }
    let s = sections as usize;
    let rows = sections + 4;
    let slots = 25 * rows as usize;
    let palette = unsafe { std::slice::from_raw_parts(palette, palette_len as usize) };
    let data = unsafe { std::slice::from_raw_parts(data, data_len as usize) };
    let mut secs = Vec::with_capacity(slots);
    for i in 0..slots {
        let bits = unsafe { *sec_bits.add(i) };
        if bits < 0 {
            secs.push(None);
            continue;
        }
        let off = unsafe { *sec_pal_off.add(i) };
        let len = unsafe { *sec_pal_len.add(i) };
        let d = unsafe { *sec_data_off.add(i) };
        if bits > 32 || off < 0 || len < 0 || d < 0 || (bits == 0 && len != 1) || (len == 0 && bits < 1) {
            return -1;
        }
        let words = if bits == 0 { 0 } else { 4096usize.div_ceil(64 / bits as usize) };
        let Some(ids) = palette.get(off as usize..(off + len) as usize) else { return -1 };
        let Some(raw) = data.get(d as usize..d as usize + words) else { return -1 };
        let max_state = t.props.len() as i32;
        if ids.iter().any(|id| *id < 0 || *id >= max_state) {
            return -1;
        }
        secs.push(Some(Section::new(bits as u32, ids, raw)));
    }
    QUEUES.with(|q| {
        let mut q = q.borrow_mut();
        let (inc, dec, null_check) = &mut *q;
        null_check.clear();
        null_check.resize(s + 2, false);
        let mut e = Engine {
            sky: sky != 0,
            s: sections,
            air,
            props: &t.props,
            faces: &t.faces,
            face_count: t.face_count,
            occ_table: &t.occludes,
            occ_cb,
            failed: std::cell::Cell::new(false),
            chunk_present: unsafe { std::slice::from_raw_parts(chunk_present, 25) },
            empt_present: unsafe { std::slice::from_raw_parts(empt_present, 25) },
            empt: unsafe { std::slice::from_raw_parts(empt, 25 * s) },
            sections: secs,
            nib: unsafe { std::slice::from_raw_parts_mut(nib, slots) },
            data: unsafe { std::slice::from_raw_parts_mut(nib_data, slots * 2048) },
            null_check: std::mem::take(null_check),
            inc: std::mem::take(inc),
            inc_len: 0,
            dec: std::mem::take(dec),
            dec_len: 0,
            delayed_center: [0; 256],
            delayed_neighbour: [0; 256],
        };
        if e.sky { e.light_sky() } else { e.light_block() }
        let failed = e.failed.get();
        *inc = std::mem::take(&mut e.inc);
        *dec = std::mem::take(&mut e.dec);
        *null_check = std::mem::take(&mut e.null_check);
        if failed { -3 } else { 0 }
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn magic_division_matches_for_every_width() {
        for bits in 1..=32u32 {
            let words = vec![0i64; 4096];
            let sec = Section::new(bits, &[], &words);
            for index in 0..4096u64 {
                assert_eq!((index * sec.magic) >> 32, index / sec.per as u64, "bits {bits} index {index}");
            }
        }
    }

    #[test]
    fn packed_get_matches_simple_bit_storage() {
        for bits in [1u32, 4, 5, 6, 7, 9, 15] {
            let per = (64 / bits) as usize;
            let mut words = vec![0i64; 4096usize.div_ceil(per)];
            let mask = (1u64 << bits) - 1;
            for i in 0..4096usize {
                let v = (i as u64 * 2654435761) & mask;
                words[i / per] |= (v << (i % per * bits as usize)) as i64;
            }
            let sec = Section::new(bits, &[], &words);
            for i in 0..4096usize {
                assert_eq!(sec.get(i) as u64, (i as u64 * 2654435761) & mask);
            }
        }
    }
}
