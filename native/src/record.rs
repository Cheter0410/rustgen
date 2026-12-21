//! Record / replay of real chunks for offline testing and benchmarking.
//!
//! Recording (server side): set `RUSTGEN_RECORD=<dir>` (and optionally `RUSTGEN_RECORD_N`, default 400 chunks per
//! kind) in the server's environment. The first N surface and N fill calls are written to `<dir>/surface-<i>.wgr` /
//! `<dir>/fill-<i>.wgr`, plus `<dir>/blocks.wgr` (the block table). Each file holds the raw input struct, every
//! array it points to, every callback answer (including the density slabs Java writes into native buffers) and the
//! output native produced. Recorded outputs come from a build verified bit-exact against Java.
//!
//! Replay (`cargo run --release --bin replay -- <dir> [bench-rounds]`) rebuilds the inputs, answers callbacks from the
//! recording (looked up by arguments, so evaluation order may change), and compares every output byte.

use crate::fill::FillInput;
use crate::program::Program;
use crate::surface::{BLOCKS, Callback, OP_DENSITY_SLAB, SurfaceInput};
use std::cell::RefCell;
use std::collections::HashMap;
use std::io::{Read, Write};
use std::sync::atomic::{AtomicU32, Ordering};
use std::sync::{Mutex, OnceLock};

// ---------------------------------------------------------------------------------------------------------------
// file format: "WGR1", then blobs: [name_len u8][name][count u64][bytes...] until EOF. Element type is implied by name.
// ---------------------------------------------------------------------------------------------------------------

#[derive(Default)]
pub struct Blobs {
    pub map: HashMap<String, Vec<u8>>,
}

impl Blobs {
    pub fn put<T: Copy>(&mut self, name: &str, data: &[T]) {
        let bytes = unsafe { std::slice::from_raw_parts(data.as_ptr() as *const u8, std::mem::size_of_val(data)) };
        self.map.insert(name.to_string(), bytes.to_vec());
    }

    pub unsafe fn put_raw<T: Copy>(&mut self, name: &str, ptr: *const T, count: usize) {
        if ptr.is_null() || count == 0 {
            self.map.insert(name.to_string(), Vec::new());
        } else {
            self.put(name, unsafe { std::slice::from_raw_parts(ptr, count) });
        }
    }

    pub fn get<T: Copy + Default>(&self, name: &str) -> Vec<T> {
        let b = self.map.get(name).unwrap_or_else(|| panic!("blob {name} missing"));
        let n = b.len() / std::mem::size_of::<T>();
        let mut v = vec![T::default(); n];
        unsafe { std::ptr::copy_nonoverlapping(b.as_ptr(), v.as_mut_ptr() as *mut u8, n * std::mem::size_of::<T>()) };
        v
    }

    pub fn has(&self, name: &str) -> bool {
        self.map.contains_key(name)
    }

    pub fn write(&self, path: &std::path::Path) -> std::io::Result<()> {
        let mut out = Vec::new();
        out.extend_from_slice(b"WGR1");
        let mut keys: Vec<&String> = self.map.keys().collect();
        keys.sort();
        for k in keys {
            let v = &self.map[k];
            out.push(k.len() as u8);
            out.extend_from_slice(k.as_bytes());
            out.extend_from_slice(&(v.len() as u64).to_le_bytes());
            out.extend_from_slice(v);
        }
        std::fs::File::create(path)?.write_all(&out)
    }

    pub fn read(path: &std::path::Path) -> std::io::Result<Blobs> {
        let mut buf = Vec::new();
        std::fs::File::open(path)?.read_to_end(&mut buf)?;
        if &buf[..4] != b"WGR1" {
            return Err(std::io::Error::other("bad magic"));
        }
        let mut b = Blobs::default();
        let mut p = 4;
        while p < buf.len() {
            let nl = buf[p] as usize;
            p += 1;
            let name = String::from_utf8_lossy(&buf[p..p + nl]).to_string();
            p += nl;
            let len = u64::from_le_bytes(buf[p..p + 8].try_into().unwrap()) as usize;
            p += 8;
            b.map.insert(name, buf[p..p + len].to_vec());
            p += len;
        }
        Ok(b)
    }
}

