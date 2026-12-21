//! Offline replay of recorded chunks (see `rustgen::record`): bit-exact check + benchmark of the Rust code alone.
//! usage: replay <dir> [rounds]   (rounds > 0: also time `rounds` passes over all chunks)

use std::cell::RefCell;
use std::collections::HashMap;
use std::path::Path;
use std::rc::Rc;
use rustgen::fill::FillInput;
use rustgen::program::Program;
use rustgen::record::{Blobs, CallRec};
use rustgen::surface::{BLOCKS, BlockTable, OP_DENSITY_SLAB, SurfaceInput};

struct Replay {
    calls: HashMap<(i32, i32, i32, i32, i32), CallRec>,
    slabs: Vec<f32>,
    cb_out: *mut f64,
    dens: Vec<*mut f32>,
    dens_size: [i32; 3],
    missing: u64,
}

thread_local! {
    static R: RefCell<Option<Replay>> = const { RefCell::new(None) };
}

extern "C" fn replay_cb(op: i32, a: i32, b: i32, c: i32, d: i32) -> f64 {
    R.with(|r| {
        let mut r = r.borrow_mut();
        let r = r.as_mut().unwrap();
        let Some(cr) = r.calls.get(&(op, a, b, c, d)).copied() else {
            r.missing += 1;
            return 0.0;
        };
        for k in 0..4 {
            unsafe { *r.cb_out.add(k) = cr.out[k] };
        }
        if op == OP_DENSITY_SLAB {
            let [sx, sy, sz] = r.dens_size;
            let p = r.dens[a as usize];
            let y0 = b * 16;
            let y1 = (y0 + 16).min(sy);
            let mut i = cr.slab_off as usize;
            for rz in 0..sz {
                for rx in 0..sx {
                    for ry in y0..y1 {
                        unsafe { *p.add((ry + (rx + rz * sx) * sy) as usize) = r.slabs[i] };
                        i += 1;
                    }
                }
            }
        }
        cr.ret
    })
}

/// Output buffers + all owned input arrays of one chunk.
struct Bufs {
    i32s: Vec<Vec<i32>>,
    i64s: Vec<Vec<i64>>,
    f32s: Vec<Vec<f32>>,
    ptrs: Vec<Vec<*const f32>>,
    cb_out: Vec<f64>,
}

impl Bufs {
    fn new() -> Self {
        Bufs { i32s: Vec::new(), i64s: Vec::new(), f32s: Vec::new(), ptrs: Vec::new(), cb_out: vec![0.0; 4] }
    }
    fn i(&mut self, v: Vec<i32>) -> *mut i32 {
        let mut v = v;
        if v.is_empty() {
            v.push(0);
        }
        self.i32s.push(v);
        self.i32s.last_mut().unwrap().as_mut_ptr()
    }
    fn l(&mut self, v: Vec<i64>) -> *mut i64 {
        let mut v = v;
        if v.is_empty() {
            v.push(0);
        }
        self.i64s.push(v);
        self.i64s.last_mut().unwrap().as_mut_ptr()
    }
}

fn load_struct<T>(b: &Blobs) -> T {
    let raw: Vec<u8> = b.get("struct");
    assert_eq!(raw.len(), std::mem::size_of::<T>(), "struct size changed since recording");
    unsafe { std::ptr::read_unaligned(raw.as_ptr() as *const T) }
}

fn set_replay(b: &Blobs, cb_out: *mut f64, dens: Vec<*mut f32>, dens_size: [i32; 3]) {
    let calls: Vec<CallRec> = b.get("calls");
    let map = calls.into_iter().map(|c| ((c.op, c.a, c.b, c.c, c.d), c)).collect();
    R.with(|r| *r.borrow_mut() = Some(Replay { calls: map, slabs: b.get("slabs"), cb_out, dens, dens_size, missing: 0 }));
}

fn take_missing() -> u64 {
    R.with(|r| r.borrow_mut().take().map(|r| r.missing).unwrap_or(0))
}

