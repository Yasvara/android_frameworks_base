// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

//! Pure-Rust ARM64 NEON UTF-8 / UTF-16 / Modified-UTF-8 engine for `libandroidfw`.
//!
//! Preserves 100% behavioral parity with AOSP `libutils` `Unicode.cpp` and
//! `libandroidfw` `Util.cpp`, including legacy edge cases on invalid UTF-8
//! leading/trailing bytes and unpaired UTF-16 surrogates.

#![cfg_attr(not(test), no_std)]

#[cfg(all(target_arch = "aarch64", target_feature = "neon"))]
use core::arch::aarch64::{
    vandq_u8, vceqq_u8, vcombine_u8, vdupq_n_u8, vget_high_u8, vget_low_u8, vld1q_u16, vld1q_u8,
    vmaxvq_u16, vmaxvq_u8, vmovl_u8, vorrq_u16, vorrq_u8, vqmovn_u16, vst1_u8, vst1q_u16, vst1q_u8,
};

#[inline(always)]
const fn utf8_4b_to_utf32(c1: u8, c2: u8, c3: u8, c4: u8) -> u32 {
    (((c1 & 0x07) as u32) << 18)
        | (((c2 & 0x3f) as u32) << 12)
        | (((c3 & 0x3f) as u32) << 6)
        | ((c4 & 0x3f) as u32)
}

#[inline(always)]
const fn is_any_surrogate(w: u16) -> bool {
    (w & 0xf800) == 0xd800
}

#[inline(always)]
const fn is_surrogate_pair(w1: u16, w2: u16) -> bool {
    ((w1 & 0xfc00) == 0xd800) && ((w2 & 0xfc00) == 0xdc00)
}

// ============================================================================
// UTF-8 -> UTF-16 length
// ============================================================================

#[inline]
unsafe fn utf8_to_utf16_len_impl(src: *const u8, src_len: usize) -> isize {
    if src.is_null() {
        return -1;
    }

    let mut i: usize = 0;
    let mut utf16_len: usize = 0;

    while i < src_len {
        #[cfg(all(target_arch = "aarch64", target_feature = "neon"))]
        {
            while src_len - i >= 16 {
                let v = vld1q_u8(src.add(i));
                if vmaxvq_u8(v) < 0x80 {
                    utf16_len += 16;
                    i += 16;
                } else {
                    break;
                }
            }
            if i >= src_len {
                break;
            }
            // Advance past leading ASCII bytes before the non-ASCII byte in this chunk
            // so we don't re-load the same failing 16-byte vector.
            while i < src_len && *src.add(i) < 0x80 {
                utf16_len += 1;
                i += 1;
            }
            if i >= src_len {
                break;
            }
        }

        let c = *src.add(i);
        utf16_len += 1;
        if (c & 0x80) == 0 {
            i += 1;
        } else if c < 0xc0 {
            // Match libutils Unicode.cpp: invalid leading byte 0x80..=0xBF is
            // treated as a single 1-byte sequence producing 1 UTF-16 code unit.
            i += 1;
        } else if c < 0xe0 {
            if src_len - i < 2 {
                return -1;
            }
            i += 2;
        } else if c < 0xf0 {
            if src_len - i < 3 {
                return -1;
            }
            i += 3;
        } else {
            if src_len - i < 4 {
                return -1;
            }
            let c2 = *src.add(i + 1);
            let c3 = *src.add(i + 2);
            let c4 = *src.add(i + 3);
            if utf8_4b_to_utf32(c, c2, c3, c4) >= 0x10000 {
                utf16_len += 1;
            }
            i += 4;
        }
    }

    if utf16_len < (isize::MAX as usize) {
        utf16_len as isize
    } else {
        -1
    }
}

/// Computes the number of UTF-16 code units needed for `src[..src_len]`.
#[no_mangle]
pub unsafe extern "C" fn yasvara_utf8_to_utf16_len(src: *const u8, src_len: usize) -> isize {
    utf8_to_utf16_len_impl(src, src_len)
}

// ============================================================================
// UTF-8 -> UTF-16 conversion
// ============================================================================

