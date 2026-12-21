//! 26.3 basalt-delta placement, after Java has sampled the RNG.
//!
//! For the offline planner, the snapshot and write-policy callbacks must describe one
//! stable world view. This module never modifies that world and models
//! only accepted direct writes, not engine side effects or concurrent edits.
//! A positive write decision promises that the requested state is visible
//! afterward. A JVM write's return flag alone is insufficient outside build
//! height: exclude such domains or return None.

use crate::manhattan_positions::ManhattanPositions;
use std::collections::BTreeMap;

pub type Position = [i32; 3];

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub struct Material {
    pub state_id: u32,
    pub block_id: u32,
    pub air: bool,
}

#[derive(Clone, Copy, Debug)]
pub struct Samples {
    pub radius: [i32; 2],
    pub sampled_rim: bool,
    pub rim_offset: [i32; 2],
}

#[derive(Clone, Copy)]
pub struct Palette<'a> {
    pub rim: Material,
    pub contents: Material,
    /// Java's CANNOT_REPLACE registry block IDs, not its state IDs.
    pub blocked_blocks: &'a [u32],
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub struct Attempt {
    pub position: Position,
    pub material: Material,
    pub accepted: bool,
}

#[derive(Debug, Eq, PartialEq)]
pub struct Plan {
    pub attempts: Vec<Attempt>,
}

impl Plan {
    /// DeltaFeature sets its return value before calling Feature.setBlock,
    /// which discards the level writer's acceptance result.
    pub fn placed(&self) -> bool {
        !self.attempts.is_empty()
    }
}

/// Simulate the standard 26.3 delta feature from supplied samples. A missing
/// cell or write decision, or non-standard samples, returns no plan at all.
/// A None result after sampling does not authorize rerunning Java's RNG.
pub fn plan(
    origin: Position,
    samples: Samples,
    palette: Palette<'_>,
    base: impl FnMut(Position) -> Option<Material>,
    accepts: impl FnMut(Position, Material) -> Option<bool>,
) -> Option<Plan> {
    plan_with_reads(origin, samples, palette, base, accepts, |_, _| {})
}

/// Like plan, also observing every successful read (including overlay
/// reads) in its original order, for a differential oracle.
pub fn plan_with_reads(
    origin: Position,
    samples: Samples,
    palette: Palette<'_>,
    base: impl FnMut(Position) -> Option<Material>,
    accepts: impl FnMut(Position, Material) -> Option<bool>,
    observe: impl FnMut(Position, Material),
) -> Option<Plan> {
    let mut model = Model {
        palette,
        base,
        accepts,
        observe,
        overlay: BTreeMap::new(),
        attempts: Vec::new(),
    };
    place(origin, samples, &mut model)?;
    Some(Plan { attempts: model.attempts })
}

/// The same traversal is used by the offline witness and by the live engine.
/// In the live engine a read always observes Java state, including the outcome
/// of any preceding writes; neither disallowed writes nor caches may invent it.
trait Level {
    fn read(&mut self, pos: Position, target: bool) -> Option<Read>;
    fn write(&mut self, pos: Position, rim: bool) -> Option<()>;
}

struct Read {
    air: bool,
    blocked: bool,
}

fn place(origin: Position, samples: Samples, level: &mut impl Level) -> Option<bool> {
    let [rx, rz] = samples.radius;
    let [dx, dz] = samples.rim_offset;
    if !(3..=7).contains(&rx)
        || !(3..=7).contains(&rz)
        || !(0..=2).contains(&dx)
        || !(0..=2).contains(&dz)
        || (!samples.sampled_rim && (dx != 0 || dz != 0))
    {
        return None;
    }

    let use_rim = samples.sampled_rim && dx != 0 && dz != 0;
    let mut placed = false;
    for pos in ManhattanPositions::within_clipped(origin, [rx, 0, rz])? {
        if !clear(level, pos)? {
            continue;
        }
        if use_rim {
            level.write(pos, true)?;
            placed = true;
        }
        let contents_pos = offset(pos, [dx, 0, dz]);
        if clear(level, contents_pos)? {
            level.write(contents_pos, false)?;
            placed = true;
        }
    }
    Some(placed)
}

fn clear(level: &mut impl Level, pos: Position) -> Option<bool> {
    if level.read(pos, true)?.blocked {
        return Some(false);
    }
    // Direction.values() as used by DeltaFeature.isClear. Do not batch:
    // Java short-circuits rejected positions and reads again after each write.
    for (dir, air) in [
        ([0, -1, 0], false),
        ([0, 1, 0], true),
        ([0, 0, -1], false),
        ([0, 0, 1], false),
        ([-1, 0, 0], false),
        ([1, 0, 0], false),
    ] {
        if level.read(offset(pos, dir), false)?.air != air {
            return Some(false);
        }
    }
    Some(true)
}

