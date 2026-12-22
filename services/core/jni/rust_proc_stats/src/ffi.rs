// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

//! C ABI exports for `libyasvara_proc_stats`.

use core::mem::{align_of, size_of};

use crate::neon::{
    parse_pid_stat, parse_proc_stat_totals, parse_schedstat_wait_ns, YasvaraPidStat,
    YasvaraProcDelta, YasvaraProcStatTotals,
};
use crate::store::{
    arena_bytes, diff_pid, init_arena, remove_pid, YasvaraProcArenaConfig, STATUS_INVALID_ARG,
};

/// # Safety
/// `out` must be valid for writing 8 `usize` values.
#[no_mangle]
pub unsafe extern "C" fn yasvara_proc_stats_abi_sizes(out: *mut usize) {
    if out.is_null() {
        return;
    }
    // SAFETY: Caller guarantees `out` points to at least 8 writable `usize` elements.
    let s = unsafe { core::slice::from_raw_parts_mut(out, 8) };
    s[0] = size_of::<YasvaraPidStat>();
    s[1] = align_of::<YasvaraPidStat>();
    s[2] = size_of::<YasvaraProcStatTotals>();
    s[3] = align_of::<YasvaraProcStatTotals>();
    s[4] = size_of::<YasvaraProcArenaConfig>();
    s[5] = align_of::<YasvaraProcArenaConfig>();
    s[6] = size_of::<YasvaraProcDelta>();
    s[7] = align_of::<YasvaraProcDelta>();
}

/// # Safety
/// `buf` must be valid for `len` bytes; `out_stat` must be a valid writable pointer.
#[no_mangle]
pub unsafe extern "C" fn yasvara_proc_stats_parse_pid_stat(
    buf: *const u8,
    len: usize,
    out_stat: *mut YasvaraPidStat,
) -> bool {
    if buf.is_null() || out_stat.is_null() || len == 0 {
        return false;
    }
    // SAFETY: Caller guarantees `buf[..len]` is readable and `out_stat` is writable.
    let slice = unsafe { core::slice::from_raw_parts(buf, len) };
    if let Some(st) = parse_pid_stat(slice) {
        // SAFETY: Non-null writable pointer guaranteed by caller.
        unsafe { *out_stat = st };
        true
    } else {
        false
    }
}

/// # Safety
/// `buf` must be valid for `len` bytes; `out_wait_ns` must be a valid writable pointer.
#[no_mangle]
pub unsafe extern "C" fn yasvara_proc_stats_parse_schedstat(
    buf: *const u8,
    len: usize,
    out_wait_ns: *mut u64,
) -> bool {
    if buf.is_null() || out_wait_ns.is_null() || len == 0 {
        return false;
    }
    // SAFETY: Caller guarantees `buf[..len]` is readable and `out_wait_ns` is writable.
    let slice = unsafe { core::slice::from_raw_parts(buf, len) };
    if let Some(wait_ns) = parse_schedstat_wait_ns(slice) {
        // SAFETY: Non-null writable pointer guaranteed by caller.
        unsafe { *out_wait_ns = wait_ns };
        true
    } else {
        false
    }
}

/// # Safety
/// `buf` must be valid for `len` bytes; `out_totals` must be a valid writable pointer.
#[no_mangle]
pub unsafe extern "C" fn yasvara_proc_stats_parse_proc_stat(
    buf: *const u8,
    len: usize,
    out_totals: *mut YasvaraProcStatTotals,
) -> bool {
    if buf.is_null() || out_totals.is_null() || len == 0 {
        return false;
    }
    // SAFETY: Caller guarantees `buf[..len]` is readable and `out_totals` is writable.
    let slice = unsafe { core::slice::from_raw_parts(buf, len) };
    if let Some(t) = parse_proc_stat_totals(slice) {
        // SAFETY: Non-null writable pointer guaranteed by caller.
        unsafe { *out_totals = t };
        true
    } else {
        false
    }
}

/// # Safety
/// `cfg` must be a valid readable pointer.
#[no_mangle]
pub unsafe extern "C" fn yasvara_proc_stats_arena_bytes(
    cfg: *const YasvaraProcArenaConfig,
) -> usize {
    if cfg.is_null() {
        return 0;
    }
    // SAFETY: Caller guarantees `cfg` is valid.
    arena_bytes(unsafe { &*cfg })
}

/// # Safety
/// `arena` must be 64-byte aligned and valid for `arena_len` writable bytes; `cfg` valid.
#[no_mangle]
pub unsafe extern "C" fn yasvara_proc_stats_arena_init(
    arena: *mut u8,
    arena_len: usize,
    cfg: *const YasvaraProcArenaConfig,
) -> i32 {
    if arena.is_null() || cfg.is_null() {
        return STATUS_INVALID_ARG;
    }
    // SAFETY: Caller guarantees `arena[..arena_len]` is writable and `cfg` is readable.
    let (slice, cfg_ref) = unsafe { (core::slice::from_raw_parts_mut(arena, arena_len), &*cfg) };
    init_arena(slice, cfg_ref)
}

/// # Safety
/// `arena` valid for `arena_len` writable bytes; `cur`, `out_delta`, `out_nonzero` valid.
#[no_mangle]
pub unsafe extern "C" fn yasvara_proc_stats_diff_pid(
    arena: *mut u8,
    arena_len: usize,
    pid: u32,
    cur: *const YasvaraPidStat,
    out_delta: *mut YasvaraProcDelta,
    out_nonzero: *mut bool,
) -> i32 {
    if arena.is_null() || cur.is_null() || out_delta.is_null() || out_nonzero.is_null() {
        return STATUS_INVALID_ARG;
    }
    // SAFETY: Caller guarantees non-overlapping valid pointers.
    let (slice, cur_ref, delta_ref, nz_ref) = unsafe {
        (
            core::slice::from_raw_parts_mut(arena, arena_len),
            &*cur,
            &mut *out_delta,
            &mut *out_nonzero,
        )
    };
    diff_pid(slice, pid, cur_ref, delta_ref, nz_ref)
}

/// # Safety
/// `arena` valid for `arena_len` writable bytes.
#[no_mangle]
pub unsafe extern "C" fn yasvara_proc_stats_remove_pid(
    arena: *mut u8,
    arena_len: usize,
    pid: u32,
) -> i32 {
    if arena.is_null() {
        return STATUS_INVALID_ARG;
    }
    // SAFETY: Caller guarantees `arena[..arena_len]` is writable.
    let slice = unsafe { core::slice::from_raw_parts_mut(arena, arena_len) };
    remove_pid(slice, pid)
}
