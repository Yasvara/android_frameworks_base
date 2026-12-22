// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

use core::slice;

use crate::neon;

pub const YASVARA_BPF_KEY_INFER: i32 = -1;
pub const YASVARA_BPF_KEY_INT32: i32 = 0;
pub const YASVARA_BPF_KEY_INT64: i32 = 1;
pub const YASVARA_BPF_KEY_STRING: i32 = 2;
pub const YASVARA_BPF_KEY_NO_KEY: i32 = 3;

#[repr(C)]
#[derive(Copy, Clone)]
pub struct YasvaraWattsonKey {
    pub tgid: u32,
    pub start_time: u64,
}

#[repr(C)]
#[derive(Copy, Clone)]
pub struct YasvaraWattsonAttrib {
    pub duration: u64,
    pub energy: u64,
}

#[repr(C)]
#[derive(Copy, Clone)]
pub struct YasvaraBpfMapSpec {
    pub resolved_key_type: i32,
    pub num_buckets: u32,
    pub valid: bool,
}

#[no_mangle]
pub unsafe extern "C" fn yasvara_wattson_reduce_batch(
    keys: *const YasvaraWattsonKey,
    values_flat: *const YasvaraWattsonAttrib,
    batch_count: usize,
    max_cpus: usize,
    out_triples: *mut i64,
) -> usize {
    if batch_count == 0
        || max_cpus == 0
        || keys.is_null()
        || values_flat.is_null()
        || out_triples.is_null()
    {
        return 0;
    }
    // SAFETY: Caller guarantees valid slices of batch_count, batch_count * max_cpus, and batch_count * 3.
    unsafe {
        let k = slice::from_raw_parts(keys, batch_count);
        let v = slice::from_raw_parts(values_flat, batch_count * max_cpus);
        let out = slice::from_raw_parts_mut(out_triples, batch_count * 3);
        neon::wattson_reduce_batch(k, v, batch_count, max_cpus, out)
    }
}

#[no_mangle]
pub unsafe extern "C" fn yasvara_wattson_compress_topology(
    cpu_to_policy: *const i32,
    num_cpus: usize,
    max_policies: usize,
    out_cpu_to_policy: *mut u8,
) {
    if num_cpus == 0 || max_policies == 0 || cpu_to_policy.is_null() || out_cpu_to_policy.is_null()
    {
        return;
    }
    // SAFETY: Caller guarantees both slices have at least `num_cpus` elements.
    unsafe {
        let inp = slice::from_raw_parts(cpu_to_policy, num_cpus);
        let out = slice::from_raw_parts_mut(out_cpu_to_policy, num_cpus);
        neon::wattson_compress_topology(inp, max_policies, out);
    }
}

#[no_mangle]
pub unsafe extern "C" fn yasvara_hwprops_finalize_temps(
    in_temps: *const f32,
    len: usize,
    undefined_temp: f32,
    out_temps: *mut f32,
) {
    if len == 0 || in_temps.is_null() || out_temps.is_null() {
        return;
    }
    // SAFETY: Caller guarantees both buffers have at least `len` floats.
    unsafe {
        let inp = slice::from_raw_parts(in_temps, len);
        let out = slice::from_raw_parts_mut(out_temps, len);
        neon::hwprops_finalize_temps(inp, undefined_temp, out);
    }
}

#[no_mangle]
pub extern "C" fn yasvara_bpf_validate_and_infer_key(
    key_size: u32,
    value_size: u32,
    bucket_size: u32,
    requested_key_type: i32,
    max_entries: u32,
) -> YasvaraBpfMapSpec {
    neon::bpf_validate_and_infer_key(
        key_size,
        value_size,
        bucket_size,
        requested_key_type,
        max_entries,
    )
}

#[no_mangle]
pub unsafe extern "C" fn yasvara_bpf_strnlen(ptr: *const u8, max_len: usize) -> usize {
    if ptr.is_null() || max_len == 0 {
        return 0;
    }
    // SAFETY: Caller guarantees `ptr` is valid for `max_len` bytes.
    unsafe { neon::bpf_strnlen(slice::from_raw_parts(ptr, max_len)) }
}

#[no_mangle]
pub unsafe extern "C" fn yasvara_power_stats_find_entity_idx(
    entity_ids: *const i32,
    len: usize,
    target_id: i32,
) -> i32 {
    if entity_ids.is_null() || len == 0 {
        return -1;
    }
    // SAFETY: Caller guarantees `entity_ids` has `len` elements.
    unsafe { neon::power_stats_find_entity_idx(slice::from_raw_parts(entity_ids, len), target_id) }
}

#[no_mangle]
pub unsafe extern "C" fn yasvara_power_stats_copy_u32_ids(
    src: *const i32,
    len: usize,
    dst: *mut u32,
) -> u32 {
    if len == 0 || src.is_null() || dst.is_null() {
        return 0;
    }
    // SAFETY: Caller guarantees `src` and `dst` have at least `len` elements.
    unsafe {
        let s = slice::from_raw_parts(src, len);
        let d = slice::from_raw_parts_mut(dst, len);
        neon::power_stats_copy_u32_ids(s, d)
    }
}