// ---------------------------------------------------------------------------------------------------------------
// recording
// ---------------------------------------------------------------------------------------------------------------

/// One callback answer: args, return value, cb_out[0..4], and for density slabs the slab contents afterwards.
#[derive(Clone, Copy, Default)]
#[repr(C)]
pub struct CallRec {
    pub op: i32,
    pub a: i32,
    pub b: i32,
    pub c: i32,
    pub d: i32,
    pub _pad: i32,
    pub ret: f64,
    pub out: [f64; 4],
    /// offset/length into the "slabs" blob (f32 elements); 0/0 if none
    pub slab_off: u64,
    pub slab_len: u64,
}

struct Rec {
    real: Callback,
    cb_out: *const f64,
    calls: Vec<CallRec>,
    slabs: Vec<f32>,
    // surface density buffers (for OP_DENSITY_SLAB)
    dens: Vec<*const f32>,
    dens_size: [i32; 3],
}

thread_local! {
    static REC: RefCell<Option<Rec>> = const { RefCell::new(None) };
}

struct Config {
    dir: std::path::PathBuf,
    n: u32,
}

fn config() -> Option<&'static Config> {
    static C: OnceLock<Option<Config>> = OnceLock::new();
    C.get_or_init(|| {
        let dir = std::env::var("RUSTGEN_RECORD").ok()?;
        let n = std::env::var("RUSTGEN_RECORD_N").ok().and_then(|s| s.parse().ok()).unwrap_or(400);
        let dir = std::path::PathBuf::from(dir);
        std::fs::create_dir_all(&dir).ok()?;
        Some(Config { dir, n })
    })
    .as_ref()
}

static SURFACE_N: AtomicU32 = AtomicU32::new(0);
static FILL_N: AtomicU32 = AtomicU32::new(0);
static BLOCKS_WRITTEN: AtomicU32 = AtomicU32::new(0);

/// Program sources by id (only kept while recording is enabled).
static PROGRAMS: Mutex<Vec<(u64, Vec<i32>, Vec<f64>)>> = Mutex::new(Vec::new());

pub fn note_program(p: &Program, code: &[i32], consts: &[f64]) {
    if config().is_some() {
        PROGRAMS.lock().unwrap().push((p.id, code.to_vec(), consts.to_vec()));
    }
}

extern "C" fn rec_callback(op: i32, a: i32, b: i32, c: i32, d: i32) -> f64 {
    let (real, cb_out) = REC.with(|r| {
        let r = r.borrow();
        let r = r.as_ref().unwrap();
        (r.real, r.cb_out)
    });
    // the real callback may re-enter native code on this thread (nested chunks are left to Java, so no recording)
    let ret = real(op, a, b, c, d);
    REC.with(|r| {
        let mut r = r.borrow_mut();
        let r = r.as_mut().unwrap();
        let mut cr = CallRec { op, a, b, c, d, ret, ..Default::default() };
        if !cb_out.is_null() {
            for k in 0..4 {
                cr.out[k] = unsafe { *cb_out.add(k) };
            }
        }
        if op == OP_DENSITY_SLAB {
            let [sx, sy, sz] = r.dens_size;
            let p = r.dens[a as usize];
            let y0 = b * 16;
            let y1 = (y0 + 16).min(sy);
            cr.slab_off = r.slabs.len() as u64;
            for rz in 0..sz {
                for rx in 0..sx {
                    for ry in y0..y1 {
                        r.slabs.push(unsafe { *p.add((ry + (rx + rz * sx) * sy) as usize) });
                    }
                }
            }
            cr.slab_len = r.slabs.len() as u64 - cr.slab_off;
        }
        r.calls.push(cr);
    });
    ret
}

fn write_blocks(dir: &std::path::Path) {
    if BLOCKS_WRITTEN.swap(1, Ordering::Relaxed) == 0 {
        if let Some(t) = BLOCKS.get() {
            let mut b = Blobs::default();
            b.put("flags", &t.flags);
            b.put("block_of", &t.block_of);
            b.put("hm_flags", &t.hm_flags);
            let _ = b.write(&dir.join("blocks.wgr"));
        }
    }
}

