// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

//! Pure `#![no_std]` Rust core for Android `libimagedecoder_sandbox`.
//!
//! Uses hand-written AArch64 NEON + ARMv8 CRC32C intrinsics with strictly
//! zero SVE/SVE2, zero external crates, and zero heap allocations.

#![no_std]

#[cfg(target_arch = "aarch64")]
use core::arch::aarch64::{vld1q_s32, vst1q_s32};

#[cfg(all(target_arch = "aarch64", target_feature = "crc"))]
use core::arch::aarch64::{__crc32cb, __crc32cd, __crc32ch, __crc32cw};

/// Returns `true` if `mime[0..len]` is exactly `"image/heif"` or `"image/avif"`.
///
/// # Safety
/// When `len > 0`, `mime` must be non-null and readable for `len` bytes.
#[no_mangle]
pub unsafe extern "C" fn yasvara_imgdec_is_heif_or_avif_mime(
    mime: *const u8,
    len: usize,
) -> bool {
    if mime.is_null() || len != 10 {
        return false;
    }
    // SAFETY: Caller guarantees `mime` is readable for `len == 10` bytes.
    let bytes = unsafe { core::slice::from_raw_parts(mime, 10) };
    bytes == b"image/heif" || bytes == b"image/avif"
}

/// Validates file descriptor and stream offset parameters for `createStreamFromPfd`.
///
/// Returns `0` when valid, `1` for invalid `fd < 0`, `2` for negative `offset < 0`.
#[no_mangle]
pub extern "C" fn yasvara_imgdec_validate_pfd_params(
    fd: i32,
    offset: i64,
    _length: i64,
) -> i32 {
    if fd < 0 {
        return 1;
    }
    if offset < 0 {
        return 2;
    }
    0
}

/// Maps an `SkCodec::Result` code to `onPartialImageError`.
///
/// Returns `0` on `k_success`, `ex_incomplete` on `k_incomplete`,
/// `ex_malformed` on `k_error_in_input`, or `-1` for fatal I/O failure.
#[no_mangle]
pub extern "C" fn yasvara_imgdec_map_codec_result(
    result: i32,
    k_success: i32,
    k_incomplete: i32,
    k_error_in_input: i32,
    ex_incomplete: i32,
    ex_malformed: i32,
) -> i32 {
    if result == k_success {
        0
    } else if result == k_incomplete {
        ex_incomplete
    } else if result == k_error_in_input {
        ex_malformed
    } else {
        -1
    }
}

/// Copies 4 contiguous `i32` values (LTRB insets/padding) via AArch64 128-bit NEON.
///
/// # Safety
/// Both `src4` and `dst4`, when non-null, must point to at least 4 contiguous `i32`s.
#[no_mangle]
pub unsafe extern "C" fn yasvara_imgdec_copy_rect4_neon(src4: *const i32, dst4: *mut i32) {
    if src4.is_null() || dst4.is_null() {
        return;
    }
    #[cfg(target_arch = "aarch64")]
    {
        // SAFETY: Both pointers are non-null and valid for 4 `i32` elements (16 bytes).
        unsafe {
            let v = vld1q_s32(src4);
            vst1q_s32(dst4, v);
        }
    }
    #[cfg(not(target_arch = "aarch64"))]
    {
        // SAFETY: Both pointers are non-null and valid for 4 `i32` elements.
        unsafe {
            core::ptr::copy_nonoverlapping(src4, dst4, 4);
        }
    }
}

