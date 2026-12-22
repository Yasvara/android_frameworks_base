// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

//! Pure `#![no_std]` Rust core for Android `libservices.core-gnss`.
//!
//! Uses hand-written AArch64 NEON + ARMv8 CRC32C intrinsics with strictly
//! zero SVE/SVE2, zero external crates, and zero heap allocations.

#![no_std]

#[cfg(target_arch = "aarch64")]
use core::arch::aarch64::{
    vdupq_n_u32, vld1q_f64, vld1q_s32, vld1q_u32, vorrq_u32, vst1q_f64, vst1q_s32, vst1q_u32,
};

#[cfg(all(target_arch = "aarch64", target_feature = "crc"))]
use core::arch::aarch64::{__crc32cb, __crc32cd, __crc32ch, __crc32cw};

#[cfg(not(test))]
#[panic_handler]
fn panic(_info: &core::panic::PanicInfo) -> ! {
    loop {}
}

/// OR-masks `extra_flag` into every element of `flags[0..len]` using 2x-unrolled AArch64 NEON.
///
/// # Safety
/// `flags` must be valid for reads and writes of `len` `u32` elements (`len * 4 <= isize::MAX`),
/// or null. Unaligned pointers are safely handled.
#[no_mangle]
pub unsafe extern "C" fn yasvara_gnss_or_flags_neon(
    flags: *mut u32,
    len: usize,
    extra_flag: u32,
) -> usize {
    if flags.is_null() || len == 0 {
        return 0;
    }
    if extra_flag == 0 {
        return len;
    }

    let mut i = 0usize;

    #[cfg(target_arch = "aarch64")]
    {
        // SAFETY: NEON is mandatory on AArch64 (SM8735 / Cortex-A720/X4).
        // Caller guarantees `flags` is valid for `len` u32 elements.
        unsafe {
            let mask_vec = vdupq_n_u32(extra_flag);
            while i + 8 <= len {
                let p0 = flags.add(i);
                let p1 = flags.add(i + 4);
                let v0 = vld1q_u32(p0);
                let v1 = vld1q_u32(p1);
                vst1q_u32(p0, vorrq_u32(v0, mask_vec));
                vst1q_u32(p1, vorrq_u32(v1, mask_vec));
                i += 8;
            }
            while i + 4 <= len {
                let p = flags.add(i);
                vst1q_u32(p, vorrq_u32(vld1q_u32(p), mask_vec));
                i += 4;
            }
        }
    }

    while i < len {
        // SAFETY: Unaligned read/write avoids alignment UB on arbitrary C buffers.
        unsafe {
            let ptr = flags.add(i);
            let cur = core::ptr::read_unaligned(ptr);
            core::ptr::write_unaligned(ptr, cur | extra_flag);
        }
        i += 1;
    }

    len
}

/// Branchlessly merges GNSS `ElapsedRealtime` flags into an SV flag bitfield.
#[no_mangle]
pub extern "C" fn yasvara_gnss_merge_elapsed_realtime_flags(
    sv_flag: u32,
    ert_flags: u32,
    ert_has_ts: u32,
    ert_has_unc: u32,
    sv_has_ts: u32,
    sv_has_unc: u32,
) -> u32 {
    let ts_mask = u32::from((ert_flags & ert_has_ts) != 0).wrapping_neg();
    let unc_mask = u32::from((ert_flags & ert_has_unc) != 0).wrapping_neg();
    sv_flag | (sv_has_ts & ts_mask) | (sv_has_unc & unc_mask)
}

/// Vectorized copy of `len` `i32` elements from `src` to `dst` using 2x-unrolled AArch64 NEON.
///
/// # Safety
/// `dst` and `src` must be non-overlapping and valid for `len` `i32` elements
/// (`len * 4 <= isize::MAX`), or null. Unaligned pointers are safely handled.
#[no_mangle]
pub unsafe extern "C" fn yasvara_gnss_copy_i32_neon(
    dst: *mut i32,
    src: *const i32,
    len: usize,
) -> usize {
    if dst.is_null() || src.is_null() || len == 0 {
        return 0;
    }

    let mut i = 0usize;

    #[cfg(target_arch = "aarch64")]
    {
        // SAFETY: NEON is mandatory on AArch64. Caller guarantees non-overlapping buffers of `len`.
        unsafe {
            while i + 8 <= len {
                let v0 = vld1q_s32(src.add(i));
                let v1 = vld1q_s32(src.add(i + 4));
                vst1q_s32(dst.add(i), v0);
                vst1q_s32(dst.add(i + 4), v1);
                i += 8;
            }
            while i + 4 <= len {
                vst1q_s32(dst.add(i), vld1q_s32(src.add(i)));
                i += 4;
            }
        }
    }

    while i < len {
        // SAFETY: Unaligned read/write avoids alignment UB on arbitrary C buffers.
        unsafe {
            core::ptr::write_unaligned(dst.add(i), core::ptr::read_unaligned(src.add(i)));
        }
        i += 1;
    }

    len
}