/// Section outputs in the recorded (compacted) form.
unsafe fn sec_out(count: i32, kind: *const i32, pal_off: *const i32, pal_len: *const i32, data_off: *const i32, pal: *const i32, data: *const i64) -> (Vec<i32>, Vec<i32>, Vec<i64>) {
    let n = count as usize;
    let k: Vec<i32> = unsafe { std::slice::from_raw_parts(kind, n) }.to_vec();
    let mut pals = Vec::new();
    let mut datas = Vec::new();
    for s in 0..n {
        if k[s] == -1 {
            continue;
        }
        unsafe {
            pals.extend_from_slice(std::slice::from_raw_parts(pal.add(*pal_off.add(s) as usize), *pal_len.add(s) as usize));
            let bits = (k[s] >> 16) as usize;
            if bits > 0 {
                datas.extend_from_slice(std::slice::from_raw_parts(data.add(*data_off.add(s) as usize), 4096usize.div_ceil(64 / bits)));
            }
        }
    }
    (k, pals, datas)
}

struct Case {
    kind: &'static str,
    name: String,
    blobs: Blobs,
    prog: Option<Rc<Program>>,
}

/// Run one case; returns (ok, nanos of the native call alone).
fn run_case(c: &Case, check: bool) -> (Result<(), String>, u128) {
    let b = &c.blobs;
    let mut bufs = Bufs::new();
    let secs = |bufs: &mut Bufs| -> [*mut i32; 5] {
        [bufs.i(b.get("sec_bits")), bufs.i(b.get("sec_pal_off")), bufs.i(b.get("sec_pal_len")), bufs.i(b.get("sec_data_off")), bufs.i(b.get("pal_ids"))]
    };
    let err: RefCell<Vec<String>> = RefCell::new(Vec::new());
    let cmp = |name: &str, got: &[i32]| {
        if check {
            if !b.has(name) {
                err.borrow_mut().push(format!("missing reference output {name}"));
                return;
            }
            let want: Vec<i32> = b.get(name);
            if want[..] != *got {
                err.borrow_mut().push(format!("{name} differs (len {} vs {})", want.len(), got.len()));
            }
        }
    };
    let ns;
    let ret;
    if c.kind == "surface" {
        let mut s: SurfaceInput = load_struct(b);
        let [bits, po, pl, dof, pal] = secs(&mut bufs);
        s.sec_bits = bits;
        s.sec_pal_off = po;
        s.sec_pal_len = pl;
        s.sec_data_off = dof;
        s.pal_ids = pal;
        s.data = bufs.l(b.get("data"));
        s.heightmap = bufs.i(b.get("heightmap"));
        s.surface_depth = bufs.i(b.get("surface_depth"));
        s.possible_biomes = bufs.i(b.get("possible_biomes"));
        s.random_seeds = bufs.l(b.get("random_seeds"));
        s.clay_bands = bufs.i(b.get("clay_bands"));
        s.hm_types = bufs.i(b.get("hm_types"));
        s.hm_values = bufs.i(b.get("hm_values"));
        let dn: Vec<u8> = b.get("dens_null");
        let vol = (s.dens_size_x * s.dens_size_y * s.dens_size_z).max(0) as usize;
        let mut dens = Vec::new();
        for &n in &dn {
            if n != 0 {
                dens.push(std::ptr::null_mut());
            } else {
                bufs.f32s.push(vec![0.0; vol.max(1)]);
                dens.push(bufs.f32s.last_mut().unwrap().as_mut_ptr());
            }
        }
        bufs.ptrs.push(dens.iter().map(|p| *p as *const f32).collect());
        s.dens_ptrs = bufs.ptrs.last().unwrap().as_ptr();
        s.out_changes = bufs.i(vec![0; s.out_changes_cap.max(0) as usize]);
        if !s.out_final.is_null() {
            s.out_final = bufs.i(vec![0; 256 * s.height as usize]);
        }
        if !s.out_heightmap.is_null() {
            s.out_heightmap = bufs.i(vec![0; 256]);
        }
        if !s.out_sec_kind.is_null() {
            let n = s.section_count as usize;
            s.out_sec_kind = bufs.i(vec![0; n]);
            s.out_sec_pal_off = bufs.i(vec![0; n]);
            s.out_sec_pal_len = bufs.i(vec![0; n]);
            s.out_sec_data_off = bufs.i(vec![0; n]);
            s.out_pal = bufs.i(vec![0; s.out_pal_cap.max(0) as usize]);
            s.out_data = bufs.l(vec![0; s.out_data_cap.max(0) as usize]);
        }
        if !s.out_pp.is_null() {
            s.out_pp = bufs.i(vec![0; s.out_pp_cap.max(0) as usize]);
        }
        if !s.out_counts.is_null() {
            s.out_counts = bufs.i(vec![0; 4 + 4 * s.section_count as usize]);
        }
        s.callback = replay_cb;
        s.cb_out = bufs.cb_out.as_mut_ptr();
        set_replay(b, bufs.cb_out.as_mut_ptr(), dens, [s.dens_size_x, s.dens_size_y, s.dens_size_z]);
        let t = std::time::Instant::now();
        ret = unsafe { rustgen::surface::build_with_veins(c.prog.as_ref().unwrap(), &s, std::ptr::null(), b.has("legacy"), std::ptr::null()) };
        ns = t.elapsed().as_nanos();
        if check && ret >= 0 {
            unsafe {
                cmp("o_changes", std::slice::from_raw_parts(s.out_changes, 2 * ret as usize));
                cmp("o_hm_values", std::slice::from_raw_parts(s.hm_values, 256 * s.hm_count.max(0) as usize));
                if !s.out_heightmap.is_null() {
                    cmp("o_heightmap", std::slice::from_raw_parts(s.out_heightmap, 256));
                }
                if !s.out_counts.is_null() {
                    cmp("o_pp", std::slice::from_raw_parts(s.out_pp, *s.out_counts as usize));
                }
                if !s.out_sec_kind.is_null() {
                    let (k, p, d) = sec_out(s.section_count, s.out_sec_kind, s.out_sec_pal_off, s.out_sec_pal_len, s.out_sec_data_off, s.out_pal, s.out_data);
                    cmp("o_sec_kind", &k);
                    cmp("o_pal", &p);
                    if check && b.get::<i64>("o_data") != d {
                        err.borrow_mut().push("o_data differs".into());
                    }
                }
            }
        }
    } else {
        let mut f: FillInput = load_struct(b);
        let [bits, po, pl, dof, pal] = secs(&mut bufs);
        f.sec_bits = bits;
        f.sec_pal_off = po;
        f.sec_pal_len = pl;
        f.sec_data_off = dof;
        f.pal_ids = pal;
        f.data = bufs.l(b.get("data"));
        bufs.f32s.push(b.get("density"));
        f.density = bufs.f32s.last().unwrap().as_ptr();
        f.hm_types = bufs.i(b.get("hm_types"));
        f.hm_values = bufs.i(b.get("hm_values"));
        let n = f.section_count as usize;
        f.out_sec_kind = bufs.i(vec![0; n]);
        f.out_sec_pal_off = bufs.i(vec![0; n]);
        f.out_sec_pal_len = bufs.i(vec![0; n]);
        f.out_sec_data_off = bufs.i(vec![0; n]);
        f.out_pal = bufs.i(vec![0; f.out_pal_cap.max(0) as usize]);
        f.out_data = bufs.l(vec![0; f.out_data_cap.max(0) as usize]);
        f.out_pp = bufs.i(vec![0; f.out_pp_cap.max(0) as usize]);
        f.out_counts = bufs.i(vec![0; 4 + 4 * f.section_count as usize]);
        f.callback = replay_cb;
        f.cb_out = bufs.cb_out.as_mut_ptr();
        set_replay(b, bufs.cb_out.as_mut_ptr(), Vec::new(), [0; 3]);
        let t = std::time::Instant::now();
        ret = unsafe { rustgen::fill::fill(&f) };
        ns = t.elapsed().as_nanos();
        if check && ret >= 0 {
            unsafe {
                cmp("o_hm_values", std::slice::from_raw_parts(f.hm_values, 512));
                cmp("o_pp", std::slice::from_raw_parts(f.out_pp, *f.out_counts as usize));
                cmp("o_counts", std::slice::from_raw_parts(f.out_counts, 2));
                let (k, p, d) = sec_out(f.section_count, f.out_sec_kind, f.out_sec_pal_off, f.out_sec_pal_len, f.out_sec_data_off, f.out_pal, f.out_data);
                cmp("o_sec_kind", &k);
                cmp("o_pal", &p);
                if b.get::<i64>("o_data") != d {
                    err.borrow_mut().push("o_data differs".into());
                }
            }
        }
    }
    let missing = take_missing();
    if check {
        cmp("o_ret", &[ret]);
        if missing > 0 {
            err.borrow_mut().push(format!("{missing} unrecorded callbacks"));
        }
    }
    let err = err.into_inner();
    (if err.is_empty() { Ok(()) } else { Err(err.join(", ")) }, ns)
}

