//! Auto-vectorized `f32` batch math kernels for pure vanilla `DensityBuffer` subtrees.
//!
//! Written as tight, branch-minimal loops so LLVM emits AVX2/SSE/NEON instructions
//! automatically on target platforms.

/// Supported SIMD-friendly batch operations over `f32` density buffers.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[repr(u32)]
pub enum DensityOp {
    Add = 0,
    Mul = 1,
    Clamp = 2,
    Abs = 3,
    Square = 4,
    Cube = 5,
    Squeeze = 6,
    HalfNegative = 7,
    QuarterNegative = 8,
}

impl DensityOp {
    #[must_use]
    pub fn from_u32(v: u32) -> Option<Self> {
        match v {
            0 => Some(Self::Add),
            1 => Some(Self::Mul),
            2 => Some(Self::Clamp),
            3 => Some(Self::Abs),
            4 => Some(Self::Square),
            5 => Some(Self::Cube),
            6 => Some(Self::Squeeze),
            7 => Some(Self::HalfNegative),
            8 => Some(Self::QuarterNegative),
            _ => None,
        }
    }
}

/// Applies `op` element-wise to `dst` in place.
///
/// For `Add` and `Mul`, if `rhs` is `Some(slice)` it must have the same length as `dst`;
/// otherwise scalar `p0` is used. For `Clamp`, `p0` is `min` and `p1` is `max`.
pub fn eval_density_batch(
    op: DensityOp,
    dst: &mut [f32],
    rhs: Option<&[f32]>,
    p0: f32,
    p1: f32,
) -> bool {
    match op {
        DensityOp::Add => {
            if let Some(r) = rhs {
                if r.len() != dst.len() {
                    return false;
                }
                for (d, &v) in dst.iter_mut().zip(r.iter()) {
                    *d += v;
                }
            } else {
                for d in dst.iter_mut() {
                    *d += p0;
                }
            }
        }
        DensityOp::Mul => {
            if let Some(r) = rhs {
                if r.len() != dst.len() {
                    return false;
                }
                for (d, &v) in dst.iter_mut().zip(r.iter()) {
                    *d *= v;
                }
            } else {
                for d in dst.iter_mut() {
                    *d *= p0;
                }
            }
        }
        DensityOp::Clamp => {
            if p0 > p1 {
                return false;
            }
            for d in dst.iter_mut() {
                *d = d.clamp(p0, p1);
            }
        }
        DensityOp::Abs => {
            for d in dst.iter_mut() {
                *d = d.abs();
            }
        }
        DensityOp::Square => {
            for d in dst.iter_mut() {
                let x = *d;
                *d = x * x;
            }
        }
        DensityOp::Cube => {
            for d in dst.iter_mut() {
                let x = *d;
                *d = x * x * x;
            }
        }
        DensityOp::Squeeze => {
            for d in dst.iter_mut() {
                let c = d.clamp(-1.0, 1.0);
                // Match vanilla bit-for-bit: `c / 2 - cube(c) / 24`. Multiplying
                // by `1.0 / 24.0` differs by up to 1 ulp and can flip blocks at
                // density thresholds, changing generated terrain.
                *d = c * 0.5 - (c * c * c) / 24.0;
            }
        }
        DensityOp::HalfNegative => {
            for d in dst.iter_mut() {
                let x = *d;
                *d = if x > 0.0 { x } else { x * 0.5 };
            }
        }
        DensityOp::QuarterNegative => {
            for d in dst.iter_mut() {
                let x = *d;
                *d = if x > 0.0 { x } else { x * 0.25 };
            }
        }
    }
    true
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn density_ops_match_vanilla_semantics() {
        let mut buf = [-2.0f32, -0.5, 0.0, 0.5, 2.0];
        assert!(eval_density_batch(DensityOp::Add, &mut buf, None, 1.0, 0.0));
        assert_eq!(buf, [-1.0, 0.5, 1.0, 1.5, 3.0]);

        let rhs = [2.0f32, 2.0, 2.0, 2.0, 2.0];
        assert!(eval_density_batch(
            DensityOp::Mul,
            &mut buf,
            Some(&rhs),
            0.0,
            0.0
        ));
        assert_eq!(buf, [-2.0, 1.0, 2.0, 3.0, 6.0]);

        assert!(eval_density_batch(
            DensityOp::Clamp,
            &mut buf,
            None,
            -1.0,
            2.0
        ));
        assert_eq!(buf, [-1.0, 1.0, 2.0, 2.0, 2.0]);

        assert!(eval_density_batch(
            DensityOp::HalfNegative,
            &mut buf,
            None,
            0.0,
            0.0
        ));
        assert_eq!(buf, [-0.5, 1.0, 2.0, 2.0, 2.0]);

        assert!(eval_density_batch(
            DensityOp::QuarterNegative,
            &mut buf,
            None,
            0.0,
            0.0
        ));
        assert_eq!(buf, [-0.125, 1.0, 2.0, 2.0, 2.0]);

        let mut sq = [-2.0f32, 0.0, 2.0];
        assert!(eval_density_batch(
            DensityOp::Squeeze,
            &mut sq,
            None,
            0.0,
            0.0
        ));
        assert!((sq[0] - (-1.0 / 2.0 + 1.0 / 24.0)).abs() < 1e-6);
        assert_eq!(sq[1], 0.0);
        assert!((sq[2] - (1.0 / 2.0 - 1.0 / 24.0)).abs() < 1e-6);
    }
}
