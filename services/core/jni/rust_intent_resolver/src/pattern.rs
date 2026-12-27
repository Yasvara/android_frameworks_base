// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

//! Bit-exact Android 17 `android.os.PatternMatcher` engine.
//!
//! Supports all 5 Android 17 pattern types:
//! - `PATTERN_LITERAL (0)`: NEON 128-bit exact equality
//! - `PATTERN_PREFIX (1)`: NEON 128-bit prefix equality
//! - `PATTERN_SIMPLE_GLOB (2)`: exact non-backtracking AOSP glob state machine
//! - `PATTERN_ADVANCED_GLOB (3)`: exact greedy non-backtracking pre-parsed token VM
//! - `PATTERN_SUFFIX (4)`: NEON 128-bit suffix equality

use crate::simd::{bytes_ends_with, bytes_eq, bytes_starts_with, find_byte};

pub const PATTERN_LITERAL: u8 = 0;
pub const PATTERN_PREFIX: u8 = 1;
pub const PATTERN_SIMPLE_GLOB: u8 = 2;
pub const PATTERN_ADVANCED_GLOB: u8 = 3;
pub const PATTERN_SUFFIX: u8 = 4;

// Exact AOSP PatternMatcher.java parsed token constants
const PARSED_MODIFIER_ONE_OR_MORE: i32 = -8;
const PARSED_MODIFIER_ZERO_OR_MORE: i32 = -7;
const PARSED_MODIFIER_RANGE_STOP: i32 = -6;
const PARSED_MODIFIER_RANGE_START: i32 = -5;
const PARSED_TOKEN_CHAR_ANY: i32 = -4;
const PARSED_TOKEN_CHAR_SET_STOP: i32 = -3;
const PARSED_TOKEN_CHAR_SET_INVERSE_START: i32 = -2;
const PARSED_TOKEN_CHAR_SET_START: i32 = -1;

const TOKEN_TYPE_LITERAL: u8 = 0;
const TOKEN_TYPE_ANY: u8 = 1;
const TOKEN_TYPE_SET: u8 = 2;
const TOKEN_TYPE_INVERSE_SET: u8 = 3;

const MAX_PATTERN_STORAGE: usize = 2048;

#[inline(always)]
fn is_ascii_slice(b: &[u8]) -> bool {
    b.iter().all(|&x| x < 0x80)
}

#[inline(always)]
fn is_parsed_modifier(parsed_char: i32) -> bool {
    matches!(
        parsed_char,
        PARSED_MODIFIER_ONE_OR_MORE
            | PARSED_MODIFIER_ZERO_OR_MORE
            | PARSED_MODIFIER_RANGE_STOP
            | PARSED_MODIFIER_RANGE_START
    )
}

