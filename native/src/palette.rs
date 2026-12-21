//! Bit-exact replay of `PalettedContainer<BlockState>` (Minecraft 26.3) for the sections the surface pass changed.
//!
//! Java would apply every change with `ProtoChunk.setBlockState`, growing each section's palette step by step
//! (single value -> linear(4 bits) -> hash map(5..8 bits) -> global). The palette order after a resize depends on that
//! history (`Data.copyFrom` re-adds entries in order of first appearance in storage and drops unused ones), so we
//! replay the exact same sequence of `idFor` calls and emit the resulting configuration, palette and packed storage.

use crate::surface::{BlockTable, SecIn, SecOut, ERR_BAD_INPUT, ERR_OVERFLOW, SEC_GLOBAL_KEEP as SEC_KEEP_CONFIG, SEC_UNCHANGED};
const SEC_GLOBAL_KEEP: i32 = SEC_KEEP_CONFIG;

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
enum Kind {
    Single,
    Linear,
    Hash(u32),
    /// entry bits of the `Configuration.Global` (`None` = keep the configuration the section already had)
    Global(Option<u32>),
}

struct Sim {
    kind: Kind,
    /// bits passed to the last `onResize` (the configuration Java would look up), None = never resized
    requested: Option<u32>,
    palette: Vec<u32>,
    /// palette indices (or global ids for `Global`)
    storage: Vec<u32>,
    /// (value, id) of the last `id_for` (ids are stable until the next resize, which refreshes it); value u32::MAX = none
    last: (u32, u32),
}

impl Sim {
    fn capacity(&self) -> usize {
        match self.kind {
            Kind::Single => 1,
            Kind::Linear => 16,
            Kind::Hash(b) => 1 << b,
            Kind::Global(_) => usize::MAX,
        }
    }

    /// `Palette.idFor(value, this)` with `PalettedContainer.onResize` as the resize handler.
    #[inline(always)]
    fn id_for(&mut self, v: u32) -> u32 {
        if self.last.0 == v {
            return self.last.1;
        }
        let id = self.id_for_slow(v);
        self.last = (v, id);
        id
    }

    fn id_for_slow(&mut self, v: u32) -> u32 {
        if let Kind::Global(_) = self.kind {
            return v;
        }
        if let Some(i) = self.palette.iter().position(|&p| p == v) {
            return i as u32;
        }
        if self.palette.len() < self.capacity() {
            self.palette.push(v);
            return (self.palette.len() - 1) as u32;
        }
        let new_bits = match self.kind {
            Kind::Single => 1,
            Kind::Linear => 5,
            Kind::Hash(b) => b + 1,
            Kind::Global(_) => unreachable!(),
        };
        self.resize(new_bits, v)
    }

    /// `PalettedContainer.onResize(bits, lastAddedValue)` for block states.
    fn resize(&mut self, bits: u32, last_added: u32) -> u32 {
        let new_kind = match bits {
            0 => Kind::Single,
            1..=4 => Kind::Linear,
            5..=8 => Kind::Hash(bits),
            _ => Kind::Global(Some(bits)),
        };
        let old_palette = std::mem::take(&mut self.palette);
        self.kind = new_kind;
        self.requested = Some(bits);
        let global = matches!(new_kind, Kind::Global(_));
        // Data.copyFrom
        if old_palette.len() == 1 {
            let v = old_palette[0];
            let id = if global {
                v
            } else {
                self.palette.push(v);
                0
            };
            self.storage.fill(id);
        } else {
            let mut last_old = u32::MAX;
            let mut new_id = 0;
            for i in 0..self.storage.len() {
                let old_id = self.storage[i];
                if old_id != last_old {
                    let value = old_palette[old_id as usize];
                    new_id = if global {
                        value
                    } else if let Some(p) = self.palette.iter().position(|&x| x == value) {
                        p as u32
                    } else {
                        self.palette.push(value);
                        (self.palette.len() - 1) as u32
                    };
                    last_old = old_id;
                }
                self.storage[i] = new_id;
            }
        }
        // newData.palette.idFor(lastAddedValue, noResizeExpected)
        if global {
            last_added
        } else if let Some(p) = self.palette.iter().position(|&x| x == last_added) {
            p as u32
        } else {
            self.palette.push(last_added);
            (self.palette.len() - 1) as u32
        }
    }