/// Read target (0): bit 0 is blocked. Read adjacent (1): bit 0 is air.
/// Writes (2 = rim, 3 = contents) return 0 even if the writer rejected the
/// request, just like Feature.setBlock. Negative status aborts either operation.
type LiveIo = extern "C" fn(op: i32, x: i32, y: i32, z: i32) -> i32;

struct LiveLevel(LiveIo);

impl Level for LiveLevel {
    fn read(&mut self, [x, y, z]: Position, target: bool) -> Option<Read> {
        let status = (self.0)(i32::from(!target), x, y, z);
        match status {
            0 => Some(Read { air: false, blocked: false }),
            1 => Some(Read { air: !target, blocked: target }),
            _ => None,
        }
    }

    fn write(&mut self, [x, y, z]: Position, rim: bool) -> Option<()> {
        ((self.0)(if rim { 2 } else { 3 }, x, y, z) == 0).then_some(())
    }
}

/// Returns 0/1 for the original placement result, -1 for a malformed request
/// or an aborted callback. The caller must not run Vanilla after sampling.
#[unsafe(no_mangle)]
pub extern "C" fn wg_delta_feature_v1(
    x: i32, y: i32, z: i32, rx: i32, rz: i32, dx: i32, dz: i32, sampled_rim: i32, io: Option<LiveIo>,
) -> i32 {
    let (Some(io), 0..=1) = (io, sampled_rim) else { return -1 };
    place(
        [x, y, z],
        Samples { radius: [rx, rz], sampled_rim: sampled_rim == 1, rim_offset: [dx, dz] },
        &mut LiveLevel(io),
    ).map_or(-1, i32::from)
}

struct Model<'a, R, W, O> {
    palette: Palette<'a>,
    base: R,
    accepts: W,
    observe: O,
    overlay: BTreeMap<Position, Material>,
    attempts: Vec<Attempt>,
}

impl<R, W, O> Level for Model<'_, R, W, O>
where
    R: FnMut(Position) -> Option<Material>,
    W: FnMut(Position, Material) -> Option<bool>,
    O: FnMut(Position, Material),
{
    fn read(&mut self, pos: Position, target: bool) -> Option<Read> {
        let state = match self.overlay.get(&pos) {
            Some(&state) => state,
            None => (self.base)(pos)?,
        };
        (self.observe)(pos, state);
        Some(Read {
            air: state.air,
            blocked: target && (state.block_id == self.palette.contents.block_id
                || self.palette.blocked_blocks.contains(&state.block_id)),
        })
    }

    fn write(&mut self, pos: Position, rim: bool) -> Option<()> {
        let material = if rim { self.palette.rim } else { self.palette.contents };
        let accepted = (self.accepts)(pos, material)?;
        self.attempts.push(Attempt {
            position: pos,
            material,
            accepted,
        });
        if accepted {
            self.overlay.insert(pos, material);
        }
        Some(())
    }
}

fn offset(pos: Position, delta: Position) -> Position {
    std::array::from_fn(|i| pos[i].wrapping_add(delta[i]))
}

#[cfg(test)]
mod tests {
    use super::*;

    extern "C" fn invalid_callback(op: i32, x: i32, y: i32, z: i32) -> i32 {
        if [op, x, y, z] == [0, -17, 63, -17] { 1 } else { -1 }
    }

    extern "C" fn cannot_mutate(op: i32, _: i32, _: i32, _: i32) -> i32 {
        if op == 0 { 1 } else { -1 }
    }

    #[test]
    fn abi_distinguishes_empty_completion_from_failure() {
        assert_eq!(wg_delta_feature_v1(-17, 63, -17, 3, 7, 0, 0, 0, None), -1);
        assert_eq!(wg_delta_feature_v1(-17, 63, -17, 3, 8, 0, 0, 0, Some(cannot_mutate)), -1);
        assert_eq!(wg_delta_feature_v1(-17, 63, -17, 3, 7, 1, 0, 0, Some(cannot_mutate)), -1);
        assert_eq!(wg_delta_feature_v1(-17, 63, -17, 3, 7, 0, 0, 0, Some(invalid_callback)), -1);
        assert_eq!(wg_delta_feature_v1(-17, 63, -17, 3, 7, 0, 0, 0, Some(cannot_mutate)), 0);
    }
}
