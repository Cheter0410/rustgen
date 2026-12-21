//! Ordered BlockPos geometry, independent of world state, RNG and FFM.
//!
//! The Minecraft 26.3 iterator visits ascending Manhattan depth, then
//! ascending signed x and y at that depth. The last coordinate is fixed
//! by the remaining distance: positive z first, then its negative mirror;
//! zero is emitted once. See BlockPos.manhattanOrdered and BlockPos$3.

/// Allocation-free iterator over a bounded group of three-dimensional positions.
///
/// Coordinates use Java's wrapping int addition. Negative radii and depths
/// whose iteration arithmetic would overflow a Java int are not supported;
/// callers can keep their existing Java path for those inputs.
#[derive(Clone, Debug)]
pub struct ManhattanPositions {
    origin: [i32; 3],
    reach: [i32; 3],
    max_depth: i32,
    depth: i32,
    x: i32,
    y: i32,
    max_x: i32,
    max_y: i32,
    mirror: i32,
    done: bool,
}

impl ManhattanPositions {
    /// Like BlockPos.withinBoxByManhattanDistance, traverse the entire box.
    pub fn within_box(origin: [i32; 3], reach: [i32; 3]) -> Option<Self> {
        let depth = reach[0].checked_add(reach[1])?.checked_add(reach[2])?;
        Self::new(origin, reach, depth)
    }

    /// Like BlockPos.withinClippedManhattan: depth is the largest axis reach.
    /// With y reach zero this is precisely the part consumed by DeltaFeature
    /// before the Java loop breaks at the first greater Manhattan distance.
    pub fn within_clipped(origin: [i32; 3], reach: [i32; 3]) -> Option<Self> {
        Self::new(origin, reach, reach[0].max(reach[1]).max(reach[2]))
    }

    /// Like BlockPos.withinManhattan, with the same reach along all three axes.
    pub fn within_distance(origin: [i32; 3], radius: i32) -> Option<Self> {
        Self::new(origin, [radius; 3], radius)
    }

    fn new(origin: [i32; 3], reach: [i32; 3], max_depth: i32) -> Option<Self> {
        if reach.iter().any(|&axis| axis < 0) || !(0..i32::MAX).contains(&max_depth) {
            return None;
        }
        Some(Self {
            origin,
            reach,
            max_depth,
            depth: 0,
            x: 0,
            y: 0,
            max_x: 0,
            max_y: 0,
            mirror: 0,
            done: false,
        })
    }

    fn advance_xy(&mut self) {
        if self.y < self.max_y {
            self.y += 1;
            return;
        }
        if self.x < self.max_x {
            self.x += 1;
        } else {
            if self.depth == self.max_depth {
                self.done = true;
                return;
            }
            self.depth += 1;
            self.max_x = self.reach[0].min(self.depth);
            self.x = -self.max_x;
        }
        self.max_y = self.reach[1].min(self.depth - self.x.abs());
        self.y = -self.max_y;
    }

    fn coordinates_at(&self, z: i32) -> [i32; 3] {
        [
            self.origin[0].wrapping_add(self.x),
            self.origin[1].wrapping_add(self.y),
            self.origin[2].wrapping_add(z),
        ]
    }
}

impl Iterator for ManhattanPositions {
    type Item = [i32; 3];

    fn next(&mut self) -> Option<Self::Item> {
        if self.mirror != 0 {
            let result = self.coordinates_at(-self.mirror);
            self.mirror = 0;
            self.advance_xy();
            return Some(result);
        }
        while !self.done {
            let z = self.depth - self.x.abs() - self.y.abs();
            if z > self.reach[2] {
                self.advance_xy();
                continue;
            }
            let result = self.coordinates_at(z);
            if z == 0 {
                self.advance_xy();
            } else {
                self.mirror = z;
            }
            return Some(result);
        }
        None
    }
}

impl std::iter::FusedIterator for ManhattanPositions {}

#[cfg(test)]
mod tests {
    use super::*;

    // Independent small-domain oracle: enumerate the cuboid in arbitrary
    // order, then sort by the order derived from the JVM iterator.
    fn sorted_box(origin: [i32; 3], reach: [i32; 3], depth: i32) -> Vec<[i32; 3]> {
        let mut points = Vec::new();
        for z in -reach[2]..=reach[2] {
            for y in -reach[1]..=reach[1] {
                for x in -reach[0]..=reach[0] {
                    if x.abs() + y.abs() + z.abs() <= depth {
                        points.push([x, y, z]);
                    }
                }
            }
        }
        points.sort_unstable_by_key(|&[x, y, z]| (x.abs() + y.abs() + z.abs(), x, y, z < 0));
        points
            .into_iter()
            .map(|p| std::array::from_fn(|i| origin[i].wrapping_add(p[i])))
            .collect()
    }

