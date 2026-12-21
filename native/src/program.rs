//! The material (surface) rule tree, flattened into an arena.
//!
//! Java serialises the `MaterialRule` tree in prefix order into an `i32` stream (see `ProgramWriter.java`).
//! Doubles (noise thresholds) are passed through a separate constant pool.

pub type RuleId = u32;
pub type CondId = u32;

// Rule tags
pub const R_BLOCK: i32 = 1;
pub const R_BANDLANDS: i32 = 2;
pub const R_SEQUENCE: i32 = 3;
pub const R_CONDITION: i32 = 4;
pub const R_ORE_VEIN: i32 = 5;
// Condition tags
pub const C_BIOME: i32 = 20;
pub const C_NOISE: i32 = 21;
pub const C_VERTICAL_GRADIENT: i32 = 22;
pub const C_Y_ABOVE: i32 = 23;
pub const C_WATER: i32 = 24;
pub const C_TEMPERATURE: i32 = 25;
pub const C_STEEP: i32 = 26;
pub const C_NOT: i32 = 27;
pub const C_HOLE: i32 = 28;
pub const C_ABOVE_PRELIMINARY: i32 = 29;
pub const C_STONE_DEPTH: i32 = 30;
/// Optional trailer after the entire rule tree, followed by its material noise-slot count.
const BADLANDS_V1: i32 = 0x42414431;
const ICEBERG_V1: i32 = 0x49434531;

#[derive(Debug, Clone)]
pub enum Rule {
    Block(u32),
    Bandlands,
    Sequence(Box<[RuleId]>),
    Condition(CondId, RuleId),
    /// Internal specialized rule: evaluate the original predicate, then emit this state.
    ConditionBlock(CondId, u32),
    OreVein {
        ore: u32,
        raw_ore: u32,
        filler: u32,
        raw_ore_chance: f32,
        density_slot: u32,
        richness_slot: u32,
        filler_gap_slot: u32,
        random_slot: u32,
    },
}

#[derive(Debug, Clone)]
pub enum Cond {
    /// Biome ids (our own dense numbering, assigned by Java). `index` is the biome-condition index used
    /// for per-chunk constant folding against the chunk's possible biomes.
    Biome { biomes: Box<[u32]>, fold_index: u32 },
    Noise { slot: u32, is3d: bool, min: f64, max: f64 },
    VerticalGradient { random_slot: u32, true_at_and_below: i32, false_at_and_above: i32 },
    YAbove { anchor_y: i32, surface_depth_multiplier: i32, add_stone_depth: bool },
    Water { offset: i32, surface_depth_multiplier: i32, add_stone_depth: bool },
    Temperature,
    Steep,
    Not(CondId),
    Hole,
    AbovePreliminarySurface,
    StoneDepth { offset: i32, add_surface_depth: bool, secondary_depth_range: i32, ceiling: bool },
}

/// Fold states of biome conditions for one chunk (`BiomeCondition.compile` against the chunk's possible biomes).
pub const FOLD_LAZY: u8 = 0;
pub const FOLD_NEVER: u8 = 1;
pub const FOLD_ALWAYS: u8 = 2;

/// The rule tree specialised for one biome-fold pattern: folded biome conditions are gone, nested sequences are
/// flattened and children after an always-yielding child are dropped. `below_roots` are additionally specialised
/// per y interval like `Program::below_roots`. Conditions still index `Program::conds`.
#[derive(Debug)]
pub struct Spec {
    pub rules: Vec<Rule>,
    pub root: RuleId,
    pub below_roots: Box<[RuleId]>,
    pub ore_pairs: Box<[Option<OrePair>]>,
}

/// A common specialised interval consists solely of two veins and an optional
/// fallback block. Non-positive densities reject both before any random draws.
#[derive(Debug, Clone, Copy)]
pub struct OrePair {
    pub slots: [u32; 2],
    pub fallback: Option<u32>,
}

