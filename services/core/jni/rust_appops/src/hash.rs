// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

//! Hardware-accelerated AArch64 CRC32C (`+crc`) and 128-bit NEON (`+neon`) kernels
//! with bit-identical portable scalar fallbacks for `rust_test_host`.
//!
//! Strictly NO SVE / NO SVE2 (SM8735: SVE=0, Cortex-A720 + Cortex-X4).

pub const SEED_LO: u32 = 0x9E37_79B9;
pub const SEED_HI: u32 = 0x85EB_CA6B;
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

/// Portable Castagnoli CRC32C for a `u32` (bit-exact with AArch64 `crc32cw`).
#[inline(always)]
pub const fn crc32c_u32_scalar(crc: u32, v: u32) -> u32 {
    let c0 = crc32c_u8_scalar(crc, v as u8);
    let c1 = crc32c_u8_scalar(c0, (v >> 8) as u8);
    let c2 = crc32c_u8_scalar(c1, (v >> 16) as u8);
    crc32c_u8_scalar(c2, (v >> 24) as u8)
}

/// Portable Castagnoli CRC32C for a `u64` (bit-exact with AArch64 `crc32cd`).
#[inline(always)]
pub const fn crc32c_u64_scalar(crc: u32, v: u64) -> u32 {
    let lo = crc32c_u32_scalar(crc, v as u32);
    crc32c_u32_scalar(lo, (v >> 32) as u32)
}

/// Portable Castagnoli CRC32C for a byte slice (bit-exact with AArch64 HW CRC32C).
pub fn crc32c_bytes_scalar(mut crc: u32, data: &[u8]) -> u32 {
    for &b in data {
        crc = crc32c_u8_scalar(crc, b);
    }
    crc
}

/// AArch64 HW CRC32C for `u32` (`__crc32cw`), with bit-exact scalar fallback.
#[inline(always)]
pub fn crc32c_u32(seed: u32, v: u32) -> u32 {
    #[cfg(target_arch = "aarch64")]
    {
        // SAFETY: `+crc` is mandatory on SM8735 (ARMv9.2) and enabled via yasvara_hw_rust_defaults.
        unsafe { core::arch::aarch64::__crc32cw(seed, v) }
    }
    #[cfg(not(target_arch = "aarch64"))]
    {
        crc32c_u32_scalar(seed, v)
    }
}

/// AArch64 HW CRC32C for `u64` (`__crc32cd`), with bit-exact scalar fallback.
#[inline(always)]
pub fn crc32c_u64(seed: u32, v: u64) -> u32 {
    #[cfg(target_arch = "aarch64")]
    {
        // SAFETY: `+crc` is mandatory on SM8735 (ARMv9.2) and enabled via yasvara_hw_rust_defaults.
        unsafe { core::arch::aarch64::__crc32cd(seed, v) }
    }
    #[cfg(not(target_arch = "aarch64"))]
    {
        crc32c_u64_scalar(seed, v)
    }
}