    #[test]
    fn asymmetric_flat_box_matches_reference_order() {
        let positions = ManhattanPositions::within_box([0; 3], [1, 0, 2])
            .unwrap()
            .collect::<Vec<_>>();
        assert_eq!(
            positions,
            [
                [0, 0, 0], [-1, 0, 0], [0, 0, 1], [0, 0, -1], [1, 0, 0],
                [-1, 0, 1], [-1, 0, -1], [0, 0, 2], [0, 0, -2], [1, 0, 1],
                [1, 0, -1], [-1, 0, 2], [-1, 0, -2], [1, 0, 2], [1, 0, -2],
            ]
        );
    }

    #[test]
    fn all_small_axis_reaches_match_sorted_oracle() {
        let origins = [
            [0; 3],
            [-16, 63, -32],
            [i32::MAX, i32::MIN, i32::MAX],
            [i32::MIN, i32::MAX, i32::MIN],
        ];
        for origin in origins {
            for x in 0i32..=4 {
                for y in 0i32..=4 {
                    for z in 0i32..=4 {
                        let r = [x, y, z];
                        assert_eq!(
                            ManhattanPositions::within_box(origin, r).unwrap().collect::<Vec<_>>(),
                            sorted_box(origin, r, x + y + z),
                            "box origin {origin:?}, reach {r:?}",
                        );
                        assert_eq!(
                            ManhattanPositions::within_clipped(origin, r).unwrap().collect::<Vec<_>>(),
                            sorted_box(origin, r, x.max(y).max(z)),
                            "clipped origin {origin:?}, reach {r:?}",
                        );
                    }
                }
            }
            for radius in 0..=4 {
                assert_eq!(
                    ManhattanPositions::within_distance(origin, radius).unwrap().collect::<Vec<_>>(),
                    sorted_box(origin, [radius; 3], radius),
                );
            }
        }
    }

    #[test]
    fn delta_clipping_matches_the_java_early_break_for_every_stock_size() {
        let origin = [-18_000, 63, -16];
        for x in 3..=7 {
            for z in 3..=7 {
                let reaches = [x, 0, z];
                let expected = sorted_box(origin, reaches, x + z)
                    .into_iter()
                    .take_while(|p| {
                        (p[0] - origin[0]).abs() + (p[2] - origin[2]).abs() <= x.max(z)
                    })
                    .collect::<Vec<_>>();
                assert_eq!(
                    ManhattanPositions::within_clipped(origin, reaches).unwrap().collect::<Vec<_>>(),
                    expected,
                );
            }
        }
    }

    #[test]
    fn mirror_at_integer_coordinate_limit_wraps_in_both_directions() {
        let start = [i32::MAX, i32::MIN, i32::MAX];
        let mut iter = ManhattanPositions::within_distance(start, 1).unwrap();
        assert_eq!(iter.next(), Some(start));
        assert_eq!(iter.next(), Some([i32::MAX - 1, i32::MIN, i32::MAX]));
        assert_eq!(iter.next(), Some([i32::MAX, i32::MAX, i32::MAX]));
        assert_eq!(iter.next(), Some([i32::MAX, i32::MIN, i32::MIN]));
        assert_eq!(iter.next(), Some([i32::MAX, i32::MIN, i32::MAX - 1]));
        assert_eq!(iter.next(), Some([i32::MAX, i32::MIN + 1, i32::MAX]));
        assert_eq!(iter.next(), Some([i32::MIN, i32::MIN, i32::MAX]));
        assert_eq!(iter.next(), None);
        assert_eq!(iter.next(), None);
    }

    #[test]
    fn zero_radius_and_invalid_ranges() {
        assert_eq!(
            ManhattanPositions::within_box([-1, 7, -16], [0; 3]).unwrap().collect::<Vec<_>>(),
            [[-1, 7, -16]]
        );
        assert!(ManhattanPositions::within_box([0; 3], [0, -1, 2]).is_none());
        assert!(ManhattanPositions::within_box([0; 3], [i32::MAX, 1, 0]).is_none());
        assert!(ManhattanPositions::within_box([0; 3], [i32::MAX - 1, 1, 0]).is_none());
        assert!(ManhattanPositions::within_clipped([0; 3], [i32::MAX, 0, 0]).is_none());
        assert!(ManhattanPositions::within_distance([0; 3], -1).is_none());
    }
}