/// Exact port of Android 17 `PatternMatcher.parseAndVerifyAdvancedPattern(String)`.
/// Returns pre-parsed token stream (at most 2048 `i32`s) or `None` on invalid pattern.
pub fn parse_advanced_pattern(pattern_bytes: &[u8]) -> Option<Vec<i32>> {
    let pattern_str = core::str::from_utf8(pattern_bytes).ok()?;
    let chars: Vec<u16> = pattern_str.encode_utf16().collect();
    let lp = chars.len();
    let mut out: Vec<i32> = Vec::with_capacity(lp.min(64) * 2);

    let mut ip = 0usize;
    let mut in_set = false;
    let mut in_range = false;
    let mut in_char_class = false;

    while ip < lp {
        if out.len() > MAX_PATTERN_STORAGE - 3 {
            return None;
        }
        let c = chars[ip];
        let mut add_to_parsed = false;

        match c {
            0x5B /* '[' */ => {
                if in_set {
                    add_to_parsed = true;
                } else {
                    if ip + 1 < lp && chars[ip + 1] == b'^' as u16 {
                        out.push(PARSED_TOKEN_CHAR_SET_INVERSE_START);
                        ip += 1;
                    } else {
                        out.push(PARSED_TOKEN_CHAR_SET_START);
                    }
                    ip += 1;
                    in_set = true;
                    continue;
                }
            }
            0x5D /* ']' */ => {
                if !in_set {
                    add_to_parsed = true;
                } else {
                    let prev = *out.last()?;
                    if prev == PARSED_TOKEN_CHAR_SET_START
                        || prev == PARSED_TOKEN_CHAR_SET_INVERSE_START
                    {
                        return None;
                    }
                    out.push(PARSED_TOKEN_CHAR_SET_STOP);
                    in_set = false;
                    in_char_class = false;
                }
            }
            0x7B /* '{' */ => {
                if !in_set {
                    if out.is_empty() || is_parsed_modifier(*out.last().unwrap()) {
                        return None;
                    }
                    out.push(PARSED_MODIFIER_RANGE_START);
                    ip += 1;
                    in_range = true;
                    continue;
                } else {
                    add_to_parsed = true;
                }
            }
            0x7D /* '}' */ => {
                // Exact AOSP quirk: unmatched '}' outside a range is silently ignored!
                if in_range {
                    out.push(PARSED_MODIFIER_RANGE_STOP);
                    in_range = false;
                }
            }
            0x2A /* '*' */ => {
                if !in_set {
                    if out.is_empty() || is_parsed_modifier(*out.last().unwrap()) {
                        return None;
                    }
                    out.push(PARSED_MODIFIER_ZERO_OR_MORE);
                } else {
                    add_to_parsed = true;
                }
            }
            0x2B /* '+' */ => {
                if !in_set {
                    if out.is_empty() || is_parsed_modifier(*out.last().unwrap()) {
                        return None;
                    }
                    out.push(PARSED_MODIFIER_ONE_OR_MORE);
                } else {
                    add_to_parsed = true;
                }
            }
            0x2E /* '.' */ => {
                if !in_set {
                    out.push(PARSED_TOKEN_CHAR_ANY);
                } else {
                    add_to_parsed = true;
                }
            }
            0x5C /* '\\' */ => {
                if ip + 1 >= lp {
                    return None;
                }
                ip += 1;
                add_to_parsed = true;
            }
            _ => {
                add_to_parsed = true;
            }
        }

        if in_set {
            let ch = chars[ip] as i32;
            if in_char_class {
                out.push(ch);
                in_char_class = false;
            } else if ip + 2 < lp && chars[ip + 1] == b'-' as u16 && chars[ip + 2] != b']' as u16
            {
                in_char_class = true;
                out.push(ch);
                ip += 1; // skip '-'
            } else {
                out.push(ch);
                out.push(ch);
            }
        } else if in_range {
            let mut end_of_set = ip;
            while end_of_set < lp && chars[end_of_set] != b'}' as u16 {
                end_of_set += 1;
            }
            if end_of_set >= lp {
                return None;
            }
            let range_str = String::from_utf16(&chars[ip..end_of_set]).ok()?;
            let (range_min, range_max): (i32, i32) = if let Some(comma) = range_str.find(',') {
                let min_s = &range_str[..comma];
                let max_s = &range_str[comma + 1..];
                let rmin = min_s.parse::<i32>().ok()?;
                let rmax = if max_s.is_empty() {
                    i32::MAX
                } else {
                    max_s.parse::<i32>().ok()?
                };
                (rmin, rmax)
            } else {
                let exact = range_str.parse::<i32>().ok()?;
                (exact, exact)
            };
            if range_min > range_max {
                return None;
            }
            out.push(range_min);
            out.push(range_max);
            ip = end_of_set; // points at '}', handled in next iteration
            continue;
        } else if add_to_parsed {
            out.push(chars[ip] as i32);
        }

        ip += 1;
    }

    if in_set || in_range {
        return None;
    }
    Some(out)
}

