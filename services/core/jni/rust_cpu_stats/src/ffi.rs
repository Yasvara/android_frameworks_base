// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

//! Pure C ABI boundary for `libyasvara_cpu_stats`. Zero business logic.

use core::mem::{align_of, size_of};
use core::slice;

use crate::neon;
use crate::store::{
    self, YasvaraCpuStatsConfig, YasvaraCpuStatsHeader, YasvaraUidBucket, STATUS_INVALID_ARG,
    STATUS_NULL, STATUS_OK, STATUS_OUT_OF_BOUNDS,
};

/// # Safety
/// `out` must be a valid writable pointer to at least 6 `usize` elements.
#[no_mangle]
pub unsafe extern "C" fn yasvara_cpu_stats_abi_sizes(out: *mut usize) {
    if out.is_null() {
        return;
    }
    // SAFETY: per this function's contract.
    let s = unsafe { slice::from_raw_parts_mut(out, 6) };
    s[0] = size_of::<YasvaraCpuStatsConfig>();
    s[1] = align_of::<YasvaraCpuStatsConfig>();
    s[2] = size_of::<YasvaraUidBucket>();
    s[3] = align_of::<YasvaraUidBucket>();
    s[4] = size_of::<YasvaraCpuStatsHeader>();
    s[5] = align_of::<YasvaraCpuStatsHeader>();
}

/// # Safety
/// `cfg` must point to a valid `YasvaraCpuStatsConfig`.
#[no_mangle]
pub unsafe extern "C" fn yasvara_cpu_stats_arena_bytes(cfg: *const YasvaraCpuStatsConfig) -> usize {
    if cfg.is_null() {
        return 0;
    }
    // SAFETY: per this function's contract.
    let cfg_ref = unsafe { &*cfg };
    store::arena_bytes(cfg_ref)
}

/// # Safety
/// `arena` must be valid for `arena_len` writable bytes (64-byte aligned);
/// `cfg` must point to a valid `YasvaraCpuStatsConfig`.
#[no_mangle]
pub unsafe extern "C" fn yasvara_cpu_stats_init(
    arena: *mut u8,
    arena_len: usize,
    cfg: *const YasvaraCpuStatsConfig,
) -> i32 {
    if arena.is_null() || cfg.is_null() || arena_len == 0 {
        return STATUS_NULL;
    }
    // SAFETY: per this function's contract.
    let buf = unsafe { slice::from_raw_parts_mut(arena, arena_len) };
    // SAFETY: per this function's contract.
    let cfg_ref = unsafe { &*cfg };
    store::init_arena(buf, cfg_ref)
}

/// # Safety
/// `src_ns` and `dst_ms` must be valid for `len` `u64` elements.
#[no_mangle]
pub unsafe extern "C" fn yasvara_cpu_stats_ns_to_ms(
    src_ns: *const u64,
    dst_ms: *mut u64,
    len: usize,
) {
    if len == 0 || src_ns.is_null() || dst_ms.is_null() {
        return;
    }
    // SAFETY: per this function's contract.
    let src = unsafe { slice::from_raw_parts(src_ns, len) };
    // SAFETY: per this function's contract.
    let dst = unsafe { slice::from_raw_parts_mut(dst_ms, len) };
    neon::ns_to_ms_slice(src, dst);
}

/// # Safety
/// `cur`, `prev_inout`, and `delta_out` must be valid for `len` `u64` elements.
/// `out_total` may be null.
#[no_mangle]
pub unsafe extern "C" fn yasvara_cpu_stats_monotonic_delta(
    cur: *const u64,
    prev_inout: *mut u64,
    delta_out: *mut u64,
    len: usize,
    out_total: *mut u64,
) -> bool {
    if len == 0 || cur.is_null() || prev_inout.is_null() || delta_out.is_null() {
        if !out_total.is_null() {
            // SAFETY: checked non-null.
            unsafe { *out_total = 0 };
        }
        return false;
    }
    // SAFETY: per this function's contract.
    let c = unsafe { slice::from_raw_parts(cur, len) };
    // SAFETY: per this function's contract.
    let p = unsafe { slice::from_raw_parts_mut(prev_inout, len) };
    // SAFETY: per this function's contract.
    let d = unsafe { slice::from_raw_parts_mut(delta_out, len) };
    let (total, any_nz) = neon::monotonic_delta_update_u64(c, p, d);
    if !out_total.is_null() {
        // SAFETY: checked non-null.
        unsafe { *out_total = total };
    }
    any_nz
}

/// # Safety
/// `src_ns` must be valid for `chunk_len` `u64`s, `bracket_map` for `map_len` `i32`s,
/// `out_brackets_ms` for `bracket_count` `u64`s.
#[no_mangle]
pub unsafe extern "C" fn yasvara_cpu_stats_combine_ns_chunk(
    src_ns: *const u64,
    chunk_len: usize,
    bracket_map: *const i32,
    map_len: usize,
    step_offset: usize,
    out_brackets_ms: *mut u64,
    bracket_count: usize,
) -> i32 {
    if chunk_len == 0 {
        return STATUS_OK;
    }
    if src_ns.is_null() || bracket_map.is_null() || out_brackets_ms.is_null() {
        return STATUS_NULL;
    }
    let Some(end_step) = step_offset.checked_add(chunk_len) else {
        return STATUS_OUT_OF_BOUNDS;
    };
    if end_step > map_len {
        return STATUS_OUT_OF_BOUNDS;
    }
    // SAFETY: per this function's contract.
    let src = unsafe { slice::from_raw_parts(src_ns, chunk_len) };
    // SAFETY: per this function's contract.
    let map = unsafe { slice::from_raw_parts(bracket_map, map_len) };
    // SAFETY: per this function's contract.
    let out = unsafe { slice::from_raw_parts_mut(out_brackets_ms, bracket_count) };

    for i in 0..chunk_len {
        let b_raw = map[step_offset + i];
        if b_raw < 0 || (b_raw as usize) >= bracket_count {
            return STATUS_OUT_OF_BOUNDS;
        }
        out[b_raw as usize] = out[b_raw as usize].wrapping_add(neon::div_1_000_000_u64(src[i]));
    }
    STATUS_OK
}