    fn bits_in_memory(&self, global_bits: u32) -> u32 {
        match self.kind {
            Kind::Single => 0,
            Kind::Linear => 4,
            Kind::Hash(b) => b,
            Kind::Global(_) => global_bits,
        }
    }
}

/// Decode section `s` of the input into palette (global ids) + raw palette-index storage.
unsafe fn load(inp: &SecIn, s: usize) -> Result<Sim, i32> {
    unsafe {
        let bits = *inp.bits.add(s);
        let pal_off = *inp.pal_off.add(s) as usize;
        let pal_len = *inp.pal_len.add(s) as usize;
        let data_off = *inp.data_off.add(s) as usize;
        let palette: Vec<u32> = std::slice::from_raw_parts(inp.pal_ids.add(pal_off), pal_len).iter().map(|&v| v as u32).collect();
        let kind = if bits == 0 {
            Kind::Single
        } else if pal_len == 0 {
            Kind::Global(None)
        } else if bits == 4 {
            Kind::Linear
        } else if (5..=8).contains(&bits) {
            Kind::Hash(bits as u32)
        } else {
            return Err(ERR_BAD_INPUT);
        };
        let mut storage = vec![0u32; 4096];
        if bits > 0 {
            let bits = bits as u32;
            let per_long = (64 / bits) as usize;
            let mask = (1u64 << bits) - 1;
            let n_longs = 4096usize.div_ceil(per_long);
            let data = std::slice::from_raw_parts(inp.data.add(data_off) as *const u64, n_longs);
            for (li, &word) in data.iter().enumerate() {
                let start = li * per_long;
                let end = (start + per_long).min(4096);
                let mut w = word;
                for v in &mut storage[start..end] {
                    *v = (w & mask) as u32;
                    w >>= bits;
                }
            }
        }
        if kind == Kind::Single && palette.len() != 1 {
            return Err(ERR_BAD_INPUT);
        }
        Ok(Sim { last: (u32::MAX, 0), kind, requested: None, palette, storage })
    }
}

/// Mirror LevelChunkSection.recalcBlockCounts without unpacking the Java section again.
/// A global palette uses Java's recount (indicated by -1).
pub(crate) unsafe fn write_counts(out: *mut i32, s: usize, tab: &BlockTable, palette: &[u32], histogram: &[u16]) {
    if out.is_null() { return; }
    let mut counts = [0i32; 4];
    if palette.is_empty() {
        counts[0] = -1;
    }
    for (&id, &n) in palette.iter().zip(histogram) {
        if n == 0 { continue; }
        let flags = tab.flags[id as usize];
        if flags & crate::surface::F_AIR != 0 { continue; }
        counts[0] += n as i32;
        if flags & crate::surface::F_TICK_BLOCK != 0 { counts[2] += n as i32; }
        if flags & crate::surface::F_FLUID != 0 {
            counts[1] += n as i32;
            if flags & crate::surface::F_TICK_FLUID != 0 { counts[3] += n as i32; }
        }
    }
    unsafe { std::ptr::copy_nonoverlapping(counts.as_ptr(), out.add(4 + 4 * s), 4) };
}

/// Replay the change list per section and write the resulting containers to the `out_sec_*` buffers.
pub unsafe fn build_sections(inp: &SecIn, out: &SecOut, tab: &BlockTable, changes: &[i32]) -> Result<(), i32> {
    let n_sec = inp.count as usize;
    let h = inp.height;
    // bucket changes per section, keeping their order (counting pass, then one flat array)
    let mut start = vec![0usize; n_sec + 1];
    for c in changes.chunks_exact(2) {
        let yrel = c[0] >> 8;
        if yrel < 0 || yrel >= h {
            return Err(ERR_BAD_INPUT);
        }
        start[(yrel >> 4) as usize + 1] += 1;
    }
    for s in 0..n_sec {
        start[s + 1] += start[s];
    }
    let mut fill_at = start.clone();
    let mut flat = crate::scratch::FLAT.take();
    flat.clear();
    flat.resize(changes.len() / 2, (0, 0));
    let r = unsafe { build_from(inp, out, tab, &mut flat, &start, &mut fill_at, changes) };
    crate::scratch::FLAT.set(flat);
    r
}

