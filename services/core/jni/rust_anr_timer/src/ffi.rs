// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

//! C ABI exports for `libyasvara_anr_timer`.

use core::mem::{align_of, size_of};
use core::slice;

use crate::heap::{
    heap_bytes, heap_init, heap_insert, heap_len, heap_peek_min, heap_pop_expired, heap_remove,
    heap_remove_by_service, parse_schedstat_pair, YasvaraAnrEntry, YasvaraAnrHeapConfig,
    STATUS_ERR_INVALID,
};

/// # Safety
/// `out` must point to 4 writable `usize` elements.
#[no_mangle]
pub unsafe extern "C" fn yasvara_anr_timer_abi_sizes(out: *mut usize) {
    if out.is_null() {
        return;
    }
    // SAFETY: Caller guarantees 4 writable `usize` elements.
    let s = unsafe { slice::from_raw_parts_mut(out, 4) };
    s[0] = size_of::<YasvaraAnrHeapConfig>();
    s[1] = align_of::<YasvaraAnrHeapConfig>();
    s[2] = size_of::<YasvaraAnrEntry>();
    s[3] = align_of::<YasvaraAnrEntry>();
}

/// # Safety
/// `cfg` must be a valid pointer.
#[no_mangle]
pub unsafe extern "C" fn yasvara_anr_heap_bytes(cfg: *const YasvaraAnrHeapConfig) -> usize {
    if cfg.is_null() {
        return 0;
    }
    // SAFETY: Non-null pointer validated above.
    heap_bytes(unsafe { &*cfg })
}

/// # Safety
/// `arena` valid for `arena_len` bytes; `cfg` valid.
#[no_mangle]
pub unsafe extern "C" fn yasvara_anr_heap_init(
    arena: *mut u8,
    arena_len: usize,
    cfg: *const YasvaraAnrHeapConfig,
) -> i32 {
    if arena.is_null() || cfg.is_null() {
        return STATUS_ERR_INVALID;
    }
    // SAFETY: Caller guarantees valid arena slice and config pointer.
    let (buf, cfg_ref) = unsafe { (slice::from_raw_parts_mut(arena, arena_len), &*cfg) };
    heap_init(buf, cfg_ref)
}

/// # Safety
/// `arena` valid for `arena_len` writable bytes.
#[no_mangle]
pub unsafe extern "C" fn yasvara_anr_heap_insert(
    arena: *mut u8,
    arena_len: usize,
    scheduled_ns: i64,
    timer_id: u32,
    service_ptr: u64,
) -> i32 {
    if arena.is_null() {
        return STATUS_ERR_INVALID;
    }
    // SAFETY: Caller guarantees valid arena slice.
    let buf = unsafe { slice::from_raw_parts_mut(arena, arena_len) };
    heap_insert(buf, scheduled_ns, timer_id, service_ptr)
}

/// # Safety
/// `arena` valid for `arena_len` writable bytes.
#[no_mangle]
pub unsafe extern "C" fn yasvara_anr_heap_remove(
    arena: *mut u8,
    arena_len: usize,
    timer_id: u32,
) -> bool {
    if arena.is_null() {
        return false;
    }
    // SAFETY: Caller guarantees valid arena slice.
    let buf = unsafe { slice::from_raw_parts_mut(arena, arena_len) };
    heap_remove(buf, timer_id)
}

/// # Safety
/// `arena` valid for `arena_len` writable bytes.
#[no_mangle]
pub unsafe extern "C" fn yasvara_anr_heap_remove_by_service(
    arena: *mut u8,
    arena_len: usize,
    service_ptr: u64,
) -> u32 {
    if arena.is_null() {
        return 0;
    }
    // SAFETY: Caller guarantees valid arena slice.
    let buf = unsafe { slice::from_raw_parts_mut(arena, arena_len) };
    heap_remove_by_service(buf, service_ptr)
}

/// # Safety
/// `arena` valid for `arena_len` readable bytes.
#[no_mangle]
pub unsafe extern "C" fn yasvara_anr_heap_len(arena: *const u8, arena_len: usize) -> u32 {
    if arena.is_null() {
        return 0;
    }
    // SAFETY: Caller guarantees valid arena slice.
    heap_len(unsafe { slice::from_raw_parts(arena, arena_len) })
}

/// # Safety
/// `arena` valid for `arena_len` readable bytes; `out_entry` valid writable pointer.
#[no_mangle]
pub unsafe extern "C" fn yasvara_anr_heap_peek_min(
    arena: *const u8,
    arena_len: usize,
    out_entry: *mut YasvaraAnrEntry,
) -> bool {
    if arena.is_null() || out_entry.is_null() {
        return false;
    }
    // SAFETY: Caller guarantees valid arena slice and writable `out_entry`.
    let buf = unsafe { slice::from_raw_parts(arena, arena_len) };
    if let Some(e) = heap_peek_min(buf) {
        // SAFETY: Non-null `out_entry` validated above.
        unsafe { *out_entry = e };
        true
    } else {
        false
    }
}

/// # Safety
/// `arena` valid for `arena_len` bytes; `out_entries` valid for `out_cap` entries.
#[no_mangle]
pub unsafe extern "C" fn yasvara_anr_heap_pop_expired(
    arena: *mut u8,
    arena_len: usize,
    now_ns: i64,
    out_entries: *mut YasvaraAnrEntry,
    out_cap: u32,
) -> u32 {
    if arena.is_null() || out_entries.is_null() || out_cap == 0 {
        return 0;
    }
    // SAFETY: Caller guarantees valid arena and output slice.
    let (buf, out) = unsafe {
        (
            slice::from_raw_parts_mut(arena, arena_len),
            slice::from_raw_parts_mut(out_entries, out_cap as usize),
        )
    };
    heap_pop_expired(buf, now_ns, out)
}

/// # Safety
/// `buf` valid for `len` bytes; `out_cpu_time_ns` and `out_cpu_delay_ns` writable.
#[no_mangle]
pub unsafe extern "C" fn yasvara_anr_parse_schedstat_pair(
    buf: *const u8,
    len: usize,
    out_cpu_time_ns: *mut i64,
    out_cpu_delay_ns: *mut i64,
) -> bool {
    if buf.is_null() || out_cpu_time_ns.is_null() || out_cpu_delay_ns.is_null() || len == 0 {
        return false;
    }
    // SAFETY: Caller guarantees valid readable slice.
    let s = unsafe { slice::from_raw_parts(buf, len) };
    if let Some((t1, t2)) = parse_schedstat_pair(s) {
        // SAFETY: Non-null output pointers validated above.
        unsafe {
            *out_cpu_time_ns = t1;
            *out_cpu_delay_ns = t2;
        }
        true
    } else {
        false
    }
}
