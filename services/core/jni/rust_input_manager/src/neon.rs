// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

use crate::ffi::{YasvaraInputIdSet, YASVARA_INPUT_IDSET_CAP, YASVARA_INPUT_MAX_VIBRATE_MS};

/// Exact lookup table for 2^(speed / 4) for speed in [-7..=7].
/// Matches `exp2f(speed * 0.25f)` to 0 ULP across the full Android pointer speed range.
const WHEEL_SCALE_LUT: [f32; 15] = [
    0.297_301_77, // -7: 2^(-7/4)
    0.353_553_38, // -6: 2^(-6/4)
    0.420_448_2,  // -5: 2^(-5/4)
    0.5,          // -4: 2^(-4/4)
    0.594_603_54, // -3: 2^(-3/4)
    core::f32::consts::FRAC_1_SQRT_2, // -2: 2^(-2/4)
    0.840_896_4,  // -1: 2^(-1/4)
    1.0,          //  0: 2^(0/4)
    1.189_207_1,  // +1: 2^(1/4)
    core::f32::consts::SQRT_2,        // +2: 2^(2/4)
    1.681_792_9,  // +3: 2^(3/4)
    2.0,          // +4: 2^(4/4)
    2.378_414_2,  // +5: 2^(5/4)
    2.828_427,    // +6: 2^(6/4)
    3.363_585_7,  // +7: 2^(7/4)
];

#[inline]
pub fn wheel_scale(mouse_scrolling_speed: i32, accel_enabled: bool) -> f32 {
    if accel_enabled {
        return 1.0f32;
    }
    if (-7..=7).contains(&mouse_scrolling_speed) {
        return WHEEL_SCALE_LUT[(mouse_scrolling_speed + 7) as usize];
    }
    // General exact integer-quarter-power fallback for out-of-range speeds:
    // 2^(n/4) = 2^q * 2^(r/4) where r in 0..4
    let clamped = mouse_scrolling_speed.clamp(-60, 60);
    let q = clamped.div_euclid(4);
    let r = clamped.rem_euclid(4) as usize;
    let frac = WHEEL_SCALE_LUT[7 + r];
    let exp_bits = ((127 + q) as u32) << 23;
    frac * f32::from_bits(exp_bits)
}

#[inline]
pub fn idset_find_index(set: &YasvaraInputIdSet, id: i32) -> Option<usize> {
    let n = (set.len as usize).min(YASVARA_INPUT_IDSET_CAP);
    if n == 0 {
        return None;
    }

    #[cfg(target_arch = "aarch64")]
    {
        use core::arch::aarch64::{vceqq_s32, vdupq_n_s32, vld1q_s32, vmaxvq_u32};
        let mut i = 0usize;
        // SAFETY: AArch64 NEON is mandatory on SM8735; i + 4 <= n <= YASVARA_INPUT_IDSET_CAP.
        unsafe {
            let needle = vdupq_n_s32(id);
            while i + 4 <= n {
                let v = vld1q_s32(set.items.as_ptr().add(i));
                let eq = vceqq_s32(v, needle);
                if vmaxvq_u32(eq) != 0 {
                    for k in 0..4 {
                        if set.items[i + k] == id {
                            return Some(i + k);
                        }
                    }
                }
                i += 4;
            }
        }
        while i < n {
            if set.items[i] == id {
                return Some(i);
            }
            i += 1;
        }
        None
    }

    #[cfg(not(target_arch = "aarch64"))]
    {
        let mut i = 0usize;
        while i < n {
            if set.items[i] == id {
                return Some(i);
            }
            i += 1;
        }
        None
    }
}

#[inline]
pub fn idset_contains(set: &YasvaraInputIdSet, id: i32) -> bool {
    idset_find_index(set, id).is_some()
}

