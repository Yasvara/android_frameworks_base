// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

//! Single-cycle AArch64 HW CRC32C (`__crc32cd`) key hashing for `libyasvara_permission_cache`,
//! with bit-exact portable Castagnoli scalar fallback for `rust_test_host`.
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

/// Portable Castagnoli CRC32C for a `u64` (bit-exact with AArch64 `__crc32cd`).
#[inline(always)]
pub const fn crc32c_u64_scalar(mut crc: u32, v: u64) -> u32 {
    let mut i = 0;
    while i < 8 {
        crc = crc32c_u8_scalar(crc, ((v >> (i * 8)) & 0xFF) as u8);
        i += 1;
    }
    crc
}

/// Single-instruction AArch64 HW CRC32C (`__crc32cd(SEED, key)`) with bit-exact scalar fallback.
#[inline(always)]
pub fn hash_key_64(key: u64) -> u32 {
    #[cfg(target_arch = "aarch64")]
    {
        // SAFETY: `+crc` is mandatory on SM8735 (ARMv9.2) and enabled via `yasvara_hw_rust_defaults`.
        unsafe { core::arch::aarch64::__crc32cd(CRC_SEED, key) }
    }
    #[cfg(not(target_arch = "aarch64"))]
    {
        crc32c_u64_scalar(CRC_SEED, key)
    }
}
