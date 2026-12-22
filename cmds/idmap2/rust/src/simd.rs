// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

//! Hand-written AArch64 NEON + ARMv8.1 HW CRC32/CRC32C kernels for SM8735
//! (ARMv9.2 Cortex-A720, strictly 0 SVE/SVE2, with scalar fallbacks for host).

use std::hash::{BuildHasher, Hasher};
use std::sync::atomic::{compiler_fence, Ordering};

/// Hardware-accelerated IEEE 802.3 CRC32 (4-way PMULL + ARMv8 `__crc32d` via `libyasvara_hw`).
#[inline]
pub fn hw_crc32(seed: u32, data: &[u8]) -> u32 {
    #[cfg(feature = "yasvara_hw")]
    {
        yasvara_hw::simd::crc32_hw(seed, data)
    }
    #[cfg(not(feature = "yasvara_hw"))]
    {
        let mut crc = !seed;
        for &b in data {
            crc ^= b as u32;
            for _ in 0..8 {
                let mask = (crc & 1).wrapping_neg();
                crc = (crc >> 1) ^ (0xEDB8_8320 & mask);
            }
        }
        !crc
    }
}

/// Hardware-accelerated Castagnoli CRC32C (ARMv8.1+ `__crc32cd` via `libyasvara_hw`).
#[inline]
pub fn hw_crc32c(seed: u32, data: &[u8]) -> u32 {
    #[cfg(feature = "yasvara_hw")]
    {
        yasvara_hw::simd::crc32c_hw(seed, data)
    }
    #[cfg(not(feature = "yasvara_hw"))]
    {
        let mut crc = !seed;
        for &b in data {
            crc ^= b as u32;
            for _ in 0..8 {
                let mask = (crc & 1).wrapping_neg();
                crc = (crc >> 1) ^ (0x82F6_3B78 & mask);
            }
        }
        !crc
    }
}

/// Fast 64-bit hash state backed by ARMv8.1 HW CRC32C for target container caches
/// and constraint sets.
#[derive(Clone, Copy, Debug)]
pub struct Crc32cHasher {
    lo: u32,
    hi: u32,
}

impl Default for Crc32cHasher {
    #[inline]
    fn default() -> Self {
        Self {
            lo: 0x9E37_79B9,
            hi: 0x85EB_CA6B,
        }
    }
}

impl Hasher for Crc32cHasher {
    #[inline]
    fn write(&mut self, bytes: &[u8]) {
        self.lo = hw_crc32c(self.lo, bytes);
        self.hi = hw_crc32c(self.hi ^ (bytes.len() as u32), bytes);
    }

    #[inline]
    fn finish(&self) -> u64 {
        ((self.hi as u64) << 32) | (self.lo as u64)
    }
}

#[derive(Clone, Copy, Default, Debug)]
pub struct Crc32cBuildHasher;

impl BuildHasher for Crc32cBuildHasher {
    type Hasher = Crc32cHasher;

    #[inline]
    fn build_hasher(&self) -> Self::Hasher {
        Crc32cHasher::default()
    }
}

/// Copies `src` into `dst`, replacing every `/` (`0x2F`) with `@` (`0x40`) using
/// 16-byte-per-cycle AArch64 NEON (`vceqq_u8` + `vbslq_u8`).
///
/// Used by `canonical_idmap_path_for` on the hot path of `IIdmap2::getIdmapPath`,
/// `verifyIdmap`, and `createIdmap`.
#[inline]
pub fn neon_replace_slash_with_at(src: &[u8], dst: &mut Vec<u8>) {
    let start = dst.len();
    dst.resize(start + src.len(), 0);
    let out = &mut dst[start..];

    #[cfg(all(target_arch = "aarch64", target_feature = "neon"))]
    unsafe {
        use core::arch::aarch64::*;
        let slash = vdupq_n_u8(b'/');
        let at = vdupq_n_u8(b'@');
        let mut i = 0usize;
        let n = src.len();
        while i + 16 <= n {
            let v = vld1q_u8(src.as_ptr().add(i));
            let mask = vceqq_u8(v, slash);
            let res = vbslq_u8(mask, at, v);
            vst1q_u8(out.as_mut_ptr().add(i), res);
            i += 16;
        }
        while i < n {
            let b = *src.get_unchecked(i);
            *out.get_unchecked_mut(i) = if b == b'/' { b'@' } else { b };
            i += 1;
        }
    }

    #[cfg(not(all(target_arch = "aarch64", target_feature = "neon")))]
    {
        for (o, &b) in out.iter_mut().zip(src.iter()) {
            *o = if b == b'/' { b'@' } else { b };
        }
    }
}