#[inline]
pub fn idset_insert(set: &mut YasvaraInputIdSet, id: i32) -> bool {
    if idset_find_index(set, id).is_some() {
        return false;
    }
    let n = set.len as usize;
    if n >= YASVARA_INPUT_IDSET_CAP {
        return false;
    }
    set.items[n] = id;
    set.len = (n + 1) as u32;
    true
}

#[inline]
pub fn idset_remove(set: &mut YasvaraInputIdSet, id: i32) -> bool {
    let Some(idx) = idset_find_index(set, id) else {
        return false;
    };
    let last = (set.len as usize).saturating_sub(1);
    set.items[idx] = set.items[last];
    set.items[last] = 0;
    set.len = last as u32;
    true
}

#[inline]
pub fn clamp_vibrate_durations(durations_in: &[i64], durations_out: &mut [i64]) {
    let n = durations_in.len().min(durations_out.len());
    let mut i = 0usize;

    #[cfg(target_arch = "aarch64")]
    {
        use core::arch::aarch64::{vbslq_s64, vcgtq_s64, vdupq_n_s64, vld1q_s64, vst1q_s64};
        // SAFETY: AArch64 NEON is mandatory on SM8735; i + 2 <= n guarantees in-bounds access.
        unsafe {
            let v_zero = vdupq_n_s64(0);
            let v_max = vdupq_n_s64(YASVARA_INPUT_MAX_VIBRATE_MS);
            while i + 2 <= n {
                let v = vld1q_s64(durations_in.as_ptr().add(i));
                let gt_zero = vcgtq_s64(v, v_zero);
                let non_neg = vbslq_s64(gt_zero, v, v_zero);
                let gt_max = vcgtq_s64(non_neg, v_max);
                let clamped = vbslq_s64(gt_max, v_max, non_neg);
                vst1q_s64(durations_out.as_mut_ptr().add(i), clamped);
                i += 2;
            }
        }
    }

    while i < n {
        durations_out[i] = durations_in[i].clamp(0, YASVARA_INPUT_MAX_VIBRATE_MS);
        i += 1;
    }
}

#[inline]
pub fn clamp_vibrate_pattern(
    durations_in: &[i64],
    amplitudes_in: &[i32],
    durations_out: &mut [i64],
    amplitudes_out: &mut [u8],
) {
    let n = durations_in
        .len()
        .min(amplitudes_in.len())
        .min(durations_out.len())
        .min(amplitudes_out.len());
    clamp_vibrate_durations(&durations_in[..n], &mut durations_out[..n]);

    let mut i = 0usize;
    #[cfg(target_arch = "aarch64")]
    {
        use core::arch::aarch64::{vcombine_u16, vld1q_u32, vmovn_u16, vmovn_u32, vst1_u8};
        // SAFETY: AArch64 NEON is mandatory on SM8735; i + 8 <= n guarantees in-bounds access.
        unsafe {
            while i + 8 <= n {
                let a0 = vld1q_u32(amplitudes_in.as_ptr().add(i) as *const u32);
                let a1 = vld1q_u32(amplitudes_in.as_ptr().add(i + 4) as *const u32);
                let n0 = vmovn_u32(a0);
                let n1 = vmovn_u32(a1);
                let bytes = vmovn_u16(vcombine_u16(n0, n1));
                vst1_u8(amplitudes_out.as_mut_ptr().add(i), bytes);
                i += 8;
            }
        }
    }

    while i < n {
        amplitudes_out[i] = amplitudes_in[i] as u8;
        i += 1;
    }
}

#[inline]
pub fn parse_u8_port(bytes: &[u8]) -> Option<u8> {
    if bytes.is_empty() || bytes.len() > 3 {
        return None;
    }
    let mut acc: u32 = 0;
    for &b in bytes {
        if !b.is_ascii_digit() {
            return None;
        }
        acc = acc * 10 + (b - b'0') as u32;
    }
    if acc <= 255 {
        Some(acc as u8)
    } else {
        None
    }
}

