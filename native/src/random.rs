//! Bit-exact ports of Minecraft's Xoroshiro128++ random source and its positional factory.

/// `Mth.getSeed(x, y, z)`. Note that `x * 3129871` is an *int* multiplication in Java (it overflows
/// before being widened), while `z * 116129781L` is a long multiplication.
#[inline(always)]
pub fn get_seed(x: i32, y: i32, z: i32) -> i64 {
    let mut seed: i64 = (x.wrapping_mul(3129871) as i64) ^ (z as i64).wrapping_mul(116129781) ^ (y as i64);
    seed = seed.wrapping_mul(seed).wrapping_mul(42317861).wrapping_add(seed.wrapping_mul(11));
    seed >> 16
}

#[derive(Clone, Copy, Debug)]
pub struct Xoroshiro {
    lo: i64,
    hi: i64,
}

impl Xoroshiro {
    #[inline(always)]
    pub fn new(lo: i64, hi: i64) -> Self {
        if (lo | hi) == 0 {
            Self { lo: -7046029254386353131, hi: 7640891576956012809 }
        } else {
            Self { lo, hi }
        }
    }

    #[inline(always)]
    pub fn next_long(&mut self) -> i64 {
        let s0 = self.lo;
        let mut s1 = self.hi;
        let result = s0.wrapping_add(s1).rotate_left(17).wrapping_add(s0);
        s1 ^= s0;
        self.lo = s0.rotate_left(49) ^ s1 ^ (s1 << 21);
        self.hi = s1.rotate_left(28);
        result
    }

    #[inline(always)]
    fn next_bits(&mut self, bits: u32) -> i64 {
        ((self.next_long() as u64) >> (64 - bits)) as i64
    }

    #[inline(always)]
    pub fn next_int(&mut self) -> i32 {
        self.next_long() as i32
    }

    /// `XoroshiroRandomSource.nextInt(bound)` (Lemire's method, as implemented by Mojang).
    #[inline(always)]
    pub fn next_int_bound(&mut self, bound: i32) -> i32 {
        debug_assert!(bound > 0);
        let mut random_bits = self.next_int() as u32 as i64;
        let mut multiplied = random_bits.wrapping_mul(bound as i64);
        let mut fractional = multiplied & 0xFFFF_FFFF;
        if fractional < bound as i64 {
            let unbiased_start = ((!bound).wrapping_add(1) as u32 % bound as u32) as i64;
            while fractional < unbiased_start {
                random_bits = self.next_int() as u32 as i64;
                multiplied = random_bits.wrapping_mul(bound as i64);
                fractional = multiplied & 0xFFFF_FFFF;
            }
        }
        (multiplied >> 32) as i32
    }

    #[inline(always)]
    pub fn next_float(&mut self) -> f32 {
        (self.next_bits(24) as f32) * 5.9604645E-8f32
    }

    #[inline(always)]
    pub fn next_double(&mut self) -> f64 {
        (self.next_bits(53) as f64) * 1.1102230246251565E-16f64
    }
}

/// `XoroshiroRandomSource.XoroshiroPositionalRandomFactory`.
#[derive(Clone, Copy, Debug, Default)]
pub struct PositionalFactory {
    pub seed_lo: i64,
    pub seed_hi: i64,
}

impl PositionalFactory {
    #[inline(always)]
    pub fn at(&self, x: i32, y: i32, z: i32) -> Xoroshiro {
        Xoroshiro::new(get_seed(x, y, z) ^ self.seed_lo, self.seed_hi)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn get_seed_int_overflow() {
        // x * 3129871 overflows int for |x| > ~686; make sure we wrap like Java.
        let s = get_seed(100_000, 64, -100_000);
        let x = 100_000i32.wrapping_mul(3129871) as i64;
        let mut e = x ^ (-100_000i64 * 116129781) ^ 64;
        e = e.wrapping_mul(e).wrapping_mul(42317861).wrapping_add(e.wrapping_mul(11));
        assert_eq!(s, e >> 16);
    }
}

/// Positional RNG used by the legacy noise settings (Nether and End).
/// The selection is explicit so every possible xoroshiro seed stays valid.
pub enum SurfaceRandom {
    Modern(Xoroshiro),
    Legacy(u64),
}

impl PositionalFactory {
    #[inline]
    pub fn surface(&self, x: i32, y: i32, z: i32, legacy: bool) -> SurfaceRandom {
        if legacy {
            let seed = (get_seed(x, y, z) ^ self.seed_lo) as u64;
            SurfaceRandom::Legacy((seed ^ 25214903917) & ((1 << 48) - 1))
        } else {
            SurfaceRandom::Modern(self.at(x, y, z))
        }
    }
}

impl SurfaceRandom {
    #[inline]
    fn bits(seed: &mut u64, bits: u32) -> i32 {
        *seed = seed.wrapping_mul(25214903917).wrapping_add(11) & ((1 << 48) - 1);
        (*seed >> (48 - bits)) as i32
    }

    #[inline]
    pub fn next_float(&mut self) -> f32 {
        match self {
            Self::Modern(r) => r.next_float(),
            Self::Legacy(s) => Self::bits(s, 24) as f32 * 5.9604645E-8,
        }
    }

    pub fn next_int_bound(&mut self, bound: i32) -> i32 {
        match self {
            Self::Modern(r) => r.next_int_bound(bound),
            Self::Legacy(s) => {
                if bound & (bound - 1) == 0 {
                    return (bound as i64 * Self::bits(s, 31) as i64 >> 31) as i32;
                }
                loop {
                    let v = Self::bits(s, 31);
                    let rem = v % bound;
                    if (v - rem).wrapping_add(bound - 1) >= 0 { return rem; }
                }
            }
        }
    }

    pub fn next_double(&mut self) -> f64 {
        match self {
            Self::Modern(r) => r.next_double(),
            Self::Legacy(s) => {
                let hi = Self::bits(s, 26) as i64;
                let lo = Self::bits(s, 27) as i64;
                // 26.3 BitRandomSource.nextDouble converts directly from long
                // to double and scales by 2^-53 (l2d, dmul in the original).
                (((hi << 27) + lo) as f64) * 1.1102230246251565E-16
            }
        }
    }
}

#[test]
fn legacy_origin_matches_java_random_zero() {
    let factory = PositionalFactory::default();
    let mut random = factory.surface(0, 0, 0, true);
    assert_eq!(random.next_float(), 0.73096776);
    assert_eq!(random.next_int_bound(4), 3);
    assert_eq!(random.next_int_bound(10), 9);
}
