// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

//! C ABI exports for `libyasvara_broadcast_queue`.

use core::mem::{align_of, size_of};
use core::slice;

use crate::heap::{
    heap_bytes, heap_find_min_urgent, heap_init, heap_len, heap_peek_min, heap_remove,
    heap_upsert, uid_table_get, uid_table_put, uid_table_remove, YasvaraBroadcastHeapConfig,
    STATUS_ERR_INVALID,
};

/// # Safety
/// `out` must point to a writable array of at least 2 `usize` elements.
#[no_mangle]
pub unsafe extern "C" fn yasvara_broadcast_queue_abi_sizes(out: *mut usize) {
    if out.is_null() {
        return;
    }
    // SAFETY: Caller guarantees 2 writable `usize` slots.
    let s = unsafe { slice::from_raw_parts_mut(out, 2) };
    s[0] = size_of::<YasvaraBroadcastHeapConfig>();
    s[1] = align_of::<YasvaraBroadcastHeapConfig>();
}

/// # Safety
/// `cfg` must be a valid pointer to `YasvaraBroadcastHeapConfig`.
#[no_mangle]
pub unsafe extern "C" fn yasvara_broadcast_heap_bytes(
    cfg: *const YasvaraBroadcastHeapConfig,
) -> usize {
    if cfg.is_null() {
        return 0;
    }
    // SAFETY: Non-null pointer checked above.
    heap_bytes(unsafe { &*cfg })
}

/// # Safety
/// `arena` must be valid for `arena_len` writable bytes; `cfg` must be non-null.
#[no_mangle]
pub unsafe extern "C" fn yasvara_broadcast_heap_init(
    arena: *mut u8,
    arena_len: usize,
    cfg: *const YasvaraBroadcastHeapConfig,
) -> i32 {
    if arena.is_null() || cfg.is_null() {
        return STATUS_ERR_INVALID;
    }
    // SAFETY: Caller guarantees valid arena slice and config pointer.
    heap_init(unsafe { slice::from_raw_parts_mut(arena, arena_len) }, unsafe { &*cfg })
}

/// # Safety
/// `arena` must be valid for `arena_len` writable bytes.
#[no_mangle]
pub unsafe extern "C" fn yasvara_broadcast_heap_upsert(
    arena: *mut u8,
    arena_len: usize,
    queue_id: u32,
    runnable_at: i64,
    flags: u8,
) -> i32 {
    if arena.is_null() {
        return STATUS_ERR_INVALID;
    }
    // SAFETY: Caller guarantees valid arena slice.
    heap_upsert(
        unsafe { slice::from_raw_parts_mut(arena, arena_len) },
        queue_id,
        runnable_at,
        flags,
    )
}

/// # Safety
/// `arena` must be valid for `arena_len` writable bytes.
#[no_mangle]
pub unsafe extern "C" fn yasvara_broadcast_heap_remove(
    arena: *mut u8,
    arena_len: usize,
    queue_id: u32,
) -> i32 {
    if arena.is_null() {
        return STATUS_ERR_INVALID;
    }
    // SAFETY: Caller guarantees valid arena slice.
    heap_remove(unsafe { slice::from_raw_parts_mut(arena, arena_len) }, queue_id)
}

/// # Safety
/// `arena` must be valid for `arena_len` readable bytes.
#[no_mangle]
pub unsafe extern "C" fn yasvara_broadcast_heap_len(arena: *const u8, arena_len: usize) -> u32 {
    if arena.is_null() {
        return 0;
    }
    // SAFETY: Caller guarantees valid arena slice.
    heap_len(unsafe { slice::from_raw_parts(arena, arena_len) })
}

/// # Safety
/// `arena` must be valid for `arena_len` readable bytes. Optional out pointers may be null.
#[no_mangle]
pub unsafe extern "C" fn yasvara_broadcast_heap_peek_min(
    arena: *const u8,
    arena_len: usize,
    out_runnable_at: *mut i64,
    out_flags: *mut u8,
) -> i32 {
    if arena.is_null() {
        return -1;
    }
    // SAFETY: Caller guarantees valid arena slice and optional out pointers.
    let res = heap_peek_min(unsafe { slice::from_raw_parts(arena, arena_len) });
    if let Some((id, key, flg)) = res {
        if !out_runnable_at.is_null() {
            // SAFETY: Non-null out pointer checked above.
            unsafe { *out_runnable_at = key };
        }
        if !out_flags.is_null() {
            // SAFETY: Non-null out pointer checked above.
            unsafe { *out_flags = flg };
        }
        id as i32
    } else {
        -1
    }
}

/// # Safety
/// `arena` must be valid for `arena_len` readable bytes. `out_runnable_at` may be null.
#[no_mangle]
pub unsafe extern "C" fn yasvara_broadcast_heap_find_min_urgent(
    arena: *const u8,
    arena_len: usize,
    out_runnable_at: *mut i64,
) -> i32 {
    if arena.is_null() {
        return -1;
    }
    // SAFETY: Caller guarantees valid arena slice and optional out pointer.
    let res = heap_find_min_urgent(unsafe { slice::from_raw_parts(arena, arena_len) });
    if let Some((id, key)) = res {
        if !out_runnable_at.is_null() {
            // SAFETY: Non-null out pointer checked above.
            unsafe { *out_runnable_at = key };
        }
        id as i32
    } else {
        -1
    }
}

/// # Safety
/// `arena` must be valid for `arena_len` writable bytes.
#[no_mangle]
pub unsafe extern "C" fn yasvara_broadcast_uid_table_put(
    arena: *mut u8,
    arena_len: usize,
    uid: u32,
    name_hash: u32,
    queue_id: u32,
) -> i32 {
    if arena.is_null() {
        return STATUS_ERR_INVALID;
    }
    // SAFETY: Caller guarantees valid arena slice.
    uid_table_put(
        unsafe { slice::from_raw_parts_mut(arena, arena_len) },
        uid,
        name_hash,
        queue_id,
    )
}

/// # Safety
/// `arena` must be valid for `arena_len` readable bytes.
#[no_mangle]
pub unsafe extern "C" fn yasvara_broadcast_uid_table_get(
    arena: *const u8,
    arena_len: usize,
    uid: u32,
    name_hash: u32,
) -> i32 {
    if arena.is_null() {
        return -1;
    }
    // SAFETY: Caller guarantees valid arena slice.
    uid_table_get(unsafe { slice::from_raw_parts(arena, arena_len) }, uid, name_hash)
        .map_or(-1, |id| id as i32)
}

/// # Safety
/// `arena` must be valid for `arena_len` writable bytes.
#[no_mangle]
pub unsafe extern "C" fn yasvara_broadcast_uid_table_remove(
    arena: *mut u8,
    arena_len: usize,
    uid: u32,
    name_hash: u32,
) -> i32 {
    if arena.is_null() {
        return STATUS_ERR_INVALID;
    }
    // SAFETY: Caller guarantees valid arena slice.
    uid_table_remove(
        unsafe { slice::from_raw_parts_mut(arena, arena_len) },
        uid,
        name_hash,
    )
}