impl OrePair {
    fn detect(rules: &[Rule], root: RuleId) -> Option<Self> {
        let Rule::Sequence(seq) = &rules[root as usize] else { return None };
        let [a, b, tail @ ..] = &seq[..] else { return None };
        let Rule::OreVein { density_slot: first, .. } = rules[*a as usize] else { return None };
        let Rule::OreVein { density_slot: second, .. } = rules[*b as usize] else { return None };
        let fallback = match tail {
            [] => None,
            [id] => match rules[*id as usize] {
                Rule::Block(state) => Some(state),
                _ => return None,
            },
            _ => return None,
        };
        Some(Self { slots: [first, second], fallback })
    }
}

#[derive(Debug, Default)]
pub struct Program {
    /// Unique per parsed program (cache key; addresses can be reused after `wg_program_free`).
    pub id: u64,
    pub rules: Vec<Rule>,
    pub conds: Vec<Cond>,
    pub root: RuleId,
    pub biome_conds: u32,
    pub noise_slots: u32,
    /// BAD1 programs append clay, surface, pillar and pillar-roof stacks to the v5 table.
    pub badlands: bool,
    /// Optional ICE1 follows any BAD1 entries, and carries three independent stacks.
    pub iceberg: bool,
    pub random_slots: u32,
    pub density_slots: u32,
    /// Highest biome id referenced + 1.
    pub biome_id_bound: u32,
    /// Specialisation of `root` for blocks below the preliminary surface (`AbovePreliminarySurface` false), per
    /// y interval: interval `i` covers `y_breaks[i-1] <= y < y_breaks[i]`; within an interval every purely
    /// y-dependent condition has a constant outcome and is folded away.
    pub y_breaks: Box<[i32]>,
    pub below_roots: Box<[RuleId]>,
}

struct Reader<'a> {
    code: &'a [i32],
    consts: &'a [f64],
    pos: usize,
}

impl Reader<'_> {
    fn next(&mut self) -> Result<i32, String> {
        let v = *self.code.get(self.pos).ok_or("unexpected end of program")?;
        self.pos += 1;
        Ok(v)
    }
    fn next_u(&mut self) -> Result<u32, String> {
        let v = self.next()?;
        if v < 0 {
            return Err(format!("negative operand {v} at {}", self.pos - 1));
        }
        Ok(v as u32)
    }
    fn konst(&mut self) -> Result<f64, String> {
        let i = self.next_u()? as usize;
        self.consts.get(i).copied().ok_or_else(|| format!("bad const index {i}"))
    }
}

impl Program {
    pub fn parse(code: &[i32], consts: &[f64]) -> Result<Program, String> {
        static NEXT_ID: std::sync::atomic::AtomicU64 = std::sync::atomic::AtomicU64::new(1);
        let mut p = Program { id: NEXT_ID.fetch_add(1, std::sync::atomic::Ordering::Relaxed), ..Program::default() };
        let mut r = Reader { code, consts, pos: 0 };
        p.root = p.parse_rule(&mut r)?;
        if let Ok(slots) = i32::try_from(p.noise_slots) {
            if code[r.pos..].starts_with(&[BADLANDS_V1, slots]) {
                p.badlands = true;
                r.pos += 2;
            }
            if code[r.pos..].starts_with(&[ICEBERG_V1, slots]) {
                p.iceberg = true;
                r.pos += 2;
            }
        }
        if r.pos != code.len() {
            return Err(format!("trailing data in program: {} of {}", r.pos, code.len()));
        }
        p.specialize_below();
        if let Ok(path) = std::env::var("RUSTGEN_DUMP") {
            let mut out = String::new();
            out += "== root\n";
            p.dump_rule(p.root, 0, &mut out);
            for (i, &r) in p.below_roots.iter().enumerate() {
                let lo = if i == 0 { "-inf".to_string() } else { p.y_breaks[i - 1].to_string() };
                let hi = if i == p.y_breaks.len() { "+inf".to_string() } else { p.y_breaks[i].to_string() };
                out += &format!("== below [{lo}, {hi})\n");
                p.dump_rule(r, 0, &mut out);
            }
            let _ = std::fs::write(path, out);
        }
        Ok(p)
    }