/// Vectorized copy of `len` `f64` elements from `src` to `dst` using 2x-unrolled AArch64 NEON.
///
/// # Safety
/// `dst` and `src` must be non-overlapping and valid for `len` `f64` elements
/// (`len * 8 <= isize::MAX`), or null. Unaligned pointers are safely handled.
#[no_mangle]
pub unsafe extern "C" fn yasvara_gnss_copy_f64_neon(
    dst: *mut f64,
    src: *const f64,
    len: usize,
) -> usize {
    if dst.is_null() || src.is_null() || len == 0 {
        return 0;
    }

    let mut i = 0usize;

    #[cfg(target_arch = "aarch64")]
    {
        // SAFETY: NEON is mandatory on AArch64. Caller guarantees non-overlapping buffers of `len`.
        unsafe {
            while i + 4 <= len {
                let v0 = vld1q_f64(src.add(i));
                let v1 = vld1q_f64(src.add(i + 2));
                vst1q_f64(dst.add(i), v0);
                vst1q_f64(dst.add(i + 2), v1);
                i += 4;
            }
            while i + 2 <= len {
                vst1q_f64(dst.add(i), vld1q_f64(src.add(i)));
                i += 2;
            }
        }
    }

    while i < len {
        // SAFETY: Unaligned read/write avoids alignment UB on arbitrary C buffers.
        unsafe {
            core::ptr::write_unaligned(dst.add(i), core::ptr::read_unaligned(src.add(i)));
        }
        i += 1;
    }

    len
}

/// Validates GNSS antenna info gain/phase grid dimensions.
///
/// Phi angle separation is `180.0 / (num_cols - 1)`, so `num_cols` must be >= 2.
#[no_mangle]
pub extern "C" fn yasvara_gnss_validate_antenna_grid(num_rows: i32, num_cols: i32) -> bool {
    num_rows > 0 && num_cols > 1
}

#[inline]
const fn hex_nibble(b: u8) -> Option<u8> {
    match b {
        b'0'..=b'9' => Some(b - b'0'),
        b'A'..=b'F' => Some(b - b'A' + 10),
        b'a'..=b'f' => Some(b - b'a' + 10),
        _ => None,
    }
}

/// Validates an NMEA-0183 sentence checksum (`$...*HH[\\r][\\n]`).
///
/// Rejects embedded `$`, `\r`, `\n` before `*` and any trailing garbage after `*HH`.
///
/// # Safety
/// `nmea` must be valid for reads of `len` bytes (`len <= isize::MAX`) within a single
/// allocation, or null.
#[no_mangle]
pub unsafe extern "C" fn yasvara_gnss_nmea_checksum_ok(nmea: *const u8, len: usize) -> bool {
    if nmea.is_null() || len < 4 {
        return false;
    }
    // SAFETY: Caller guarantees `nmea` is valid for `len` bytes.
    let bytes = unsafe { core::slice::from_raw_parts(nmea, len) };
    if bytes[0] != b'$' {
        return false;
    }

    let mut xor_sum = 0u8;
    let mut star_idx = None;
    for (idx, &b) in bytes.iter().enumerate().skip(1) {
        if b == b'*' {
            star_idx = Some(idx);
            break;
        }
        if b == b'$' || b == b'\r' || b == b'\n' {
            return false;
        }
        xor_sum ^= b;
    }

    let Some(pos) = star_idx else {
        return false;
    };
    if pos + 2 >= bytes.len() {
        return false;
    }
    let trailing = &bytes[pos + 3..];
    if !matches!(trailing, [] | [b'\r'] | [b'\n'] | [b'\r', b'\n']) {
        return false;
    }
    let (Some(hi), Some(lo)) = (hex_nibble(bytes[pos + 1]), hex_nibble(bytes[pos + 2])) else {
        return false;
    };
    xor_sum == ((hi << 4) | lo)
}

