// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

//! Zero-allocation, NEON-accelerated `/proc` line and key-value parser for
//! `frameworks/base/core/jni/android_util_Process.cpp`.
//!
//! Preserves 100% exact Android `Process.PROC_*` semantics without mutating
//! the caller's input buffer.

use core::slice;

pub const PROC_TERM_MASK: i32 = 0xff;
pub const PROC_ZERO_TERM: i32 = 0;
pub const PROC_SPACE_TERM: i32 = b' ' as i32;
pub const PROC_TAB_TERM: i32 = b'\t' as i32;
pub const PROC_NEWLINE_TERM: i32 = b'\n' as i32;
pub const PROC_COMBINE: i32 = 0x100;
pub const PROC_PARENS: i32 = 0x200;
pub const PROC_QUOTES: i32 = 0x400;
pub const PROC_CHAR: i32 = 0x800;
pub const PROC_OUT_STRING: i32 = 0x1000;
pub const PROC_OUT_LONG: i32 = 0x2000;
pub const PROC_OUT_FLOAT: i32 = 0x4000;

pub const YASVARA_PROC_NO_STRING: usize = usize::MAX;

#[repr(C)]
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct YasvaraProcLineResult {
    pub out_count: usize,
    pub ok: bool,
}

/// Fast byte search: AArch64 NEON 16-byte SIMD on `aarch64`, 8-byte SWAR on other targets.
#[inline]
fn find_byte(haystack: &[u8], needle: u8) -> Option<usize> {
    #[cfg(target_arch = "aarch64")]
    {
        find_byte_neon(haystack, needle)
    }
    #[cfg(not(target_arch = "aarch64"))]
    {
        find_byte_swar(haystack, needle)
    }
}

