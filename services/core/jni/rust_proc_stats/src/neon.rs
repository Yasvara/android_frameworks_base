// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

//! Hand-written AArch64 NEON `/proc` parsers and `u64x2` monotonic delta engine.
//! Strictly 0 SVE/SVE2; pure `core`-only `#![no_std]`.

#[repr(C)]
#[derive(Copy, Clone, Debug, Default, PartialEq, Eq)]
pub struct YasvaraPidStat {
    pub utime: u64,
    pub stime: u64,
    pub minflt: u64,
    pub majflt: u64,
    pub ppid: i32,
    pub _pad: u32,
}

#[repr(C)]
#[derive(Copy, Clone, Debug, Default, PartialEq, Eq)]
pub struct YasvaraProcStatTotals {
    pub user: u64,
    pub nice: u64,
    pub system: u64,
    pub idle: u64,
    pub iowait: u64,
    pub irq: u64,
    pub softirq: u64,
    pub _reserved: u64,
}

#[repr(C)]
#[derive(Copy, Clone, Debug, Default, PartialEq, Eq)]
pub struct YasvaraProcDelta {
    pub d_utime: u64,
    pub d_stime: u64,
    pub d_minflt: u64,
    pub d_majflt: u64,
}

/// Finds the LAST occurrence of `needle` in `buf` using AArch64 NEON 16-byte chunks.
#[inline]
pub fn rfind_byte_neon(buf: &[u8], needle: u8) -> Option<usize> {
    let mut i = buf.len();

    #[cfg(target_arch = "aarch64")]
    // SAFETY: `i >= 16` guarantees `[i - 16 .. i]` is valid to read with `vld1q_u8`.
    unsafe {
        use core::arch::aarch64::*;
        let ptr = buf.as_ptr();
        let vn = vdupq_n_u8(needle);
        while i >= 16 {
            let start = i - 16;
            let v = vld1q_u8(ptr.add(start));
            let cmp = vceqq_u8(v, vn);
            if vmaxvq_u8(cmp) != 0 {
                let mut k = 16usize;
                while k > 0 {
                    k -= 1;
                    if *ptr.add(start + k) == needle {
                        return Some(start + k);
                    }
                }
            }
            i = start;
        }
    }

    while i > 0 {
        i -= 1;
        if buf[i] == needle {
            return Some(i);
        }
    }
    None
}

/// Parses an unsigned decimal integer starting at `pos`, advancing `pos` past all ASCII digits.
#[inline(always)]
fn parse_u64_at(buf: &[u8], pos: &mut usize) -> Option<u64> {
    let len = buf.len();
    let mut i = *pos;
    while i < len && (buf[i] == b' ' || buf[i] == b'\t') {
        i += 1;
    }
    if i >= len {
        return None;
    }
    let start = i;
    let mut acc = 0u64;
    while i < len {
        let d = buf[i].wrapping_sub(b'0');
        if d > 9 {
            break;
        }
        acc = acc.saturating_mul(10).saturating_add(d as u64);
        i += 1;
    }
    if i == start {
        return None;
    }
    *pos = i;
    Some(acc)
}

/// Parses a signed decimal `i32` starting at `pos`.
#[inline(always)]
fn parse_i32_at(buf: &[u8], pos: &mut usize) -> Option<i32> {
    let len = buf.len();
    let mut i = *pos;
    while i < len && (buf[i] == b' ' || buf[i] == b'\t') {
        i += 1;
    }
    if i >= len {
        return None;
    }
    let neg = if buf[i] == b'-' {
        i += 1;
        true
    } else {
        false
    };
    *pos = i;
    let u = parse_u64_at(buf, pos)?;
    if neg {
        Some((u as i64).wrapping_neg() as i32)
    } else {
        Some(u as i32)
    }
}

/// Skips one whitespace-delimited token starting at `pos`.
#[inline(always)]
fn skip_token(buf: &[u8], pos: &mut usize) -> bool {
    let len = buf.len();
    let mut i = *pos;
    while i < len && (buf[i] == b' ' || buf[i] == b'\t') {
        i += 1;
    }
    let start = i;
    while i < len && buf[i] != b' ' && buf[i] != b'\t' && buf[i] != b'\n' && buf[i] != b'\r' {
        i += 1;
    }
    *pos = i;
    i > start
}