/// Computes CRC32C (Castagnoli) using ARMv8 hardware instructions on AArch64 (`+crc`).
///
/// # Safety
/// `data` must be valid for reads of `len` bytes (`len <= isize::MAX`) within a single
/// allocation, or null.
#[no_mangle]
pub unsafe extern "C" fn yasvara_gnss_crc32c(data: *const u8, len: usize) -> u32 {
    if data.is_null() || len == 0 {
        return 0;
    }
    // SAFETY: Caller guarantees `data` is valid for `len` bytes.
    let bytes = unsafe { core::slice::from_raw_parts(data, len) };
    let mut crc = !0u32;
    let mut i = 0usize;

    #[cfg(all(target_arch = "aarch64", target_feature = "crc"))]
    {
        let ptr = bytes.as_ptr();
        // SAFETY: Guarded by `target_feature = "crc"`, bounds checked per chunk, unaligned reads.
        unsafe {
            while i + 8 <= len {
                let chunk = u64::from_le(core::ptr::read_unaligned(ptr.add(i).cast::<u64>()));
                crc = __crc32cd(crc, chunk);
                i += 8;
            }
            if i + 4 <= len {
                let chunk = u32::from_le(core::ptr::read_unaligned(ptr.add(i).cast::<u32>()));
                crc = __crc32cw(crc, chunk);
                i += 4;
            }
            if i + 2 <= len {
                let chunk = u16::from_le(core::ptr::read_unaligned(ptr.add(i).cast::<u16>()));
                crc = __crc32ch(crc, chunk);
                i += 2;
            }
            if i < len {
                crc = __crc32cb(crc, *ptr.add(i));
            }
        }
        !crc
    }

    #[cfg(not(all(target_arch = "aarch64", target_feature = "crc")))]
    {
        while i < len {
            crc ^= bytes[i] as u32;
            for _ in 0..8 {
                let mask = (crc & 1).wrapping_neg();
                crc = (crc >> 1) ^ (0x82F6_3B78 & mask);
            }
            i += 1;
        }
        !crc
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_or_flags_neon_lengths() {
        for len in [0usize, 1, 3, 4, 5, 7, 8, 9, 15, 16, 17] {
            let mut flags = [0u32; 17];
            for (idx, v) in flags.iter_mut().enumerate() {
                *v = idx as u32;
            }
            // SAFETY: Valid mutable buffer of at least `len` elements.
            let n = unsafe { yasvara_gnss_or_flags_neon(flags.as_mut_ptr(), len, 0x80) };
            assert_eq!(n, len);
            for (idx, &v) in flags.iter().enumerate() {
                if idx < len {
                    assert_eq!(v, (idx as u32) | 0x80);
                } else {
                    assert_eq!(v, idx as u32);
                }
            }
        }
        // extra_flag == 0 returns len without mutating
        let mut f = [1u32, 2, 3];
        // SAFETY: Valid mutable slice.
        assert_eq!(unsafe { yasvara_gnss_or_flags_neon(f.as_mut_ptr(), 3, 0) }, 3);
        assert_eq!(f, [1, 2, 3]);
    }

    #[test]
    fn test_merge_elapsed_realtime_flags_all_cases() {
        assert_eq!(
            yasvara_gnss_merge_elapsed_realtime_flags(0x05, 0x00, 0x01, 0x02, 0x10, 0x20),
            0x05
        );
        assert_eq!(
            yasvara_gnss_merge_elapsed_realtime_flags(0x00, 0x01, 0x01, 0x02, 0x10, 0x20),
            0x10
        );
        assert_eq!(
            yasvara_gnss_merge_elapsed_realtime_flags(0x00, 0x02, 0x01, 0x02, 0x10, 0x20),
            0x20
        );
        assert_eq!(
            yasvara_gnss_merge_elapsed_realtime_flags(0x01, 0x03, 0x01, 0x02, 0x10, 0x20),
            0x31
        );
    }

    #[test]
    fn test_copy_i32_and_f64_neon_lengths() {
        for len in [0usize, 1, 2, 3, 4, 5, 7, 8, 9, 17] {
            let mut src_i = [0i32; 17];
            let mut dst_i = [0i32; 17];
            for (idx, v) in src_i.iter_mut().enumerate() {
                *v = (idx as i32) * -7 + 3;
            }
            // SAFETY: Valid non-overlapping buffers.
            let ni = unsafe { yasvara_gnss_copy_i32_neon(dst_i.as_mut_ptr(), src_i.as_ptr(), len) };
            assert_eq!(ni, len);
            assert_eq!(&dst_i[..len], &src_i[..len]);

            let mut src_f = [0.0f64; 17];
            let mut dst_f = [0.0f64; 17];
            for (idx, v) in src_f.iter_mut().enumerate() {
                *v = (idx as f64) * 1.5 - 4.25;
            }
            // SAFETY: Valid non-overlapping buffers.
            let nf = unsafe { yasvara_gnss_copy_f64_neon(dst_f.as_mut_ptr(), src_f.as_ptr(), len) };
            assert_eq!(nf, len);
            assert_eq!(&dst_f[..len], &src_f[..len]);
        }
    }

    #[test]
    fn test_validate_antenna_grid_edges() {
        assert!(!yasvara_gnss_validate_antenna_grid(0, 0));
        assert!(!yasvara_gnss_validate_antenna_grid(0, 4));
        assert!(!yasvara_gnss_validate_antenna_grid(1, 1));
        assert!(!yasvara_gnss_validate_antenna_grid(-1, 5));
        assert!(!yasvara_gnss_validate_antenna_grid(5, -1));
        assert!(!yasvara_gnss_validate_antenna_grid(i32::MIN, 2));
        assert!(yasvara_gnss_validate_antenna_grid(1, 2));
        assert!(yasvara_gnss_validate_antenna_grid(10, 36));
    }

    #[test]
    fn test_nmea_checksum_edges() {
        let valid_cases: &[&[u8]] = &[
            b"$GPGGA,123519,4807.038,N,01131.000,E,1,08,0.9,545.4,M,46.9,M,,*47\r\n",
            b"$*00",
            b"$*00\n",
            b"$*00\r",
            b"$*00\r\n",
            b"$A*41",
            b"$a*61",
            b"$~*7e",
            b"$~*7E",
        ];
        let invalid_cases: &[&[u8]] = &[
            b"",
            b"$",
            b"$*0",
            b"GPGGA*00",
            b"$GPGGA",
            b"$*00XYZ",
            b"$A$B*03",
            b"$A\n*41",
            b"$*4G",
            b"$GPGGA,123519,4807.038,N,01131.000,E,1,08,0.9,545.4,M,46.9,M,,*48\r\n",
        ];
        // SAFETY: All test slices are valid byte buffers.
        unsafe {
            for s in valid_cases {
                assert!(yasvara_gnss_nmea_checksum_ok(s.as_ptr(), s.len()), "expected ok");
            }
            for s in invalid_cases {
                assert!(!yasvara_gnss_nmea_checksum_ok(s.as_ptr(), s.len()), "expected fail");
            }
            assert!(!yasvara_gnss_nmea_checksum_ok(core::ptr::null(), 0));
        }
    }

    #[test]
    fn test_crc32c_vectors_and_unaligned() {
        let padded = b"XX123456789YY";
        // SAFETY: Valid slice offsets.
        unsafe {
            assert_eq!(yasvara_gnss_crc32c(padded[2..11].as_ptr(), 9), 0xE306_9283);
            assert_eq!(yasvara_gnss_crc32c(padded.as_ptr(), 0), 0);
            assert_eq!(yasvara_gnss_crc32c(core::ptr::null(), 10), 0);
            for len in [1usize, 2, 3, 4, 5, 7, 8, 9, 13] {
                let c = yasvara_gnss_crc32c(padded.as_ptr(), len);
                assert_ne!(c, 0);
            }
        }
    }

    #[test]
    fn test_null_guards() {
        let mut buf_i = [1i32; 4];
        let mut buf_f = [1.0f64; 4];
        // SAFETY: Testing explicit null-pointer guards.
        unsafe {
            assert_eq!(yasvara_gnss_or_flags_neon(core::ptr::null_mut(), 8, 1), 0);
            assert_eq!(yasvara_gnss_copy_i32_neon(core::ptr::null_mut(), buf_i.as_ptr(), 4), 0);
            assert_eq!(yasvara_gnss_copy_i32_neon(buf_i.as_mut_ptr(), core::ptr::null(), 4), 0);
            assert_eq!(yasvara_gnss_copy_f64_neon(core::ptr::null_mut(), buf_f.as_ptr(), 4), 0);
            assert_eq!(yasvara_gnss_copy_f64_neon(buf_f.as_mut_ptr(), core::ptr::null(), 4), 0);
        }
    }
}
