// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

use crate::ffi::{
    YasvaraBpfMapSpec, YasvaraWattsonAttrib, YasvaraWattsonKey, YASVARA_BPF_KEY_INFER,
    YASVARA_BPF_KEY_INT32, YASVARA_BPF_KEY_INT64, YASVARA_BPF_KEY_NO_KEY, YASVARA_BPF_KEY_STRING,
};

const MAX_BPF_ELEMENT_SIZE: u32 = 65_536;
const MAX_STACK_CPUS: usize = 64;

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

/// Reduces per-CPU Wattson `{ duration, energy }` records using AArch64 NEON 128-bit `u64x2`
/// accumulation and writes `(packed_key, total_energy, total_duration)` triples to `out_triples`.
#[inline]
pub fn wattson_reduce_batch(
    keys: &[YasvaraWattsonKey],
    values_flat: &[YasvaraWattsonAttrib],
    batch_count: usize,
    max_cpus: usize,
    out_triples: &mut [i64],
) -> usize {
    let n = batch_count
        .min(keys.len())
        .min(out_triples.len() / 3);
    if n == 0 || max_cpus == 0 || values_flat.len() < n * max_cpus {
        return 0;
    }

    let mut b = 0usize;
    while b < n {
        let row = &values_flat[b * max_cpus..(b + 1) * max_cpus];
        let (total_duration, total_energy) = sum_wattson_row(row);

        let start_time_ms = keys[b].start_time / 1_000_000;
        let packed_key =
            ((keys[b].tgid as i64) << 32) | ((start_time_ms & 0xFFFF_FFFF) as i64);

        let base = b * 3;
        out_triples[base] = packed_key;
        out_triples[base + 1] = total_energy as i64;
        out_triples[base + 2] = total_duration as i64;
        b += 1;
    }
    n * 3
}

#[inline]
fn sum_wattson_row(row: &[YasvaraWattsonAttrib]) -> (u64, u64) {
    #[cfg(target_arch = "aarch64")]
    {
        use core::arch::aarch64::{vaddq_u64, vdupq_n_u64, vgetq_lane_u64, vld1q_u64};
        let n = row.len();
        let mut i = 0usize;
        // SAFETY: YasvaraWattsonAttrib is #[repr(C)] { duration: u64, energy: u64 } (16 bytes).
        // Each vld1q_u64 loads 1 YasvaraWattsonAttrib (lane 0 = duration, lane 1 = energy).
        unsafe {
            let mut acc0 = vdupq_n_u64(0);
            let mut acc1 = vdupq_n_u64(0);
            let ptr = row.as_ptr() as *const u64;
            while i + 2 <= n {
                let v0 = vld1q_u64(ptr.add(i * 2));
                let v1 = vld1q_u64(ptr.add((i + 1) * 2));
                acc0 = vaddq_u64(acc0, v0);
                acc1 = vaddq_u64(acc1, v1);
                i += 2;
            }
            let mut sum = vaddq_u64(acc0, acc1);
            if i < n {
                sum = vaddq_u64(sum, vld1q_u64(ptr.add(i * 2)));
            }
            (vgetq_lane_u64::<0>(sum), vgetq_lane_u64::<1>(sum))
        }
    }

    #[cfg(not(target_arch = "aarch64"))]
    {
        let mut total_dur = 0u64;
        let mut total_energy = 0u64;
        for a in row {
            total_dur = total_dur.wrapping_add(a.duration);
            total_energy = total_energy.wrapping_add(a.energy);
        }
        (total_dur, total_energy)
    }
}

/// Zero-allocation CPU-to-policy deduplication, insertion sort, and contiguous index compression.
#[inline]
pub fn wattson_compress_topology(
    cpu_to_policy: &[i32],
    max_policies: usize,
    out_cpu_to_policy: &mut [u8],
) {
    let n = cpu_to_policy
        .len()
        .min(out_cpu_to_policy.len())
        .min(MAX_STACK_CPUS);
    if n == 0 || max_policies == 0 {
        return;
    }

    let mut unique = [0u32; MAX_STACK_CPUS];
    let mut unique_len = 0usize;

    let mut i = 0usize;
    while i < n {
        let p = cpu_to_policy[i] as u32;
        let mut found = false;
        let mut j = 0usize;
        while j < unique_len {
            if unique[j] == p {
                found = true;
                break;
            }
            j += 1;
        }
        if !found {
            unique[unique_len] = p;
            unique_len += 1;
        }
        i += 1;
    }

    // Insertion sort on <= 64 unique policy IDs
    let mut a = 1usize;
    while a < unique_len {
        let key = unique[a];
        let mut b = a;
        while b > 0 && unique[b - 1] > key {
            unique[b] = unique[b - 1];
            b -= 1;
        }
        unique[b] = key;
        a += 1;
    }

    let max_idx = (max_policies - 1) as u8;
    let mut c = 0usize;
    while c < n {
        let raw = cpu_to_policy[c] as u32;
        let mut idx = 0usize;
        while idx < unique_len {
            if unique[idx] == raw {
                break;
            }
            idx += 1;
        }
        let clamped = if idx >= max_policies {
            max_idx
        } else {
            idx as u8
        };
        out_cpu_to_policy[c] = clamped;
        c += 1;
    }
}