    /// Partially evaluate the tree for each y interval under `AbovePreliminarySurface == false`.
    ///
    /// Sound because every condition is a pure function of the evaluation context (random conditions use
    /// positional randoms, noises/densities are pure), so dropping a test whose outcome is known does not change
    /// what any later test or rule observes.
    fn specialize_below(&mut self) {
        let mut breaks = Vec::new();
        for c in &self.conds {
            match *c {
                Cond::VerticalGradient { true_at_and_below, false_at_and_above, .. } => {
                    breaks.push(true_at_and_below.wrapping_add(1));
                    breaks.push(false_at_and_above);
                }
                Cond::YAbove { anchor_y, surface_depth_multiplier: 0, add_stone_depth: false } => breaks.push(anchor_y),
                _ => {}
            }
        }
        breaks.sort_unstable();
        breaks.dedup();
        let mut roots = Vec::with_capacity(breaks.len() + 1);
        for i in 0..=breaks.len() {
            // representative y of interval i
            let y = if i == 0 { i32::MIN } else { breaks[i - 1] };
            let r = self.simplify(self.root, y).unwrap_or_else(|| {
                self.rules.push(Rule::Sequence(Box::new([])));
                (self.rules.len() - 1) as RuleId
            });
            roots.push(r);
        }
        self.y_breaks = breaks.into_boxed_slice();
        self.below_roots = roots.into_boxed_slice();
    }

    fn dump_rule(&self, r: RuleId, d: usize, out: &mut String) {
        let pad = "  ".repeat(d);
        match &self.rules[r as usize] {
            Rule::Sequence(c) => {
                *out += &format!("{pad}seq\n");
                for &x in c.iter() {
                    self.dump_rule(x, d + 1, out);
                }
            }
            Rule::Condition(c, t) => {
                *out += &format!("{pad}if {}\n", self.dump_cond(*c));
                self.dump_rule(*t, d + 1, out);
            }
            other => *out += &format!("{pad}{other:?}\n"),
        }
    }

    fn dump_cond(&self, c: CondId) -> String {
        match &self.conds[c as usize] {
            Cond::Not(i) => format!("!{}", self.dump_cond(*i)),
            Cond::Biome { biomes, .. } => format!("Biome({} ids)", biomes.len()),
            other => format!("{other:?}"),
        }
    }

    /// Specialise the tree for the biome folds of one chunk (see `Spec`).
    pub fn specialize_chunk(&self, fold: &[u8]) -> Spec {
        let mut rules = Vec::new();
        let root = self.spec(&mut rules, self.root, None, fold);
        let below: Vec<Option<RuleId>> = (0..=self.y_breaks.len())
            .map(|i| {
                let y = if i == 0 { i32::MIN } else { self.y_breaks[i - 1] };
                self.spec(&mut rules, self.root, Some(y), fold)
            })
            .collect();
        let empty = rules.len() as RuleId;
        rules.push(Rule::Sequence(Box::new([])));
        let fix = |r: Option<RuleId>| r.unwrap_or(empty);
        let below_roots: Box<[_]> = below.into_iter().map(fix).collect();
        let ore_pairs = below_roots.iter().map(|&r| OrePair::detect(&rules, r)).collect();
        Spec { root: fix(root), below_roots, ore_pairs, rules }
    }

    /// Like `known`, but also folds biome conditions; `y` = None means nothing about y is known (the root tree).
    fn known_ext(&self, c: CondId, y: Option<i32>, fold: &[u8]) -> Option<bool> {
        match &self.conds[c as usize] {
            Cond::Biome { fold_index, .. } => match fold.get(*fold_index as usize) {
                Some(&FOLD_NEVER) => Some(false),
                Some(&FOLD_ALWAYS) => Some(true),
                _ => None,
            },
            Cond::Not(inner) => self.known_ext(*inner, y, fold).map(|b| !b),
            _ => y.and_then(|y| self.known(c, y)),
        }
    }