#[inline]
unsafe fn utf8_to_utf16_impl(
    src: *const u8,
    src_len: usize,
    dst: *mut u16,
    dst_len: usize,
) -> usize {
    if src.is_null() || dst.is_null() || src_len == 0 || dst_len == 0 {
        return 0;
    }

    let mut i: usize = 0;
    let mut o: usize = 0;

    while i < src_len && o < dst_len {
        #[cfg(all(target_arch = "aarch64", target_feature = "neon"))]
        {
            while src_len - i >= 16 && dst_len - o >= 16 {
                let v = vld1q_u8(src.add(i));
                if vmaxvq_u8(v) < 0x80 {
                    let lo = vmovl_u8(vget_low_u8(v));
                    let hi = vmovl_u8(vget_high_u8(v));
                    vst1q_u16(dst.add(o), lo);
                    vst1q_u16(dst.add(o + 8), hi);
                    i += 16;
                    o += 16;
                } else {
                    break;
                }
            }
            if i >= src_len || o >= dst_len {
                break;
            }
            while i < src_len && o < dst_len {
                let b = *src.add(i);
                if b < 0x80 {
                    *dst.add(o) = b as u16;
                    i += 1;
                    o += 1;
                } else {
                    break;
                }
            }
            if i >= src_len || o >= dst_len {
                break;
            }
        }

        let c = *src.add(i);
        i += 1;

        if (c & 0x80) == 0 {
            *dst.add(o) = c as u16;
            o += 1;
        } else if c < 0xc0 {
            // Match libutils Unicode.cpp: invalid leading byte 0x80..=0xBF.
            *dst.add(o) = c as u16;
            o += 1;
        } else if c < 0xe0 {
            if i + 1 > src_len {
                return o;
            }
            let c2 = *src.add(i);
            i += 1;
            *dst.add(o) = (((c & 0x1f) as u16) << 6) | ((c2 & 0x3f) as u16);
            o += 1;
        } else if c < 0xf0 {
            if i + 2 > src_len {
                return o;
            }
            let c2 = *src.add(i);
            let c3 = *src.add(i + 1);
            i += 2;
            *dst.add(o) = (((c & 0x0f) as u16) << 12)
                | (((c2 & 0x3f) as u16) << 6)
                | ((c3 & 0x3f) as u16);
            o += 1;
        } else {
            if i + 3 > src_len {
                return o;
            }
            let c2 = *src.add(i);
            let c3 = *src.add(i + 1);
            let c4 = *src.add(i + 2);
            i += 3;
            let w = utf8_4b_to_utf32(c, c2, c3, c4);
            if w < 0x10000 {
                *dst.add(o) = w as u16;
                o += 1;
            } else {
                if o + 2 > dst_len {
                    return o;
                }
                *dst.add(o) = (((w - 0x10000) >> 10) + 0xd800) as u16;
                *dst.add(o + 1) = (((w - 0x10000) & 0x3ff) + 0xdc00) as u16;
                o += 2;
            }
        }
    }

    o
}

/// Converts UTF-8 `src[..src_len]` into UTF-16 `dst[..dst_len]` (no trailing NUL).
/// Returns the number of UTF-16 code units written.
#[no_mangle]
pub unsafe extern "C" fn yasvara_utf8_to_utf16(
    src: *const u8,
    src_len: usize,
    dst: *mut u16,
    dst_len: usize,
) -> usize {
    utf8_to_utf16_impl(src, src_len, dst, dst_len)
}

// ============================================================================
// UTF-16 -> UTF-8 length
// ============================================================================