/// A four-bit section that never grows beyond 16 entries doesn't need a
/// 4096-element unpack/repack pass. Edit the original words in order; if a
/// resize would occur, restart that section via Sim with untouched input.
fn edit_linear(palette: &mut [u32; 16], mut len: usize, data: &mut [u64], changes: &[(u32, u32)]) -> Option<usize> {
    let mut last = (u32::MAX, 0u64);
    for &(pos, value) in changes {
        if last.0 != value {
            let id = match palette[..len].iter().position(|&p| p == value) {
                Some(id) => id,
                None if len == 16 => return None,
                None => {
                    palette[len] = value;
                    len += 1;
                    len - 1
                }
            };
            last = (value, id as u64);
        }
        let word = &mut data[(pos >> 4) as usize];
        let shift = (pos & 15) * 4;
        *word = (*word & !(15u64 << shift)) | (last.1 << shift);
    }
    Some(len)
}

fn linear_histogram(data: &[u64]) -> [u16; 16] {
    let mut counts = [0; 16];
    for &word in data {
        if word == (word & 15) * 0x1111_1111_1111_1111 {
            counts[(word & 15) as usize] += 16;
        } else {
            for i in 0..16 {
                counts[((word >> (4 * i)) & 15) as usize] += 1;
            }
        }
    }
    counts
}

unsafe fn linear(inp: &SecIn, out: &SecOut, tab: &BlockTable, s: usize,
                list: &[(u32, u32)], pal: usize, data: usize) -> Option<usize> {
    unsafe {
        let n = *inp.pal_len.add(s) as usize;
        if *inp.bits.add(s) != 4 || !(1..=16).contains(&n) ||
            pal + 16 > out.pal_cap as usize || data + 256 > out.data_cap as usize {
            return None;
        }
        let mut palette = [0u32; 16];
        let source = inp.pal_ids.add(*inp.pal_off.add(s) as usize).cast::<u32>();
        std::ptr::copy_nonoverlapping(source, palette.as_mut_ptr(), n);
        let source = inp.data.add(*inp.data_off.add(s) as usize);
        std::ptr::copy_nonoverlapping(source, out.data.add(data), 256);
        let words = std::slice::from_raw_parts_mut(out.data.add(data).cast::<u64>(), 256);
        let len = edit_linear(&mut palette, n, words, list)?;
        std::ptr::copy_nonoverlapping(palette.as_ptr(), out.pal.add(pal).cast::<u32>(), len);
        *out.kind.add(s) = SEC_KEEP_CONFIG | (4 << 16);
        *out.pal_off.add(s) = pal as i32;
        *out.pal_len.add(s) = len as i32;
        *out.data_off.add(s) = data as i32;
        write_counts(out.counts, s, tab, &palette[..len], &linear_histogram(words));
        Some(len)
    }
}

const SECTION_CELLS: usize = 4096;

/// SimpleBitStorage keeps each value within its own word, including at
/// non-divisor widths. The old simulator repacks and zeros both kinds of
/// padding; a packed edit must produce the identical words, not just IDs.
#[derive(Clone, Copy)]
struct Packed {
    bits: usize,
    per_word: usize,
    words: usize,
    value_mask: u64,
    full_mask: u64,
}

impl Packed {
    #[inline(always)]
    fn new(bits: usize) -> Self {
        let per_word = 64 / bits;
        Self {
            bits,
            per_word,
            words: SECTION_CELLS.div_ceil(per_word),
            value_mask: u64::MAX >> (64 - bits),
            full_mask: u64::MAX >> (64 - bits * per_word),
        }
    }

    #[inline(always)]
    fn copy_canonical(self, source: &[u64], dest: &mut [u64]) {
        if self.full_mask == u64::MAX {
            dest.copy_from_slice(source);
        } else {
            for (word, &raw) in dest.iter_mut().zip(source) {
                *word = raw & self.full_mask;
            }
        }
        let tail = SECTION_CELLS % self.per_word;
        if tail != 0 {
            dest[self.words - 1] &= u64::MAX >> (64 - self.bits * tail);
        }
    }

    #[inline(always)]
    fn set(self, words: &mut [u64], position: usize, id: u32) {
        let word = position / self.per_word;
        let shift = (position - word * self.per_word) * self.bits;
        words[word] = (words[word] & !(self.value_mask << shift)) | ((u64::from(id) & self.value_mask) << shift);
    }