/// AArch64 HW CRC32C over an arbitrary byte slice (`__crc32cd`/`cw`/`ch`/`cb`),
/// with bit-exact portable scalar fallback.
#[inline]
pub fn crc32c_bytes(mut crc: u32, data: &[u8]) -> u32 {
    #[cfg(target_arch = "aarch64")]
    {
        use core::arch::aarch64::{__crc32cb, __crc32cd, __crc32ch, __crc32cw};
        let mut ptr = data.as_ptr();
        let mut rem = data.len();
        // SAFETY: Every pointer advance is bounded by `rem`; unaligned reads via `read_unaligned`.
        // `+crc` is enabled unconditionally on SM8735 (ARMv9.2).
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

/// 64-bit dual-stream HW CRC32C hash of `(uid, bytes)`.
#[inline]
pub fn hash_uid_bytes_64(uid: u32, bytes: &[u8]) -> u64 {
    let lo = crc32c_bytes(crc32c_u32(SEED_LO, uid), bytes);
    let hi = crc32c_bytes(crc32c_u32(SEED_HI, uid ^ 0xA5A5_5A5A), bytes);
    ((hi as u64) << 32) | (lo as u64)
}

/// 64-bit dual-stream HW CRC32C hash of `(uid, pkg, tag)`.
#[inline]
pub fn hash_uid_pkg_tag_64(uid: u32, pkg: &[u8], tag: &[u8]) -> u64 {
    let lo0 = crc32c_bytes(crc32c_u32(SEED_LO, uid), pkg);
    let lo = crc32c_bytes(crc32c_u32(lo0, tag.len() as u32), tag);
    let hi0 = crc32c_bytes(crc32c_u32(SEED_HI, uid ^ 0x5A5A_A5A5), pkg);
    let hi = crc32c_bytes(crc32c_u32(hi0, (pkg.len() as u32) ^ 0xFF), tag);
    ((hi as u64) << 32) | (lo as u64)
}

/// 64-bit dual-stream HW CRC32C hash of a byte slice (guaranteed non-zero for non-empty input).
#[inline]
pub fn hash_tag_64(tag: &[u8]) -> u64 {
    if tag.is_empty() {
        return 0;
    }
    let lo = crc32c_bytes(SEED_LO, tag);
    let hi = crc32c_bytes(SEED_HI ^ (tag.len() as u32), tag);
    let h = ((hi as u64) << 32) | (lo as u64);
    if h == 0 { 1 } else { h }
}

/// 64-bit hash of a package name alone (for package interner table).
#[inline]
pub fn hash_str_64(s: &[u8]) -> u64 {
    let lo = crc32c_bytes(SEED_LO, s);
    let hi = crc32c_bytes(SEED_HI ^ (s.len() as u32), s);
    ((hi as u64) << 32) | (lo as u64)
}

/// Fast 32-bit bucket index hash for a UID.
#[inline(always)]
pub fn hash_uid_32(uid: u32) -> u32 {
    let h = crc32c_u32(SEED_LO, uid);
    crc32c_u32(h, uid.wrapping_mul(0x9E37_79B1))
}

/// Fast 32-bit bucket index hash for an EventSlot key.
#[inline(always)]
pub fn hash_event_key_32(uid: u32, pkg_id: u32, tag_hash: u64, meta_key: u32) -> u32 {
    let h0 = crc32c_u32(SEED_LO, uid);
    let h1 = crc32c_u32(h0, pkg_id);
    let h2 = crc32c_u64(h1, tag_hash);
    crc32c_u32(h2, meta_key)
}

/// Portable scalar exact byte slice equality (oracle for NEON equivalence tests).
#[inline]
pub fn bytes_eq_scalar(a: &[u8], b: &[u8]) -> bool {
    a == b
}

/// AArch64 NEON 128-bit (`vld1q_u8` + `vceqq_u8` + `vminvq_u8`) byte slice equality
/// with bit-exact scalar fallback. Zero heap allocation.
#[inline]
pub fn bytes_eq(a: &[u8], b: &[u8]) -> bool {
    if a.len() != b.len() {
        return false;
    }
    let len = a.len();
    let mut i = 0usize;

    #[cfg(target_arch = "aarch64")]
    // SAFETY: `i + 16 <= len` guarantees 16 readable bytes in both `a` and `b`.
    // NEON is mandatory on AArch64 (SM8735).
    unsafe {
        use core::arch::aarch64::{vceqq_u8, vld1q_u8, vminvq_u8};
        let pa = a.as_ptr();
        let pb = b.as_ptr();
        while i + 16 <= len {
            let va = vld1q_u8(pa.add(i));
            let vb = vld1q_u8(pb.add(i));
            if vminvq_u8(vceqq_u8(va, vb)) == 0 {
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

/// Portable scalar fill of a 96-byte packed-nibble mode array.
#[inline]
pub fn fill_96_bytes_scalar(dst: &mut [u8; 96], val: u8) {
    dst.fill(val);
}

/// AArch64 NEON 128-bit (`vdupq_n_u8` + 6× `vst1q_u8`) bulk fill of a 96-byte packed-nibble array.
#[inline]
pub fn fill_96_bytes(dst: &mut [u8; 96], val: u8) {
    #[cfg(target_arch = "aarch64")]
    // SAFETY: `dst` is exactly 96 bytes = 6 × 16 bytes. NEON is mandatory on AArch64.
    unsafe {
        use core::arch::aarch64::{vdupq_n_u8, vst1q_u8};
        let v = vdupq_n_u8(val);
        let p = dst.as_mut_ptr();
        vst1q_u8(p, v);
        vst1q_u8(p.add(16), v);
        vst1q_u8(p.add(32), v);
        vst1q_u8(p.add(48), v);
        vst1q_u8(p.add(64), v);
        vst1q_u8(p.add(80), v);
    }
    #[cfg(not(target_arch = "aarch64"))]
    {
        fill_96_bytes_scalar(dst, val);
    }
}

/// Portable scalar oracle: returns `true` iff every 4-bit nibble in `modes`
/// is either `0xF` (unset) or equal to the corresponding nibble in `defaults`.
#[inline]
pub fn are_all_modes_default_96_scalar(modes: &[u8; 96], defaults: &[u8; 96]) -> bool {
    for i in 0..96 {
        let m = modes[i];
        let d = defaults[i];
        let m_lo = m & 0x0F;
        let d_lo = d & 0x0F;
        if m_lo != 0x0F && m_lo != d_lo {
            return false;
        }
        let m_hi = m >> 4;
        let d_hi = d >> 4;
        if m_hi != 0x0F && m_hi != d_hi {
            return false;
        }
    }
    true
}

/// AArch64 NEON 128-bit vectorized `areAllModesDefault` check across all 192 packed nibbles (96B).
#[inline]
pub fn are_all_modes_default_96(modes: &[u8; 96], defaults: &[u8; 96]) -> bool {
    #[cfg(target_arch = "aarch64")]
    // SAFETY: `modes` and `defaults` are both 96 bytes = 6 × 16 bytes. NEON is mandatory.
    unsafe {
        use core::arch::aarch64::{
            vandq_u8, vceqq_u8, vdupq_n_u8, vld1q_u8, vminvq_u8, vorrq_u8, vshrq_n_u8,
        };
        let mask_lo = vdupq_n_u8(0x0F);
        let unset = vdupq_n_u8(0x0F);
        let mut all_ok = vdupq_n_u8(0xFF);
        let mp = modes.as_ptr();
        let dp = defaults.as_ptr();
        let mut off = 0usize;
        while off < 96 {
            let mv = vld1q_u8(mp.add(off));
            let dv = vld1q_u8(dp.add(off));

            let m_lo = vandq_u8(mv, mask_lo);
            let d_lo = vandq_u8(dv, mask_lo);
            let ok_lo = vorrq_u8(vceqq_u8(m_lo, unset), vceqq_u8(m_lo, d_lo));

            let m_hi = vshrq_n_u8::<4>(mv);
            let d_hi = vshrq_n_u8::<4>(dv);
            let ok_hi = vorrq_u8(vceqq_u8(m_hi, unset), vceqq_u8(m_hi, d_hi));

            all_ok = vandq_u8(all_ok, vandq_u8(ok_lo, ok_hi));
            off += 16;
        }
        vminvq_u8(all_ok) == 0xFF
    }
    #[cfg(not(target_arch = "aarch64"))]
    {
        are_all_modes_default_96_scalar(modes, defaults)
    }
}

/// Portable scalar oracle: replaces nibbles whose bit-mask in `reset_mask` is set with `defaults`.
#[inline]
pub fn reset_resettable_96_scalar(
    modes: &mut [u8; 96],
    reset_mask: &[u8; 96],
    defaults: &[u8; 96],
) {
    for i in 0..96 {
        let mask = reset_mask[i];
        modes[i] = (defaults[i] & mask) | (modes[i] & !mask);
    }
}

/// AArch64 NEON 128-bit (`vbslq_u8`) bulk reset of resettable op modes across 192 nibbles (96B).
#[inline]
pub fn reset_resettable_96(modes: &mut [u8; 96], reset_mask: &[u8; 96], defaults: &[u8; 96]) {
    #[cfg(target_arch = "aarch64")]
    // SAFETY: All three arrays are exactly 96 bytes = 6 × 16 bytes. NEON is mandatory.
    unsafe {
        use core::arch::aarch64::{vbslq_u8, vld1q_u8, vst1q_u8};
        let mp = modes.as_mut_ptr();
        let rp = reset_mask.as_ptr();
        let dp = defaults.as_ptr();
        let mut off = 0usize;
        while off < 96 {
            let mv = vld1q_u8(mp.add(off));
            let rv = vld1q_u8(rp.add(off));
            let dv = vld1q_u8(dp.add(off));
            let out = vbslq_u8(rv, dv, mv);
            vst1q_u8(mp.add(off), out);
            off += 16;
        }
    }
    #[cfg(not(target_arch = "aarch64"))]
    {
        reset_resettable_96_scalar(modes, reset_mask, defaults);
    }
}

/// Portable scalar oracle: checks if all 96 bytes equal `0xFF` (all nibbles unset).
#[inline]
pub fn are_all_unset_96_scalar(modes: &[u8; 96]) -> bool {
    modes.iter().all(|&b| b == 0xFF)
}

/// AArch64 NEON 128-bit check whether all 96 bytes equal `0xFF`.
#[inline]
pub fn are_all_unset_96(modes: &[u8; 96]) -> bool {
    #[cfg(target_arch = "aarch64")]
    // SAFETY: `modes` is 96 bytes = 6 × 16 bytes. NEON is mandatory.
    unsafe {
        use core::arch::aarch64::{vandq_u8, vld1q_u8, vminvq_u8};
        let p = modes.as_ptr();
        let v0 = vld1q_u8(p);
        let v1 = vld1q_u8(p.add(16));
        let v2 = vld1q_u8(p.add(32));
        let v3 = vld1q_u8(p.add(48));
        let v4 = vld1q_u8(p.add(64));
        let v5 = vld1q_u8(p.add(80));
        let a = vandq_u8(vandq_u8(v0, v1), vandq_u8(v2, v3));
        let b = vandq_u8(a, vandq_u8(v4, v5));
        vminvq_u8(b) == 0xFF
    }
    #[cfg(not(target_arch = "aarch64"))]
    {
        are_all_unset_96_scalar(modes)
    }
}
