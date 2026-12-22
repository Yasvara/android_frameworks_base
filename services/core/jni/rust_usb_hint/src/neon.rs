// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

//! AArch64 NEON + ARMv8 CRC32C kernels for UsbDeviceManager, UsbAlsaJackDetector, and HintManagerService.

#[cfg(target_arch = "aarch64")]
use core::arch::aarch64::{
    __crc32cw, int64x2x2_t, vceqq_u8, vld1q_s32, vld1q_s64, vld1q_u8, vminvq_u8, vst1q_s32,
    vst2q_s64,
};

use crate::YasvaraWorkDurationPair;

/// AArch64 NEON-accelerated byte slice equality (`vld1q_u8` + `vceqq_u8` + `vminvq_u8`).
#[inline]
pub fn bytes_eq_neon(a: &[u8], b: &[u8]) -> bool {
    if a.len() != b.len() {
        return false;
    }
    let len = a.len();
    let mut i = 0usize;

    #[cfg(target_arch = "aarch64")]
    {
        // SAFETY: NEON is mandatory on AArch64; `i + 16 <= len` guarantees valid 16-byte loads.
        unsafe {
            while i + 16 <= len {
                let va = vld1q_u8(a.as_ptr().add(i));
                let vb = vld1q_u8(b.as_ptr().add(i));
                let cmp = vceqq_u8(va, vb);
                if vminvq_u8(cmp) != 0xFF {
                    return false;
                }
                i += 16;
            }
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

/// Copies `src` into `dst` using AArch64 NEON 4-wide `i32` loads/stores and computes an ARMv8 CRC32C hash.
#[inline]
pub fn copy_tids_and_hash_neon(dst: &mut [i32], src: &[i32]) -> u32 {
    let len = dst.len().min(src.len());
    let mut i = 0usize;
    let mut crc = !0u32;

    #[cfg(target_arch = "aarch64")]
    {
        // SAFETY: NEON + ARMv8 CRC32C are mandatory on SM8735 (ARMv9.2); bounds checked by `i + 4 <= len`.
        unsafe {
            while i + 4 <= len {
                let v = vld1q_s32(src.as_ptr().add(i));
                vst1q_s32(dst.as_mut_ptr().add(i), v);
                crc = __crc32cw(crc, *src.get_unchecked(i) as u32);
                crc = __crc32cw(crc, *src.get_unchecked(i + 1) as u32);
                crc = __crc32cw(crc, *src.get_unchecked(i + 2) as u32);
                crc = __crc32cw(crc, *src.get_unchecked(i + 3) as u32);
                i += 4;
            }
            while i < len {
                let val = *src.get_unchecked(i);
                *dst.get_unchecked_mut(i) = val;
                crc = __crc32cw(crc, val as u32);
                i += 1;
            }
        }
    }

    #[cfg(not(target_arch = "aarch64"))]
    {
        while i < len {
            let val = src[i];
            dst[i] = val;
            for b in (val as u32).to_le_bytes() {
                crc ^= u32::from(b);
                for _ in 0..8 {
                    let mask = (crc & 1).wrapping_neg();
                    crc = (crc >> 1) ^ (0x82F6_3B78 & mask);
                }
            }
            i += 1;
        }
    }

    !crc
}

/// Interleaves `timestamps[i]` and `durations[i]` into `out_pairs[i]` using AArch64 NEON `vst2q_s64`.
#[inline]
pub fn zip_work_durations_neon(
    out_pairs: &mut [YasvaraWorkDurationPair],
    durations: &[i64],
    timestamps: &[i64],
) {
    let len = out_pairs.len().min(durations.len()).min(timestamps.len());
    let mut i = 0usize;

    #[cfg(target_arch = "aarch64")]
    {
        // SAFETY: `YasvaraWorkDurationPair` is `#[repr(C)]` with two contiguous `i64` fields
        // (`timestamp_nanos`, `duration_nanos`), so storing 2 interleaved `int64x2_t` via `vst2q_s64`
        // writes `[ts0, dur0, ts1, dur1]` directly into `out_pairs[i..i+2]`.
        unsafe {
            let out_i64 = out_pairs.as_mut_ptr() as *mut i64;
            while i + 2 <= len {
                let vts = vld1q_s64(timestamps.as_ptr().add(i));
                let vdur = vld1q_s64(durations.as_ptr().add(i));
                vst2q_s64(out_i64.add(i * 2), int64x2x2_t(vts, vdur));
                i += 2;
            }
        }
    }

    while i < len {
        out_pairs[i] = YasvaraWorkDurationPair {
            timestamp_nanos: timestamps[i],
            duration_nanos: durations[i],
        };
        i += 1;
    }
}
