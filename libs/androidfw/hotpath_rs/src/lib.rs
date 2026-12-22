// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

//! Rust Edition 2024 + baseline AArch64 NEON128 hotpaths for libandroidfw.

#[cfg(target_arch = "aarch64")]
use core::arch::aarch64::*;

/// Decode one UTF-8 character from `bytes[pos..]` into 1 or 2 UTF-16 code units,
/// matching Android's `utf8_to_utf16` behavior (stopping at invalid bytes or end).
#[inline]
fn decode_one_utf8_to_utf16(bytes: &[u8], pos: &mut usize) -> Option<(u16, Option<u16>)> {
    if *pos >= bytes.len() {
        return None;
    }
    let b0 = bytes[*pos];
    if b0 < 0x80 {
        *pos += 1;
        return Some((b0 as u16, None));
    }
    if (b0 & 0xE0) == 0xC0 {
        if *pos + 1 >= bytes.len() {
            *pos = bytes.len();
            return None;
        }
        let b1 = bytes[*pos + 1];
        let cp = (((b0 & 0x1F) as u32) << 6) | ((b1 & 0x3F) as u32);
        *pos += 2;
        return Some((cp as u16, None));
    }
    if (b0 & 0xF0) == 0xE0 {
        if *pos + 2 >= bytes.len() {
            *pos = bytes.len();
            return None;
        }
        let b1 = bytes[*pos + 1];
        let b2 = bytes[*pos + 2];
        let cp = (((b0 & 0x0F) as u32) << 12)
            | (((b1 & 0x3F) as u32) << 6)
            | ((b2 & 0x3F) as u32);
        *pos += 3;
        return Some((cp as u16, None));
    }
    if (b0 & 0xF8) == 0xF0 {
        if *pos + 3 >= bytes.len() {
            *pos = bytes.len();
            return None;
        }
        let b1 = bytes[*pos + 1];
        let b2 = bytes[*pos + 2];
        let b3 = bytes[*pos + 3];
        let cp = (((b0 & 0x07) as u32) << 18)
            | (((b1 & 0x3F) as u32) << 12)
            | (((b2 & 0x3F) as u32) << 6)
            | ((b3 & 0x3F) as u32);
        *pos += 4;
        if cp >= 0x1_0000 {
            let adj = cp - 0x1_0000;
            let hi = (0xD800 + (adj >> 10)) as u16;
            let lo = (0xDC00 + (adj & 0x3FF)) as u16;
            return Some((hi, Some(lo)));
        }
        return Some((cp as u16, None));
    }
    // Malformed lead byte: advance by 1 and emit replacement-like byte value as fallback.
    *pos += 1;
    Some((b0 as u16, None))
}

