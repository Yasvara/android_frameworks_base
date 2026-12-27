// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

//! C ABI FFI layer for `libyasvara_content_observer`.

use core::slice;

use crate::trie::ContentObserverTrie;

#[inline]
unsafe fn engine_mut<'a>(handle: u64) -> Option<&'a mut ContentObserverTrie> {
    if handle == 0 {
        None
    } else {
        // SAFETY: `handle` was produced by `Box::into_raw` in `yasvara_co_create` and
        // caller serializes access under `ContentService.mRootNode`.
        Some(unsafe { &mut *(handle as *mut ContentObserverTrie) })
    }
}

#[inline]
unsafe fn engine_ref<'a>(handle: u64) -> Option<&'a ContentObserverTrie> {
    if handle == 0 {
        None
    } else {
        // SAFETY: `handle` was produced by `Box::into_raw` in `yasvara_co_create` and
        // caller serializes access under `ContentService.mRootNode`.
        Some(unsafe { &*(handle as *const ContentObserverTrie) })
    }
}

#[inline]
unsafe fn raw_bytes<'a>(ptr: *const u8, len: usize) -> &'a [u8] {
    if ptr.is_null() || len == 0 {
        &[]
    } else {
        // SAFETY: Caller guarantees `ptr` is valid for reading `len` bytes.
        unsafe { slice::from_raw_parts(ptr, len) }
    }
}

#[no_mangle]
pub extern "C" fn yasvara_co_create() -> u64 {
    let boxed = Box::new(ContentObserverTrie::new());
    Box::into_raw(boxed) as u64
}

/// Destroys a trie instance created by `yasvara_co_create`.
///
/// # Safety
/// `engine` must be `0` or a valid handle previously returned by `yasvara_co_create`
/// that has not already been destroyed.
#[no_mangle]
pub unsafe extern "C" fn yasvara_co_destroy(engine: u64) {
    if engine != 0 {
        // SAFETY: Reclaims Box created by `yasvara_co_create`.
        let _ = unsafe { Box::from_raw(engine as *mut ContentObserverTrie) };
    }
}

/// Inserts an observer handle at `uri_utf8`.
///
/// # Safety
/// `engine` must be valid; `uri_utf8` must be valid for `uri_len` bytes (or null with len 0).
#[no_mangle]
pub unsafe extern "C" fn yasvara_co_insert(
    engine: u64,
    handle: u32,
    uri_utf8: *const u8,
    uri_len: usize,
    user_id: i32,
    notify_descendants: bool,
) -> bool {
    // SAFETY: Caller guarantees valid engine handle & exclusive lock.
    let Some(trie) = (unsafe { engine_mut(engine) }) else {
        return false;
    };
    // SAFETY: Caller guarantees `uri_utf8` readable for `uri_len` bytes.
    let uri = unsafe { raw_bytes(uri_utf8, uri_len) };
    trie.insert(handle, uri, user_id, notify_descendants)
}

/// Removes all slots associated with `handle` in O(1).
///
/// # Safety
/// `engine` must be valid.
#[no_mangle]
pub unsafe extern "C" fn yasvara_co_remove_handle(engine: u64, handle: u32) -> u32 {
    // SAFETY: Caller guarantees valid engine handle & exclusive lock.
    let Some(trie) = (unsafe { engine_mut(engine) }) else {
        return 0;
    };
    trie.remove_handle(handle)
}

/// Collects matching observer handles into `out_handles[0..out_cap]`.
///
/// # Safety
/// `engine` must be valid; `uri_utf8` valid for `uri_len` bytes; `out_handles` valid for
/// writing `out_cap` elements when `out_cap > 0`.
#[no_mangle]
pub unsafe extern "C" fn yasvara_co_collect(
    engine: u64,
    uri_utf8: *const u8,
    uri_len: usize,
    target_user_id: i32,
    notify_flags: u32,
    sender_handle: i32,
    wants_self: bool,
    out_handles: *mut i32,
    out_cap: i32,
) -> i32 {
    // SAFETY: Caller guarantees valid engine handle.
    let Some(trie) = (unsafe { engine_ref(engine) }) else {
        return 0;
    };
    // SAFETY: Caller guarantees `uri_utf8` readable for `uri_len` bytes.
    let uri = unsafe { raw_bytes(uri_utf8, uri_len) };
    let cap = if out_handles.is_null() || out_cap <= 0 {
        0usize
    } else {
        out_cap as usize
    };
    let out_slice = if cap == 0 {
        &mut [][..]
    } else {
        // SAFETY: Caller guarantees `out_handles` writable for `cap` elements.
        unsafe { slice::from_raw_parts_mut(out_handles, cap) }
    };
    trie.collect(
        uri,
        target_user_id,
        notify_flags,
        sender_handle,
        wants_self,
        out_slice,
    )
}

/// Returns total live non-root trie nodes.
///
/// # Safety
/// `engine` must be valid (or 0).
#[no_mangle]
pub unsafe extern "C" fn yasvara_co_node_count(engine: u64) -> u32 {
    // SAFETY: Caller guarantees valid engine handle.
    unsafe { engine_ref(engine) }.map_or(0, |t| t.node_count())
}