    fn spec(&self, out: &mut Vec<Rule>, r: RuleId, y: Option<i32>, fold: &[u8]) -> Option<RuleId> {
        // u32::MAX marks "never yields"
        let id = self.spec0(out, r, y, fold);
        if id == u32::MAX { None } else { Some(id) }
    }

    fn spec0(&self, out: &mut Vec<Rule>, r: RuleId, y: Option<i32>, fold: &[u8]) -> RuleId {
        let push = |out: &mut Vec<Rule>, rule: Rule| {
            out.push(rule);
            (out.len() - 1) as RuleId
        };
        match &self.rules[r as usize] {
            rule @ (Rule::Block(_) | Rule::Bandlands | Rule::OreVein { .. }) => push(out, rule.clone()),
            Rule::Condition(c, then) => match self.known_ext(*c, y, fold) {
                Some(true) => self.spec0(out, *then, y, fold),
                Some(false) => u32::MAX,
                None => {
                    let t = self.spec0(out, *then, y, fold);
                    if t == u32::MAX {
                        u32::MAX
                    } else if let Rule::Block(state) = out[t as usize] {
                        push(out, Rule::ConditionBlock(*c, state))
                    } else {
                        push(out, Rule::Condition(*c, t))
                    }
                }
            },
            Rule::ConditionBlock(c, state) => match self.known_ext(*c, y, fold) {
                Some(true) => push(out, Rule::Block(*state)),
                Some(false) => u32::MAX,
                None => push(out, Rule::ConditionBlock(*c, *state)),
            },
            Rule::Sequence(children) => {
                let mut list: Vec<RuleId> = Vec::new();
                'outer: for &ch in children.iter() {
                    let x = self.spec0(out, ch, y, fold);
                    if x == u32::MAX {
                        continue;
                    }
                    // flatten: a nested sequence contributes its children in order (first yield wins either way)
                    let parts: Vec<RuleId> = match &out[x as usize] {
                        Rule::Sequence(inner) => inner.to_vec(),
                        _ => vec![x],
                    };
                    for p in parts {
                        list.push(p);
                        if always_some_in(out, p) {
                            break 'outer;
                        }
                    }
                }
                match list.len() {
                    0 => u32::MAX,
                    1 => list[0],
                    _ => push(out, Rule::Sequence(list.into_boxed_slice())),
                }
            }
        }
    }

    /// Outcome of `c` for every y of the interval represented by `y`, below the preliminary surface; None = depends
    /// on more than y.
    fn known(&self, c: CondId, y: i32) -> Option<bool> {
        match self.conds[c as usize] {
            Cond::VerticalGradient { true_at_and_below, false_at_and_above, .. } => {
                if y <= true_at_and_below {
                    Some(true)
                } else if y >= false_at_and_above {
                    Some(false)
                } else {
                    None
                }
            }
            Cond::YAbove { anchor_y, surface_depth_multiplier: 0, add_stone_depth: false } => Some(y >= anchor_y),
            Cond::AbovePreliminarySurface => Some(false),
            Cond::Not(inner) => self.known(inner, y).map(|b| !b),
            _ => None,
        }
    }

    /// Whether applying `r` always yields a block.
    fn always_some(&self, r: RuleId) -> bool {
        match &self.rules[r as usize] {
            Rule::Block(_) | Rule::Bandlands => true,
            Rule::Sequence(c) => c.iter().any(|&x| self.always_some(x)),
            Rule::Condition(..) | Rule::ConditionBlock(..) | Rule::OreVein { .. } => false,
        }
    }

    /// Simplified copy of `r` (None = never yields a block).
    fn simplify(&mut self, r: RuleId, y: i32) -> Option<RuleId> {
        match self.rules[r as usize].clone() {
            Rule::Block(_) | Rule::Bandlands | Rule::OreVein { .. } => Some(r),
            Rule::Condition(c, then) => match self.known(c, y) {
                Some(true) => self.simplify(then, y),
                Some(false) => None,
                None => {
                    let t = self.simplify(then, y)?;
                    if t == then {
                        return Some(r);
                    }
                    self.rules.push(Rule::Condition(c, t));
                    Some((self.rules.len() - 1) as RuleId)
                }
            },
            Rule::ConditionBlock(c, state) => match self.known(c, y) {
                Some(true) => {
                    let block = self.rules.len() as RuleId;
                    self.rules.push(Rule::Block(state));
                    Some(block)
                }
                Some(false) => None,
                None => Some(r),
            },
            Rule::Sequence(children) => {
                let mut out = Vec::new();
                for &ch in children.iter() {
                    if let Some(x) = self.simplify(ch, y) {
                        out.push(x);
                        if self.always_some(x) {
                            break;
                        }
                    }
                }
                match out.len() {
                    0 => None,
                    1 => Some(out[0]),
                    _ if *out == *children => Some(r),
                    _ => {
                        self.rules.push(Rule::Sequence(out.into_boxed_slice()));
                        Some((self.rules.len() - 1) as RuleId)
                    }
                }
            }
        }
    }

    fn parse_rule(&mut self, r: &mut Reader) -> Result<RuleId, String> {
        let tag = r.next()?;
        let rule = match tag {
            R_BLOCK => Rule::Block(r.next_u()?),
            R_BANDLANDS => Rule::Bandlands,
            R_SEQUENCE => {
                let n = r.next_u()? as usize;
                let mut v = Vec::with_capacity(n);
                for _ in 0..n {
                    v.push(self.parse_rule(r)?);
                }
                if v.len() == 1 {
                    return Ok(v[0]);
                }
                Rule::Sequence(v.into_boxed_slice())
            }
            R_CONDITION => {
                let c = self.parse_cond(r)?;
                let t = self.parse_rule(r)?;
                Rule::Condition(c, t)
            }
            R_ORE_VEIN => {
                let ore = r.next_u()?;
                let raw_ore = r.next_u()?;
                let filler = r.next_u()?;
                let raw_ore_chance = f32::from_bits(r.next()? as u32);
                let density_slot = r.next_u()?;
                let richness_slot = r.next_u()?;
                let filler_gap_slot = r.next_u()?;
                let random_slot = r.next_u()?;
                self.density_slots = self.density_slots.max(density_slot + 1).max(richness_slot + 1).max(filler_gap_slot + 1);
                self.random_slots = self.random_slots.max(random_slot + 1);
                Rule::OreVein { ore, raw_ore, filler, raw_ore_chance, density_slot, richness_slot, filler_gap_slot, random_slot }
            }
            _ => return Err(format!("unknown rule tag {tag}")),
        };
        self.rules.push(rule);
        Ok((self.rules.len() - 1) as RuleId)
    }

    fn parse_cond(&mut self, r: &mut Reader) -> Result<CondId, String> {
        let tag = r.next()?;
        let cond = match tag {
            C_BIOME => {
                let n = r.next_u()? as usize;
                let mut v = Vec::with_capacity(n);
                for _ in 0..n {
                    let id = r.next_u()?;
                    self.biome_id_bound = self.biome_id_bound.max(id + 1);
                    v.push(id);
                }
                v.sort_unstable();
                v.dedup();
                let fold_index = self.biome_conds;
                self.biome_conds += 1;
                Cond::Biome { biomes: v.into_boxed_slice(), fold_index }
            }
            C_NOISE => {
                let slot = r.next_u()?;
                let is3d = r.next()? != 0;
                let min = r.konst()?;
                let max = r.konst()?;
                self.noise_slots = self.noise_slots.max(slot + 1);
                Cond::Noise { slot, is3d, min, max }
            }
            C_VERTICAL_GRADIENT => {
                let random_slot = r.next_u()?;
                self.random_slots = self.random_slots.max(random_slot + 1);
                Cond::VerticalGradient { random_slot, true_at_and_below: r.next()?, false_at_and_above: r.next()? }
            }
            C_Y_ABOVE => Cond::YAbove { anchor_y: r.next()?, surface_depth_multiplier: r.next()?, add_stone_depth: r.next()? != 0 },
            C_WATER => Cond::Water { offset: r.next()?, surface_depth_multiplier: r.next()?, add_stone_depth: r.next()? != 0 },
            C_TEMPERATURE => Cond::Temperature,
            C_STEEP => Cond::Steep,
            C_NOT => Cond::Not(self.parse_cond(r)?),
            C_HOLE => Cond::Hole,
            C_ABOVE_PRELIMINARY => Cond::AbovePreliminarySurface,
            C_STONE_DEPTH => Cond::StoneDepth {
                offset: r.next()?,
                add_surface_depth: r.next()? != 0,
                secondary_depth_range: r.next()?,
                ceiling: r.next()? != 0,
            },
            _ => return Err(format!("unknown condition tag {tag}")),
        };
        self.conds.push(cond);
        Ok((self.conds.len() - 1) as CondId)
    }
}