    /// Count final IDs without expanding the section. A uniform packed word
    /// advances by all its cells once; its padded cells never contribute.
    #[inline(always)]
    fn histogram(self, words: &[u64], counts: &mut [u16; 256]) {
        let repetitions = self.full_mask / self.value_mask;
        let tail = SECTION_CELLS % self.per_word;
        let full_words = if tail != 0 { self.words - 1 } else { self.words };
        for &word in &words[..full_words] {
            let first = word & self.value_mask;
            if word == first * repetitions {
                counts[first as usize] += self.per_word as u16;
            } else {
                let mut word = word;
                for _ in 0..self.per_word {
                    counts[(word & self.value_mask) as usize] += 1;
                    word >>= self.bits;
                }
            }
        }
        if tail != 0 {
            let mut word = words[full_words];
            for _ in 0..tail {
                counts[(word & self.value_mask) as usize] += 1;
                word >>= self.bits;
            }
        }
    }
}

/// Hash palettes that do not resize keep their original ID for every
/// existing value, including values not currently in storage.
unsafe fn stable_hash<const BITS: usize>(
    inp: &SecIn, out: &SecOut, tab: &BlockTable, section: usize,
    list: &[(u32, u32)], pal: usize, data: usize, mut len: usize,
) -> Option<(usize, usize)> {
    let cap = 1 << BITS;
    let packed = Packed::new(BITS);
    if !(1..=cap).contains(&len) || data + packed.words > out.data_cap as usize {
        return None;
    }
    unsafe {
        let mut palette = [0u32; 256];
        let pal_source = inp.pal_ids.add(*inp.pal_off.add(section) as usize).cast::<u32>();
        std::ptr::copy_nonoverlapping(pal_source, palette.as_mut_ptr(), len);
        let words = std::slice::from_raw_parts_mut(out.data.add(data).cast::<u64>(), packed.words);
        let source = std::slice::from_raw_parts(inp.data.add(*inp.data_off.add(section) as usize).cast::<u64>(), packed.words);
        packed.copy_canonical(source, words);
        let mut last = (u32::MAX, 0);
        for &(position, value) in list {
            if last.0 != value {
                let id = match palette[..len].iter().position(|&p| p == value) {
                    Some(id) => id,
                    None if len == cap => return None,
                    None => {
                        palette[len] = value;
                        len += 1;
                        len - 1
                    }
                };
                last = (value, id as u32);
            }
            packed.set(words, position as usize, last.1);
        }
        if pal + len > out.pal_cap as usize {
            return None;
        }
        *out.kind.add(section) = SEC_KEEP_CONFIG | ((BITS as i32) << 16);
        *out.pal_off.add(section) = pal as i32;
        *out.pal_len.add(section) = len as i32;
        *out.data_off.add(section) = data as i32;
        std::ptr::copy_nonoverlapping(palette.as_ptr(), out.pal.add(pal).cast::<u32>(), len);
        if !out.counts.is_null() {
            let mut counts = [0u16; 256];
            packed.histogram(words, &mut counts);
            write_counts(out.counts, section, tab, &palette[..len], &counts);
        }
        Some((len, packed.words))
    }
}

/// The existing global palette has no history-dependent local indexes.
/// This shortcut applies only if the current registry uses the same bit
/// width as the input; Java still receives the original recount sentinel.
unsafe fn stable_global<const WIDTH: usize>(
    inp: &SecIn, out: &SecOut, tab: &BlockTable, section: usize,
    list: &[(u32, u32)], pal: usize, data: usize, bits: usize,
) -> Option<(usize, usize)> {
    let packed = Packed::new(if WIDTH == 0 { bits } else { WIDTH });
    if data + packed.words > out.data_cap as usize {
        return None;
    }
    unsafe {
        let words = std::slice::from_raw_parts_mut(out.data.add(data).cast::<u64>(), packed.words);
        let source = std::slice::from_raw_parts(inp.data.add(*inp.data_off.add(section) as usize).cast::<u64>(), packed.words);
        packed.copy_canonical(source, words);
        let mut last = (u32::MAX, 0);
        for &(position, value) in list {
            if last.0 != value {
                last = (value, value);
            }
            packed.set(words, position as usize, last.1);
        }
        *out.kind.add(section) = SEC_KEEP_CONFIG | ((bits as i32) << 16);
        *out.pal_off.add(section) = pal as i32;
        *out.pal_len.add(section) = 0;
        *out.data_off.add(section) = data as i32;
        write_counts(out.counts, section, tab, &[], &[]);
        Some((0, packed.words))
    }
}

