// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

//! Hand-written AArch64 NEON kernels for `OomAdjusterImpl`:
//! - Branchless 18-slot `adj_to_slot` using 4× `int32x4_t` `vcgeq_s32` + `vaddvq_s32`.
//! - 128-bit `vorrq_u64` bitset union for process-graph reachability.

/// Exact `OomAdjusterImpl.ADJ_SLOT_VALUES` thresholds (18 entries).
pub const ADJ_MIN: i32 = -1000;
pub const ADJ_MAX: i32 = 1001;
pub const ADJ_SLOT_UNKNOWN: i32 = 17;

/// Thresholds `ADJ_SLOT_VALUES[1..17]` (16 entries packed into 4 NEON `int32x4_t` vectors).
#[repr(C, align(16))]
struct Thresholds16([i32; 16]);

static THRESHOLDS_1_TO_16: Thresholds16 = Thresholds16([
    -900, // 1: SYSTEM_ADJ
    -800, // 2: PERSISTENT_PROC_ADJ
    -700, // 3: PERSISTENT_SERVICE_ADJ
    0,    // 4: FOREGROUND_APP_ADJ
    50,   // 5: PERCEPTIBLE_RECENT_FOREGROUND_APP_ADJ
    100,  // 6: VISIBLE_APP_ADJ
    200,  // 7: PERCEPTIBLE_APP_ADJ
    225,  // 8: PERCEPTIBLE_MEDIUM_APP_ADJ
    250,  // 9: PERCEPTIBLE_LOW_APP_ADJ
    300,  // 10: BACKUP_APP_ADJ
    400,  // 11: HEAVY_WEIGHT_APP_ADJ
    500,  // 12: SERVICE_ADJ
    600,  // 13: HOME_APP_ADJ
    700,  // 14: PREVIOUS_APP_ADJ
    800,  // 15: SERVICE_B_ADJ
    900,  // 16: CACHED_APP_MIN_ADJ
]);

/// Branchless 18-slot `adj_to_slot` with exact parity to `OomAdjusterImpl.adjToSlot(int adj)`.
#[inline]
pub fn adj_to_slot(adj: i32) -> i32 {
    if !(ADJ_MIN..=ADJ_MAX).contains(&adj) {
        return ADJ_SLOT_UNKNOWN;
    }
    #[cfg(target_arch = "aarch64")]
    {
        use core::arch::aarch64::*;
        // SAFETY: NEON is mandatory on AArch64; THRESHOLDS_1_TO_16 has 16 i32 elements.
        unsafe {
            let v_adj = vdupq_n_s32(adj);
            let base = THRESHOLDS_1_TO_16.0.as_ptr();
            let m0 = vreinterpretq_s32_u32(vcgeq_s32(v_adj, vld1q_s32(base)));
            let m1 = vreinterpretq_s32_u32(vcgeq_s32(v_adj, vld1q_s32(base.add(4))));
            let m2 = vreinterpretq_s32_u32(vcgeq_s32(v_adj, vld1q_s32(base.add(8))));
            let m3 = vreinterpretq_s32_u32(vcgeq_s32(v_adj, vld1q_s32(base.add(12))));
            // Each true lane is -1 (0xFFFFFFFF); negate sum to obtain count in 0..=16.
            let sum01 = vaddq_s32(m0, m1);
            let sum23 = vaddq_s32(m2, m3);
            let count = -vaddvq_s32(vaddq_s32(sum01, sum23));
            count + i32::from(adj >= ADJ_MAX)
        }
    }
    #[cfg(not(target_arch = "aarch64"))]
    {
        let mut count = 0i32;
        let mut i = 0usize;
        while i < 16 {
            count += i32::from(adj >= THRESHOLDS_1_TO_16.0[i]);
            i += 1;
        }
        count + i32::from(adj >= ADJ_MAX)
    }
}

/// Batch branchless `adj_to_slot` over a slice of raw adj values.
#[inline]
pub fn adj_to_slot_batch(adjs: &[i32], out: &mut [i32]) {
    let n = adjs.len().min(out.len());
    let mut i = 0usize;
    while i < n {
        out[i] = adj_to_slot(adjs[i]);
        i += 1;
    }
}

/// NEON 128-bit bitwise OR: `dst[i] |= src[i]` for `i in 0..min(dst.len(), src.len())`.
#[inline]
pub fn bitset_or_neon(dst: &mut [u64], src: &[u64]) {
    let n = dst.len().min(src.len());
    let mut i = 0usize;
    #[cfg(target_arch = "aarch64")]
    {
        use core::arch::aarch64::*;
        // SAFETY: NEON is mandatory on AArch64; `i + 2 <= n` guarantees valid 16B loads/stores.
        unsafe {
            let d_ptr = dst.as_mut_ptr();
            let s_ptr = src.as_ptr();
            while i + 2 <= n {
                let vd = vld1q_u64(d_ptr.add(i));
                let vs = vld1q_u64(s_ptr.add(i));
                vst1q_u64(d_ptr.add(i), vorrq_u64(vd, vs));
                i += 2;
            }
        }
    }
    while i < n {
        dst[i] |= src[i];
        i += 1;
    }
}