/// Exact non-backtracking port of Android 17 `PatternMatcher.matchGlobPattern` for ASCII slices
/// (accelerates `.*x` scanning with NEON 128-bit `find_byte`).
fn match_simple_glob_ascii(pattern: &[u8], input: &[u8]) -> bool {
    let np = pattern.len();
    if np == 0 {
        return input.is_empty();
    }
    let nm = input.len();
    let mut ip = 0usize;
    let mut im = 0usize;
    let mut next_char = pattern[0];

    while ip < np && im < nm {
        let mut c = next_char;
        ip += 1;
        next_char = if ip < np { pattern[ip] } else { 0 };
        let escaped = c == b'\\';
        if escaped {
            c = next_char;
            ip += 1;
            next_char = if ip < np { pattern[ip] } else { 0 };
        }
        if next_char == b'*' {
            if !escaped && c == b'.' {
                if ip >= np - 1 {
                    return true;
                }
                ip += 1;
                next_char = pattern[ip];
                if next_char == b'\\' {
                    ip += 1;
                    next_char = if ip < np { pattern[ip] } else { 0 };
                }
                // Exact AOSP quirk: do-while scanning for FIRST match of `next_char` (no backtrack).
                if input[im] != next_char {
                    im += 1;
                    if im < nm {
                        if let Some(rel) = find_byte(&input[im..], next_char) {
                            im += rel;
                        } else {
                            return false;
                        }
                    }
                }
                if im == nm {
                    return false;
                }
                ip += 1;
                next_char = if ip < np { pattern[ip] } else { 0 };
                im += 1;
            } else {
                // Consume all consecutive matching `c`s greedily (no backtracking).
                loop {
                    if input[im] != c {
                        break;
                    }
                    im += 1;
                    if im >= nm {
                        break;
                    }
                }
                ip += 1;
                next_char = if ip < np { pattern[ip] } else { 0 };
            }
        } else {
            if (escaped || c != b'.') && input[im] != c {
                return false;
            }
            im += 1;
        }
    }

    if ip >= np && im >= nm {
        return true;
    }
    if ip == np - 2 && pattern[ip] == b'.' && pattern[ip + 1] == b'*' {
        return true;
    }
    false
}

/// Exact UTF-16 port of Android 17 `PatternMatcher.matchGlobPattern` for non-ASCII strings.
fn match_simple_glob_utf16(pattern: &[u16], input: &[u16]) -> bool {
    let np = pattern.len();
    if np == 0 {
        return input.is_empty();
    }
    let nm = input.len();
    let mut ip = 0usize;
    let mut im = 0usize;
    let mut next_char = pattern[0];

    while ip < np && im < nm {
        let mut c = next_char;
        ip += 1;
        next_char = if ip < np { pattern[ip] } else { 0 };
        let escaped = c == b'\\' as u16;
        if escaped {
            c = next_char;
            ip += 1;
            next_char = if ip < np { pattern[ip] } else { 0 };
        }
        if next_char == b'*' as u16 {
            if !escaped && c == b'.' as u16 {
                if ip >= np - 1 {
                    return true;
                }
                ip += 1;
                next_char = pattern[ip];
                if next_char == b'\\' as u16 {
                    ip += 1;
                    next_char = if ip < np { pattern[ip] } else { 0 };
                }
                loop {
                    if input[im] == next_char {
                        break;
                    }
                    im += 1;
                    if im >= nm {
                        break;
                    }
                }
                if im == nm {
                    return false;
                }
                ip += 1;
                next_char = if ip < np { pattern[ip] } else { 0 };
                im += 1;
            } else {
                loop {
                    if input[im] != c {
                        break;
                    }
                    im += 1;
                    if im >= nm {
                        break;
                    }
                }
                ip += 1;
                next_char = if ip < np { pattern[ip] } else { 0 };
            }
        } else {
            if (escaped || c != b'.' as u16) && input[im] != c {
                return false;
            }
            im += 1;
        }
    }

    if ip >= np && im >= nm {
        return true;
    }
    if ip == np - 2 && pattern[ip] == b'.' as u16 && pattern[ip + 1] == b'*' as u16 {
        return true;
    }
    false
}

