// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

//! Hardware-accelerated AArch64 128-bit NEON (`+neon`) and HW CRC32C (`+crc`) kernels
//! for URI segment scanning, equality, and hash-table indexing, with bit-exact portable
//! scalar fallbacks for `rust_test_host`.
//!
//! Strictly ZERO SVE / SVE2 (SM8735: Cortex-A720 + Cortex-X4).

pub const CRC_SEED: u32 = 0x9E37_79B9;
const CRC32C_POLY: u32 = 0x82F6_3B78;

/// Portable Castagnoli CRC32C step for one byte (bit-exact with AArch64 `crc32cb`).
#[inline(always)]
pub const fn crc32c_u8_scalar(mut crc: u32, byte: u8) -> u32 {
    crc ^= byte as u32;
    let mut i = 0;
    while i < 8 {
        let mask = (crc & 1).wrapping_neg();
        crc = (crc >> 1) ^ (CRC32C_POLY & mask);
        i += 1;
    }
    crc
}

/// Portable scalar Castagnoli CRC32C over a byte slice.
pub fn crc32c_bytes_scalar(mut crc: u32, data: &[u8]) -> u32 {
    for &b in data {
        crc = crc32c_u8_scalar(crc, b);
    }
    crc
}

/// AArch64 HW CRC32C (`__crc32cd`/`cw`/`ch`/`cb`) over a byte slice, with bit-exact
/// portable scalar fallback on non-aarch64 hosts.
#[inline]
pub fn crc32c_bytes(mut crc: u32, data: &[u8]) -> u32 {
    #[cfg(target_arch = "aarch64")]
    {
        use core::arch::aarch64::{__crc32cb, __crc32cd, __crc32ch, __crc32cw};
        let mut ptr = data.as_ptr();
        let mut rem = data.len();
        // SAFETY: Every read is bounded by `rem`; unaligned reads via `read_unaligned`.
        // `+crc` is enabled via `yasvara_hw_rust_defaults` on SM8735 (ARMv9.2).
        unsafe {
            while rem >= 8 {
                let v = core::ptr::read_unaligned(ptr as *const u64);
                crc = __crc32cd(crc, v);
                ptr = ptr.add(8);
                rem -= 8;
            }
            if rem >= 4 {
                let v = core::ptr::read_unaligned(ptr as *const u32);
                crc = __crc32cw(crc, v);
                ptr = ptr.add(4);
                rem -= 4;
            }
            if rem >= 2 {
                let v = core::ptr::read_unaligned(ptr as *const u16);
                crc = __crc32ch(crc, v);
                ptr = ptr.add(2);
                rem -= 2;
            }
            if rem == 1 {
                crc = __crc32cb(crc, *ptr);
            }
        }
        crc
    }
    #[cfg(not(target_arch = "aarch64"))]
    {
        crc = crc32c_bytes_scalar(crc, data);
        crc
    }
}

/// Computes a non-zero HW CRC32C segment hash.
#[inline]
pub fn hash_segment(seg: &[u8]) -> u32 {
    let h = crc32c_bytes(CRC_SEED ^ (seg.len() as u32), seg);
    if h == 0 { 1 } else { h }
}

/// Portable scalar first-occurrence byte search.
#[inline]
pub fn find_byte_scalar(haystack: &[u8], needle: u8) -> Option<usize> {
    for (i, &b) in haystack.iter().enumerate() {
        if b == needle {
            return Some(i);
        }
    }
    None
}

/// AArch64 NEON 16-byte-wide (`vld1q_u8` + `vceqq_u8` + `vmaxvq_u8`) delimiter search
/// with bit-exact scalar fallback.
#[inline]
pub fn find_byte(haystack: &[u8], needle: u8) -> Option<usize> {
    let len = haystack.len();
    let mut i = 0usize;

    #[cfg(target_arch = "aarch64")]
    // SAFETY: `i + 16 <= len` guarantees 16 readable bytes; NEON is mandatory on AArch64.
    unsafe {
        use core::arch::aarch64::{
            vceqq_u8, vdupq_n_u8, vgetq_lane_u64, vld1q_u8, vmaxvq_u8, vreinterpretq_u64_u8,
        };
        let vneedle = vdupq_n_u8(needle);
        let ptr = haystack.as_ptr();
        while i + 16 <= len {
            let v = vld1q_u8(ptr.add(i));
            let eq = vceqq_u8(v, vneedle);
            if vmaxvq_u8(eq) != 0 {
                let eq64 = vreinterpretq_u64_u8(eq);
                let lo = vgetq_lane_u64::<0>(eq64);
                if lo != 0 {
                    return Some(i + ((lo.trailing_zeros() as usize) >> 3));
                }
                let hi = vgetq_lane_u64::<1>(eq64);
                return Some(i + 8 + ((hi.trailing_zeros() as usize) >> 3));
            }
            i += 16;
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

/// Portable scalar byte slice equality.
#[inline]
pub fn bytes_eq_scalar(a: &[u8], b: &[u8]) -> bool {
    a == b
}

/// AArch64 NEON 16-byte-wide (`vld1q_u8` + `vceqq_u8` + `vminvq_u8`) segment equality
/// with bit-exact scalar fallback.
#[inline]
pub fn bytes_eq(a: &[u8], b: &[u8]) -> bool {
    if a.len() != b.len() {
        return false;
    }
    let len = a.len();
    let mut i = 0usize;

    #[cfg(target_arch = "aarch64")]
    // SAFETY: `i + 16 <= len` guarantees 16 readable bytes in both `a` and `b`.
    unsafe {
        use core::arch::aarch64::{vceqq_u8, vld1q_u8, vminvq_u8};
        let pa = a.as_ptr();
        let pb = b.as_ptr();
        while i + 16 <= len {
            let va = vld1q_u8(pa.add(i));
            let vb = vld1q_u8(pb.add(i));
            if vminvq_u8(vceqq_u8(va, vb)) != 0xFF {
                return false;
            }
            i += 16;
        }
    }

    while i < len {
        if a[i] != b[i] {
            return false;
        }
        i += 1;
    }
    true
}
