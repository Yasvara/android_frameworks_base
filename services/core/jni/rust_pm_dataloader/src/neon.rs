// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

//! AArch64 NEON + ARMv8 CRC32C kernels for PackageManagerShellCommandDataLoader.

#[cfg(target_arch = "aarch64")]
use core::arch::aarch64::{
    __crc32cb, __crc32cd, __crc32cw, vceqq_s16, vdupq_n_s16, vld1q_s16, vmaxvq_u16,
};

/// Finds the index of `needle` inside `items[0..len]`, returning `Some(idx)` or `None`.
/// Uses AArch64 NEON 8-lane `i16` comparison (`vceqq_s16` + `vmaxvq_u16`).
#[inline]
pub fn find_i16_neon(items: &[i16], needle: i16) -> Option<usize> {
    let len = items.len();
    let mut i = 0usize;

    #[cfg(target_arch = "aarch64")]
    {
        // SAFETY: NEON is mandatory on AArch64; bounds checked via `i + 8 <= len`.
        unsafe {
            let vneedle = vdupq_n_s16(needle);
            while i + 8 <= len {
                let chunk = vld1q_s16(items.as_ptr().add(i));
                let cmp = vceqq_s16(chunk, vneedle);
                if vmaxvq_u16(cmp) != 0 {
                    for j in 0..8 {
                        if *items.get_unchecked(i + j) == needle {
                            return Some(i + j);
                        }
                    }
                }
                i += 8;
            }
        }
    }

    while i < len {
        if items[i] == needle {
            return Some(i);
        }
        i += 1;
    }
    None
}

/// Hardware-accelerated ARMv8 CRC32C (with scalar fallback on non-AArch64 host tests).
#[inline]
pub fn crc32c_bytes(data: &[u8], init: u32) -> u32 {
    #[cfg(target_arch = "aarch64")]
    {
        let mut crc = !init;
        let mut idx = 0usize;
        let len = data.len();
        // SAFETY: ARMv8.1+/ARMv9.2 (SM8735) supports CRC32C instructions; all slice accesses are bounds-checked.
        unsafe {
            while idx + 8 <= len {
                let word = u64::from_le_bytes([
                    data[idx],
                    data[idx + 1],
                    data[idx + 2],
                    data[idx + 3],
                    data[idx + 4],
                    data[idx + 5],
                    data[idx + 6],
                    data[idx + 7],
                ]);
                crc = __crc32cd(crc, word);
                idx += 8;
            }
            while idx + 4 <= len {
                let word = u32::from_le_bytes([
                    data[idx],
                    data[idx + 1],
                    data[idx + 2],
                    data[idx + 3],
                ]);
                crc = __crc32cw(crc, word);
                idx += 4;
            }
            while idx < len {
                crc = __crc32cb(crc, data[idx]);
                idx += 1;
            }
        }
        !crc
    }

    #[cfg(not(target_arch = "aarch64"))]
    {
        let mut crc = !init;
        for &b in data {
            crc ^= u32::from(b);
            for _ in 0..8 {
                let mask = (crc & 1).wrapping_neg();
                crc = (crc >> 1) ^ (0x82F6_3B78 & mask);
            }
        }
        !crc
    }
}