/// Whether applying rule `r` of `rules` always yields a block.
fn always_some_in(rules: &[Rule], r: RuleId) -> bool {
    match &rules[r as usize] {
        Rule::Block(_) | Rule::Bandlands => true,
        Rule::Sequence(c) => c.iter().any(|&x| always_some_in(rules, x)),
        Rule::Condition(..) | Rule::ConditionBlock(..) | Rule::OreVein { .. } => false,
    }
}

#[test]
fn badlands_trailer_requires_exact_material_slot_count() {
    assert!(!Program::parse(&[R_BANDLANDS], &[]).unwrap().badlands);
    assert!(Program::parse(&[R_BANDLANDS, BADLANDS_V1, 0], &[]).unwrap().badlands);
    let mut rule = vec![R_CONDITION, C_NOISE, 0, 0, 0, 1, R_BLOCK, 1];
    let constants = [-1.0, 1.0];
    assert!(!Program::parse(&rule, &constants).unwrap().badlands);
    for trailer in [&[BADLANDS_V1][..], &[BADLANDS_V1, 0], &[BADLANDS_V1, 2],
                    &[BADLANDS_V1, 1, 0], &[BADLANDS_V1 + 1, 1]] {
        assert!(Program::parse(&[&rule[..], trailer].concat(), &constants).is_err());
    }
    rule.extend([BADLANDS_V1, 1]);
    let program = Program::parse(&rule, &constants).unwrap();
    assert!(program.badlands);
    assert_eq!(program.noise_slots, 1);
}