fn main() {
    let args: Vec<String> = std::env::args().collect();
    let dir = Path::new(args.get(1).expect("usage: replay <dir> [rounds]"));
    let rounds: usize = args.get(2).map(|s| s.parse().expect("invalid round count")).unwrap_or(0);
    let filter = args.get(3).cloned().unwrap_or_default();
    if filter == "noise" {
        return noise_replay(dir, rounds);
    }
    let bl = Blobs::read(&dir.join("blocks.wgr")).expect("blocks.wgr");
    let flags: Vec<u8> = bl.get("flags");
    let n = flags.len();
    let global_bits = if n <= 1 { 0 } else { usize::BITS - (n - 1).leading_zeros() };
    let _ = BLOCKS.set(BlockTable { flags, block_of: bl.get("block_of"), hm_flags: bl.get("hm_flags"), global_bits });

    // As on the server, identical material programs share the per-program specialisation cache.
    let mut progs: HashMap<(Vec<i32>, Vec<u64>), Rc<Program>> = HashMap::new();
    let mut cases = Vec::new();
    let mut names: Vec<_> = std::fs::read_dir(dir).unwrap().filter_map(|e| e.ok()).map(|e| e.file_name().to_string_lossy().to_string()).collect();
    names.sort();
    for name in names {
        let kind = if name.starts_with("surface-") {
            "surface"
        } else if name.starts_with("fill-") {
            "fill"
        } else {
            continue;
        };
        if !filter.is_empty() && kind != filter {
            continue;
        }
        let blobs = Blobs::read(&dir.join(&name)).unwrap();
        let mut prog = None;
        if kind == "surface" {
            let code: Vec<i32> = blobs.get("prog_code");
            let consts: Vec<f64> = blobs.get("prog_consts");
            let key = (code.clone(), consts.iter().map(|c| c.to_bits()).collect::<Vec<u64>>());
            prog = Some(progs.entry(key).or_insert_with(|| {
                Rc::new(Program::parse(&code, &consts).expect("program parse"))
            }).clone());
        }
        cases.push(Case { kind, name, blobs, prog });
    }
    if cases.is_empty() {
        eprintln!("no matching cases in {} (filter: {filter:?})", dir.display());
        std::process::exit(1);
    }
    let (mut ok, mut bad) = (0, 0);
    for c in &cases {
        match run_case(c, true).0 {
            Ok(()) => ok += 1,
            Err(e) => {
                bad += 1;
                if bad <= 10 {
                    println!("MISMATCH {}: {}", c.name, e);
                }
            }
        }
    }
    println!("check: {ok} ok, {bad} mismatched ({} cases)", cases.len());
    if bad != 0 {
        std::process::exit(1);
    }
    if rounds > 0 {
        for kind in ["surface", "fill"] {
            let sel: Vec<&Case> = cases.iter().filter(|c| c.kind == kind).collect();
            if sel.is_empty() {
                continue;
            }
            let mut times = Vec::with_capacity(rounds);
            for _ in 0..rounds {
                let mut total = 0u128;
                for c in &sel {
                    total += run_case(c, false).1;
                }
                times.push(total as f64 / 1000.0 / sel.len() as f64);
            }
            times.sort_by(f64::total_cmp);
            let median = (times[(rounds - 1) / 2] + times[rounds / 2]) / 2.0;
            println!("bench {kind}: {:.1} us/chunk (best of {rounds} rounds over {} chunks), median {median:.1}", times[0], sel.len());
            if kind == "fill" {
                use std::sync::atomic::Ordering::Relaxed;
                let st = &rustgen::surface::STATS;
                let n = st[16].load(Relaxed).max(1) as f64;
                println!("  fill loop {:.1} us, build {:.1} us per call", st[14].load(Relaxed) as f64 / 1000.0 / n, st[15].load(Relaxed) as f64 / 1000.0 / n);
            }
        }
    }
}