#[inline]
unsafe fn utf16_to_utf8_len_impl(src: *const u16, src_len: usize) -> isize {
    if src.is_null() || src_len == 0 {
        return -1;
    }

    let mut i: usize = 0;
    let mut utf8_len: usize = 0;

    while i < src_len {
        #[cfg(all(target_arch = "aarch64", target_feature = "neon"))]
        {
            while src_len - i >= 16 {
                let v0 = vld1q_u16(src.add(i));
                let v1 = vld1q_u16(src.add(i + 8));
                if vmaxvq_u16(vorrq_u16(v0, v1)) < 0x0080 {
                    utf8_len += 16;
                    i += 16;
                } else {
                    break;
                }
            }
            if src_len - i >= 8 {
                let v = vld1q_u16(src.add(i));
                if vmaxvq_u16(v) < 0x0080 {
                    utf8_len += 8;
                    i += 8;
                }
            }
            if i >= src_len {
                break;
            }
            while i < src_len && *src.add(i) < 0x0080 {
                utf8_len += 1;
                i += 1;
            }
            if i >= src_len {
                break;
            }
        }

        let w = *src.add(i);
        i += 1;

        if w < 0x0080 {
            utf8_len += 1;
        } else if w < 0x0800 {
            utf8_len += 2;
        } else if !is_any_surrogate(w) {
            utf8_len += 3;
        } else if i < src_len && is_surrogate_pair(w, *src.add(i)) {
            utf8_len += 4;
            i += 1;
        }
        // Invalid/unpaired surrogate is intentionally skipped (matches Unicode.cpp).
    }

    if utf8_len < (isize::MAX as usize) {
        utf8_len as isize
    } else {
        -1
    }
}

/// Computes the number of UTF-8 bytes needed for `src[..src_len]`.
#[no_mangle]
pub unsafe extern "C" fn yasvara_utf16_to_utf8_len(src: *const u16, src_len: usize) -> isize {
    utf16_to_utf8_len_impl(src, src_len)
}

// ============================================================================
// UTF-16 -> UTF-8 conversion
// ============================================================================

#[inline]
unsafe fn utf16_to_utf8_impl(
    src: *const u16,
    src_len: usize,
    dst: *mut u8,
    dst_len: usize,
) -> usize {
    if src.is_null() || dst.is_null() || src_len == 0 || dst_len == 0 {
        return 0;
    }

    let mut i: usize = 0;
    let mut o: usize = 0;

    while i < src_len {
        #[cfg(all(target_arch = "aarch64", target_feature = "neon"))]
        {
            while src_len - i >= 16 && dst_len - o >= 16 {
                let v0 = vld1q_u16(src.add(i));
                let v1 = vld1q_u16(src.add(i + 8));
                if vmaxvq_u16(vorrq_u16(v0, v1)) < 0x0080 {
                    let packed = vcombine_u8(vqmovn_u16(v0), vqmovn_u16(v1));
                    vst1q_u8(dst.add(o), packed);
                    i += 16;
                    o += 16;
                } else {
                    break;
                }
            }
            if src_len - i >= 8 && dst_len - o >= 8 {
                let v = vld1q_u16(src.add(i));
                if vmaxvq_u16(v) < 0x0080 {
                    let narrowed = vqmovn_u16(v);
                    vst1_u8(dst.add(o), narrowed);
                    i += 8;
                    o += 8;
                }
            }
            if i >= src_len {
                break;
            }
            while i < src_len && o < dst_len {
                let w = *src.add(i);
                if w < 0x0080 {
                    *dst.add(o) = w as u8;
                    i += 1;
                    o += 1;
                } else {
                    break;
                }
            }
            if i >= src_len {
                break;
            }
        }

        let w = *src.add(i);
        i += 1;

        if w < 0x0080 {
            if o + 1 > dst_len {
                return o;
            }
            *dst.add(o) = (w & 0xff) as u8;
            o += 1;
        } else if w < 0x0800 {
            if o + 2 > dst_len {
                return o;
            }
            *dst.add(o) = (0xc0 | ((w >> 6) & 0x1f)) as u8;
            *dst.add(o + 1) = (0x80 | (w & 0x3f)) as u8;
            o += 2;
        } else if !is_any_surrogate(w) {
            if o + 3 > dst_len {
                return o;
            }
            *dst.add(o) = (0xe0 | ((w >> 12) & 0x0f)) as u8;
            *dst.add(o + 1) = (0x80 | ((w >> 6) & 0x3f)) as u8;
            *dst.add(o + 2) = (0x80 | (w & 0x3f)) as u8;
            o += 3;
        } else if i < src_len && is_surrogate_pair(w, *src.add(i)) {
            if o + 4 > dst_len {
                return o;
            }
            let w2 = *src.add(i);
            i += 1;
            let dw = 0x10000u32 + (((w - 0xd800) as u32) << 10) + ((w2 - 0xdc00) as u32);
            *dst.add(o) = (0xf0 | ((dw >> 18) & 0x07)) as u8;
            *dst.add(o + 1) = (0x80 | ((dw >> 12) & 0x3f)) as u8;
            *dst.add(o + 2) = (0x80 | ((dw >> 6) & 0x3f)) as u8;
            *dst.add(o + 3) = (0x80 | (dw & 0x3f)) as u8;
            o += 4;
        }
        // Invalid/unpaired surrogate is intentionally skipped (matches Unicode.cpp).
    }

    o
}

