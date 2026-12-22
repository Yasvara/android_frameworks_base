// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

//! Hand-written AArch64 NEON + ARMv8 CRC32C kernels for `BatteryStatsService`.

#[repr(C)]
#[derive(Clone, Copy)]
pub struct YasvaraByteSlice {
    pub ptr: *const u8,
    pub len: usize,
}

#[inline]
fn copy_bytes_neon(dst: &mut [u8], src: &[u8]) {
    let n = dst.len().min(src.len());
    let mut i = 0usize;
    #[cfg(target_arch = "aarch64")]
    {
        use core::arch::aarch64::*;
        // SAFETY: NEON is mandatory on AArch64; `i + 16 <= n` guarantees valid 16B load/store.
        unsafe {
            let d_ptr = dst.as_mut_ptr();
            let s_ptr = src.as_ptr();
            while i + 16 <= n {
                let v = vld1q_u8(s_ptr.add(i));
                vst1q_u8(d_ptr.add(i), v);
                i += 16;
            }
        }
    }
    while i < n {
        dst[i] = src[i];
        i += 1;
    }
}

/// Joins `parts` with `b':'` directly into `out_buf` (always NUL-terminated when `out_buf.len() > 0`).
pub fn join_wakeup_reasons(parts: &[&[u8]], out_buf: &mut [u8]) -> usize {
    if out_buf.is_empty() {
        return 0;
    }
    let limit = out_buf.len() - 1;
    let mut pos = 0usize;
    for (idx, part) in parts.iter().enumerate() {
        if idx > 0 {
            if pos >= limit {
                break;
            }
            out_buf[pos] = b':';
            pos += 1;
        }
        let avail = limit - pos;
        if avail == 0 {
            break;
        }
        let take = part.len().min(avail);
        if take > 0 {
            copy_bytes_neon(&mut out_buf[pos..pos + take], &part[..take]);
            pos += take;
        }
    }
    out_buf[pos] = 0;
    pos
}

/// AArch64 NEON `u64x2` check: returns true iff `timestamp <= i64::MAX && energy <= i64::MAX`.
#[inline]
pub fn rail_sample_valid(timestamp: u64, energy: u64) -> bool {
    #[cfg(target_arch = "aarch64")]
    {
        use core::arch::aarch64::*;
        // SAFETY: NEON is mandatory on AArch64; stack array has 2 u64 lanes.
        unsafe {
            let pair = [timestamp, energy];
            let v = vld1q_u64(pair.as_ptr());
            let v_max = vdupq_n_u64(i64::MAX as u64);
            let gt = vcgtq_u64(v, v_max);
            (vgetq_lane_u64(gt, 0) | vgetq_lane_u64(gt, 1)) == 0
        }
    }
    #[cfg(not(target_arch = "aarch64"))]
    {
        timestamp <= (i64::MAX as u64) && energy <= (i64::MAX as u64)
    }
}

#[inline]
pub fn rail_hash(rail_index: u32) -> u32 {
    #[cfg(target_arch = "aarch64")]
    {
        // SAFETY: ARMv8.0+ CRC32C is mandatory on SM8735 (ARMv9.2).
        unsafe { core::arch::aarch64::__crc32cw(0x9E37_79B9, rail_index) }
    }
    #[cfg(not(target_arch = "aarch64"))]
    {
        let mut h = rail_index.wrapping_mul(0x9E37_79B1);
        h ^= h >> 16;
        h.wrapping_mul(0x85EB_CA6B)
    }
}
