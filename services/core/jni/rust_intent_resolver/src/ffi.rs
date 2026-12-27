// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

//! C ABI FFI layer for `libyasvara_intent_resolver`.

use core::slice;
use std::sync::Arc;

use crate::arena::{build_snapshot_from_wire, ResolverSnapshot};
use crate::matcher::{query_snapshot, IntentQuery};

#[repr(C)]
#[derive(Clone, Copy)]
pub struct YasvaraByteSlice {
    pub ptr: *const u8,
    pub len: usize,
    pub present: bool,
}

#[repr(C)]
pub struct YasvaraIntentQuery {
    pub action: YasvaraByteSlice,
    pub resolved_type: YasvaraByteSlice,
    pub scheme: YasvaraByteSlice,
    pub host: YasvaraByteSlice,
    pub path: YasvaraByteSlice,
    pub ssp: YasvaraByteSlice,
    pub query: YasvaraByteSlice,
    pub fragment: YasvaraByteSlice,
    pub categories: *const YasvaraByteSlice,
    pub category_count: usize,
    pub port: i32,
    pub has_data_uri: bool,
    pub default_only: bool,
}

#[inline(always)]
unsafe fn opt_slice<'a>(s: YasvaraByteSlice) -> Option<&'a [u8]> {
    if !s.present {
        return None;
    }
    if s.ptr.is_null() || s.len == 0 {
        Some(&[])
    } else {
        // SAFETY: Caller guarantees `s.ptr` is valid for `s.len` readable bytes.
        Some(unsafe { slice::from_raw_parts(s.ptr, s.len) })
    }
}

/// Builds an immutable `Arc<ResolverSnapshot>` from a flat wire buffer.
///
/// # Safety
/// `wire_ptr` must be null or valid for reading `wire_len` bytes.
#[no_mangle]
pub unsafe extern "C" fn yasvara_ir_build_snapshot(
    wire_ptr: *const u8,
    wire_len: usize,
) -> u64 {
    if wire_ptr.is_null() || wire_len < 12 {
        return 0;
    }
    // SAFETY: Caller guarantees `wire_ptr` is valid for `wire_len` readable bytes.
    let wire = unsafe { slice::from_raw_parts(wire_ptr, wire_len) };
    let Some(snap) = build_snapshot_from_wire(wire) else {
        return 0;
    };
    let arc = Arc::new(snap);
    Arc::into_raw(arc) as usize as u64
}

/// Increments the reference count of an existing snapshot handle.
///
/// # Safety
/// `handle` must be 0 or a live handle returned by `yasvara_ir_build_snapshot`/`clone`.
#[no_mangle]
pub unsafe extern "C" fn yasvara_ir_clone_snapshot(handle: u64) -> u64 {
    if handle == 0 {
        return 0;
    }
    let ptr = handle as usize as *const ResolverSnapshot;
    // SAFETY: `handle` came from `Arc::into_raw` and remains live with refcount >= 1.
    unsafe { Arc::increment_strong_count(ptr) };
    handle
}

/// Releases one reference to a snapshot handle.
///
/// # Safety
/// `handle` must be 0 or a live handle whose ownership is transferred by the caller.
#[no_mangle]
pub unsafe extern "C" fn yasvara_ir_release_snapshot(handle: u64) {
    if handle == 0 {
        return;
    }
    let ptr = handle as usize as *const ResolverSnapshot;
    // SAFETY: Caller transfers ownership of one strong reference created by build/clone.
    let _ = unsafe { Arc::from_raw(ptr) };
}

/// Executes a zero-allocation intent query against an immutable snapshot.
///
/// # Safety
/// `handle` must be 0 or a live snapshot handle; `query` must point to a valid
/// `YasvaraIntentQuery` with valid byte slices; `out_pairs` must be null or writable for
/// `out_cap_i32` `i32` elements.
#[no_mangle]
pub unsafe extern "C" fn yasvara_ir_query(
    handle: u64,
    query: *const YasvaraIntentQuery,
    out_pairs: *mut i32,
    out_cap_i32: usize,
) -> i32 {
    if handle == 0 || query.is_null() {
        return -1;
    }
    // SAFETY: `handle` points to a live immutable `ResolverSnapshot`, `query` is valid for call.
    let (snap, q_raw) = unsafe { (&*(handle as usize as *const ResolverSnapshot), &*query) };

    // Zero-allocation stack array for up to 16 categories (99.999% of Android intents have 0..2).
    let mut cat_stack: [&[u8]; 16] = [&[]; 16];
    let mut cat_heap: Vec<&[u8]> = Vec::new();
    let cats: &[&[u8]] = if q_raw.category_count == 0 || q_raw.categories.is_null() {
        &[]
    } else if q_raw.category_count <= cat_stack.len() {
        // SAFETY: Caller guarantees `categories` has `category_count` valid elements.
        let raw_cats = unsafe { slice::from_raw_parts(q_raw.categories, q_raw.category_count) };
        for (i, c) in raw_cats.iter().enumerate() {
            // SAFETY: Each category slice is valid for the duration of this call.
            cat_stack[i] = unsafe { opt_slice(*c) }.unwrap_or(&[]);
        }
        &cat_stack[..q_raw.category_count]
    } else {
        // SAFETY: Caller guarantees `categories` has `category_count` valid elements.
        let raw_cats = unsafe { slice::from_raw_parts(q_raw.categories, q_raw.category_count) };
        cat_heap.reserve(q_raw.category_count);
        for c in raw_cats {
            // SAFETY: Each category slice is valid for the duration of this call.
            cat_heap.push(unsafe { opt_slice(*c) }.unwrap_or(&[]));
        }
        &cat_heap
    };

    // SAFETY: All `YasvaraByteSlice` fields in `q_raw` are valid for the duration of this call.
    let q = unsafe {
        IntentQuery {
            action: opt_slice(q_raw.action),
            resolved_type: opt_slice(q_raw.resolved_type),
            scheme: opt_slice(q_raw.scheme),
            host: opt_slice(q_raw.host),
            port: q_raw.port,
            path: opt_slice(q_raw.path),
            ssp: opt_slice(q_raw.ssp),
            query: opt_slice(q_raw.query),
            fragment: opt_slice(q_raw.fragment),
            categories: cats,
            has_data_uri: q_raw.has_data_uri,
            default_only: q_raw.default_only,
        }
    };

    let out_slice = if out_pairs.is_null() || out_cap_i32 == 0 {
        &mut []
    } else {
        // SAFETY: Caller guarantees `out_pairs` is writable for `out_cap_i32` i32s.
        unsafe { slice::from_raw_parts_mut(out_pairs, out_cap_i32) }
    };

    query_snapshot(snap, &q, out_slice) as i32
}

/// Reports diagnostic stats for a snapshot handle.
///
/// # Safety
/// `handle` must be 0 or a live snapshot handle; output pointers must be null or valid writable
/// pointers.
#[no_mangle]
pub unsafe extern "C" fn yasvara_ir_snapshot_stats(
    handle: u64,
    out_filter_count: *mut u32,
    out_slab_bytes: *mut u32,
) {
    if handle == 0 {
        return;
    }
    // SAFETY: `handle` points to a live immutable `ResolverSnapshot`; output pointers checked non-null.
    unsafe {
        let snap = &*(handle as usize as *const ResolverSnapshot);
        if !out_filter_count.is_null() {
            *out_filter_count = snap.filters.len() as u32;
        }
        if !out_slab_bytes.is_null() {
            *out_slab_bytes = snap.strings.len() as u32;
        }
    }
}