/// Section input arrays (shared by both kinds).
unsafe fn put_sections(b: &mut Blobs, count: i32, bits: *const i32, pal_off: *const i32, pal_len: *const i32, data_off: *const i32, pal_ids: *const i32, data: *const i64) {
    let n = count as usize;
    let bits_v: Vec<i32> = unsafe { std::slice::from_raw_parts(bits, n) }.to_vec();
    let po: Vec<i32> = unsafe { std::slice::from_raw_parts(pal_off, n) }.to_vec();
    let pl: Vec<i32> = unsafe { std::slice::from_raw_parts(pal_len, n) }.to_vec();
    let dof: Vec<i32> = unsafe { std::slice::from_raw_parts(data_off, n) }.to_vec();
    let pal_total = (0..n).map(|s| (po[s] + pl[s]) as usize).max().unwrap_or(0);
    let data_total = (0..n)
        .map(|s| if bits_v[s] > 0 { dof[s] as usize + 4096usize.div_ceil((64 / bits_v[s]) as usize) } else { 0 })
        .max()
        .unwrap_or(0);
    b.put("sec_bits", &bits_v);
    b.put("sec_pal_off", &po);
    b.put("sec_pal_len", &pl);
    b.put("sec_data_off", &dof);
    unsafe {
        b.put_raw("pal_ids", pal_ids, pal_total);
        b.put_raw("data", data, data_total);
    }
}

/// Section outputs after a successful call.
unsafe fn put_sec_out(b: &mut Blobs, count: i32, kind: *const i32, pal_off: *const i32, pal_len: *const i32, data_off: *const i32, pal: *const i32, data: *const i64) {
    let n = count as usize;
    let k: Vec<i32> = unsafe { std::slice::from_raw_parts(kind, n) }.to_vec();
    b.put("o_sec_kind", &k);
    let mut pals = Vec::new();
    let mut datas = Vec::new();
    for s in 0..n {
        if k[s] == -1 {
            continue;
        }
        unsafe {
            let po = *pal_off.add(s) as usize;
            let pl = *pal_len.add(s) as usize;
            pals.extend_from_slice(std::slice::from_raw_parts(pal.add(po), pl));
            let bits = (k[s] >> 16) as usize;
            if bits > 0 {
                let nl = 4096usize.div_ceil(64 / bits);
                datas.extend_from_slice(std::slice::from_raw_parts(data.add(*data_off.add(s) as usize), nl));
            }
        }
    }
    b.put("o_pal", &pals);
    b.put("o_data", &datas);
}

fn finish(b: &mut Blobs) {
    REC.with(|r| {
        let r = r.borrow_mut().take().unwrap();
        b.put("calls", &r.calls);
        b.put("slabs", &r.slabs);
    });
}