/// Zero-allocation streaming comparison of a UTF-8 slice against a UTF-16 slice in `strzcmp16`
/// order, with NEON128 ASCII fast-path (8 code units/iter).
///
/// # Safety
/// - If `u8_len > 0`, `u8_ptr` must be valid for reads of `u8_len` bytes.
/// - If `u16_len > 0`, `u16_ptr` must be valid for reads of `u16_len` `u16` elements.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn androidfw_rs_cmp_utf8_utf16(
    u8_ptr: *const u8,
    u8_len: usize,
    u16_ptr: *const u16,
    u16_len: usize,
) -> i32 {
    let s8: &[u8] = if u8_len == 0 || u8_ptr.is_null() {
        &[]
    } else {
        // SAFETY: Caller guarantees `u8_ptr` is readable for `u8_len` bytes.
        unsafe { core::slice::from_raw_parts(u8_ptr, u8_len) }
    };
    let s16: &[u16] = if u16_len == 0 || u16_ptr.is_null() {
        &[]
    } else {
        // SAFETY: Caller guarantees `u16_ptr` is readable for `u16_len` elements.
        unsafe { core::slice::from_raw_parts(u16_ptr, u16_len) }
    };

    let mut i8 = 0usize;
    let mut i16 = 0usize;

    #[cfg(target_arch = "aarch64")]
    {
        // Fast path: 8 ASCII bytes vs 8 UTF-16 code units with no NUL and all equal.
        let zero8 = {
            // SAFETY: Pure NEON128 register constant.
            unsafe { vdup_n_u8(0) }
        };
        while i8 + 8 <= s8.len() && i16 + 8 <= s16.len() {
            // SAFETY: Bounds `i8 + 8 <= s8.len()` and `i16 + 8 <= s16.len()` checked above.
            let all_match = unsafe {
                let v8 = vld1_u8(s8.as_ptr().add(i8));
                // Reject non-ASCII (>= 0x80) or embedded NUL (== 0).
                if vmaxv_u8(v8) >= 0x80 || vminv_u8(v8) == 0 {
                    false
                } else {
                    let v8_w = vmovl_u8(v8);
                    let v16 = vld1q_u16(s16.as_ptr().add(i16));
                    let eq = vceqq_u16(v8_w, v16);
                    let _ = zero8;
                    vminvq_u16(eq) == 0xFFFF
                }
            };
            if all_match {
                i8 += 8;
                i16 += 8;
            } else {
                break;
            }
        }
    }

    let mut pending_lo: Option<u16> = None;

    loop {
        let c1 = if let Some(lo) = pending_lo.take() {
            Some(lo)
        } else {
            match decode_one_utf8_to_utf16(s8, &mut i8) {
                Some((hi, lo)) => {
                    pending_lo = lo;
                    if hi == 0 { None } else { Some(hi) }
                }
                None => None,
            }
        };

        let c2 = if i16 < s16.len() {
            let v = s16[i16];
            i16 += 1;
            if v == 0 { None } else { Some(v) }
        } else {
            None
        };

        match (c1, c2) {
            (None, None) => return 0,
            (None, Some(_)) => return -1,
            (Some(_), None) => return 1,
            (Some(a), Some(b)) if a != b => return (a as i32) - (b as i32),
            (Some(_), Some(_)) => {}
        }
    }
}

/// NEON128-accelerated `strzcmp16` (8 `u16` code units per iteration).
///
/// # Safety
/// - If `n1 > 0`, `s1` must be valid for reads of `n1` `u16` elements.
/// - If `n2 > 0`, `s2` must be valid for reads of `n2` `u16` elements.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn androidfw_rs_strzcmp16(
    s1: *const u16,
    n1: usize,
    s2: *const u16,
    n2: usize,
) -> i32 {
    let a: &[u16] = if n1 == 0 || s1.is_null() {
        &[]
    } else {
        // SAFETY: Caller guarantees `s1` is readable for `n1` elements.
        unsafe { core::slice::from_raw_parts(s1, n1) }
    };
    let b: &[u16] = if n2 == 0 || s2.is_null() {
        &[]
    } else {
        // SAFETY: Caller guarantees `s2` is readable for `n2` elements.
        unsafe { core::slice::from_raw_parts(s2, n2) }
    };

    let min_len = a.len().min(b.len());
    let mut i = 0usize;

    #[cfg(target_arch = "aarch64")]
    {
        while i + 8 <= min_len {
            // SAFETY: `i + 8 <= min_len` ensures both slices have 8 readable `u16` elements.
            let skip = unsafe {
                let va = vld1q_u16(a.as_ptr().add(i));
                let vb = vld1q_u16(b.as_ptr().add(i));
                let eq = vceqq_u16(va, vb);
                vminvq_u16(eq) == 0xFFFF && vminvq_u16(va) != 0
            };
            if skip {
                i += 8;
            } else {
                break;
            }
        }
    }

    while i < min_len {
        let ca = a[i];
        let cb = b[i];
        if ca != cb {
            return (ca as i32) - (cb as i32);
        }
        if ca == 0 {
            return 0;
        }
        i += 1;
    }

    let c1 = if i < a.len() { a[i] } else { 0 };
    let c2 = if i < b.len() { b[i] } else { 0 };
    (c1 as i32) - (c2 as i32)
}