#[inline]
pub fn find_comma(bytes: &[u8]) -> usize {
    let n = bytes.len();
    let mut i = 0usize;

    #[cfg(target_arch = "aarch64")]
    {
        use core::arch::aarch64::{vceqq_u8, vdupq_n_u8, vld1q_u8, vmaxvq_u8};
        // SAFETY: AArch64 NEON is mandatory on SM8735; i + 16 <= n guarantees in-bounds access.
        unsafe {
            let v_comma = vdupq_n_u8(b',');
            while i + 16 <= n {
                let v = vld1q_u8(bytes.as_ptr().add(i));
                let eq = vceqq_u8(v, v_comma);
                if vmaxvq_u8(eq) != 0 {
                    for k in 0..16 {
                        if bytes[i + k] == b',' {
                            return i + k;
                        }
                    }
                }
                i += 16;
            }
        }
    }

    while i < n {
        if bytes[i] == b',' {
            return i;
        }
        i += 1;
    }
    n
}

#[inline]
pub fn validate_affine_6(in_matrix: &[f32; 6], out_matrix: &mut [f32; 6]) {
    let mut all_finite = true;

    #[cfg(target_arch = "aarch64")]
    {
        use core::arch::aarch64::{vandq_u32, vceqq_u32, vdupq_n_u32, vld1q_u32, vmaxvq_u32};
        // SAFETY: AArch64 NEON is mandatory on SM8735; in_matrix has 6 f32 elements (first 4 via NEON).
        unsafe {
            let exp_mask = vdupq_n_u32(0x7F80_0000);
            let v0 = vld1q_u32(in_matrix.as_ptr() as *const u32);
            let is_inf_or_nan = vceqq_u32(vandq_u32(v0, exp_mask), exp_mask);
            if vmaxvq_u32(is_inf_or_nan) != 0 {
                all_finite = false;
            }
        }
        if !in_matrix[4].is_finite() || !in_matrix[5].is_finite() {
            all_finite = false;
        }
    }

    #[cfg(not(target_arch = "aarch64"))]
    {
        for &v in in_matrix {
            if !v.is_finite() {
                all_finite = false;
                break;
            }
        }
    }

    if all_finite {
        *out_matrix = *in_matrix;
    } else {
        *out_matrix = [1.0, 0.0, 0.0, 0.0, 1.0, 0.0];
    }
}

#[inline]
fn crc32c_u32(crc: u32, val: u32) -> u32 {
    #[cfg(all(target_arch = "aarch64", target_feature = "crc"))]
    {
        // SAFETY: Guarded by cfg(all(target_arch = "aarch64", target_feature = "crc")).
        unsafe { core::arch::aarch64::__crc32cw(crc, val) }
    }
    #[cfg(not(all(target_arch = "aarch64", target_feature = "crc")))]
    {
        let mut c = crc ^ val;
        let mut bit = 0;
        while bit < 32 {
            let mask = (c & 1).wrapping_neg();
            c = (c >> 1) ^ (0x82F6_3B78 & mask);
            bit += 1;
        }
        c
    }
}

#[inline]
pub fn remap_hash(from_codes: &[i32], to_codes: &[i32]) -> u32 {
    let n = from_codes.len().min(to_codes.len());
    let mut h = crc32c_u32(0xFFFF_FFFF, n as u32);
    let mut i = 0usize;
    while i < n {
        h = crc32c_u32(h, from_codes[i] as u32);
        h = crc32c_u32(h, to_codes[i] as u32);
        i += 1;
    }
    !h
}

#[inline]
pub fn apply_intercept_actions(
    wm_actions: i32,
    policy_flags: u32,
    pass_to_user_action: i32,
    pass_to_user_flag: u32,
) -> u32 {
    let mask = if (wm_actions & pass_to_user_action) != 0 {
        pass_to_user_flag
    } else {
        0
    };
    policy_flags | mask
}