/// Replays recorded `NoiseStack.addToVolume` calls: bit-exact check against the recorded output + benchmark.
fn noise_replay(dir: &Path, rounds: usize) {
    use rustgen::noise::{Stack, Volume};
    let mut stacks: HashMap<u64, Stack> = HashMap::new();
    struct Call {
        id: u64,
        vol: Volume,
        scales: Vec<f64>,
        amp: f32,
        before: Vec<f32>,
        after: Vec<f32>,
    }
    let mut calls = Vec::new();
    let mut names: Vec<_> = std::fs::read_dir(dir).unwrap().filter_map(|e| e.ok()).map(|e| e.file_name().to_string_lossy().to_string()).collect();
    names.sort();
    for name in &names {
        if let Some(id) = name.strip_prefix("noise-stack-").and_then(|s| s.strip_suffix(".wgr")) {
            let b = Blobs::read(&dir.join(name)).unwrap();
            let n = b.get::<u32>("n")[0] as usize;
            let (perms, doubles, amps, kinds) = (b.get::<u8>("perms"), b.get::<f64>("doubles"), b.get::<f32>("amps"), b.get::<u8>("kinds"));
            let st = unsafe { rustgen::noise::new_stack(n, perms.as_ptr(), doubles.as_ptr(), amps.as_ptr(), kinds.as_ptr()) };
            stacks.insert(u64::from_str_radix(id, 16).unwrap(), st);
        } else if name.starts_with("noise-calls-") {
            let b = Blobs::read(&dir.join(name)).unwrap();
            let mut k = 0;
            while b.has(&format!("{k}.id")) {
                let v: Vec<i32> = b.get(&format!("{k}.vol"));
                calls.push(Call {
                    id: b.get::<u64>(&format!("{k}.id"))[0],
                    vol: Volume { size: [v[0], v[1], v[2]], min: [v[3], v[4], v[5]], step: [v[6], v[7], v[8]] },
                    scales: b.get(&format!("{k}.scales")),
                    amp: b.get::<f32>(&format!("{k}.amp"))[0],
                    before: b.get(&format!("{k}.before")),
                    after: b.get(&format!("{k}.after")),
                });
                k += 1;
            }
        }
    }
    let points: usize = calls.iter().map(|c| c.before.len()).sum();
    let layers: usize = calls.iter().map(|c| stacks[&c.id].layers.len() * c.before.len()).sum();
    let mut sizes: HashMap<[i32; 3], usize> = HashMap::new();
    for c in &calls {
        *sizes.entry(c.vol.size).or_default() += 1;
    }
    let mut sizes: Vec<_> = sizes.into_iter().collect();
    sizes.sort_by_key(|e| std::cmp::Reverse(e.1));
    println!("{} stacks, {} calls, {} points, {} layer-points; top volume sizes: {:?}", stacks.len(), calls.len(), points, layers, &sizes[..sizes.len().min(6)]);
    let (mut ok, mut bad) = (0, 0);
    let mut buf = Vec::new();
    for c in &calls {
        buf.clear();
        buf.extend_from_slice(&c.before);
        stacks[&c.id].add_to_volume(&mut buf, &c.vol, c.scales[0], c.scales[1], c.amp);
        if buf.len() != c.after.len() {
            eprintln!("noise output length mismatch: {} vs {}", buf.len(), c.after.len());
            std::process::exit(1);
        }
        if buf.iter().zip(&c.after).all(|(a, b)| a.to_bits() == b.to_bits()) {
            ok += 1;
        } else {
            bad += 1;
            if bad <= 5 {
                let i = buf.iter().zip(&c.after).position(|(a, b)| a.to_bits() != b.to_bits()).unwrap();
                println!("MISMATCH call {:?} {:?} at {i}: {} vs {}", c.vol.size, c.vol.step, buf[i], c.after[i]);
            }
        }
    }
    println!("check: {ok} ok, {bad} mismatched ({} cases)", calls.len());
    if bad != 0 || calls.is_empty() {
        std::process::exit(1);
    }
    if let Ok(path) = std::env::var("NOISE_EXPORT") {
        // flat little-endian dump for the Java harness: stacks, then calls
        let mut o: Vec<u8> = Vec::new();
        let ids: Vec<u64> = { let mut v: Vec<u64> = stacks.keys().copied().collect(); v.sort(); v };
        o.extend((ids.len() as i32).to_le_bytes());
        for id in &ids {
            let st = &stacks[id];
            o.extend(id.to_le_bytes());
            o.extend((st.layers.len() as i32).to_le_bytes());
            for l in &st.layers {
                o.extend_from_slice(&l.perms);
                for d in l.offset { o.extend(d.to_le_bytes()); }
                o.extend(l.frequency.to_le_bytes());
                o.extend(l.amplitude.to_le_bytes());
                o.push(l.smear.is_some() as u8);
                o.extend(l.smear.unwrap_or(0.0).to_le_bytes());
            }
        }
        o.extend((calls.len() as i32).to_le_bytes());
        for c in &calls {
            o.extend(c.id.to_le_bytes());
            for a in [c.vol.size, c.vol.min, c.vol.step] { for x in a { o.extend(x.to_le_bytes()); } }
            o.extend(c.scales[0].to_le_bytes());
            o.extend(c.scales[1].to_le_bytes());
            o.extend(c.amp.to_le_bytes());
            for f in &c.before { o.extend(f.to_le_bytes()); }
            for f in &c.after { o.extend(f.to_le_bytes()); }
        }
        std::fs::write(&path, o).unwrap();
        println!("exported to {path}");
    }
    if std::env::var("NOISE_STATS").is_ok() {
        let mut hist = [0usize; 6];
        for c in &calls {
            for l in &stacks[&c.id].layers {
                let d = (c.vol.step[1] as f64 * c.scales[1] * l.frequency).abs();
                let b = if d >= 1.0 { 0 } else if d >= 0.5 { 1 } else if d >= 0.25 { 2 } else if d >= 0.125 { 3 } else if d >= 0.0625 { 4 } else { 5 };
                hist[b] += c.before.len();
            }
        }
        println!("y-step in lattice units (layer-points): >=1: {} >=.5: {} >=.25: {} >=.125: {} >=1/16: {} smaller: {}", hist[0], hist[1], hist[2], hist[3], hist[4], hist[5]);
    }
    let mut best = u128::MAX;
    for _ in 0..rounds {
        let t = std::time::Instant::now();
        for c in &calls {
            buf.clear();
            buf.extend_from_slice(&c.before);
            stacks[&c.id].add_to_volume(&mut buf, &c.vol, c.scales[0], c.scales[1], c.amp);
        }
        std::hint::black_box(&buf);
        best = best.min(t.elapsed().as_nanos());
    }
    if let Ok(t) = std::env::var("NOISE_THREADS") {
        // same work on t threads at once (SMT contention like in the server)
        let t: usize = t.parse().unwrap();
        let (calls, stacks) = (&calls, &stacks);
        let per = std::thread::scope(|sc| {
            let hs: Vec<_> = (0..t)
                .map(|_| {
                    sc.spawn(move || {
                        let mut buf = Vec::new();
                        let mut best = u128::MAX;
                        for _ in 0..rounds.max(1) {
                            let st = std::time::Instant::now();
                            for c in calls {
                                buf.clear();
                                buf.extend_from_slice(&c.before);
                                stacks[&c.id].add_to_volume(&mut buf, &c.vol, c.scales[0], c.scales[1], c.amp);
                            }
                            std::hint::black_box(&buf);
                            best = best.min(st.elapsed().as_nanos());
                        }
                        best
                    })
                })
                .collect();
            hs.into_iter().map(|h| h.join().unwrap()).collect::<Vec<_>>()
        });
        let avg = per.iter().sum::<u128>() as f64 / per.len() as f64;
        println!("bench noise x{t} threads: {:.2} ns/layer-point, {:.0} ns/call per thread", avg / layers as f64, avg / calls.len() as f64);
    }
    if rounds > 0 {
        println!("bench noise: {:.2} ns/layer-point, {:.0} ns/call (best of {rounds})", best as f64 / layers as f64, best as f64 / calls.len() as f64);
    }
}