/// NEON128-accelerated lookup in a verified contiguous array of sorted
/// `ResTable_sparseTypeEntry` (`{ idx: u16, offset: u16 }` packed in LE `u32`).
///
/// # Safety
/// - If `count > 0`, `entries` must point to `count` readable `u32` elements.
/// - `out_offset` must be a valid, non-null writable pointer.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn androidfw_rs_sparse_entry_find(
    entries: *const u32,
    count: usize,
    target_idx: u16,
    out_offset: *mut u32,
) -> u8 {
    if entries.is_null() || out_offset.is_null() || count == 0 {
        return 0;
    }

    // SAFETY: Caller guarantees `entries` is valid for `count` readable `u32` entries.
    let slice = unsafe { core::slice::from_raw_parts(entries, count) };

    // Narrow to a <= 16-entry window via branchless-friendly binary search for larger tables.
    let mut lo = 0usize;
    let mut hi = count;
    while hi - lo > 16 {
        let mid = lo + ((hi - lo) >> 1);
        let mid_idx = (slice[mid] & 0xFFFF) as u16;
        if mid_idx < target_idx {
            lo = mid + 1;
        } else {
            hi = mid + 1;
        }
    }

    #[cfg(target_arch = "aarch64")]
    {
        // SAFETY: `lo + 8 <= hi <= count`, each `u32` holds 2 `u16`s so `vld2q_u16` reads 8 entries.
        unsafe {
            let target_v = vdupq_n_u16(target_idx);
            while lo + 8 <= hi {
                let p16 = slice.as_ptr().add(lo) as *const u16;
                let pair = vld2q_u16(p16);
                let eq = vceqq_u16(pair.0, target_v);
                if vmaxvq_u16(eq) != 0 {
                    for k in 0..8 {
                        let e = slice[lo + k];
                        if (e & 0xFFFF) as u16 == target_idx {
                            *out_offset = ((e >> 16) & 0xFFFF) * 4;
                            return 1;
                        }
                    }
                }
                lo += 8;
            }
        }
    }

    for &e in &slice[lo..hi] {
        let idx = (e & 0xFFFF) as u16;
        if idx == target_idx {
            // SAFETY: `out_offset` verified non-null above.
            unsafe { *out_offset = ((e >> 16) & 0xFFFF) * 4 };
            return 1;
        }
        if idx > target_idx {
            break;
        }
    }
    0
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_cmp_utf8_utf16_ascii_and_unicode() {
        let s8 = "android:layout_width_12345";
        let s16: Vec<u16> = s8.encode_utf16().collect();
        // SAFETY: Valid slices.
        unsafe {
            assert_eq!(
                androidfw_rs_cmp_utf8_utf16(s8.as_ptr(), s8.len(), s16.as_ptr(), s16.len()),
                0
            );
            let s8_lt = "android:layout_widtg_12345";
            assert!(
                androidfw_rs_cmp_utf8_utf16(s8_lt.as_ptr(), s8_lt.len(), s16.as_ptr(), s16.len())
                    < 0
            );
        }

        // Surrogate pair (4-byte UTF-8 emoji)
        let emoji = "hello😀world";
        let emoji16: Vec<u16> = emoji.encode_utf16().collect();
        // SAFETY: Valid slices.
        unsafe {
            assert_eq!(
                androidfw_rs_cmp_utf8_utf16(
                    emoji.as_ptr(),
                    emoji.len(),
                    emoji16.as_ptr(),
                    emoji16.len()
                ),
                0
            );
        }
    }

    #[test]
    fn test_strzcmp16() {
        let a: Vec<u16> = "res/drawable-xxhdpi/ic_launcher.png".encode_utf16().collect();
        let b: Vec<u16> = "res/drawable-xxhdpi/ic_launcher.xml".encode_utf16().collect();
        // SAFETY: Valid slices.
        unsafe {
            assert_eq!(androidfw_rs_strzcmp16(a.as_ptr(), a.len(), a.as_ptr(), a.len()), 0);
            assert!(androidfw_rs_strzcmp16(a.as_ptr(), a.len(), b.as_ptr(), b.len()) < 0);
            assert!(androidfw_rs_strzcmp16(b.as_ptr(), b.len(), a.as_ptr(), a.len()) > 0);
        }
    }

    #[test]
    fn test_sparse_entry_find() {
        let entries: Vec<u32> = (0u16..40)
            .map(|i| ((i as u32) * 3) | ((((i as u32) + 10) & 0xFFFF) << 16))
            .collect();
        let mut out = 0u32;
        // SAFETY: Valid slice and output pointer.
        unsafe {
            assert_eq!(
                androidfw_rs_sparse_entry_find(entries.as_ptr(), entries.len(), 27, &mut out),
                1
            );
            assert_eq!(out, (9 + 10) * 4);
            assert_eq!(
                androidfw_rs_sparse_entry_find(entries.as_ptr(), entries.len(), 28, &mut out),
                0
            );
        }
    }
}