/// Replaces NaN lanes with `undefined_temp` using 4-lane AArch64 NEON `vceqq_f32` + `vbslq_f32`.
#[inline]
pub fn hwprops_finalize_temps(in_temps: &[f32], undefined_temp: f32, out_temps: &mut [f32]) {
    let n = in_temps.len().min(out_temps.len());
    let mut i = 0usize;

    #[cfg(target_arch = "aarch64")]
    {
        use core::arch::aarch64::{vbslq_f32, vceqq_f32, vdupq_n_f32, vld1q_f32, vst1q_f32};
        // SAFETY: AArch64 NEON is mandatory on SM8735; i + 4 <= n guarantees in-bounds access.
        unsafe {
            let v_undef = vdupq_n_f32(undefined_temp);
            while i + 4 <= n {
                let v = vld1q_f32(in_temps.as_ptr().add(i));
                // IEEE-754: v == v is all-1s for non-NaN and 0 for NaN
                let not_nan = vceqq_f32(v, v);
                let res = vbslq_f32(not_nan, v, v_undef);
                vst1q_f32(out_temps.as_mut_ptr().add(i), res);
                i += 4;
            }
        }
    }

    while i < n {
        let t = in_temps[i];
        out_temps[i] = if t.is_nan() { undefined_temp } else { t };
        i += 1;
    }
}

#[inline]
pub fn bpf_validate_and_infer_key(
    key_size: u32,
    value_size: u32,
    bucket_size: u32,
    requested_key_type: i32,
    max_entries: u32,
) -> YasvaraBpfMapSpec {
    let resolved = if requested_key_type == YASVARA_BPF_KEY_INFER {
        if max_entries == 1 {
            YASVARA_BPF_KEY_NO_KEY
        } else if key_size == 4 {
            YASVARA_BPF_KEY_INT32
        } else if key_size == 8 {
            YASVARA_BPF_KEY_INT64
        } else {
            YASVARA_BPF_KEY_STRING
        }
    } else {
        requested_key_type
    };

    if key_size == 0
        || key_size > MAX_BPF_ELEMENT_SIZE
        || value_size == 0
        || value_size > MAX_BPF_ELEMENT_SIZE
        || bucket_size == 0
        || !value_size.is_multiple_of(bucket_size)
    {
        return YasvaraBpfMapSpec {
            resolved_key_type: resolved,
            num_buckets: 0,
            valid: false,
        };
    }

    YasvaraBpfMapSpec {
        resolved_key_type: resolved,
        num_buckets: value_size / bucket_size,
        valid: true,
    }
}

#[inline]
pub fn bpf_strnlen(bytes: &[u8]) -> usize {
    let n = bytes.len();
    let mut i = 0usize;

    #[cfg(target_arch = "aarch64")]
    {
        use core::arch::aarch64::{vceqq_u8, vdupq_n_u8, vld1q_u8, vmaxvq_u8};
        // SAFETY: AArch64 NEON is mandatory on SM8735; i + 16 <= n guarantees in-bounds access.
        unsafe {
            let zero = vdupq_n_u8(0);
            while i + 16 <= n {
                let v = vld1q_u8(bytes.as_ptr().add(i));
                let eq = vceqq_u8(v, zero);
                if vmaxvq_u8(eq) != 0 {
                    for k in 0..16 {
                        if bytes[i + k] == 0 {
                            return i + k;
                        }
                    }
                }
                i += 16;
            }
        }
    }

    while i < n {
        if bytes[i] == 0 {
            return i;
        }
        i += 1;
    }
    n
}

#[inline]
pub fn power_stats_find_entity_idx(entity_ids: &[i32], target_id: i32) -> i32 {
    let n = entity_ids.len();
    let mut i = 0usize;

    #[cfg(target_arch = "aarch64")]
    {
        use core::arch::aarch64::{vceqq_s32, vdupq_n_s32, vld1q_s32, vmaxvq_u32};
        // SAFETY: AArch64 NEON is mandatory on SM8735; i + 4 <= n guarantees in-bounds access.
        unsafe {
            let needle = vdupq_n_s32(target_id);
            while i + 4 <= n {
                let v = vld1q_s32(entity_ids.as_ptr().add(i));
                let eq = vceqq_s32(v, needle);
                if vmaxvq_u32(eq) != 0 {
                    for k in 0..4 {
                        if entity_ids[i + k] == target_id {
                            return (i + k) as i32;
                        }
                    }
                }
                i += 4;
            }
        }
    }

    while i < n {
        if entity_ids[i] == target_id {
            return i as i32;
        }
        i += 1;
    }
    -1
}

#[inline]
pub fn power_stats_copy_u32_ids(src: &[i32], dst: &mut [u32]) -> u32 {
    let n = src.len().min(dst.len());
    let mut i = 0usize;
    let mut h = crc32c_u32(0xFFFF_FFFF, n as u32);

    #[cfg(target_arch = "aarch64")]
    {
        use core::arch::aarch64::{vld1q_u32, vst1q_u32};
        // SAFETY: AArch64 NEON is mandatory on SM8735; i + 4 <= n guarantees in-bounds access.
        unsafe {
            while i + 4 <= n {
                let v = vld1q_u32(src.as_ptr().add(i) as *const u32);
                vst1q_u32(dst.as_mut_ptr().add(i), v);
                h = crc32c_u32(h, src[i] as u32);
                h = crc32c_u32(h, src[i + 1] as u32);
                h = crc32c_u32(h, src[i + 2] as u32);
                h = crc32c_u32(h, src[i + 3] as u32);
                i += 4;
            }
        }
    }

    while i < n {
        let v = src[i] as u32;
        dst[i] = v;
        h = crc32c_u32(h, v);
        i += 1;
    }
    !h
}