/// Returns `true` if every byte in `buf` is zero, using 16-byte NEON vector OR
/// reduction (`vorrq_u8` + `vmaxvq_u8`).
#[inline]
pub fn neon_is_all_zero(buf: &[u8]) -> bool {
    #[cfg(all(target_arch = "aarch64", target_feature = "neon"))]
    unsafe {
        use core::arch::aarch64::*;
        let mut acc = vdupq_n_u8(0);
        let mut i = 0usize;
        let n = buf.len();
        while i + 16 <= n {
            let v = vld1q_u8(buf.as_ptr().add(i));
            acc = vorrq_u8(acc, v);
            i += 16;
        }
        if vmaxvq_u8(acc) != 0 {
            return false;
        }
        while i < n {
            if *buf.get_unchecked(i) != 0 {
                return false;
            }
            i += 1;
        }
        true
    }

    #[cfg(not(all(target_arch = "aarch64", target_feature = "neon")))]
    {
        buf.iter().all(|&b| b == 0)
    }
}

/// Vectorized byte-slice equality using 16-byte AArch64 NEON (`vceqq_u8` + `vminvq_u8`).
#[inline]
pub fn neon_memeq(a: &[u8], b: &[u8]) -> bool {
    if a.len() != b.len() {
        return false;
    }
    #[cfg(all(target_arch = "aarch64", target_feature = "neon"))]
    unsafe {
        use core::arch::aarch64::*;
        let mut i = 0usize;
        let n = a.len();
        while i + 16 <= n {
            let va = vld1q_u8(a.as_ptr().add(i));
            let vb = vld1q_u8(b.as_ptr().add(i));
            if vminvq_u8(vceqq_u8(va, vb)) != 0xFF {
                return false;
            }
            i += 16;
        }
        while i < n {
            if *a.get_unchecked(i) != *b.get_unchecked(i) {
                return false;
            }
            i += 1;
        }
        true
    }

    #[cfg(not(all(target_arch = "aarch64", target_feature = "neon")))]
    {
        a == b
    }
}

/// Vectorized 4-lane `u32` scan using AArch64 NEON (`vceqq_u32` + `vmaxvq_u32`) for
/// rapid resource ID table scanning in `.idmap` data sections.
#[inline]
pub fn neon_find_u32(slice: &[u32], needle: u32) -> Option<usize> {
    #[cfg(all(target_arch = "aarch64", target_feature = "neon"))]
    unsafe {
        use core::arch::aarch64::*;
        let target = vdupq_n_u32(needle);
        let mut i = 0usize;
        let n = slice.len();
        while i + 4 <= n {
            let v = vld1q_u32(slice.as_ptr().add(i));
            if vmaxvq_u32(vceqq_u32(v, target)) != 0 {
                for lane in 0..4 {
                    if *slice.get_unchecked(i + lane) == needle {
                        return Some(i + lane);
                    }
                }
            }
            i += 4;
        }
        while i < n {
            if *slice.get_unchecked(i) == needle {
                return Some(i);
            }
            i += 1;
        }
        None
    }

    #[cfg(not(all(target_arch = "aarch64", target_feature = "neon")))]
    {
        slice.iter().position(|&x| x == needle)
    }
}

/// Batch 4-lane NEON resource ID lookup over a slice of `u32` IDs.
#[inline]
pub fn neon_batch_find_u32(haystack: &[u32], needles: &[u32]) -> Vec<Option<usize>> {
    let mut out = Vec::with_capacity(needles.len());
    for &needle in needles {
        out.push(neon_find_u32(haystack, needle));
    }
    out
}

/// Bulk-decodes little-endian `u32` values from `src` (length must be a multiple of 4)
/// into `out` using 16-byte (4 x `u32`) AArch64 NEON vector loads/stores.
#[inline]
pub fn neon_read_u32_le_batch(src: &[u8], out: &mut Vec<u32>) {
    let count = src.len() / 4;
    if count == 0 {
        return;
    }
    let start = out.len();
    out.resize(start + count, 0);
    let dst = &mut out[start..];

    #[cfg(all(
        target_arch = "aarch64",
        target_feature = "neon",
        target_endian = "little"
    ))]
    unsafe {
        use core::arch::aarch64::*;
        let mut i = 0usize;
        let mut byte_off = 0usize;
        while i + 4 <= count {
            let raw = vld1q_u8(src.as_ptr().add(byte_off));
            let words = vreinterpretq_u32_u8(raw);
            vst1q_u32(dst.as_mut_ptr().add(i), words);
            i += 4;
            byte_off += 16;
        }
        while i < count {
            let p = src.as_ptr().add(byte_off);
            *dst.get_unchecked_mut(i) = u32::from_le_bytes([
                *p,
                *p.add(1),
                *p.add(2),
                *p.add(3),
            ]);
            i += 1;
            byte_off += 4;
        }
    }

    #[cfg(not(all(
        target_arch = "aarch64",
        target_feature = "neon",
        target_endian = "little"
    )))]
    {
        for (slot, chunk) in dst.iter_mut().zip(src.chunks_exact(4)) {
            *slot = u32::from_le_bytes([chunk[0], chunk[1], chunk[2], chunk[3]]);
        }
    }
}