/// Recording wrapper around `surface::build_surface`.
pub unsafe fn surface(prog: &Program, inp: &SurfaceInput, veins: *const crate::surface::VeinPlan, legacy: bool, noises: *const *const crate::noise::Stack) -> i32 {
    let Some(cfg) = config() else { return unsafe { crate::surface::build_with_veins(prog, inp, veins, legacy, noises) } };
    let busy = REC.with(|r| r.borrow().is_some());
    let i = if busy { u32::MAX } else { SURFACE_N.fetch_add(1, Ordering::Relaxed) };
    if i >= cfg.n {
        return unsafe { crate::surface::build_with_veins(prog, inp, veins, legacy, noises) };
    }
    write_blocks(&cfg.dir);
    let mut b = Blobs::default();
    let mut copy: SurfaceInput = unsafe { std::ptr::read(inp) };
    copy.callback = rec_callback;
    unsafe {
        put_sections(&mut b, inp.section_count, inp.sec_bits, inp.sec_pal_off, inp.sec_pal_len, inp.sec_data_off, inp.pal_ids, inp.data);
        b.put_raw("heightmap", inp.heightmap, 256);
        b.put_raw("surface_depth", inp.surface_depth, 256);
        b.put_raw("possible_biomes", inp.possible_biomes, inp.possible_biomes_len.max(0) as usize);
        b.put_raw("random_seeds", inp.random_seeds, 2 * inp.random_slot_count.max(0) as usize);
        b.put_raw("clay_bands", inp.clay_bands, inp.clay_bands_len.max(0) as usize);
        b.put_raw("hm_types", inp.hm_types, inp.hm_count.max(0) as usize);
        b.put_raw("hm_values", inp.hm_values as *const i32, 256 * inp.hm_count.max(0) as usize);
        let dens: Vec<*const f32> = (0..inp.dens_slot_count.max(0) as usize).map(|k| *inp.dens_ptrs.add(k)).collect();
        let null_mask: Vec<u8> = dens.iter().map(|p| p.is_null() as u8).collect();
        b.put("dens_null", &null_mask);
        REC.with(|r| {
            *r.borrow_mut() = Some(Rec {
                real: inp.callback,
                cb_out: inp.cb_out,
                calls: Vec::new(),
                slabs: Vec::new(),
                dens,
                dens_size: [inp.dens_size_x, inp.dens_size_y, inp.dens_size_z],
            })
        });
    }
    b.put("struct", unsafe { std::slice::from_raw_parts(inp as *const SurfaceInput as *const u8, std::mem::size_of::<SurfaceInput>()) });
    if let Some((_, code, consts)) = PROGRAMS.lock().unwrap().iter().find(|e| e.0 == prog.id) {
        b.put("prog_code", code);
        b.put("prog_consts", consts);
    }
    if legacy { b.put("legacy", &[1u8]); }
    let ret = unsafe { crate::surface::build_with_veins(prog, &copy, std::ptr::null(), legacy, std::ptr::null()) };
    finish(&mut b);
    b.put("o_ret", &[ret]);
    if ret >= 0 {
        unsafe {
            b.put_raw("o_changes", inp.out_changes as *const i32, 2 * ret as usize);
            b.put_raw("o_hm_values", inp.hm_values as *const i32, 256 * inp.hm_count.max(0) as usize);
            if !inp.out_heightmap.is_null() {
                b.put_raw("o_heightmap", inp.out_heightmap as *const i32, 256);
            }
            if !inp.out_counts.is_null() {
                b.put_raw("o_pp", inp.out_pp as *const i32, *inp.out_counts as usize);
            }
            if !inp.out_sec_kind.is_null() {
                put_sec_out(&mut b, inp.section_count, inp.out_sec_kind, inp.out_sec_pal_off, inp.out_sec_pal_len, inp.out_sec_data_off, inp.out_pal, inp.out_data);
            }
        }
    }
    let _ = b.write(&cfg.dir.join(format!("surface-{i}.wgr")));
    ret
}

/// Recording wrapper around `fill::fill`.
pub unsafe fn fill(inp: &FillInput) -> i32 {
    let Some(cfg) = config() else { return unsafe { crate::fill::fill(inp) } };
    let busy = REC.with(|r| r.borrow().is_some());
    let i = if busy { u32::MAX } else { FILL_N.fetch_add(1, Ordering::Relaxed) };
    if i >= cfg.n {
        return unsafe { crate::fill::fill(inp) };
    }
    write_blocks(&cfg.dir);
    let mut b = Blobs::default();
    let mut copy: FillInput = unsafe { std::ptr::read(inp) };
    copy.callback = rec_callback;
    unsafe {
        put_sections(&mut b, inp.section_count, inp.sec_bits, inp.sec_pal_off, inp.sec_pal_len, inp.sec_data_off, inp.pal_ids, inp.data);
        b.put_raw("density", inp.density, 256 * inp.vol_size_y.max(0) as usize);
        b.put_raw("hm_types", inp.hm_types, 2);
        b.put_raw("hm_values", inp.hm_values as *const i32, 512);
    }
    REC.with(|r| {
        *r.borrow_mut() = Some(Rec { real: inp.callback, cb_out: inp.cb_out, calls: Vec::new(), slabs: Vec::new(), dens: Vec::new(), dens_size: [0; 3] })
    });
    b.put("struct", unsafe { std::slice::from_raw_parts(inp as *const FillInput as *const u8, std::mem::size_of::<FillInput>()) });
    let ret = unsafe { crate::fill::fill(&copy) };
    finish(&mut b);
    b.put("o_ret", &[ret]);
    if ret >= 0 {
        unsafe {
            b.put_raw("o_hm_values", inp.hm_values as *const i32, 512);
            b.put_raw("o_pp", inp.out_pp as *const i32, *inp.out_counts as usize);
            b.put_raw("o_counts", inp.out_counts as *const i32, 2);
            put_sec_out(&mut b, inp.section_count, inp.out_sec_kind, inp.out_sec_pal_off, inp.out_sec_pal_len, inp.out_sec_data_off, inp.out_pal, inp.out_data);
        }
    }
    let _ = b.write(&cfg.dir.join(format!("fill-{i}.wgr")));
    ret
}