/// Parses Linux `/proc/<pid>/stat` in a single pass.
/// Fields after `')'`:
///   idx 0: state (field 3)
///   idx 1: ppid  (field 4)
///   idx 2..6: pgrp, session, tty_nr, tpgid, flags (fields 5..9)
///   idx 7: minflt (field 10)
///   idx 8: cminflt (field 11)
///   idx 9: majflt (field 12)
///   idx 10: cmajflt (field 13)
///   idx 11: utime (field 14)
///   idx 12: stime (field 15)
pub fn parse_pid_stat(buf: &[u8]) -> Option<YasvaraPidStat> {
    let rparen = rfind_byte_neon(buf, b')')?;
    let mut pos = rparen + 1;

    // idx 0: state
    if !skip_token(buf, &mut pos) {
        return None;
    }
    // idx 1: ppid
    let ppid = parse_i32_at(buf, &mut pos)?;
    // idx 2..=6: skip 5 fields
    for _ in 0..5 {
        if !skip_token(buf, &mut pos) {
            return None;
        }
    }
    // idx 7: minflt
    let minflt = parse_u64_at(buf, &mut pos)?;
    // idx 8: cminflt
    if !skip_token(buf, &mut pos) {
        return None;
    }
    // idx 9: majflt
    let majflt = parse_u64_at(buf, &mut pos)?;
    // idx 10: cmajflt
    if !skip_token(buf, &mut pos) {
        return None;
    }
    // idx 11: utime
    let utime = parse_u64_at(buf, &mut pos)?;
    // idx 12: stime
    let stime = parse_u64_at(buf, &mut pos)?;

    Some(YasvaraPidStat {
        utime,
        stime,
        minflt,
        majflt,
        ppid,
        _pad: 0,
    })
}

/// Parses Linux `/proc/<pid>/schedstat` (`<run_ns> <wait_ns> <slices>`), returning `wait_ns`.
pub fn parse_schedstat_wait_ns(buf: &[u8]) -> Option<u64> {
    let mut pos = 0usize;
    let _run_ns = parse_u64_at(buf, &mut pos)?;
    parse_u64_at(buf, &mut pos)
}

/// Parses the first `cpu ` aggregate line of `/proc/stat`.
pub fn parse_proc_stat_totals(buf: &[u8]) -> Option<YasvaraProcStatTotals> {
    if buf.len() < 4 || &buf[0..3] != b"cpu" {
        return None;
    }
    let mut pos = 3usize;
    if buf[pos] != b' ' && buf[pos] != b'\t' {
        return None;
    }
    let user = parse_u64_at(buf, &mut pos)?;
    let nice = parse_u64_at(buf, &mut pos)?;
    let system = parse_u64_at(buf, &mut pos)?;
    let idle = parse_u64_at(buf, &mut pos)?;
    let iowait = parse_u64_at(buf, &mut pos).unwrap_or(0);
    let irq = parse_u64_at(buf, &mut pos).unwrap_or(0);
    let softirq = parse_u64_at(buf, &mut pos).unwrap_or(0);

    Some(YasvaraProcStatTotals {
        user,
        nice,
        system,
        idle,
        iowait,
        irq,
        softirq,
        _reserved: 0,
    })
}

/// Hand-written AArch64 NEON 4-lane (`2 x u64x2`) monotonic delta update for
/// `[utime, stime, minflt, majflt]`. Updates `prev` in-place and returns `(delta, any_nonzero)`.
#[inline]
pub fn monotonic_delta_4x_u64(cur: &[u64; 4], prev: &mut [u64; 4]) -> ([u64; 4], bool) {
    let mut out = [0u64; 4];
    let any_nonzero: bool;

    #[cfg(target_arch = "aarch64")]
    // SAFETY: `cur`, `prev`, and `out` are exact `[u64; 4]` arrays (32 bytes = 2 NEON q-regs).
    unsafe {
        use core::arch::aarch64::*;
        let zero = vdupq_n_u64(0);
        let c0 = vld1q_u64(cur.as_ptr());
        let p0 = vld1q_u64(prev.as_ptr());
        let m0 = vcgtq_u64(c0, p0);
        let d0 = vbslq_u64(m0, vsubq_u64(c0, p0), zero);
        vst1q_u64(out.as_mut_ptr(), d0);
        vst1q_u64(prev.as_mut_ptr(), c0);

        let c1 = vld1q_u64(cur.as_ptr().add(2));
        let p1 = vld1q_u64(prev.as_ptr().add(2));
        let m1 = vcgtq_u64(c1, p1);
        let d1 = vbslq_u64(m1, vsubq_u64(c1, p1), zero);
        vst1q_u64(out.as_mut_ptr().add(2), d1);
        vst1q_u64(prev.as_mut_ptr().add(2), c1);

        let nz = vorrq_u64(d0, d1);
        any_nonzero = vmaxvq_u32(vreinterpretq_u32_u64(nz)) != 0;
    }

    #[cfg(not(target_arch = "aarch64"))]
    {
        let mut nz = 0u64;
        for i in 0..4 {
            let d = cur[i].saturating_sub(prev[i]);
            out[i] = d;
            prev[i] = cur[i];
            nz |= d;
        }
        any_nonzero = nz != 0;
    }

    (out, any_nonzero)
}