/// # Safety
/// `arena` must be valid for `arena_len` writable bytes; `cur_ms` for `state_count` `u64`s;
/// `delta_out` for `state_count` `i64`s; `out_any_nonzero` must be non-null.
#[no_mangle]
pub unsafe extern "C" fn yasvara_cpu_stats_diff_uid(
    arena: *mut u8,
    arena_len: usize,
    uid: u32,
    cur_ms: *const u64,
    state_count: usize,
    delta_out: *mut i64,
    out_any_nonzero: *mut bool,
) -> i32 {
    if arena.is_null()
        || cur_ms.is_null()
        || delta_out.is_null()
        || out_any_nonzero.is_null()
        || arena_len == 0
        || state_count == 0
    {
        return STATUS_NULL;
    }
    // SAFETY: per this function's contract.
    let buf = unsafe { slice::from_raw_parts_mut(arena, arena_len) };
    // SAFETY: per this function's contract.
    let cur = unsafe { slice::from_raw_parts(cur_ms, state_count) };
    // SAFETY: per this function's contract.
    let out = unsafe { slice::from_raw_parts_mut(delta_out, state_count) };
    match store::diff_uid(buf, uid, cur, out) {
        Ok(any_nz) => {
            // SAFETY: checked non-null.
            unsafe { *out_any_nonzero = any_nz };
            STATUS_OK
        }
        Err(rc) => {
            // SAFETY: checked non-null.
            unsafe { *out_any_nonzero = false };
            rc
        }
    }
}

/// # Safety
/// `arena` must be valid for `arena_len` writable bytes.
#[no_mangle]
pub unsafe extern "C" fn yasvara_cpu_stats_remove_uid(
    arena: *mut u8,
    arena_len: usize,
    uid: u32,
) -> i32 {
    if arena.is_null() || arena_len == 0 {
        return STATUS_NULL;
    }
    // SAFETY: per this function's contract.
    let buf = unsafe { slice::from_raw_parts_mut(arena, arena_len) };
    store::remove_uid(buf, uid)
}

/// # Safety
/// `arena` must be valid for `arena_len` writable bytes.
#[no_mangle]
pub unsafe extern "C" fn yasvara_cpu_stats_remove_uids_in_range(
    arena: *mut u8,
    arena_len: usize,
    start_uid: u32,
    end_uid: u32,
) -> i32 {
    if arena.is_null() || arena_len == 0 {
        return STATUS_NULL;
    }
    // SAFETY: per this function's contract.
    let buf = unsafe { slice::from_raw_parts_mut(arena, arena_len) };
    store::remove_uids_in_range(buf, start_uid, end_uid)
}

/// # Safety
/// `arena` must be valid for `arena_len` writable bytes.
#[no_mangle]
pub unsafe extern "C" fn yasvara_cpu_stats_clear(arena: *mut u8, arena_len: usize) -> i32 {
    if arena.is_null() || arena_len == 0 {
        return STATUS_NULL;
    }
    // SAFETY: per this function's contract.
    let buf = unsafe { slice::from_raw_parts_mut(arena, arena_len) };
    store::clear_arena(buf)
}

/// # Safety
/// `arena` must be valid for `arena_len` readable bytes.
#[no_mangle]
pub unsafe extern "C" fn yasvara_cpu_stats_stats(
    arena: *const u8,
    arena_len: usize,
    out_live: *mut u32,
    out_tombstones: *mut u32,
) -> i32 {
    if arena.is_null() || arena_len == 0 {
        return STATUS_NULL;
    }
    // SAFETY: per this function's contract.
    let buf = unsafe { slice::from_raw_parts(arena, arena_len) };
    match store::arena_stats(buf) {
        Ok((live, tombs)) => {
            if !out_live.is_null() {
                // SAFETY: checked non-null.
                unsafe { *out_live = live };
            }
            if !out_tombstones.is_null() {
                // SAFETY: checked non-null.
                unsafe { *out_tombstones = tombs };
            }
            STATUS_OK
        }
        Err(rc) => rc,
    }
}

/// # Safety
/// `buf` must be valid for `buf_len` readable bytes; `out_freqs_khz` and `out_times_ms`
/// must each be valid for `max_entries` writable `u64`s.
#[no_mangle]
pub unsafe extern "C" fn yasvara_cpu_stats_parse_time_in_state(
    buf: *const u8,
    buf_len: usize,
    out_freqs_khz: *mut u64,
    out_times_ms: *mut u64,
    max_entries: usize,
) -> usize {
    if buf.is_null() || out_freqs_khz.is_null() || out_times_ms.is_null() || buf_len == 0 || max_entries == 0 {
        return 0;
    }
    // SAFETY: per this function's contract.
    let input = unsafe { slice::from_raw_parts(buf, buf_len) };
    // SAFETY: per this function's contract.
    let freqs = unsafe { slice::from_raw_parts_mut(out_freqs_khz, max_entries) };
    // SAFETY: per this function's contract.
    let times = unsafe { slice::from_raw_parts_mut(out_times_ms, max_entries) };
    neon::parse_proc_time_in_state(input, freqs, times)
}

#[allow(dead_code)]
const _ASSERT_STATUS_DISTINCT: bool = STATUS_INVALID_ARG != STATUS_OK;