/// Converts UTF-16 `src[..src_len]` into UTF-8 `dst[..dst_len]` (no trailing NUL).
/// Returns the number of UTF-8 bytes written.
#[no_mangle]
pub unsafe extern "C" fn yasvara_utf16_to_utf8(
    src: *const u16,
    src_len: usize,
    dst: *mut u8,
    dst_len: usize,
) -> usize {
    utf16_to_utf8_impl(src, src_len, dst, dst_len)
}

// ============================================================================
// Modified UTF-8 fast pre-scan
// ============================================================================

#[inline]
unsafe fn utf8_needs_modified_utf8_impl(src: *const u8, src_len: usize) -> bool {
    if src.is_null() || src_len == 0 {
        return false;
    }

    let mut i: usize = 0;

    #[cfg(all(target_arch = "aarch64", target_feature = "neon"))]
    {
        let mask = vdupq_n_u8(0xF0);
        while src_len - i >= 64 {
            let v0 = vld1q_u8(src.add(i));
            let v1 = vld1q_u8(src.add(i + 16));
            let v2 = vld1q_u8(src.add(i + 32));
            let v3 = vld1q_u8(src.add(i + 48));
            let m0 = vceqq_u8(vandq_u8(v0, mask), mask);
            let m1 = vceqq_u8(vandq_u8(v1, mask), mask);
            let m2 = vceqq_u8(vandq_u8(v2, mask), mask);
            let m3 = vceqq_u8(vandq_u8(v3, mask), mask);
            let any = vorrq_u8(vorrq_u8(m0, m1), vorrq_u8(m2, m3));
            if vmaxvq_u8(any) != 0 {
                return true;
            }
            i += 64;
        }
        while src_len - i >= 16 {
            let v = vld1q_u8(src.add(i));
            let eq = vceqq_u8(vandq_u8(v, mask), mask);
            if vmaxvq_u8(eq) != 0 {
                return true;
            }
            i += 16;
        }
    }

    while i < src_len {
        if (*src.add(i) & 0xF0) == 0xF0 {
            return true;
        }
        i += 1;
    }

    false
}

/// Returns `true` if any byte in `src[..src_len]` has `(b & 0xF0) == 0xF0`,
/// indicating a 4-byte UTF-8 sequence that needs Modified UTF-8 surrogate expansion.
#[no_mangle]
pub unsafe extern "C" fn yasvara_utf8_needs_modified_utf8(src: *const u8, src_len: usize) -> bool {
    utf8_needs_modified_utf8_impl(src, src_len)
}

// ============================================================================
// Unit tests
// ============================================================================

#[cfg(test)]
mod tests {
    use super::*;

    fn conv_u8_to_u16(input: &[u8]) -> Option<Vec<u16>> {
        let len = unsafe { yasvara_utf8_to_utf16_len(input.as_ptr(), input.len()) };
        if len < 0 {
            return None;
        }
        let len = len as usize;
        let mut out = vec![0u16; len];
        let written =
            unsafe { yasvara_utf8_to_utf16(input.as_ptr(), input.len(), out.as_mut_ptr(), len) };
        assert_eq!(written, len);
        Some(out)
    }

    fn conv_u16_to_u8(input: &[u16]) -> Option<Vec<u8>> {
        let len = unsafe { yasvara_utf16_to_utf8_len(input.as_ptr(), input.len()) };
        if len < 0 {
            return None;
        }
        let len = len as usize;
        let mut out = vec![0u8; len];
        let written =
            unsafe { yasvara_utf16_to_utf8(input.as_ptr(), input.len(), out.as_mut_ptr(), len) };
        assert_eq!(written, len);
        Some(out)
    }

