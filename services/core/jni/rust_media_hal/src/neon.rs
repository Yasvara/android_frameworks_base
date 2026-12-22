// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

//! AArch64 NEON kernels for BroadcastRadio and TvInputHal.

#[cfg(target_arch = "aarch64")]
use core::arch::aarch64::{
    vceqq_s32, vceqq_u32, vdupq_n_s32, vdupq_n_u32, vld1q_s32, vld1q_u32, vld1q_u64, vmaxvq_u32,
    vst1q_u32, vst1q_u64,
};

/// AArch64 NEON 4-wide `u32` membership test (`vld1q_u32` + `vceqq_u32` + `vmaxvq_u32`).
#[inline]
pub fn contains_u32_neon(haystack: &[u32], needle: u32) -> bool {
    let len = haystack.len();
    let mut i = 0usize;

    #[cfg(target_arch = "aarch64")]
    {
        // SAFETY: NEON is mandatory on AArch64; `i + 4 <= len` bounds-checks vector loads.
        unsafe {
            let vneedle = vdupq_n_u32(needle);
            while i + 4 <= len {
                let v = vld1q_u32(haystack.as_ptr().add(i));
                if vmaxvq_u32(vceqq_u32(v, vneedle)) != 0 {
                    return true;
                }
                i += 4;
            }
        }
    }

    while i < len {
        if haystack[i] == needle {
            return true;
        }
        i += 1;
    }
    false
}

/// AArch64 NEON 4-wide `i32` search returning index or `None`.
#[inline]
pub fn find_i32_neon(haystack: &[i32], needle: i32) -> Option<usize> {
    let len = haystack.len();
    let mut i = 0usize;

    #[cfg(target_arch = "aarch64")]
    {
        // SAFETY: NEON is mandatory on AArch64; `i + 4 <= len` bounds-checks vector loads.
        unsafe {
            let vneedle = vdupq_n_s32(needle);
            while i + 4 <= len {
                let v = vld1q_s32(haystack.as_ptr().add(i));
                if vmaxvq_u32(vceqq_s32(v, vneedle)) != 0 {
                    for j in 0..4 {
                        if *haystack.get_unchecked(i + j) == needle {
                            return Some(i + j);
                        }
                    }
                }
                i += 4;
            }
        }
    }

    while i < len {
        if haystack[i] == needle {
            return Some(i);
        }
        i += 1;
    }
    None
}

/// AArch64 NEON 4-wide copy of `u32` elements into `i32` buffer.
#[inline]
pub fn copy_u32_to_i32_neon(dst: &mut [i32], src: &[u32]) {
    let len = dst.len().min(src.len());
    let mut i = 0usize;

    #[cfg(target_arch = "aarch64")]
    {
        // SAFETY: NEON is mandatory on AArch64; `dst` and `src` are disjoint slices of length >= `len`.
        unsafe {
            let dst_u32 = dst.as_mut_ptr() as *mut u32;
            while i + 4 <= len {
                let v = vld1q_u32(src.as_ptr().add(i));
                vst1q_u32(dst_u32.add(i), v);
                i += 4;
            }
        }
    }

    while i < len {
        dst[i] = src[i] as i32;
        i += 1;
    }
}

/// AArch64 NEON 2-wide copy of `u64` elements into `i64` buffer.
#[inline]
pub fn copy_u64_to_i64_neon(dst: &mut [i64], src: &[u64]) {
    let len = dst.len().min(src.len());
    let mut i = 0usize;

    #[cfg(target_arch = "aarch64")]
    {
        // SAFETY: NEON is mandatory on AArch64; `dst` and `src` are disjoint slices of length >= `len`.
        unsafe {
            let dst_u64 = dst.as_mut_ptr() as *mut u64;
            while i + 2 <= len {
                let v = vld1q_u64(src.as_ptr().add(i));
                vst1q_u64(dst_u64.add(i), v);
                i += 2;
            }
        }
    }

    while i < len {
        dst[i] = src[i] as i64;
        i += 1;
    }
}
