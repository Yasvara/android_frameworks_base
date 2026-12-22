// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

//! Hand-written AArch64 NEON + ARMv8.1 HW CRC32C primitives for `incidentd`.
//!
//! Targets SM8735 (ARMv9.2 Cortex-A720): strictly 128-bit NEON (`target_feature = "neon"`)
//! and ARMv8.1 HW CRC32C (`yasvara_hw::simd::crc32c_hw`), strictly 0 SVE/SVE2.

use std::hash::{BuildHasher, Hasher};

/// Hardware-accelerated CRC32C (Castagnoli) over `data` seeded with `seed`.
///
/// Uses ARMv8.1 `__crc32cd`/`__crc32cb` via `libyasvara_hw` on device builds,
/// with a deterministic scalar fallback for host unit tests.
#[inline]
pub fn crc32c(seed: u32, data: &[u8]) -> u32 {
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

/// Computes a hardware CRC32C integrity digest for an incident section payload,
/// domain-separated by `section_id`.
#[inline]
pub fn section_checksum_crc32c(section_id: i32, payload: &[u8]) -> u32 {
    let seed = crc32c(0x5941_5356, &section_id.to_le_bytes());
    crc32c(seed, payload)
}

/// Counts protobuf varint terminator bytes (`(b & 0x80) == 0`) in `data` using
/// hand-written 128-bit AArch64 NEON (`vld1q_u8` + `vcgeq_s8` + `vsubq_u8` + `vpaddlq_*`).
///
/// Useful for fast wire-format profiling and dense packed-varint validation.
#[inline]
pub fn neon_count_varint_terminators(data: &[u8]) -> usize {
    #[cfg(all(target_arch = "aarch64", target_feature = "neon"))]
    unsafe {
        use core::arch::aarch64::*;
        let ptr = data.as_ptr();
        let len = data.len();
        let mut i = 0usize;
        let mut total = 0usize;
        let zero_s8 = vdupq_n_s8(0);

        // Process up to 255 chunks of 16 bytes before widening to prevent u8 lane overflow.
        while i + 16 <= len {
            let mut acc = vdupq_n_u8(0);
            let mut inner = 0usize;
            while inner < 255 && i + 16 <= len {
                let v = vreinterpretq_s8_u8(vld1q_u8(ptr.add(i)));
                // Signed byte >= 0 iff MSB == 0 (varint terminator); mask lane is 0xFF (-1).
                let is_term = vcgeq_s8(v, zero_s8);
                acc = vsubq_u8(acc, is_term);
                i += 16;
                inner += 1;
            }
            // Widen u8 lanes to u16 -> u32 -> u64 to avoid any overflow.
            let sum16 = vpaddlq_u8(acc);
            let sum32 = vpaddlq_u16(sum16);
            let sum64 = vpaddlq_u32(sum32);
            total += (vgetq_lane_u64(sum64, 0) + vgetq_lane_u64(sum64, 1)) as usize;
        }

        while i < len {
            if (*ptr.add(i) & 0x80) == 0 {
                total += 1;
            }
            i += 1;
        }
        total
    }
    #[cfg(not(all(target_arch = "aarch64", target_feature = "neon")))]
    {
        data.iter().filter(|&&b| (b & 0x80) == 0).count()
    }
}

/// Scans `buf` starting at `start` for the first byte with MSB == 0 (end of a protobuf varint),
/// using hand-written 128-bit NEON (`vcgeq_s8` + `vshrn_n_u16` + `trailing_zeros`) when at least
/// 16 bytes remain.
#[inline]
pub fn neon_find_varint_end(buf: &[u8], start: usize) -> Option<usize> {
    let rem = buf.get(start..)?;
    #[cfg(all(target_arch = "aarch64", target_feature = "neon"))]
    unsafe {
        use core::arch::aarch64::*;
        if rem.len() >= 16 {
            let v = vreinterpretq_s8_u8(vld1q_u8(rem.as_ptr()));
            let is_term = vcgeq_s8(v, vdupq_n_s8(0));
            let narrowed = vshrn_n_u16(vreinterpretq_u16_u8(is_term), 4);
            let mask = vget_lane_u64(vreinterpret_u64_u8(narrowed), 0);
            if mask != 0 {
                return Some(start + (mask.trailing_zeros() >> 2) as usize);
            }
            // Protobuf varints are at most 10 bytes; if none of the first 16 bytes
            // had MSB == 0, the varint is malformed/overflowing.
            return None;
        }
    }
    for (idx, &b) in rem.iter().take(10).enumerate() {
        if (b & 0x80) == 0 {
            return Some(start + idx);
        }
    }
    None
}

/// Finds the first occurrence of `needle` in `haystack` using hand-written 128-bit NEON
/// (`vdupq_n_u8` + `vceqq_u8` + `vshrn_n_u16` + `trailing_zeros`), scanning 16 bytes per iteration.
#[inline]
pub fn neon_find_byte(haystack: &[u8], needle: u8) -> Option<usize> {
    #[cfg(all(target_arch = "aarch64", target_feature = "neon"))]
    unsafe {
        use core::arch::aarch64::*;
        let ptr = haystack.as_ptr();
        let len = haystack.len();
        let vneedle = vdupq_n_u8(needle);
        let mut i = 0usize;

        while i + 16 <= len {
            let chunk = vld1q_u8(ptr.add(i));
            let cmp = vceqq_u8(chunk, vneedle);
            let narrowed = vshrn_n_u16(vreinterpretq_u16_u8(cmp), 4);
            let mask = vget_lane_u64(vreinterpret_u64_u8(narrowed), 0);
            if mask != 0 {
                return Some(i + (mask.trailing_zeros() >> 2) as usize);
            }
            i += 16;
        }
        while i < len {
            if *ptr.add(i) == needle {
                return Some(i);
            }
            i += 1;
        }
        None
    }
    #[cfg(not(all(target_arch = "aarch64", target_feature = "neon")))]
    {
        haystack.iter().position(|&b| b == needle)
    }
}

/// Replaces all occurrences of `needle` in `buf` with `replacement` in-place
/// using hand-written AArch64 NEON (`vceqq_u8` + `vbslq_u8`).
#[inline]
pub fn neon_replace_byte(buf: &mut [u8], needle: u8, replacement: u8) {
    #[cfg(all(target_arch = "aarch64", target_feature = "neon"))]
    unsafe {
        use core::arch::aarch64::*;
        let ptr = buf.as_mut_ptr();
        let len = buf.len();
        let vneedle = vdupq_n_u8(needle);
        let vrepl = vdupq_n_u8(replacement);
        let mut i = 0usize;

        while i + 16 <= len {
            let chunk = vld1q_u8(ptr.add(i));
            let mask = vceqq_u8(chunk, vneedle);
            let out = vbslq_u8(mask, vrepl, chunk);
            vst1q_u8(ptr.add(i), out);
            i += 16;
        }
        while i < len {
            let p = ptr.add(i);
            if *p == needle {
                *p = replacement;
            }
            i += 1;
        }
    }
    #[cfg(not(all(target_arch = "aarch64", target_feature = "neon")))]
    {
        for b in buf.iter_mut() {
            if *b == needle {
                *b = replacement;
            }
        }
    }
}

/// Sanitizes non-whitespace ASCII control bytes (`0x00..=0x1F` excluding `\t`, `\n`, `\r`,
/// plus `0x7F` DEL) in `buf` in-place with `replacement`, using hand-written 128-bit AArch64 NEON
/// (`vcltq_u8` + `vceqq_u8` + `vorrq_u8` + `vbicq_u8` + `vbslq_u8`).
#[inline]
pub fn neon_sanitize_control_bytes(buf: &mut [u8], replacement: u8) {
    #[cfg(all(target_arch = "aarch64", target_feature = "neon"))]
    unsafe {
        use core::arch::aarch64::*;
        let ptr = buf.as_mut_ptr();
        let len = buf.len();
        let vspace = vdupq_n_u8(0x20);
        let vtab = vdupq_n_u8(b'\t');
        let vlf = vdupq_n_u8(b'\n');
        let vcr = vdupq_n_u8(b'\r');
        let vdel = vdupq_n_u8(0x7F);
        let vrepl = vdupq_n_u8(replacement);
        let mut i = 0usize;

        while i + 16 <= len {
            let chunk = vld1q_u8(ptr.add(i));
            let lt_space = vcltq_u8(chunk, vspace);
            let keep_ws = vorrq_u8(
                vorrq_u8(vceqq_u8(chunk, vtab), vceqq_u8(chunk, vlf)),
                vceqq_u8(chunk, vcr),
            );
            let bad_ctrl = vbicq_u8(lt_space, keep_ws);
            let mask = vorrq_u8(bad_ctrl, vceqq_u8(chunk, vdel));
            let out = vbslq_u8(mask, vrepl, chunk);
            vst1q_u8(ptr.add(i), out);
            i += 16;
        }
        while i < len {
            let p = ptr.add(i);
            let b = *p;
            if (b < 0x20 && b != b'\t' && b != b'\n' && b != b'\r') || b == 0x7F {
                *p = replacement;
            }
            i += 1;
        }
    }
    #[cfg(not(all(target_arch = "aarch64", target_feature = "neon")))]
    {
        for b in buf.iter_mut() {
            if (*b < 0x20 && *b != b'\t' && *b != b'\n' && *b != b'\r') || *b == 0x7F {
                *b = replacement;
            }
        }
    }
}

/// Fast 64-bit hasher backed by ARMv8.1 HW CRC32C.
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
        self.lo = crc32c(self.lo, bytes);
        self.hi = crc32c(self.hi ^ (bytes.len() as u32), bytes);
    }

    #[inline]
    fn write_u64(&mut self, i: u64) {
        self.lo = crc32c(self.lo, &i.to_ne_bytes());
        self.hi = self.hi.wrapping_mul(0x27D4_EB2D) ^ (i as u32);
    }

    #[inline]
    fn write_i32(&mut self, i: i32) {
        self.lo = crc32c(self.lo, &i.to_ne_bytes());
        self.hi = self.hi.wrapping_mul(0x27D4_EB2D) ^ (i as u32);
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
