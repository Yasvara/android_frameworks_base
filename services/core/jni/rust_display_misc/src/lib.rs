// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

//! Pure `#![no_std]` Rust core for DisplayControl and SystemClockTime.

#![cfg_attr(not(test), no_std)]
#![allow(missing_docs, clippy::missing_safety_doc)]

#[cfg(target_arch = "aarch64")]
use core::arch::aarch64::{
    vceqq_s32, vdupq_n_s32, vld1q_s32, vld1q_u64, vmaxvq_u32, vst1q_s32, vst1q_u64,
};
use core::slice;

#[inline]
pub fn contains_i32_neon(haystack: &[i32], needle: i32) -> bool {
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

/// Filters positive HDR output types, deduplicates via NEON, and insertion-sorts ascending.
pub fn collect_unique_hdr_types(
    output_types: &[i32],
    adds_latency: Option<&[bool]>,
    require_latency: bool,
    out: &mut [i32],
) -> usize {
    let mut count = 0usize;
    for (i, &t) in output_types.iter().enumerate() {
        if t <= 0 {
            continue;
        }
        if require_latency {
            let lat = adds_latency.and_then(|a| a.get(i)).copied().unwrap_or(false);
            if !lat {
                continue;
            }
        }
        if contains_i32_neon(&out[..count], t) {
            continue;
        }
        if count >= out.len() {
            break;
        }
        // Maintain sorted ascending order matching std::set<int>.
        let mut pos = count;
        while pos > 0 && out[pos - 1] > t {
            out[pos] = out[pos - 1];
            pos -= 1;
        }
        out[pos] = t;
        count += 1;
    }
    count
}

#[inline]
pub fn copy_i32_neon(dst: &mut [i32], src: &[i32]) {
    let len = dst.len().min(src.len());
    let mut i = 0usize;

    #[cfg(target_arch = "aarch64")]
    {
        // SAFETY: NEON is mandatory on AArch64; `dst` and `src` are disjoint slices of length >= `len`.
        unsafe {
            while i + 4 <= len {
                let v = vld1q_s32(src.as_ptr().add(i));
                vst1q_s32(dst.as_mut_ptr().add(i), v);
                i += 4;
            }
        }
    }

    while i < len {
        dst[i] = src[i];
        i += 1;
    }
}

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

#[inline]
pub const fn millis_to_timeval(millis: i64) -> Option<(i64, i64)> {
    if millis <= 0 {
        return None;
    }
    Some((millis / 1000, (millis % 1000) * 1000))
}

#[no_mangle]
pub unsafe extern "C" fn yasvara_display_collect_unique_hdr_types(
    output_types: *const i32,
    adds_latency: *const bool,
    len: usize,
    require_latency: bool,
    out: *mut i32,
    out_cap: usize,
) -> usize {
    if output_types.is_null() || out.is_null() || len == 0 || out_cap == 0 {
        return 0;
    }
    // SAFETY: Caller guarantees valid slices of lengths `len` and `out_cap`.
    let types = unsafe { slice::from_raw_parts(output_types, len) };
    let latency = if adds_latency.is_null() {
        None
    } else {
        // SAFETY: Non-null `adds_latency` points to `len` readable bools.
        Some(unsafe { slice::from_raw_parts(adds_latency, len) })
    };
    // SAFETY: Caller guarantees `out` points to `out_cap` writable `i32`s.
    let out_slice = unsafe { slice::from_raw_parts_mut(out, out_cap) };
    collect_unique_hdr_types(types, latency, require_latency, out_slice)
}

#[no_mangle]
pub unsafe extern "C" fn yasvara_display_copy_i32_neon(
    dst: *mut i32,
    src: *const i32,
    len: usize,
) {
    if dst.is_null() || src.is_null() || len == 0 {
        return;
    }
    // SAFETY: Caller guarantees non-overlapping valid buffers of length `len`.
    let d = unsafe { slice::from_raw_parts_mut(dst, len) };
    // SAFETY: Caller guarantees valid readable buffer of length `len`.
    let s = unsafe { slice::from_raw_parts(src, len) };
    copy_i32_neon(d, s);
}

#[no_mangle]
pub unsafe extern "C" fn yasvara_display_copy_u64_to_i64(
    dst: *mut i64,
    src: *const u64,
    len: usize,
) {
    if dst.is_null() || src.is_null() || len == 0 {
        return;
    }
    // SAFETY: Caller guarantees non-overlapping valid buffers of length `len`.
    let d = unsafe { slice::from_raw_parts_mut(dst, len) };
    // SAFETY: Caller guarantees valid readable buffer of length `len`.
    let s = unsafe { slice::from_raw_parts(src, len) };
    copy_u64_to_i64_neon(d, s);
}

#[no_mangle]
pub unsafe extern "C" fn yasvara_clock_millis_to_timeval(
    millis: i64,
    out_sec: *mut i64,
    out_usec: *mut i64,
) -> bool {
    match millis_to_timeval(millis) {
        Some((sec, usec)) => {
            if !out_sec.is_null() {
                // SAFETY: Non-null pointer checked above.
                unsafe {
                    *out_sec = sec;
                }
            }
            if !out_usec.is_null() {
                // SAFETY: Non-null pointer checked above.
                unsafe {
                    *out_usec = usec;
                }
            }
            true
        }
        None => false,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_collect_unique_hdr_types_sorted_no_sdr() {
        let types = [0, 3, 1, 2, 3, 0, 1, 4, 2];
        let mut out = [0i32; 8];
        let n = collect_unique_hdr_types(&types, None, false, &mut out);
        assert_eq!(n, 4);
        assert_eq!(&out[..n], &[1, 2, 3, 4]);
    }

    #[test]
    fn test_collect_unique_hdr_types_with_latency() {
        let types = [0, 3, 1, 2, 3, 4];
        let latency = [true, true, false, true, false, false];
        let mut out = [0i32; 8];
        let n = collect_unique_hdr_types(&types, Some(&latency), true, &mut out);
        assert_eq!(n, 2);
        assert_eq!(&out[..n], &[2, 3]);
    }

    #[test]
    fn test_copy_i32_neon() {
        let src = [10, 20, 30, 40, 50, 60];
        let mut dst = [0i32; 6];
        copy_i32_neon(&mut dst, &src);
        assert_eq!(dst, src);
    }

    #[test]
    fn test_copy_u64_to_i64_neon() {
        let src = [100u64, 200, 300];
        let mut dst = [0i64; 3];
        copy_u64_to_i64_neon(&mut dst, &src);
        assert_eq!(dst, [100, 200, 300]);
    }

    #[test]
    fn test_millis_to_timeval() {
        assert_eq!(millis_to_timeval(0), None);
        assert_eq!(millis_to_timeval(-5), None);
        assert_eq!(millis_to_timeval(1_700_000_001_234), Some((1_700_000_001, 234_000)));
    }

    #[test]
    fn test_ffi_null_safety() {
        // SAFETY: Testing explicit null-pointer guards.
        unsafe {
            assert_eq!(
                yasvara_display_collect_unique_hdr_types(
                    core::ptr::null(),
                    core::ptr::null(),
                    4,
                    false,
                    core::ptr::null_mut(),
                    4
                ),
                0
            );
            yasvara_display_copy_i32_neon(core::ptr::null_mut(), core::ptr::null(), 0);
            yasvara_display_copy_u64_to_i64(core::ptr::null_mut(), core::ptr::null(), 0);
        }
    }
}
