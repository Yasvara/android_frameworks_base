// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

//! Hardware-accelerated AArch64 CRC32C (`+crc`) and 128-bit NEON (`+neon`)
//! string equality, ASCII case-insensitive equality, prefix/suffix, and byte search
//! kernels with bit-exact portable scalar fallbacks for `rust_test_host`.
//!
//! Strictly NO SVE / NO SVE2 (SM8735: SVE=0, Cortex-A720 + Cortex-X4).

const CRC32C_POLY: u32 = 0x82F6_3B78;
const SEED_LO: u32 = 0x9E37_79B9;
const SEED_HI: u32 = 0x85EB_CA6B;

#[inline(always)]
const fn crc32c_u8_scalar(mut crc: u32, byte: u8) -> u32 {
    crc ^= byte as u32;
    let mut i = 0;
    while i < 8 {
        let mask = (crc & 1).wrapping_neg();
        crc = (crc >> 1) ^ (CRC32C_POLY & mask);
        i += 1;
    }
    crc
}

pub fn crc32c_bytes_scalar(mut crc: u32, data: &[u8]) -> u32 {
    for &b in data {
        crc = crc32c_u8_scalar(crc, b);
    }
    crc
}

/// AArch64 HW CRC32C (`__crc32cd`/`cw`/`ch`/`cb`) with bit-exact portable scalar fallback.
#[inline]
pub fn crc32c_bytes(mut crc: u32, data: &[u8]) -> u32 {
    #[cfg(target_arch = "aarch64")]
    {
        use core::arch::aarch64::{__crc32cb, __crc32cd, __crc32ch, __crc32cw};
        let mut ptr = data.as_ptr();
        let mut rem = data.len();
        // SAFETY: Every pointer advance is bounded by `rem`; `+crc` is mandatory on SM8735.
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

/// 64-bit dual-stream HW CRC32C hash over a UTF-8 byte slice.
#[inline]
pub fn hash_bytes_64(data: &[u8]) -> u64 {
    let lo = crc32c_bytes(SEED_LO, data);
    let hi = crc32c_bytes(SEED_HI ^ (data.len() as u32), data);
    let h = ((hi as u64) << 32) | (lo as u64);
    if h == 0 { 1 } else { h }
}

/// Portable scalar exact byte equality (oracle for equivalence testing).
#[inline]
pub fn bytes_eq_scalar(a: &[u8], b: &[u8]) -> bool {
    a == b
}

/// AArch64 NEON 128-bit (`vld1q_u8` + `vceqq_u8` + `vminvq_u8`) exact byte equality.
#[inline]
pub fn bytes_eq(a: &[u8], b: &[u8]) -> bool {
    if a.len() != b.len() {
        return false;
    }
    let len = a.len();
    let mut i = 0usize;

    #[cfg(target_arch = "aarch64")]
    // SAFETY: Bounds checked via `i + 32 <= len` and `i + 16 <= len`. NEON is mandatory on SM8735.
    unsafe {
        use core::arch::aarch64::{vandq_u8, vceqq_u8, vld1q_u8, vminvq_u8};
        let pa = a.as_ptr();
        let pb = b.as_ptr();
        while i + 32 <= len {
            let eq0 = vceqq_u8(vld1q_u8(pa.add(i)), vld1q_u8(pb.add(i)));
            let eq1 = vceqq_u8(vld1q_u8(pa.add(i + 16)), vld1q_u8(pb.add(i + 16)));
            if vminvq_u8(vandq_u8(eq0, eq1)) == 0 {
                return false;
            }
            i += 32;
        }
        while i + 16 <= len {
            let eq = vceqq_u8(vld1q_u8(pa.add(i)), vld1q_u8(pb.add(i)));
            if vminvq_u8(eq) == 0 {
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

/// NEON-accelerated prefix check (`PATTERN_PREFIX` & MIME `base/` matching).
#[inline]
pub fn bytes_starts_with(haystack: &[u8], prefix: &[u8]) -> bool {
    if haystack.len() < prefix.len() {
        return false;
    }
    bytes_eq(&haystack[..prefix.len()], prefix)
}

/// NEON-accelerated suffix check (`PATTERN_SUFFIX`).
#[inline]
pub fn bytes_ends_with(haystack: &[u8], suffix: &[u8]) -> bool {
    if haystack.len() < suffix.len() {
        return false;
    }
    bytes_eq(&haystack[haystack.len() - suffix.len()..], suffix)
}

/// Unicode case-insensitive comparison matching Java `String.compareToIgnoreCase`
/// for non-ASCII strings (only hit if any byte >= 0x80).
fn utf8_eq_ignore_case_unicode(a: &[u8], b: &[u8]) -> bool {
    let (Ok(sa), Ok(sb)) = (core::str::from_utf8(a), core::str::from_utf8(b)) else {
        return false;
    };
    let mut ia = sa.encode_utf16();
    let mut ib = sb.encode_utf16();
    loop {
        match (ia.next(), ib.next()) {
            (None, None) => return true,
            (Some(ca), Some(cb)) => {
                if ca == cb {
                    continue;
                }
                let ua = char::from_u32(ca as u32)
                    .map(|c| {
                        let up = c.to_uppercase().next().unwrap_or(c);
                        up.to_lowercase().next().unwrap_or(up)
                    })
                    .unwrap_or('\0');
                let ub = char::from_u32(cb as u32)
                    .map(|c| {
                        let up = c.to_uppercase().next().unwrap_or(c);
                        up.to_lowercase().next().unwrap_or(up)
                    })
                    .unwrap_or('\0');
                if ua != ub {
                    return false;
                }
            }
            _ => return false,
        }
    }
}

/// Portable scalar case-insensitive equality matching Java `String.compareToIgnoreCase`.
#[inline]
pub fn eq_ignore_case_scalar(a: &[u8], b: &[u8]) -> bool {
    if a.len() == b.len() {
        let mut has_non_ascii = false;
        for i in 0..a.len() {
            let ba = a[i];
            let bb = b[i];
            if (ba | bb) >= 0x80 {
                has_non_ascii = true;
                break;
            }
            if !ba.eq_ignore_ascii_case(&bb) {
                return false;
            }
        }
        if !has_non_ascii {
            return true;
        }
    }
    utf8_eq_ignore_case_unicode(a, b)
}

/// AArch64 NEON 128-bit ASCII case-insensitive equality (`AuthorityEntry.match` host check),
/// with exact Unicode fallback if any byte >= 0x80.
#[inline]
pub fn eq_ignore_case(a: &[u8], b: &[u8]) -> bool {
    if a.len() != b.len() {
        // Non-ASCII UTF-8 strings could theoretically differ in UTF-8 byte length across case.
        if a.iter().any(|&x| x >= 0x80) || b.iter().any(|&x| x >= 0x80) {
            return utf8_eq_ignore_case_unicode(a, b);
        }
        return false;
    }

    let len = a.len();
    let mut i = 0usize;

    #[cfg(target_arch = "aarch64")]
    // SAFETY: `i + 16 <= len` guarantees 16 readable bytes in both slices. NEON is mandatory.
    unsafe {
        use core::arch::aarch64::{
            vandq_u8, vceqq_u8, vcgeq_u8, vcleq_u8, vdupq_n_u8, vld1q_u8, vmaxvq_u8, vminvq_u8,
            vorrq_u8,
        };
        let pa = a.as_ptr();
        let pb = b.as_ptr();
        let cap_a = vdupq_n_u8(b'A');
        let cap_z = vdupq_n_u8(b'Z');
        let bit5 = vdupq_n_u8(0x20);

        while i + 16 <= len {
            let va = vld1q_u8(pa.add(i));
            let vb = vld1q_u8(pb.add(i));
            if vmaxvq_u8(vorrq_u8(va, vb)) >= 0x80 {
                return utf8_eq_ignore_case_unicode(a, b);
            }
            let mask_a = vandq_u8(vcgeq_u8(va, cap_a), vcleq_u8(va, cap_z));
            let mask_b = vandq_u8(vcgeq_u8(vb, cap_a), vcleq_u8(vb, cap_z));
            let la = vorrq_u8(va, vandq_u8(mask_a, bit5));
            let lb = vorrq_u8(vb, vandq_u8(mask_b, bit5));
            if vminvq_u8(vceqq_u8(la, lb)) == 0 {
                return false;
            }
            i += 16;
        }
    }

    while i < len {
        let ba = a[i];
        let bb = b[i];
        if (ba | bb) >= 0x80 {
            return utf8_eq_ignore_case_unicode(a, b);
        }
        if !ba.eq_ignore_ascii_case(&bb) {
            return false;
        }
        i += 1;
    }
    true
}

/// Case-insensitive suffix match for wildcard `AuthorityEntry` hosts (`*.example.com`).
#[inline]
pub fn ends_with_ignore_case(host: &[u8], suffix: &[u8]) -> bool {
    if host.iter().all(|&b| b < 0x80) && suffix.iter().all(|&b| b < 0x80) {
        if host.len() < suffix.len() {
            return false;
        }
        return eq_ignore_case(&host[host.len() - suffix.len()..], suffix);
    }
    let (Ok(sh), Ok(ss)) = (core::str::from_utf8(host), core::str::from_utf8(suffix)) else {
        return false;
    };
    let uh: Vec<u16> = sh.encode_utf16().collect();
    let us: Vec<u16> = ss.encode_utf16().collect();
    if uh.len() < us.len() {
        return false;
    }
    let tail = &uh[uh.len() - us.len()..];
    for (&ca, &cb) in tail.iter().zip(us.iter()) {
        if ca == cb {
            continue;
        }
        let ua = char::from_u32(ca as u32)
            .map(|c| {
                let up = c.to_uppercase().next().unwrap_or(c);
                up.to_lowercase().next().unwrap_or(up)
            })
            .unwrap_or('\0');
        let ub = char::from_u32(cb as u32)
            .map(|c| {
                let up = c.to_uppercase().next().unwrap_or(c);
                up.to_lowercase().next().unwrap_or(up)
            })
            .unwrap_or('\0');
        if ua != ub {
            return false;
        }
    }
    true
}

/// Portable scalar single-byte search (oracle for NEON equivalence tests).
#[inline]
pub fn find_byte_scalar(haystack: &[u8], needle: u8) -> Option<usize> {
    haystack.iter().position(|&b| b == needle)
}

/// AArch64 NEON 128-bit single-byte scan (`vceqq_u8` + `vmaxvq_u8`) with scalar tail.
#[inline]
pub fn find_byte(haystack: &[u8], needle: u8) -> Option<usize> {
    let len = haystack.len();
    let mut i = 0usize;

    #[cfg(target_arch = "aarch64")]
    // SAFETY: `i + 16 <= len` guarantees 16 readable bytes. NEON is mandatory on SM8735.
    unsafe {
        use core::arch::aarch64::{vceqq_u8, vdupq_n_u8, vld1q_u8, vmaxvq_u8};
        let p = haystack.as_ptr();
        let target = vdupq_n_u8(needle);
        while i + 16 <= len {
            let chunk = vld1q_u8(p.add(i));
            let cmp = vceqq_u8(chunk, target);
            if vmaxvq_u8(cmp) != 0 {
                // Find first matching lane in these 16 bytes.
                for lane in 0..16 {
                    if *p.add(i + lane) == needle {
                        return Some(i + lane);
                    }
                }
            }
            i += 16;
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