// ---- noise stacks -------------------------------------------------------------------------------------------------
// `noise-stack-<id>.wgr`: the stack parameters (written once per stack); `noise-calls-<t>-<k>.wgr`: batches of
// addToVolume calls with input and output buffers. Limit: RUSTGEN_RECORD_N * 40 calls.

static NOISE_N: AtomicU32 = AtomicU32::new(0);
static NOISE_FILES: AtomicU32 = AtomicU32::new(0);
static NOISE_STACKS: Mutex<Vec<u64>> = Mutex::new(Vec::new());

thread_local! {
    static NOISE_BATCH: RefCell<(Blobs, u32)> = RefCell::new((Blobs::default(), 0));
}

pub fn noise_stack(id: u64, n: usize, perms: &[u8], doubles: &[f64], amps: &[f32], kinds: &[u8]) {
    let Some(cfg) = config() else { return };
    let mut b = Blobs::default();
    b.put("n", &[n as u32]);
    b.put("perms", perms);
    b.put("doubles", doubles);
    b.put("amps", amps);
    b.put("kinds", kinds);
    let _ = b.write(&cfg.dir.join(format!("noise-stack-{id:x}.wgr")));
}

/// Records one call (`before` = buffer before the call, `after` = after).
pub fn noise_call(stack_id: u64, vol: &[i32; 9], scales: [f64; 2], amplitude: f32, before: &[f32], after: &[f32]) {
    let Some(cfg) = config() else { return };
    // RUSTGEN_RECORD_NOISE_EVERY=k: keep every k-th call (spreads the sample over the whole run)
    static EVERY: std::sync::OnceLock<u32> = std::sync::OnceLock::new();
    let every = *EVERY.get_or_init(|| std::env::var("RUSTGEN_RECORD_NOISE_EVERY").ok().and_then(|s| s.parse().ok()).unwrap_or(1).max(1));
    let c = NOISE_N.fetch_add(1, Ordering::Relaxed);
    if c % every != 0 || c / every >= cfg.n * 40 {
        return;
    }
    NOISE_BATCH.with(|nb| {
        let (b, k) = &mut *nb.borrow_mut();
        b.put(&format!("{k}.id"), &[stack_id]);
        b.put(&format!("{k}.vol"), vol);
        b.put(&format!("{k}.scales"), &scales);
        b.put(&format!("{k}.amp"), &[amplitude]);
        b.put(&format!("{k}.before"), before);
        b.put(&format!("{k}.after"), after);
        *k += 1;
        if *k == 256 {
            let f = NOISE_FILES.fetch_add(1, Ordering::Relaxed);
            let _ = b.write(&cfg.dir.join(format!("noise-calls-{f}.wgr")));
            *b = Blobs::default();
            *k = 0;
        }
    });
}

pub fn recording() -> bool {
    config().is_some()
}

pub fn note_noise_stack(id: u64) -> bool {
    let mut s = NOISE_STACKS.lock().unwrap();
    if s.contains(&id) {
        false
    } else {
        s.push(id);
        true
    }
}
