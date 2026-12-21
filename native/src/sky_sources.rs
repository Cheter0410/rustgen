//! Stock ChunkSkyLightSources::fillFrom; Java keeps the pure voxel-face test.
use std::collections::HashMap;

#[derive(Clone, Copy)]
struct Section<'a> { bits: usize, ids: &'a [i32], words: &'a [i64], empty: bool }

impl Section<'_> {
    fn id(&self, block: usize) -> Option<i32> {
        let index = if self.bits == 0 { 0 } else {
            let per = 64 / self.bits;
            ((self.words[block / per] as u64 >> (block % per * self.bits)) & ((1 << self.bits) - 1)) as usize
        };
        self.ids.get(index).copied().filter(|id| *id >= 0)
    }
}

fn solve(secs: &[Section<'_>], min: i32, air: i32, mut edge: impl FnMut(i32,i32) -> Option<bool>, out: &mut [i32]) -> bool {
    let mut memo = HashMap::new();
    for col in 0..256 {
        let mut above = air;
        out[col] = min - 1;
        'column: for s in (0..secs.len()).rev() {
            let sec = secs[s];
            if sec.empty {
                above = air;
                continue;
            }
            for dy in (0..16).rev() {
                let Some(below) = sec.id(col + 256 * dy) else { return false };
                let pair = (above, below);
                let stopped = match memo.get(&pair) {
                    Some(&value) => value,
                    None => {
                        let Some(value) = edge(above,below) else { return false; };
                        memo.insert(pair,value);
                        value
                    }
                };
                if stopped {
                    out[col] = min + (s * 16 + dy) as i32 + 1;
                    break 'column;
                }
                above = below;
            }
        }
    }
    true
}

type Edge = extern "C" fn(above: i32, below: i32) -> i32;

#[unsafe(no_mangle)]
pub unsafe extern "C" fn wg_stock_sky_initial_sources_v1(
    count: i32, highest: i32, min_y: i32, air: i32,
    bits: *const i32, offsets: *const i32, lengths: *const i32, word_offsets: *const i32, empty: *const i32,
    palette: *const i32, palette_len: i32, data: *const i64, data_len: i32, result: *mut i32, edge: Option<Edge>,
) -> i32 {
    let Some(edge) = edge else { return -1; };
    if !(1..=64).contains(&count) || !(-1..count).contains(&highest)
        || !(-4096..=4096).contains(&min_y) || air<0
        || !(1..=16384).contains(&palette_len) || !(0..=262144).contains(&data_len)
        || [bits,offsets,lengths,word_offsets,empty,palette,result.cast_const()].iter().any(|p| p.is_null()) || data.is_null()
    { return -1; }
    let palette = unsafe { std::slice::from_raw_parts(palette, palette_len as usize) };
    let data = unsafe { std::slice::from_raw_parts(data, data_len as usize) };
    let mut secs = Vec::with_capacity((highest+1) as usize);
    for s in 0..(highest+1) as usize {
        let b=unsafe{*bits.add(s)};
        let off=unsafe{*offsets.add(s)};
        let len=unsafe{*lengths.add(s)};
        let d=unsafe{*word_offsets.add(s)};
        if !matches!(b,0|4..=8) || off<0 || d<0 || !(1..=(1<<b)).contains(&len) { return -1; }
        let words = if b==0 {0} else {4096usize.div_ceil(64 / b as usize)};
        let Some(ids)=palette.get(off as usize..off as usize+len as usize) else { return -1; };
        let Some(raw)=data.get(d as usize..d as usize+words) else { return -1; };
        secs.push(Section{bits:b as usize,ids,words:raw,empty:unsafe{*empty.add(s)}!=0});
    }
    let out=unsafe{std::slice::from_raw_parts_mut(result,256)};
    if solve(&secs,min_y,air,|a,b| match edge(a,b){0=>Some(false),1=>Some(true),_=>None},out) { 0 } else { -1 }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn pending_air_crosses_empty_sections_and_caches_pure_edge_pairs() {
        let mut out=[-99;256];
        let secs=[
            Section{bits:0,ids:&[9],words:&[],empty:false},
            Section{bits:0,ids:&[7],words:&[],empty:true},
            Section{bits:0,ids:&[8],words:&[],empty:false},
        ];
        let mut calls=vec![];
        assert!(solve(&secs,-64,1,|a,b|{calls.push((a,b));Some(b==9)},&mut out));
        assert_eq!(calls,[(1,8),(8,8),(1,9)]);
        assert_eq!(out,[-48;256]);
    }

    #[test]
    fn failed_edge_does_not_produce_a_complete_result() {
        let mut out=[-99;256];
        let s=Section{bits:0,ids:&[7],words:&[],empty:false};
        assert!(!solve(&[s],0,1,|_,_|None,&mut out));
        assert_eq!(out[1],-99);
    }
}
