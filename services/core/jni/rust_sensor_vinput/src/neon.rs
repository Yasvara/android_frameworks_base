// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

//! AArch64 NEON kernels for SensorService and VirtualInputDeviceController.

#[cfg(target_arch = "aarch64")]
use core::arch::aarch64::{vceqq_f32, vld1q_f32, vst1q_f32, vst1q_u32};

/// Copies `len` floats from `src` to `dst` using AArch64 NEON 4-wide vectors.
#[inline]
pub fn copy_f32_neon(dst: &mut [f32], src: &[f32]) {
    let len = dst.len().min(src.len());
    let mut i = 0usize;

    #[cfg(target_arch = "aarch64")]
    {
        // SAFETY: NEON is mandatory on AArch64; `i + 4 <= len` bounds-checks vector loads/stores.
        unsafe {
            while i + 4 <= len {
                let v = vld1q_f32(src.as_ptr().add(i));
                vst1q_f32(dst.as_mut_ptr().add(i), v);
                i += 4;
            }
        }
    }

    while i < len {
        dst[i] = src[i];
        i += 1;
    }
}

/// Evaluates `is_not_nan` for 8 `f32` lanes using two AArch64 NEON `vceqq_f32(v, v)` instructions.
/// Returns an 8-bit bitmask where bit `i` is 1 iff `vals[i]` is not NaN.
#[inline]
pub fn not_nan_mask_8_neon(vals: &[f32; 8]) -> u8 {
    #[cfg(target_arch = "aarch64")]
    {
        let mut masks = [0u32; 8];
        // SAFETY: NEON is mandatory on AArch64; `vals` has 8 elements and `masks` has 8 elements.
        unsafe {
            let v0 = vld1q_f32(vals.as_ptr());
            let v1 = vld1q_f32(vals.as_ptr().add(4));
            let m0 = vceqq_f32(v0, v0);
            let m1 = vceqq_f32(v1, v1);
            vst1q_u32(masks.as_mut_ptr(), m0);
            vst1q_u32(masks.as_mut_ptr().add(4), m1);
        }
        let mut bits = 0u8;
        let mut i = 0usize;
        while i < 8 {
            if masks[i] != 0 {
                bits |= 1u8 << i;
            }
            i += 1;
        }
        bits
    }

    #[cfg(not(target_arch = "aarch64"))]
    {
        let mut bits = 0u8;
        let mut i = 0usize;
        while i < 8 {
            if !vals[i].is_nan() {
                bits |= 1u8 << i;
            }
            i += 1;
        }
        bits
    }
}