    #[test]
    fn test_null_and_empty() {
        unsafe {
            assert_eq!(yasvara_utf8_to_utf16_len(core::ptr::null(), 0), -1);
            assert_eq!(yasvara_utf8_to_utf16_len(b"".as_ptr(), 0), 0);
            assert_eq!(
                yasvara_utf8_to_utf16(core::ptr::null(), 0, core::ptr::null_mut(), 0),
                0
            );

            assert_eq!(yasvara_utf16_to_utf8_len(core::ptr::null(), 0), -1);
            assert_eq!(yasvara_utf16_to_utf8_len([].as_ptr(), 0), -1);
            assert_eq!(
                yasvara_utf16_to_utf8(core::ptr::null(), 0, core::ptr::null_mut(), 0),
                0
            );

            assert!(!yasvara_utf8_needs_modified_utf8(core::ptr::null(), 0));
            assert!(!yasvara_utf8_needs_modified_utf8(b"".as_ptr(), 0));
        }
    }

    #[test]
    fn test_ascii_various_lengths() {
        for len in [1, 7, 8, 15, 16, 17, 31, 32, 33, 63, 64, 65, 127, 128, 257] {
            let s: Vec<u8> = (0..len).map(|i| ((i % 95) + 32) as u8).collect();
            let expected_u16: Vec<u16> = s.iter().map(|&b| b as u16).collect();
            assert_eq!(conv_u8_to_u16(&s), Some(expected_u16.clone()));
            assert_eq!(conv_u16_to_u8(&expected_u16), Some(s.clone()));
            assert!(!unsafe { yasvara_utf8_needs_modified_utf8(s.as_ptr(), s.len()) });
        }
    }

    #[test]
    fn test_bmp_2byte_and_3byte() {
        // Mix of ASCII, 2-byte Latin/Cyrillic/Arabic, and 3-byte CJK/symbols
        let s = "Hello, café! Привет мир! مرحبا 日本語テスト ✓★☆ — 0123456789abcdef0123456789abcdef";
        let expected_u16: Vec<u16> = s.encode_utf16().collect();
        assert_eq!(conv_u8_to_u16(s.as_bytes()), Some(expected_u16.clone()));
        assert_eq!(
            conv_u16_to_u8(&expected_u16),
            Some(s.as_bytes().to_vec())
        );
        assert!(!unsafe { yasvara_utf8_needs_modified_utf8(s.as_ptr(), s.len()) });
    }

    #[test]
    fn test_4byte_emoji_and_surrogate_pairs() {
        let s = "0123456789abcdef🚀✨🔥𐐷𤭢🎉0123456789abcdef0123456789abcdef😀";
        let expected_u16: Vec<u16> = s.encode_utf16().collect();
        assert_eq!(conv_u8_to_u16(s.as_bytes()), Some(expected_u16.clone()));
        assert_eq!(
            conv_u16_to_u8(&expected_u16),
            Some(s.as_bytes().to_vec())
        );
        assert!(unsafe { yasvara_utf8_needs_modified_utf8(s.as_ptr(), s.len()) });
    }

    #[test]
    fn test_modified_utf8_scan_boundaries() {
        // Place a 4-byte lead byte at every offset across 0..80
        for total in [1usize, 15, 16, 17, 63, 64, 65, 80] {
            let clean = vec![b'a'; total];
            assert!(!unsafe { yasvara_utf8_needs_modified_utf8(clean.as_ptr(), clean.len()) });

            for pos in 0..total {
                let mut buf = clean.clone();
                buf[pos] = 0xF0;
                assert!(unsafe { yasvara_utf8_needs_modified_utf8(buf.as_ptr(), buf.len()) });
                buf[pos] = 0xF4;
                assert!(unsafe { yasvara_utf8_needs_modified_utf8(buf.as_ptr(), buf.len()) });
                buf[pos] = 0xEF; // 3-byte lead must NOT trigger
                assert!(!unsafe { yasvara_utf8_needs_modified_utf8(buf.as_ptr(), buf.len()) });
            }
        }
    }