#[cfg(target_arch = "aarch64")]
#[inline]
fn find_byte_neon(haystack: &[u8], needle: u8) -> Option<usize> {
    use core::arch::aarch64::*;

    let len = haystack.len();
    let mut i = 0usize;
    if len >= 16 {
        // SAFETY: NEON is architectural on AArch64 and `i + 16 <= len` guarantees valid loads.
        unsafe {
            let vneedle = vdupq_n_u8(needle);
            let ptr = haystack.as_ptr();
            while i + 16 <= len {
                let chunk = vld1q_u8(ptr.add(i));
                let cmp = vceqq_u8(chunk, vneedle);
                let nibbles = vget_lane_u64::<0>(vreinterpret_u64_u8(vshrn_n_u16::<4>(
                    vreinterpretq_u16_u8(cmp),
                )));
                if nibbles != 0 {
                    return Some(i + ((nibbles.trailing_zeros() as usize) >> 2));
                }
                i += 16;
            }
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

#[cfg(not(target_arch = "aarch64"))]
#[inline]
fn find_byte_swar(haystack: &[u8], needle: u8) -> Option<usize> {
    const LO: u64 = 0x0101_0101_0101_0101;
    const HI: u64 = 0x8080_8080_8080_8080;

    let len = haystack.len();
    let mut i = 0usize;
    if len >= 8 {
        let repeat = (needle as u64).wrapping_mul(LO);
        while i + 8 <= len {
            let word = u64::from_le_bytes([
                haystack[i],
                haystack[i + 1],
                haystack[i + 2],
                haystack[i + 3],
                haystack[i + 4],
                haystack[i + 5],
                haystack[i + 6],
                haystack[i + 7],
            ]);
            let x = word ^ repeat;
            let mask = x.wrapping_sub(LO) & !x & HI;
            if mask != 0 {
                return Some(i + ((mask.trailing_zeros() as usize) >> 3));
            }
            i += 8;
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

/// Fast consecutive-byte skipper for `PROC_COMBINE`.
#[inline]
fn skip_byte(haystack: &[u8], byte: u8) -> usize {
    let len = haystack.len();
    let mut i = 0usize;

    #[cfg(target_arch = "aarch64")]
    {
        use core::arch::aarch64::*;
        if len >= 16 {
            // SAFETY: NEON is architectural on AArch64 and `i + 16 <= len` guarantees valid loads.
            unsafe {
                let vbyte = vdupq_n_u8(byte);
                let ptr = haystack.as_ptr();
                while i + 16 <= len {
                    let chunk = vld1q_u8(ptr.add(i));
                    let neq = vmvnq_u8(vceqq_u8(chunk, vbyte));
                    let nibbles = vget_lane_u64::<0>(vreinterpret_u64_u8(vshrn_n_u16::<4>(
                        vreinterpretq_u16_u8(neq),
                    )));
                    if nibbles != 0 {
                        return i + ((nibbles.trailing_zeros() as usize) >> 2);
                    }
                    i += 16;
                }
            }
        }
    }

    while i < len && haystack[i] == byte {
        i += 1;
    }
    i
}

#[inline]
fn is_c_space(b: u8) -> bool {
    matches!(b, b' ' | b'\t' | b'\n' | b'\r' | 0x0b | 0x0c)
}

/// Zero-alloc base-10 integer parser matching C `strtoll(s, &end, 10)` semantics:
/// - Skips leading C whitespace
/// - Handles optional `+`/`-`
/// - Stops at first non-digit byte
/// - Clamps overflow to `i64::MAX` / `i64::MIN`
/// - Returns `0` if no digits are present
#[inline]
fn parse_strtoll_10(bytes: &[u8]) -> i64 {
    let len = bytes.len();
    let mut i = 0usize;

    while i < len && is_c_space(bytes[i]) {
        i += 1;
    }
    if i >= len {
        return 0;
    }

    let mut neg = false;
    match bytes[i] {
        b'-' => {
            neg = true;
            i += 1;
        }
        b'+' => {
            i += 1;
        }
        _ => {}
    }

    let mut acc: u64 = 0;
    let limit: u64 = if neg {
        (i64::MAX as u64) + 1 // 9223372036854775808 == |i64::MIN|
    } else {
        i64::MAX as u64
    };
    let cutoff: u64 = limit / 10;
    let cutlim: u64 = limit % 10;
    let mut overflow = false;

    while i < len {
        let d = bytes[i].wrapping_sub(b'0');
        if d > 9 {
            break;
        }
        let d = d as u64;
        if acc > cutoff || (acc == cutoff && d > cutlim) {
            overflow = true;
            // Continue consuming digits (not strictly needed since we don't return endptr).
            break;
        }
        acc = acc * 10 + d;
        i += 1;
    }

    if overflow {
        return if neg { i64::MIN } else { i64::MAX };
    }
    if neg {
        if acc == (i64::MAX as u64) + 1 {
            i64::MIN
        } else {
            -(acc as i64)
        }
    } else {
        acc as i64
    }
}

/// Zero-alloc float parser matching C `strtof(s, &end)` semantics.
///
/// Scans the longest valid ASCII floating-point prefix (leading whitespace,
/// optional sign, decimal digits/fraction/exponent, or `inf`/`infinity`/`nan`)
/// and delegates exact IEEE-754 rounding to Rust `core`'s Eisel-Lemire `f32::from_str`.
#[inline]
fn parse_strtof(bytes: &[u8]) -> f32 {
    let len = bytes.len();
    let mut i = 0usize;

    while i < len && is_c_space(bytes[i]) {
        i += 1;
    }
    if i >= len {
        return 0.0;
    }

    let sign_start = i;
    let mut neg = false;
    match bytes[i] {
        b'-' => {
            neg = true;
            i += 1;
        }
        b'+' => {
            i += 1;
        }
        _ => {}
    }
    if i >= len {
        return 0.0;
    }

    // Handle special values: inf / infinity / nan (case-insensitive).
    let rem = &bytes[i..];
    if rem.len() >= 3 {
        let a = rem[0] | 0x20;
        let b = rem[1] | 0x20;
        let c = rem[2] | 0x20;
        if a == b'i' && b == b'n' && c == b'f' {
            return if neg { f32::NEG_INFINITY } else { f32::INFINITY };
        }
        if a == b'n' && b == b'a' && c == b'n' {
            return if neg { -f32::NAN } else { f32::NAN };
        }
    }

    let mut has_digits = false;
    while i < len && bytes[i].is_ascii_digit() {
        has_digits = true;
        i += 1;
    }
    if i < len && bytes[i] == b'.' {
        i += 1;
        while i < len && bytes[i].is_ascii_digit() {
            has_digits = true;
            i += 1;
        }
    }
    if !has_digits {
        return 0.0;
    }

    let mut float_end = i;
    if i < len && (bytes[i] == b'e' || bytes[i] == b'E') {
        let mut j = i + 1;
        if j < len && (bytes[j] == b'+' || bytes[j] == b'-') {
            j += 1;
        }
        let exp_digit_start = j;
        while j < len && bytes[j].is_ascii_digit() {
            j += 1;
        }
        if j > exp_digit_start {
            float_end = j;
        }
    }

    // SAFETY: `bytes[sign_start..float_end]` was just verified to contain only
    // ASCII '+', '-', '.', 'e', 'E', and '0'..='9'.
    let s = unsafe { core::str::from_utf8_unchecked(&bytes[sign_start..float_end]) };
    s.parse::<f32>().unwrap_or(0.0)
}

/// Pure safe Rust implementation of `android_os_Process_parseProcLineArray`.
pub fn parse_proc_line_slice(
    buf: &[u8],
    start_idx: usize,
    end_idx: usize,
    format: &[i32],
    mut out_str_offsets: Option<&mut [usize]>,
    mut out_str_lens: Option<&mut [usize]>,
    mut out_longs: Option<&mut [i64]>,
    mut out_floats: Option<&mut [f32]>,
) -> YasvaraProcLineResult {
    let end_idx = end_idx.min(buf.len());
    let mut i = start_idx;
    let mut di = 0usize;
    let mut res = true;

    for &raw_mode in format {
        let mut mode = raw_mode;
        if (mode & PROC_PARENS) != 0 {
            i = i.saturating_add(1);
        } else if (mode & PROC_QUOTES) != 0 {
            if i < end_idx && buf[i] == b'"' {
                i += 1;
            } else {
                mode &= !PROC_QUOTES;
            }
        }

        let term = (mode & PROC_TERM_MASK) as u8;
        let start = i;
        if i >= end_idx {
            res = false;
            break;
        }

        let mut end: Option<usize> = None;
        if (mode & PROC_PARENS) != 0 {
            match find_byte(&buf[i..end_idx], b')') {
                Some(rel) => i += rel,
                None => i = end_idx,
            }
            end = Some(i);
            i += 1;
        } else if (mode & PROC_QUOTES) != 0 {
            match find_byte(&buf[i..end_idx], b'"') {
                Some(rel) => i += rel,
                None => i = end_idx,
            }
            end = Some(i);
            i += 1;
        }

        if i < end_idx {
            match find_byte(&buf[i..end_idx], term) {
                Some(rel) => i += rel,
                None => i = end_idx,
            }
        }
        let end = end.unwrap_or(i);

        if i < end_idx {
            i += 1;
            if (mode & PROC_COMBINE) != 0 && i < end_idx {
                i += skip_byte(&buf[i..end_idx], term);
            }
        }

        if (mode & (PROC_OUT_FLOAT | PROC_OUT_LONG | PROC_OUT_STRING)) != 0 {
            let field = &buf[start..end];

            if (mode & PROC_OUT_FLOAT) != 0 {
                if let Some(ref mut floats) = out_floats {
                    if di < floats.len() {
                        floats[di] = parse_strtof(field);
                    }
                }
            }

            if (mode & PROC_OUT_LONG) != 0 {
                if let Some(ref mut longs) = out_longs {
                    if di < longs.len() {
                        if (mode & PROC_CHAR) != 0 {
                            longs[di] = if !field.is_empty() {
                                field[0] as i64
                            } else {
                                0
                            };
                        } else {
                            longs[di] = parse_strtoll_10(field);
                        }
                    }
                }
            }

            if let (Some(ref mut offsets), Some(ref mut lens)) =
                (out_str_offsets.as_deref_mut(), out_str_lens.as_deref_mut())
            {
                if di < offsets.len() && di < lens.len() {
                    if (mode & PROC_OUT_STRING) != 0 {
                        offsets[di] = start;
                        lens[di] = end - start;
                    } else {
                        offsets[di] = YASVARA_PROC_NO_STRING;
                        lens[di] = 0;
                    }
                }
            }

            di += 1;
        }
    }

    YasvaraProcLineResult {
        out_count: di,
        ok: res,
    }
}

/// Pure safe Rust implementation of `android_os_Process_readProcLines` scanning.
pub fn find_proc_line_kv_slice(buf: &[u8], keys: &[&[u8]], out_values: &mut [i64]) -> usize {
    let count = keys.len().min(out_values.len());
    for v in &mut out_values[..count] {
        *v = 0;
    }
    if count == 0 || buf.is_empty() {
        return 0;
    }

    // Match C `while (*p)` NUL-termination semantics.
    let active_len = find_byte(buf, 0).unwrap_or(buf.len());
    let data = &buf[..active_len];

    let mut found_count = 0usize;
    let mut pos = 0usize;

    while pos < data.len() && found_count < count {
        let rest = &data[pos..];
        let mut matched = false;
        let mut skip_to_eol = true;

        for i in 0..count {
            let key = keys[i];
            if rest.len() >= key.len() && &rest[..key.len()] == key {
                let mut p = pos + key.len();
                while p < data.len() && (data[p] == b' ' || data[p] == b'\t') {
                    p += 1;
                }
                let num_start = p;
                while p < data.len() && data[p].is_ascii_digit() {
                    p += 1;
                }
                let num_end = p;
                skip_to_eol = p < data.len() && data[p] != b'\n';
                if p < data.len() {
                    p += 1;
                }
                out_values[i] = parse_strtoll_10(&data[num_start..num_end]);
                found_count += 1;
                pos = p;
                matched = true;
                break;
            }
        }

        if !matched || skip_to_eol {
            if pos < data.len() {
                match find_byte(&data[pos..], b'\n') {
                    Some(rel) => pos += rel + 1,
                    None => pos = data.len(),
                }
            }
        }
    }

    found_count
}

/// C ABI entry point for `android_os_Process_parseProcLineArray`.
///
/// # Safety
/// Caller must ensure all non-null pointers are valid for their respective capacities
/// and `buf` is valid for at least `end_idx` bytes.
#[no_mangle]
pub unsafe extern "C" fn yasvara_parse_proc_line(
    buf: *const u8,
    start_idx: usize,
    end_idx: usize,
    format: *const i32,
    format_len: usize,
    out_str_offsets: *mut usize,
    out_str_lens: *mut usize,
    out_str_cap: usize,
    out_longs: *mut i64,
    out_longs_cap: usize,
    out_floats: *mut f32,
    out_floats_cap: usize,
) -> YasvaraProcLineResult {
    if format_len == 0 {
        return YasvaraProcLineResult {
            out_count: 0,
            ok: true,
        };
    }
    if format.is_null() || (buf.is_null() && end_idx > 0) {
        return YasvaraProcLineResult {
            out_count: 0,
            ok: false,
        };
    }

    let buf_slice = if end_idx == 0 {
        &[]
    } else {
        // SAFETY: caller guarantees `buf` is valid for `end_idx` bytes.
        unsafe { slice::from_raw_parts(buf, end_idx) }
    };
    // SAFETY: caller guarantees `format` is valid for `format_len` elements.
    let fmt_slice = unsafe { slice::from_raw_parts(format, format_len) };

    let str_offsets = if !out_str_offsets.is_null() && !out_str_lens.is_null() && out_str_cap > 0 {
        // SAFETY: caller guarantees validity for `out_str_cap` elements.
        Some(unsafe { slice::from_raw_parts_mut(out_str_offsets, out_str_cap) })
    } else {
        None
    };
    let str_lens = if !out_str_offsets.is_null() && !out_str_lens.is_null() && out_str_cap > 0 {
        // SAFETY: caller guarantees validity for `out_str_cap` elements.
        Some(unsafe { slice::from_raw_parts_mut(out_str_lens, out_str_cap) })
    } else {
        None
    };
    let longs = if !out_longs.is_null() && out_longs_cap > 0 {
        // SAFETY: caller guarantees validity for `out_longs_cap` elements.
        Some(unsafe { slice::from_raw_parts_mut(out_longs, out_longs_cap) })
    } else {
        None
    };
    let floats = if !out_floats.is_null() && out_floats_cap > 0 {
        // SAFETY: caller guarantees validity for `out_floats_cap` elements.
        Some(unsafe { slice::from_raw_parts_mut(out_floats, out_floats_cap) })
    } else {
        None
    };

    parse_proc_line_slice(
        buf_slice,
        start_idx,
        end_idx,
        fmt_slice,
        str_offsets,
        str_lens,
        longs,
        floats,
    )
}

/// C ABI entry point for `android_os_Process_readProcLines`.
///
/// # Safety
/// Caller must ensure `buf` is valid for `buf_len` bytes, `keys` and `key_lens` are valid
/// for `key_count` entries (each `keys[i]` valid for `key_lens[i]` bytes), and `out_values`
/// is valid for `key_count` elements.
#[no_mangle]
pub unsafe extern "C" fn yasvara_find_proc_line_kv(
    buf: *const u8,
    buf_len: usize,
    keys: *const *const u8,
    key_lens: *const usize,
    key_count: usize,
    out_values: *mut i64,
) -> usize {
    if key_count == 0 || out_values.is_null() {
        return 0;
    }
    // SAFETY: caller guarantees `out_values` is valid for `key_count` elements.
    let out_slice = unsafe { slice::from_raw_parts_mut(out_values, key_count) };
    for v in out_slice.iter_mut() {
        *v = 0;
    }
    if buf.is_null() || buf_len == 0 || keys.is_null() || key_lens.is_null() {
        return 0;
    }

    // SAFETY: caller guarantees `buf` is valid for `buf_len` bytes.
    let buf_slice = unsafe { slice::from_raw_parts(buf, buf_len) };
    // SAFETY: caller guarantees `keys` and `key_lens` are valid for `key_count` entries.
    let key_ptrs = unsafe { slice::from_raw_parts(keys, key_count) };
    let lens = unsafe { slice::from_raw_parts(key_lens, key_count) };

    let active_len = find_byte(buf_slice, 0).unwrap_or(buf_slice.len());
    let data = &buf_slice[..active_len];

    let mut found_count = 0usize;
    let mut pos = 0usize;

    while pos < data.len() && found_count < key_count {
        let rest = &data[pos..];
        let mut matched = false;
        let mut skip_to_eol = true;

        for i in 0..key_count {
            let klen = lens[i];
            let kptr = key_ptrs[i];
            let key = if klen == 0 || kptr.is_null() {
                &[]
            } else {
                // SAFETY: caller guarantees `kptr` is valid for `klen` bytes.
                unsafe { slice::from_raw_parts(kptr, klen) }
            };
            if rest.len() >= key.len() && &rest[..key.len()] == key {
                let mut p = pos + key.len();
                while p < data.len() && (data[p] == b' ' || data[p] == b'\t') {
                    p += 1;
                }
                let num_start = p;
                while p < data.len() && data[p].is_ascii_digit() {
                    p += 1;
                }
                let num_end = p;
                skip_to_eol = p < data.len() && data[p] != b'\n';
                if p < data.len() {
                    p += 1;
                }
                out_slice[i] = parse_strtoll_10(&data[num_start..num_end]);
                found_count += 1;
                pos = p;
                matched = true;
                break;
            }
        }

        if !matched || skip_to_eol {
            if pos < data.len() {
                match find_byte(&data[pos..], b'\n') {
                    Some(rel) => pos += rel + 1,
                    None => pos = data.len(),
                }
            }
        }
    }

    found_count
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_proc_pid_stat_with_parens_and_char() {
        let line = b"1234 (com.android.sys) S 1 1234 1234 0 -1 4194624 12345 0 10 20 150 75\n";
        let fmt = [
            PROC_SPACE_TERM | PROC_OUT_LONG,                       // pid
            PROC_SPACE_TERM | PROC_PARENS | PROC_OUT_STRING,       // comm
            PROC_SPACE_TERM | PROC_CHAR | PROC_OUT_LONG,           // state 'S'
            PROC_SPACE_TERM | PROC_OUT_LONG,                       // ppid
            PROC_SPACE_TERM,                                       // pgrp (skip)
            PROC_SPACE_TERM,                                       // session (skip)
            PROC_SPACE_TERM,                                       // tty_nr (skip)
            PROC_SPACE_TERM | PROC_OUT_LONG,                       // tpgid (-1)
            PROC_SPACE_TERM,                                       // flags
            PROC_SPACE_TERM | PROC_OUT_LONG,                       // minflt
            PROC_SPACE_TERM,                                       // cminflt
            PROC_SPACE_TERM,                                       // majflt
            PROC_SPACE_TERM,                                       // cmajflt
            PROC_SPACE_TERM | PROC_OUT_LONG,                       // utime
            PROC_NEWLINE_TERM | PROC_OUT_LONG,                     // stime
        ];
        let mut str_off = [0usize; 8];
        let mut str_len = [0usize; 8];
        let mut longs = [0i64; 8];

        let r = parse_proc_line_slice(
            line,
            0,
            line.len(),
            &fmt,
            Some(&mut str_off),
            Some(&mut str_len),
            Some(&mut longs),
            None,
        );
        assert!(r.ok);
        assert_eq!(r.out_count, 8);
        assert_eq!(longs[0], 1234);
        assert_eq!(str_off[0], YASVARA_PROC_NO_STRING);
        assert_eq!(&line[str_off[1]..str_off[1] + str_len[1]], b"com.android.sys");
        assert_eq!(longs[2], b'S' as i64);
        assert_eq!(longs[3], 1);
        assert_eq!(longs[4], -1);
        assert_eq!(longs[5], 12345);
        assert_eq!(longs[6], 150);
        assert_eq!(longs[7], 75);
    }

    #[test]
    fn test_proc_combine_spaces_and_floats() {
        let line = b"cpu   100   200   300   4.50   -0.25   1.5e2\n";
        let fmt = [
            PROC_SPACE_TERM | PROC_COMBINE | PROC_OUT_STRING,
            PROC_SPACE_TERM | PROC_COMBINE | PROC_OUT_LONG,
            PROC_SPACE_TERM | PROC_COMBINE | PROC_OUT_LONG,
            PROC_SPACE_TERM | PROC_COMBINE | PROC_OUT_LONG,
            PROC_SPACE_TERM | PROC_COMBINE | PROC_OUT_FLOAT,
            PROC_SPACE_TERM | PROC_COMBINE | PROC_OUT_FLOAT,
            PROC_NEWLINE_TERM | PROC_OUT_FLOAT,
        ];
        let mut str_off = [0usize; 7];
        let mut str_len = [0usize; 7];
        let mut longs = [0i64; 7];
        let mut floats = [0.0f32; 7];

        let r = parse_proc_line_slice(
            line,
            0,
            line.len(),
            &fmt,
            Some(&mut str_off),
            Some(&mut str_len),
            Some(&mut longs),
            Some(&mut floats),
        );
        assert!(r.ok);
        assert_eq!(r.out_count, 7);
        assert_eq!(&line[str_off[0]..str_off[0] + str_len[0]], b"cpu");
        assert_eq!(longs[1], 100);
        assert_eq!(longs[2], 200);
        assert_eq!(longs[3], 300);
        assert!((floats[4] - 4.50).abs() < 1e-6);
        assert!((floats[5] - (-0.25)).abs() < 1e-6);
        assert!((floats[6] - 150.0).abs() < 1e-6);
    }

    #[test]
    fn test_proc_quotes_present_and_absent() {
        let line = b"\"hello world\" plain \"second\" 42";
        let fmt = [
            PROC_SPACE_TERM | PROC_QUOTES | PROC_OUT_STRING,
            PROC_SPACE_TERM | PROC_QUOTES | PROC_OUT_STRING, // no quotes -> fallback
            PROC_SPACE_TERM | PROC_QUOTES | PROC_OUT_STRING,
            PROC_SPACE_TERM | PROC_OUT_LONG,
        ];
        let mut str_off = [0usize; 4];
        let mut str_len = [0usize; 4];
        let mut longs = [0i64; 4];

        let r = parse_proc_line_slice(
            line,
            0,
            line.len(),
            &fmt,
            Some(&mut str_off),
            Some(&mut str_len),
            Some(&mut longs),
            None,
        );
        assert!(r.ok);
        assert_eq!(r.out_count, 4);
        assert_eq!(&line[str_off[0]..str_off[0] + str_len[0]], b"hello world");
        assert_eq!(&line[str_off[1]..str_off[1] + str_len[1]], b"plain");
        assert_eq!(&line[str_off[2]..str_off[2] + str_len[2]], b"second");
        assert_eq!(longs[3], 42);
    }

    #[test]
    fn test_proc_zero_and_tab_term() {
        let cmdline = b"/system/bin/surfaceflinger\0--arg1\0val\t999\0";
        let fmt = [
            PROC_ZERO_TERM | PROC_OUT_STRING,
            PROC_ZERO_TERM | PROC_OUT_STRING,
            PROC_TAB_TERM | PROC_OUT_STRING,
            PROC_ZERO_TERM | PROC_OUT_LONG,
        ];
        let mut str_off = [0usize; 4];
        let mut str_len = [0usize; 4];
        let mut longs = [0i64; 4];

        let r = parse_proc_line_slice(
            cmdline,
            0,
            cmdline.len(),
            &fmt,
            Some(&mut str_off),
            Some(&mut str_len),
            Some(&mut longs),
            None,
        );
        assert!(r.ok);
        assert_eq!(r.out_count, 4);
        assert_eq!(
            &cmdline[str_off[0]..str_off[0] + str_len[0]],
            b"/system/bin/surfaceflinger"
        );
        assert_eq!(&cmdline[str_off[1]..str_off[1] + str_len[1]], b"--arg1");
        assert_eq!(&cmdline[str_off[2]..str_off[2] + str_len[2]], b"val");
        assert_eq!(longs[3], 999);
    }

    #[test]
    fn test_ran_off_end_returns_false_with_partial_outputs() {
        let line = b"42 99";
        let fmt = [
            PROC_SPACE_TERM | PROC_OUT_LONG,
            PROC_SPACE_TERM | PROC_OUT_LONG,
            PROC_SPACE_TERM | PROC_OUT_LONG, // missing
        ];
        let mut longs = [-1i64; 3];
        let r = parse_proc_line_slice(
            line,
            0,
            line.len(),
            &fmt,
            None,
            None,
            Some(&mut longs),
            None,
        );
        assert!(!r.ok);
        assert_eq!(r.out_count, 2);
        assert_eq!(longs[0], 42);
        assert_eq!(longs[1], 99);
        assert_eq!(longs[2], -1);
    }

    #[test]
    fn test_start_index_subslice_and_empty_fields() {
        let line = b"prefix:  10,,30";
        let fmt = [
            b',' as i32 | PROC_OUT_LONG,
            b',' as i32 | PROC_OUT_LONG | PROC_OUT_STRING,
            b',' as i32 | PROC_OUT_LONG,
        ];
        let mut str_off = [0usize; 3];
        let mut str_len = [0usize; 3];
        let mut longs = [-1i64; 3];
        let r = parse_proc_line_slice(
            line,
            7, // points at "  10,,30"
            line.len(),
            &fmt,
            Some(&mut str_off),
            Some(&mut str_len),
            Some(&mut longs),
            None,
        );
        assert!(r.ok);
        assert_eq!(r.out_count, 3);
        assert_eq!(longs[0], 10);
        assert_eq!(longs[1], 0);
        assert_eq!(str_len[1], 0);
        assert_eq!(longs[2], 30);
    }

    #[test]
    fn test_strtoll_overflow_and_edge_cases() {
        assert_eq!(parse_strtoll_10(b""), 0);
        assert_eq!(parse_strtoll_10(b"   "), 0);
        assert_eq!(parse_strtoll_10(b"abc"), 0);
        assert_eq!(parse_strtoll_10(b"  +12345xyz"), 12345);
        assert_eq!(parse_strtoll_10(b"  -9223372036854775808"), i64::MIN);
        assert_eq!(parse_strtoll_10(b"9223372036854775807"), i64::MAX);
        assert_eq!(parse_strtoll_10(b"9223372036854775808"), i64::MAX);
        assert_eq!(parse_strtoll_10(b"-9223372036854775809"), i64::MIN);
        assert_eq!(parse_strtoll_10(b"99999999999999999999999"), i64::MAX);
        assert_eq!(parse_strtoll_10(b"-99999999999999999999999"), i64::MIN);
    }

    #[test]
    fn test_strtof_edge_cases() {
        assert_eq!(parse_strtof(b""), 0.0);
        assert_eq!(parse_strtof(b"xyz"), 0.0);
        assert!((parse_strtof(b"  .5abc") - 0.5).abs() < 1e-6);
        assert!((parse_strtof(b"123.xyz") - 123.0).abs() < 1e-6);
        assert!((parse_strtof(b"123e") - 123.0).abs() < 1e-6);
        assert!((parse_strtof(b"123e+") - 123.0).abs() < 1e-6);
        assert!((parse_strtof(b"-3.14e-2") - (-0.0314)).abs() < 1e-7);
        assert!(parse_strtof(b"inf").is_infinite());
        assert!(parse_strtof(b"-INFINITY").is_infinite());
        assert!(parse_strtof(b"-INFINITY").is_sign_negative());
        assert!(parse_strtof(b"NaN").is_nan());
    }

    #[test]
    fn test_long_buffer_simd_scan() {
        let mut buf = vec![b'a'; 128];
        buf[67] = b' ';
        buf[68] = b' ';
        buf[69] = b' ';
        buf[70] = b'9';
        buf[71] = b'8';
        buf[72] = b'7';
        let fmt = [
            PROC_SPACE_TERM | PROC_COMBINE | PROC_OUT_STRING,
            PROC_SPACE_TERM | PROC_OUT_LONG,
        ];
        let mut str_off = [0usize; 2];
        let mut str_len = [0usize; 2];
        let mut longs = [0i64; 2];
        let r = parse_proc_line_slice(
            &buf,
            0,
            buf.len(),
            &fmt,
            Some(&mut str_off),
            Some(&mut str_len),
            Some(&mut longs),
            None,
        );
        assert!(r.ok);
        assert_eq!(str_off[0], 0);
        assert_eq!(str_len[0], 67);
        assert_eq!(longs[1], 987);
    }

    #[test]
    fn test_find_proc_line_kv_meminfo() {
        let meminfo = b"\
MemTotal:       12123456 kB\n\
MemFree:          543210 kB\n\
MemAvailable:    6543210 kB\n\
Buffers:          111222 kB\n\
Cached:          3334444 kB\n\
SwapTotal:       4194304 kB\n\
SwapFree:        4194300 kB\n";

        let keys: [&[u8]; 4] = [b"MemTotal:", b"MemFree:", b"Cached:", b"MissingKey:"];
        let mut out = [-1i64; 4];
        let found = find_proc_line_kv_slice(meminfo, &keys, &mut out);
        assert_eq!(found, 3);
        assert_eq!(out[0], 12123456);
        assert_eq!(out[1], 543210);
        assert_eq!(out[2], 3334444);
        assert_eq!(out[3], 0);
    }

    #[test]
    fn test_find_proc_line_kv_ffi_and_nul_truncation() {
        let status = b"Uid:\t1000\t1000\nGid:\t1000\n\0VmRSS:\t9999 kB\n";
        let k0 = b"Uid:";
        let k1 = b"Gid:";
        let k2 = b"VmRSS:";
        let key_ptrs = [k0.as_ptr(), k1.as_ptr(), k2.as_ptr()];
        let key_lens = [k0.len(), k1.len(), k2.len()];
        let mut out = [-1i64; 3];

        // SAFETY: all pointers and lengths are valid for the duration of the call.
        let found = unsafe {
            yasvara_find_proc_line_kv(
                status.as_ptr(),
                status.len(),
                key_ptrs.as_ptr(),
                key_lens.as_ptr(),
                3,
                out.as_mut_ptr(),
            )
        };
        assert_eq!(found, 2);
        assert_eq!(out[0], 1000);
        assert_eq!(out[1], 1000);
        assert_eq!(out[2], 0); // truncated at NUL
    }

    #[test]
    fn test_ffi_parse_proc_line() {
        let line = b"555 (zygote64) R 1 555\n";
        let fmt = [
            PROC_SPACE_TERM | PROC_OUT_LONG,
            PROC_SPACE_TERM | PROC_PARENS | PROC_OUT_STRING,
            PROC_SPACE_TERM | PROC_CHAR | PROC_OUT_LONG,
            PROC_SPACE_TERM | PROC_OUT_LONG,
        ];
        let mut str_off = [0usize; 4];
        let mut str_len = [0usize; 4];
        let mut longs = [0i64; 4];

        // SAFETY: all pointers and lengths are valid for the duration of the call.
        let r = unsafe {
            yasvara_parse_proc_line(
                line.as_ptr(),
                0,
                line.len(),
                fmt.as_ptr(),
                fmt.len(),
                str_off.as_mut_ptr(),
                str_len.as_mut_ptr(),
                str_off.len(),
                longs.as_mut_ptr(),
                longs.len(),
                core::ptr::null_mut(),
                0,
            )
        };
        assert!(r.ok);
        assert_eq!(r.out_count, 4);
        assert_eq!(longs[0], 555);
        assert_eq!(&line[str_off[1]..str_off[1] + str_len[1]], b"zygote64");
        assert_eq!(longs[2], b'R' as i64);
        assert_eq!(longs[3], 1);
    }
}