#[inline]
fn match_char_adv(
    ch: i32,
    token_type: u8,
    parsed: &[i32],
    token_start: usize,
    token_end: usize,
) -> bool {
    match token_type {
        TOKEN_TYPE_ANY => true,
        TOKEN_TYPE_LITERAL => ch == parsed[token_start],
        TOKEN_TYPE_SET => {
            let mut i = token_start;
            while i < token_end {
                let lo = parsed[i];
                let hi = parsed[i + 1];
                if ch >= lo && ch <= hi {
                    return true;
                }
                i += 2;
            }
            false
        }
        TOKEN_TYPE_INVERSE_SET => {
            let mut i = token_start;
            while i < token_end {
                let lo = parsed[i];
                let hi = parsed[i + 1];
                if ch >= lo && ch <= hi {
                    return false;
                }
                i += 2;
            }
            true
        }
        _ => false,
    }
}

/// Exact greedy non-backtracking port of Android 17 `PatternMatcher.matchAdvancedPattern`
/// operating on a generic slice of UTF-16 code units (or ASCII bytes).
fn match_advanced_tokens_ascii(parsed: &[i32], input: &[u8]) -> bool {
    let lp = parsed.len();
    let lm = input.len();
    let mut ip = 0usize;
    let mut im = 0usize;

    while ip < lp {
        let token = parsed[ip];
        let (token_type, token_start, token_end) = match token {
            PARSED_TOKEN_CHAR_ANY => {
                ip += 1;
                (TOKEN_TYPE_ANY, 0usize, 0usize)
            }
            PARSED_TOKEN_CHAR_SET_START | PARSED_TOKEN_CHAR_SET_INVERSE_START => {
                let tt = if token == PARSED_TOKEN_CHAR_SET_START {
                    TOKEN_TYPE_SET
                } else {
                    TOKEN_TYPE_INVERSE_SET
                };
                let start = ip + 1;
                let mut cur = start;
                while cur < lp && parsed[cur] != PARSED_TOKEN_CHAR_SET_STOP {
                    cur += 1;
                }
                let end = cur;
                ip = cur + 1;
                (tt, start, end)
            }
            _ => {
                let start = ip;
                ip += 1;
                (TOKEN_TYPE_LITERAL, start, start)
            }
        };

        let (min_rep, max_rep): (usize, usize) = if ip >= lp {
            (1, 1)
        } else {
            match parsed[ip] {
                PARSED_MODIFIER_ZERO_OR_MORE => {
                    ip += 1;
                    (0, usize::MAX)
                }
                PARSED_MODIFIER_ONE_OR_MORE => {
                    ip += 1;
                    (1, usize::MAX)
                }
                PARSED_MODIFIER_RANGE_START => {
                    let rmin = parsed.get(ip + 1).copied().unwrap_or(0).max(0) as usize;
                    let rmax_raw = parsed.get(ip + 2).copied().unwrap_or(0);
                    let rmax = if rmax_raw == i32::MAX {
                        usize::MAX
                    } else {
                        rmax_raw.max(0) as usize
                    };
                    ip += 4; // skip RANGE_START, min, max, RANGE_STOP
                    (rmin, rmax)
                }
                _ => (1, 1),
            }
        };

        let mut matched = 0usize;
        while matched < max_rep && im + matched < lm {
            if match_char_adv(input[im + matched] as i32, token_type, parsed, token_start, token_end)
            {
                matched += 1;
            } else {
                break;
            }
        }
        if matched < min_rep {
            return false;
        }
        im += matched;
    }

    ip >= lp && im >= lm
}