unsafe fn stable_packed(
    inp: &SecIn, out: &SecOut, tab: &BlockTable, section: usize,
    list: &[(u32, u32)], pal: usize, data: usize,
) -> Option<(usize, usize)> {
    unsafe {
        let width = *inp.bits.add(section);
        let len = *inp.pal_len.add(section) as usize;
        if len != 0 {
            match width {
                5 => stable_hash::<5>(inp, out, tab, section, list, pal, data, len),
                6 => stable_hash::<6>(inp, out, tab, section, list, pal, data, len),
                7 => stable_hash::<7>(inp, out, tab, section, list, pal, data, len),
                8 => stable_hash::<8>(inp, out, tab, section, list, pal, data, len),
                _ => None,
            }
        } else if (9..=32).contains(&width) && width as u32 == tab.global_bits {
            let width = width as usize;
            match width {
                14 => stable_global::<14>(inp, out, tab, section, list, pal, data, width),
                15 => stable_global::<15>(inp, out, tab, section, list, pal, data, width),
                16 => stable_global::<16>(inp, out, tab, section, list, pal, data, width),
                _ => stable_global::<0>(inp, out, tab, section, list, pal, data, width),
            }
        } else {
            None
        }
    }
}

unsafe fn build_from(inp: &SecIn, out: &SecOut, tab: &BlockTable, flat: &mut [(u32, u32)], start: &[usize], fill_at: &mut [usize], changes: &[i32]) -> Result<(), i32> {
    let n_sec = inp.count as usize;
    for c in changes.chunks_exact(2) {
        let packed = c[0];
        let col = (packed & 255) as u32;
        let yrel = packed >> 8;
        let s = (yrel >> 4) as usize;
        let ly = (yrel & 15) as u32;
        flat[fill_at[s]] = ((ly << 8) | ((col >> 4) << 4) | (col & 15), c[1] as u32);
        fill_at[s] += 1;
    }
    let (mut pal_used, mut data_used) = (0usize, 0usize);
    unsafe {
        for s in 0..n_sec {
            let list = &flat[start[s]..start[s + 1]];
            if list.is_empty() {
                *out.kind.add(s) = SEC_UNCHANGED;
                continue;
            }
            if let Some(len) = linear(inp, out, tab, s, list, pal_used, data_used) {
                pal_used += len;
                data_used += 256;
                continue;
            }
            if let Some((pal_len, words)) = stable_packed(inp, out, tab, s, list, pal_used, data_used) {
                pal_used += pal_len;
                data_used += words;
                continue;
            }
            let mut sim = load(inp, s)?;
            for &(index, value) in list {
                let id = sim.id_for(value);
                sim.storage[index as usize] = id;
            }
            // low 16 bits: bits to look the configuration up with (or KEEP), high bits: bits in memory we packed with
            let bits = sim.bits_in_memory(tab.global_bits);
            let lookup = match sim.requested {
                Some(b) => b as i32,
                None => SEC_GLOBAL_KEEP,
            };
            *out.kind.add(s) = lookup | ((bits as i32) << 16);
            // palette
            if pal_used + sim.palette.len() > out.pal_cap as usize {
                return Err(ERR_OVERFLOW);
            }
            *out.pal_off.add(s) = pal_used as i32;
            *out.pal_len.add(s) = sim.palette.len() as i32;
            for (k, &v) in sim.palette.iter().enumerate() {
                *out.pal.add(pal_used + k) = v as i32;
            }
            pal_used += sim.palette.len();
            // storage (SimpleBitStorage packing: values from the low bits up, never spanning two longs)
            *out.data_off.add(s) = data_used as i32;
            let mut histogram = [0u16; 256];
            if bits == 0 {
                histogram[0] = 4096;
            } else {
                let per_long = (64 / bits) as usize;
                let n_longs = 4096usize.div_ceil(per_long);
                if data_used + n_longs > out.data_cap as usize {
                    return Err(ERR_OVERFLOW);
                }
                let out = std::slice::from_raw_parts_mut(out.data.add(data_used) as *mut u64, n_longs);
                let mask = (1u64 << bits) - 1;
                for (li, word) in out.iter_mut().enumerate() {
                    let mut w = 0u64;
                    let start = li * per_long;
                    let end = (start + per_long).min(4096);
                    for i in (start..end).rev() {
                        let id = sim.storage[i];
                        if bits <= 8 { histogram[id as usize] += 1; }
                        w = (w << bits) | (id as u64 & mask);
                    }
                    *word = w;
                }
                data_used += n_longs;
            }
            write_counts(out.counts, s, tab, &sim.palette, &histogram);
        }
    }
    Ok(())
}