/// Computes Castagnoli CRC32C using ARMv8 hardware `crc32cx/w/h/b` on `aarch64`
/// and a bitwise Castagnoli fallback on other architectures.
///
/// # Safety
/// When `len > 0`, `data` must be non-null and readable for `len` bytes.
#[no_mangle]
pub unsafe extern "C" fn yasvara_imgdec_crc32c(data: *const u8, len: usize) -> u32 {
    if data.is_null() || len == 0 {
        return 0;
    }
    let mut crc: u32 = !0u32;
    let mut i: usize = 0;

    #[cfg(all(target_arch = "aarch64", target_feature = "crc"))]
    {
        while i + 8 <= len {
            // SAFETY: `i + 8 <= len` and unaligned read is valid on AArch64.
            let word = unsafe { core::ptr::read_unaligned(data.add(i) as *const u64) };
            // SAFETY: `+crc` target feature is enabled by cfg guard.
            crc = unsafe { __crc32cd(crc, word) };
            i += 8;
        }
        if i + 4 <= len {
            // SAFETY: `i + 4 <= len`.
            let word = unsafe { core::ptr::read_unaligned(data.add(i) as *const u32) };
            // SAFETY: `+crc` target feature is enabled by cfg guard.
            crc = unsafe { __crc32cw(crc, word) };
            i += 4;
        }
        if i + 2 <= len {
            // SAFETY: `i + 2 <= len`.
            let half = unsafe { core::ptr::read_unaligned(data.add(i) as *const u16) };
            // SAFETY: `+crc` target feature is enabled by cfg guard.
            crc = unsafe { __crc32ch(crc, half) };
            i += 2;
        }
        if i < len {
            // SAFETY: `i < len`.
            let b = unsafe { *data.add(i) };
            // SAFETY: `+crc` target feature is enabled by cfg guard.
            crc = unsafe { __crc32cb(crc, b) };
        }
    }

    #[cfg(not(all(target_arch = "aarch64", target_feature = "crc")))]
    {
        const POLY: u32 = 0x82F6_3B78;
        while i < len {
            // SAFETY: `i < len`.
            let b = unsafe { *data.add(i) };
            crc ^= b as u32;
            let mut bit = 0;
            while bit < 8 {
                let mask = (crc & 1).wrapping_neg();
                crc = (crc >> 1) ^ (POLY & mask);
                bit += 1;
            }
            i += 1;
        }
    }

    !crc
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_heif_avif_mime() {
        // SAFETY: Valid static byte slices and null pointer edge case.
        unsafe {
            assert!(yasvara_imgdec_is_heif_or_avif_mime(b"image/heif".as_ptr(), 10));
            assert!(yasvara_imgdec_is_heif_or_avif_mime(b"image/avif".as_ptr(), 10));
            assert!(!yasvara_imgdec_is_heif_or_avif_mime(b"image/jpeg".as_ptr(), 10));
            assert!(!yasvara_imgdec_is_heif_or_avif_mime(b"image/png".as_ptr(), 9));
            assert!(!yasvara_imgdec_is_heif_or_avif_mime(core::ptr::null(), 10));
        }
    }

    #[test]
    fn test_pfd_and_codec_result() {
        assert_eq!(yasvara_imgdec_validate_pfd_params(5, 0, 1024), 0);
        assert_eq!(yasvara_imgdec_validate_pfd_params(-1, 0, 1024), 1);
        assert_eq!(yasvara_imgdec_validate_pfd_params(5, -4, 1024), 2);

        assert_eq!(yasvara_imgdec_map_codec_result(0, 0, 1, 2, 10, 20), 0);
        assert_eq!(yasvara_imgdec_map_codec_result(1, 0, 1, 2, 10, 20), 10);
        assert_eq!(yasvara_imgdec_map_codec_result(2, 0, 1, 2, 10, 20), 20);
        assert_eq!(yasvara_imgdec_map_codec_result(9, 0, 1, 2, 10, 20), -1);
    }

    #[test]
    fn test_rect4_and_crc32c() {
        let src = [10i32, 20, 30, 40];
        let mut dst = [0i32; 4];
        // SAFETY: Stack arrays of length 4 and static byte slice / null edge case.
        unsafe {
            yasvara_imgdec_copy_rect4_neon(src.as_ptr(), dst.as_mut_ptr());
            assert_eq!(dst, src);
            assert_eq!(yasvara_imgdec_crc32c(b"123456789".as_ptr(), 9), 0xE306_9283);
            assert_eq!(yasvara_imgdec_crc32c(core::ptr::null(), 0), 0);
        }
    }
}