#[test]
fn iceberg_trailer_follows_optional_badlands() {
    let alone = Program::parse(&[R_BLOCK, 1, ICEBERG_V1, 0], &[]).unwrap();
    assert!(alone.iceberg && !alone.badlands);
    let both = Program::parse(&[R_BLOCK, 1, BADLANDS_V1, 0, ICEBERG_V1, 0], &[]).unwrap();
    assert!(both.iceberg && both.badlands);
    assert!(Program::parse(&[R_BLOCK, 1, ICEBERG_V1, 0, BADLANDS_V1, 0], &[]).is_err());
    assert!(Program::parse(&[R_BLOCK, 1, ICEBERG_V1, 1], &[]).is_err());
}

#[test]
fn specialized_condition_block_keeps_dynamic_predicate_and_folds_only_known_values() {
    let p = Program::parse(&[R_CONDITION, C_BIOME, 1, 7, R_BLOCK, 42], &[]).unwrap();
    assert!(matches!(p.rules[p.root as usize], Rule::Condition(..)));
    let dynamic = p.specialize_chunk(&[FOLD_LAZY]);
    assert!(matches!(dynamic.rules[dynamic.root as usize], Rule::ConditionBlock(0, 42)));
    let always = p.specialize_chunk(&[FOLD_ALWAYS]);
    assert!(matches!(always.rules[always.root as usize], Rule::Block(42)));
    let never = p.specialize_chunk(&[FOLD_NEVER]);
    assert!(matches!(&never.rules[never.root as usize], Rule::Sequence(rules) if rules.is_empty()));
}