/// Returns `true` if `bytes` is non-empty and consists solely of printable ASCII
/// characters (`0x20..=0x7E`, rejecting NUL, control characters, and non-ASCII bytes),
/// using 16-byte AArch64 NEON range comparisons (`vcgeq_u8` + `vcleq_u8` + `vminvq_u8`).
#[inline]
pub fn neon_is_valid_ascii_path(bytes: &[u8]) -> bool {
    if bytes.is_empty() {
        return false;
    }
    #[cfg(all(target_arch = "aarch64", target_feature = "neon"))]
    unsafe {
        use core::arch::aarch64::*;
        let lo = vdupq_n_u8(0x20);
        let hi = vdupq_n_u8(0x7E);
        let mut i = 0usize;
        let n = bytes.len();
        while i + 16 <= n {
            let v = vld1q_u8(bytes.as_ptr().add(i));
            let ok = vandq_u8(vcgeq_u8(v, lo), vcleq_u8(v, hi));
            if vminvq_u8(ok) != 0xFF {
                return false;
            }
            i += 16;
        }
        while i < n {
            let b = *bytes.get_unchecked(i);
            if !(0x20..=0x7E).contains(&b) {
                return false;
            }
            i += 1;
        }
        true
    }

    #[cfg(not(all(target_arch = "aarch64", target_feature = "neon")))]
    {
        bytes.iter().all(|&b| (0x20..=0x7E).contains(&b))
    }
}

/// Returns `true` if `bytes` is a safe single filename component: non-empty, not `.` or `..`,
/// printable ASCII (`0x20..=0x7E`), and contains no `/` path separator (`0x2F`),
/// verified in 16-byte chunks via AArch64 NEON.
#[inline]
pub fn neon_is_safe_filename_component(bytes: &[u8]) -> bool {
    if bytes.is_empty() || bytes == b"." || bytes == b".." {
        return false;
    }
    #[cfg(all(target_arch = "aarch64", target_feature = "neon"))]
    unsafe {
        use core::arch::aarch64::*;
        let lo = vdupq_n_u8(0x20);
        let hi = vdupq_n_u8(0x7E);
        let slash = vdupq_n_u8(b'/');
        let mut i = 0usize;
        let n = bytes.len();
        while i + 16 <= n {
            let v = vld1q_u8(bytes.as_ptr().add(i));
            let in_range = vandq_u8(vcgeq_u8(v, lo), vcleq_u8(v, hi));
            let has_slash = vceqq_u8(v, slash);
            if vminvq_u8(in_range) != 0xFF || vmaxvq_u8(has_slash) != 0 {
                return false;
            }
            i += 16;
        }
        while i < n {
            let b = *bytes.get_unchecked(i);
            if !(0x20..=0x7E).contains(&b) || b == b'/' {
                return false;
            }
            i += 1;
        }
        true
    }

    #[cfg(not(all(target_arch = "aarch64", target_feature = "neon")))]
    {
        bytes.iter().all(|&b| (0x20..=0x7E).contains(&b) && b != b'/')
    }
}

/// Hand-written AArch64 NEON memory wipe for temporary buffers.
#[inline]
pub fn neon_zeroize(buf: &mut [u8]) {
    #[cfg(all(target_arch = "aarch64", target_feature = "neon"))]
    unsafe {
        use core::arch::aarch64::*;
        let zero = vdupq_n_u8(0);
        let mut ptr = buf.as_mut_ptr();
        let mut rem = buf.len();
        while rem >= 16 {
            vst1q_u8(ptr, zero);
            ptr = ptr.add(16);
            rem -= 16;
        }
        while rem > 0 {
            core::ptr::write_volatile(ptr, 0);
            ptr = ptr.add(1);
            rem -= 1;
        }
    }

    #[cfg(not(all(target_arch = "aarch64", target_feature = "neon")))]
    {
        for b in buf.iter_mut() {
            unsafe { core::ptr::write_volatile(b, 0) };
        }
    }
    core::hint::black_box(buf.as_mut_ptr());
    compiler_fence(Ordering::SeqCst);
}