#[test]
fn section_counts_skip_air_and_distinguish_ticking_fluids() {
    use crate::surface::{F_AIR, F_FLUID, F_TICK_BLOCK, F_TICK_FLUID};
    let tab = BlockTable {
        flags: vec![F_AIR | F_FLUID | F_TICK_BLOCK, 0, F_FLUID, F_TICK_BLOCK, F_FLUID | F_TICK_FLUID],
        block_of: vec![], hm_flags: vec![], global_bits: 15,
    };
    let mut out = [99; 12];
    unsafe {
        write_counts(out.as_mut_ptr(), 1, &tab, &[0, 1, 2, 3, 4], &[4000, 60, 20, 10, 6]);
        write_counts(out.as_mut_ptr(), 0, &tab, &[], &[]);
    }
    assert_eq!(out, [99, 99, 99, 99, -1, 0, 0, 0, 96, 26, 10, 6]);
}

#[test]
fn packed_edits_match_ordered_ids_and_trigger_resize() {
    let mut palette = [0; 16];
    palette[0] = 92;
    let mut data = [0u64; 256];
    let mut changes = Vec::new();
    let mut want = [0usize; 4096];
    for k in 0..8000 {
        let pos = k * 1093 % 4096;
        let id = (k / 9) % 16;
        changes.push((pos as u32, 92 + id as u32));
        want[pos] = id;
    }
    assert_eq!(edit_linear(&mut palette, 1, &mut data, &changes), Some(16));
    let mut counts = [0; 16];
    for (i, &id) in want.iter().enumerate() {
        assert_eq!((data[i >> 4] >> (4 * (i & 15))) & 15, id as u64);
        assert_eq!(palette[id], 92 + id as u32);
        counts[id] += 1;
    }
    assert_eq!(linear_histogram(&data), counts);
    assert_eq!(edit_linear(&mut palette, 16, &mut data, &[(4095, 200)]), None);
}

#[test]
fn packed_reuse_takes_stable_storage_and_defers_real_growth_or_width_changes() {
    let mut tab = BlockTable {
        flags: vec![0; 4096],
        block_of: vec![],
        hm_flags: vec![],
        global_bits: 15,
    };
    let input_words = [0; 2048];
    let input_palette: Vec<i32> = (0..256).collect();
    let mut c = [0; 8];
    let (mut kind, mut off, mut len, mut d) = (0, 0, 0, 0);
    let mut p = [0; 256];
    let mut w = [0; 2048];
    let out = SecOut {
        counts: c.as_mut_ptr(),
        kind: &mut kind,
        pal_off: &mut off,
        pal_len: &mut len,
        data_off: &mut d,
        pal: p.as_mut_ptr(),
        pal_cap: p.len() as i32,
        data: w.as_mut_ptr(),
        data_cap: w.len() as i32,
    };
    let base = SecIn {
        count: 1,
        height: 16,
        bits: &8,
        pal_off: &0,
        pal_len: &256,
        data_off: &0,
        pal_ids: input_palette.as_ptr(),
        data: input_words.as_ptr(),
    };
    unsafe {
        assert_eq!(stable_packed(&base, &out, &tab, 0, &[(4095, 127)], 0, 0), Some((256, 512)));
        assert_eq!(stable_packed(&base, &out, &tab, 0, &[(4095, 3000)], 0, 0), None);
        let global = SecIn { bits: &15, pal_len: &0, ..base };
        assert_eq!(stable_packed(&global, &out, &tab, 0, &[(4095, 127)], 0, 0), Some((0, 1024)));
        tab.global_bits = 16;
        assert_eq!(stable_packed(&global, &out, &tab, 0, &[(4095, 127)], 0, 0), None);
    }
}