fn match_advanced_tokens_utf16(parsed: &[i32], input: &[u16]) -> bool {
    let lp = parsed.len();
    let lm = input.len();
    let mut ip = 0usize;
    let mut im = 0usize;

    while ip < lp {
        let token = parsed[ip];
        let (token_type, token_start, token_end) = match token {
            PARSED_TOKEN_CHAR_ANY => {
                ip += 1;
                (TOKEN_TYPE_ANY, 0usize, 0usize)
            }
            PARSED_TOKEN_CHAR_SET_START | PARSED_TOKEN_CHAR_SET_INVERSE_START => {
                let tt = if token == PARSED_TOKEN_CHAR_SET_START {
                    TOKEN_TYPE_SET
                } else {
                    TOKEN_TYPE_INVERSE_SET
                };
                let start = ip + 1;
                let mut cur = start;
                while cur < lp && parsed[cur] != PARSED_TOKEN_CHAR_SET_STOP {
                    cur += 1;
                }
                let end = cur;
                ip = cur + 1;
                (tt, start, end)
            }
            _ => {
                let start = ip;
                ip += 1;
                (TOKEN_TYPE_LITERAL, start, start)
            }
        };

        let (min_rep, max_rep): (usize, usize) = if ip >= lp {
            (1, 1)
        } else {
            match parsed[ip] {
                PARSED_MODIFIER_ZERO_OR_MORE => {
                    ip += 1;
                    (0, usize::MAX)
                }
                PARSED_MODIFIER_ONE_OR_MORE => {
                    ip += 1;
                    (1, usize::MAX)
                }
                PARSED_MODIFIER_RANGE_START => {
                    let rmin = parsed.get(ip + 1).copied().unwrap_or(0).max(0) as usize;
                    let rmax_raw = parsed.get(ip + 2).copied().unwrap_or(0);
                    let rmax = if rmax_raw == i32::MAX {
                        usize::MAX
                    } else {
                        rmax_raw.max(0) as usize
                    };
                    ip += 4;
                    (rmin, rmax)
                }
                _ => (1, 1),
            }
        };

        let mut matched = 0usize;
        while matched < max_rep && im + matched < lm {
            if match_char_adv(input[im + matched] as i32, token_type, parsed, token_start, token_end)
            {
                matched += 1;
            } else {
                break;
            }
        }
        if matched < min_rep {
            return false;
        }
        im += matched;
    }

    ip >= lp && im >= lm
}

/// Evaluates an Android 17 `PatternMatcher` against `input` (`None` -> always `false`).
#[inline]
pub fn match_pattern(
    kind: u8,
    pattern: &[u8],
    adv_tokens: &[i32],
    input: Option<&[u8]>,
) -> bool {
    let Some(inp) = input else {
        return false;
    };
    match kind {
        PATTERN_LITERAL => bytes_eq(inp, pattern),
        PATTERN_PREFIX => bytes_starts_with(inp, pattern),
        PATTERN_SUFFIX => bytes_ends_with(inp, pattern),
        PATTERN_SIMPLE_GLOB => {
            if is_ascii_slice(pattern) && is_ascii_slice(inp) {
                match_simple_glob_ascii(pattern, inp)
            } else {
                let (Ok(sp), Ok(si)) = (core::str::from_utf8(pattern), core::str::from_utf8(inp))
                else {
                    return false;
                };
                let up: Vec<u16> = sp.encode_utf16().collect();
                let ui: Vec<u16> = si.encode_utf16().collect();
                match_simple_glob_utf16(&up, &ui)
            }
        }
        PATTERN_ADVANCED_GLOB => {
            if is_ascii_slice(inp) {
                match_advanced_tokens_ascii(adv_tokens, inp)
            } else {
                let Ok(si) = core::str::from_utf8(inp) else {
                    return false;
                };
                let ui: Vec<u16> = si.encode_utf16().collect();
                match_advanced_tokens_utf16(adv_tokens, &ui)
            }
        }
        _ => false,
    }
}