    #[test]
    fn test_invalid_utf8_matches_libutils() {
        // 1. Truncated 2-byte, 3-byte, 4-byte sequences -> len returns -1
        assert_eq!(conv_u8_to_u16(&[0xC2]), None);
        assert_eq!(conv_u8_to_u16(&[0xE2, 0x82]), None);
        assert_eq!(conv_u8_to_u16(&[0xF0, 0x9F, 0x98]), None);
        assert_eq!(conv_u8_to_u16(b"0123456789abcdef\xE2\x82"), None);

        // 2. Invalid leading continuation byte 0x80..=0xBF -> treated as 1-byte code unit
        let cont = [b'A', 0x80, 0xBF, b'Z'];
        assert_eq!(conv_u8_to_u16(&cont), Some(vec![b'A' as u16, 0x80, 0xBF, b'Z' as u16]));

        // 3. Overlong 4-byte sequence decoding to < 0x10000 -> 1 UTF-16 code unit (matches Unicode.cpp)
        let overlong_4b = [0xF0, 0x80, 0x81, 0x81]; // w = 0x0041 ('A')
        assert_eq!(conv_u8_to_u16(&overlong_4b), Some(vec![0x0041]));

        // 4. Invalid leading byte >= 0xF8 -> treated as 4-byte sequence with (c & 0x07)
        let high_lead = [0xF8, 0x90, 0x80, 0x80]; // w = 0x10000 -> surrogate pair D800 DC00
        assert_eq!(conv_u8_to_u16(&high_lead), Some(vec![0xD800, 0xDC00]));

        // 5. Truncated conversion into small dst stops cleanly without overrunning
        let emoji = "🚀".as_bytes();
        let mut small = [0u16; 1];
        let written =
            unsafe { yasvara_utf8_to_utf16(emoji.as_ptr(), emoji.len(), small.as_mut_ptr(), 1) };
        assert_eq!(written, 0);
    }

    #[test]
    fn test_invalid_utf16_surrogates_match_libutils() {
        // Lone high surrogate at end -> skipped (length 0)
        assert_eq!(conv_u16_to_u8(&[0xD800]), Some(vec![]));

        // Lone low surrogate -> skipped
        assert_eq!(conv_u16_to_u8(&[0xDC00]), Some(vec![]));

        // High surrogate followed by ASCII -> high skipped, ASCII preserved
        assert_eq!(
            conv_u16_to_u8(&[b'a' as u16, 0xD800, b'b' as u16]),
            Some(b"ab".to_vec())
        );

        // High surrogate followed by valid surrogate pair -> first high skipped, pair decoded
        let rocket: Vec<u16> = "🚀".encode_utf16().collect();
        let input = [0xD800, rocket[0], rocket[1]];
        assert_eq!(conv_u16_to_u8(&input), Some("🚀".as_bytes().to_vec()));

        // Reversed surrogate pair (low then high) -> both skipped
        assert_eq!(
            conv_u16_to_u8(&[b'x' as u16, 0xDC00, 0xD800, b'y' as u16]),
            Some(b"xy".to_vec())
        );

        // Long ASCII prefix (> 16 units) followed by unpaired surrogate and ASCII suffix
        let mut long_u16: Vec<u16> = b"0123456789abcdef0123".iter().map(|&b| b as u16).collect();
        long_u16.push(0xD83D);
        long_u16.push(b'!' as u16);
        assert_eq!(
            conv_u16_to_u8(&long_u16),
            Some(b"0123456789abcdef0123!".to_vec())
        );
    }

    #[test]
    fn test_all_unicode_scalar_boundaries() {
        let chars = [
            '\u{0000}', '\u{007F}', '\u{0080}', '\u{07FF}', '\u{0800}', '\u{D7FF}', '\u{E000}',
            '\u{FFFF}', '\u{10000}', '\u{10FFFF}',
        ];
        let s: String = chars.iter().collect();
        let u16s: Vec<u16> = s.encode_utf16().collect();
        assert_eq!(conv_u8_to_u16(s.as_bytes()), Some(u16s.clone()));
        assert_eq!(conv_u16_to_u8(&u16s), Some(s.as_bytes().to_vec()));
        assert!(unsafe { yasvara_utf8_needs_modified_utf8(s.as_ptr(), s.len()) });
    }
}
