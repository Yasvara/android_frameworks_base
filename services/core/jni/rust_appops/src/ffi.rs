// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

//! C ABI FFI layer for `libyasvara_appops`.

use core::slice;
use std::sync::OnceLock;

use crate::event_ring::{EventRing, STATUS_INVALID, STATUS_OK};
use crate::hash::hash_tag_64;
use crate::mode_table::{ModeTable, MODE_ALLOWED, MODE_FOREGROUND, MODE_MISS};

pub struct AppOpsEngine {
    pub modes: ModeTable,
    pub events: EventRing,
}

impl AppOpsEngine {
    pub fn new() -> Self {
        Self {
            modes: ModeTable::new(),
            events: EventRing::new(),
        }
    }

    /// Combined fast-path `noteOp`: wait-free mode resolution + off-heap `EventRing` LSE update.
    ///
    /// Return encoding (`i64`):
    /// - bits `0..8`: resolved mode (`0..=4`), or `0xFF` (`255`) on mode cache miss
    /// - bit `8`: `1` if event timestamp was recorded off-heap (`STATUS_OK`)
    /// - bit `9`: `1` if resolved mode was `MODE_FOREGROUND` (caller must run Java fg eval)
    #[allow(clippy::too_many_arguments)]
    pub fn note_op_fast(
        &self,
        uid: u32,
        user_id: u32,
        pkg: &[u8],
        tag: &[u8],
        op: i32,
        switch_op: i32,
        uid_state: i32,
        op_flags: i32,
        note_time_ms: i64,
        duration_ms: i64,
        count: i32,
    ) -> i64 {
        let mode = self.modes.check_op(uid, user_id, pkg, switch_op);
        if mode < 0 {
            return 0xFF;
        }
        if mode == MODE_FOREGROUND {
            return (MODE_FOREGROUND as i64) | (1i64 << 9);
        }
        let pkg_id = self.modes.intern_pkg(pkg);
        if pkg_id == 0 {
            return mode as i64;
        }
        let tag_hash = hash_tag_64(tag);
        let status = if mode == MODE_ALLOWED {
            self.events.record_access(
                uid,
                pkg_id,
                tag_hash,
                op,
                uid_state,
                op_flags,
                note_time_ms,
                duration_ms,
                count,
                false,
            )
        } else {
            self.events.record_reject(
                uid,
                pkg_id,
                tag_hash,
                op,
                uid_state,
                op_flags,
                note_time_ms,
                count,
            )
        };
        let recorded_bit = if status == STATUS_OK { 1i64 << 8 } else { 0 };
        (mode as i64) | recorded_bit
    }
}

impl Default for AppOpsEngine {
    fn default() -> Self {
        Self::new()
    }
}

static ENGINE: OnceLock<AppOpsEngine> = OnceLock::new();

#[inline(always)]
fn engine() -> Option<&'static AppOpsEngine> {
    ENGINE.get()
}

#[inline(always)]
unsafe fn slice_from_raw<'a>(ptr: *const u8, len: usize) -> &'a [u8] {
    if ptr.is_null() || len == 0 {
        &[]
    } else {
        // SAFETY: Caller guarantees `ptr` is valid for `len` readable bytes.
        unsafe { slice::from_raw_parts(ptr, len) }
    }
}

#[no_mangle]
pub extern "C" fn yasvara_appops_init() -> bool {
    let _ = ENGINE.get_or_init(AppOpsEngine::new);
    true
}

/// Populates the per-op default mode table.
///
/// # Safety
/// `defaults` must be null (with `len == 0`) or valid for reading `len` bytes.
#[no_mangle]
pub unsafe extern "C" fn yasvara_appops_set_default_modes(defaults: *const u8, len: usize) {
    if let Some(eng) = engine() {
        // SAFETY: Caller passes valid `defaults[0..len]` or null/0.
        let s = unsafe { slice_from_raw(defaults, len) };
        eng.modes.set_default_modes(s);
    }
}

/// Populates the per-op resettable flag bitmask.
///
/// # Safety
/// `resettable_flags` must be null (with `len == 0`) or valid for reading `len` bytes.
#[no_mangle]
pub unsafe extern "C" fn yasvara_appops_set_resettable_ops(
    resettable_flags: *const u8,
    len: usize,
) {
    if let Some(eng) = engine() {
        // SAFETY: Caller passes valid `resettable_flags[0..len]` or null/0.
        let s = unsafe { slice_from_raw(resettable_flags, len) };
        eng.modes.set_resettable_ops(s);
    }
}

#[no_mangle]
pub extern "C" fn yasvara_appops_set_restriction_mask(mask0: u64, mask1: u64, mask2: u64) {
    if let Some(eng) = engine() {
        eng.modes.set_restriction_mask(mask0, mask1, mask2);
    }
}

#[no_mangle]
pub extern "C" fn yasvara_appops_is_op_restricted(op: i32) -> bool {
    match engine() {
        Some(eng) => eng.modes.is_op_restricted(op),
        None => true,
    }
}

#[no_mangle]
pub extern "C" fn yasvara_appops_get_epoch() -> u64 {
    engine().map_or(0, |eng| eng.modes.get_epoch())
}

#[no_mangle]
pub extern "C" fn yasvara_appops_bump_epoch() -> u64 {
    engine().map_or(0, |eng| eng.modes.bump_epoch())
}

#[no_mangle]
pub extern "C" fn yasvara_appops_check_uid_mode(uid: u32, op: i32) -> i32 {
    engine().map_or(MODE_MISS, |eng| eng.modes.check_uid_mode(uid, op))
}

/// Wait-free package mode lookup.
///
/// # Safety
/// `pkg_ptr` must be null (with `pkg_len == 0`) or valid for reading `pkg_len` bytes.
#[no_mangle]
pub unsafe extern "C" fn yasvara_appops_check_pkg_mode(
    user_or_uid: u32,
    pkg_ptr: *const u8,
    pkg_len: usize,
    op: i32,
) -> i32 {
    let Some(eng) = engine() else {
        return MODE_MISS;
    };
    // SAFETY: Caller passes valid `pkg_ptr[0..pkg_len]` or null/0.
    let pkg = unsafe { slice_from_raw(pkg_ptr, pkg_len) };
    eng.modes.check_pkg_mode(user_or_uid, pkg, op)
}

/// Wait-free combined UID + package mode lookup.
///
/// # Safety
/// `pkg_ptr` must be null (with `pkg_len == 0`) or valid for reading `pkg_len` bytes.
#[no_mangle]
pub unsafe extern "C" fn yasvara_appops_check_op(
    uid: u32,
    user_id: u32,
    pkg_ptr: *const u8,
    pkg_len: usize,
    op: i32,
) -> i32 {
    let Some(eng) = engine() else {
        return MODE_MISS;
    };
    // SAFETY: Caller passes valid `pkg_ptr[0..pkg_len]` or null/0.
    let pkg = unsafe { slice_from_raw(pkg_ptr, pkg_len) };
    eng.modes.check_op(uid, user_id, pkg, op)
}

#[no_mangle]
pub extern "C" fn yasvara_appops_put_uid_mode_if_epoch(
    uid: u32,
    op: i32,
    mode: i32,
    expected_epoch: u64,
) {
    if let Some(eng) = engine() {
        eng.modes.put_uid_mode_if_epoch(uid, op, mode, expected_epoch);
    }
}

/// Epoch-guarded package mode cache insert.
///
/// # Safety
/// `pkg_ptr` must be null (with `pkg_len == 0`) or valid for reading `pkg_len` bytes.
#[no_mangle]
pub unsafe extern "C" fn yasvara_appops_put_pkg_mode_if_epoch(
    user_or_uid: u32,
    pkg_ptr: *const u8,
    pkg_len: usize,
    op: i32,
    mode: i32,
    expected_epoch: u64,
) {
    if let Some(eng) = engine() {
        // SAFETY: Caller passes valid `pkg_ptr[0..pkg_len]` or null/0.
        let pkg = unsafe { slice_from_raw(pkg_ptr, pkg_len) };
        eng.modes.put_pkg_mode_if_epoch(user_or_uid, pkg, op, mode, expected_epoch);
    }
}

#[no_mangle]
pub extern "C" fn yasvara_appops_set_uid_mode(uid: u32, op: i32, mode: i32) {
    if let Some(eng) = engine() {
        eng.modes.set_uid_mode(uid, op, mode);
    }
}

/// Direct package mode set.
///
/// # Safety
/// `pkg_ptr` must be null (with `pkg_len == 0`) or valid for reading `pkg_len` bytes.
#[no_mangle]
pub unsafe extern "C" fn yasvara_appops_set_pkg_mode(
    user_or_uid: u32,
    pkg_ptr: *const u8,
    pkg_len: usize,
    op: i32,
    mode: i32,
) {
    if let Some(eng) = engine() {
        // SAFETY: Caller passes valid `pkg_ptr[0..pkg_len]` or null/0.
        let pkg = unsafe { slice_from_raw(pkg_ptr, pkg_len) };
        eng.modes.set_pkg_mode(user_or_uid, pkg, op, mode);
    }
}

#[no_mangle]
pub extern "C" fn yasvara_appops_remove_uid(uid: u32) {
    if let Some(eng) = engine() {
        eng.modes.remove_uid(uid);
        eng.events.evict_uid(uid);
    }
}

/// Clears cached modes for `(user_or_uid, pkg)`.
///
/// # Safety
/// `pkg_ptr` must be null (with `pkg_len == 0`) or valid for reading `pkg_len` bytes.
#[no_mangle]
pub unsafe extern "C" fn yasvara_appops_remove_pkg(
    user_or_uid: u32,
    pkg_ptr: *const u8,
    pkg_len: usize,
) {
    if let Some(eng) = engine() {
        // SAFETY: Caller passes valid `pkg_ptr[0..pkg_len]` or null/0.
        let pkg = unsafe { slice_from_raw(pkg_ptr, pkg_len) };
        eng.modes.remove_pkg(user_or_uid, pkg);
    }
}

#[no_mangle]
pub extern "C" fn yasvara_appops_reset_all_modes() {
    if let Some(eng) = engine() {
        eng.modes.reset_all_modes();
    }
}

/// Wait-free verified-package cache check.
///
/// # Safety
/// `pkg_ptr`/`tag_ptr` must be null (with length 0) or valid for reading their respective lengths.
#[no_mangle]
pub unsafe extern "C" fn yasvara_appops_verify_cache_check(
    uid: u32,
    pkg_ptr: *const u8,
    pkg_len: usize,
    tag_ptr: *const u8,
    tag_len: usize,
) -> i32 {
    let Some(eng) = engine() else {
        return -1;
    };
    // SAFETY: Caller passes valid byte slices or null/0.
    let (pkg, tag) = unsafe { (slice_from_raw(pkg_ptr, pkg_len), slice_from_raw(tag_ptr, tag_len)) };
    eng.modes.verify_cache_check(uid, pkg, tag)
}

/// Epoch-guarded verified-package cache insert.
///
/// # Safety
/// `pkg_ptr`/`tag_ptr` must be null (with length 0) or valid for reading their respective lengths.
#[no_mangle]
pub unsafe extern "C" fn yasvara_appops_verify_cache_put(
    uid: u32,
    pkg_ptr: *const u8,
    pkg_len: usize,
    tag_ptr: *const u8,
    tag_len: usize,
    flags: u32,
    expected_epoch: u64,
) {
    if let Some(eng) = engine() {
        // SAFETY: Caller passes valid byte slices or null/0.
        let (pkg, tag) =
            unsafe { (slice_from_raw(pkg_ptr, pkg_len), slice_from_raw(tag_ptr, tag_len)) };
        eng.modes.verify_cache_put(uid, pkg, tag, flags, expected_epoch);
    }
}

#[no_mangle]
pub extern "C" fn yasvara_appops_verify_cache_invalidate_uid(uid: u32) {
    if let Some(eng) = engine() {
        eng.modes.verify_cache_invalidate_uid(uid);
    }
}

/// Invalidates verify-cache entries for `(uid, pkg)`.
///
/// # Safety
/// `pkg_ptr` must be null (with `pkg_len == 0`) or valid for reading `pkg_len` bytes.
#[no_mangle]
pub unsafe extern "C" fn yasvara_appops_verify_cache_invalidate_pkg(
    uid: u32,
    pkg_ptr: *const u8,
    pkg_len: usize,
) {
    if let Some(eng) = engine() {
        // SAFETY: Caller passes valid `pkg_ptr[0..pkg_len]` or null/0.
        let pkg = unsafe { slice_from_raw(pkg_ptr, pkg_len) };
        eng.modes.verify_cache_invalidate_pkg(uid, pkg);
    }
}

/// Interns a package string into the immutable arena.
///
/// # Safety
/// `pkg_ptr` must be null (with `pkg_len == 0`) or valid for reading `pkg_len` bytes.
#[no_mangle]
pub unsafe extern "C" fn yasvara_appops_intern_pkg(pkg_ptr: *const u8, pkg_len: usize) -> u32 {
    let Some(eng) = engine() else {
        return 0;
    };
    // SAFETY: Caller passes valid `pkg_ptr[0..pkg_len]` or null/0.
    let pkg = unsafe { slice_from_raw(pkg_ptr, pkg_len) };
    eng.modes.intern_pkg(pkg)
}

/// Computes a 64-bit HW CRC32C hash of an attribution tag.
///
/// # Safety
/// `tag_ptr` must be null (with `tag_len == 0`) or valid for reading `tag_len` bytes.
#[no_mangle]
pub unsafe extern "C" fn yasvara_appops_hash_tag(tag_ptr: *const u8, tag_len: usize) -> u64 {
    // SAFETY: Caller passes valid `tag_ptr[0..tag_len]` or null/0.
    let tag = unsafe { slice_from_raw(tag_ptr, tag_len) };
    hash_tag_64(tag)
}

/// Combined fast-path `noteOp` check and off-heap event timestamp update.
///
/// # Safety
/// `pkg_ptr`/`tag_ptr` must be null (with length 0) or valid for reading their respective lengths.
#[no_mangle]
pub unsafe extern "C" fn yasvara_appops_note_op(
    uid: u32,
    user_id: u32,
    pkg_ptr: *const u8,
    pkg_len: usize,
    tag_ptr: *const u8,
    tag_len: usize,
    op: i32,
    switch_op: i32,
    uid_state: i32,
    op_flags: i32,
    note_time_ms: i64,
    duration_ms: i64,
    count: i32,
) -> i64 {
    let Some(eng) = engine() else {
        return 0xFF;
    };
    // SAFETY: Caller passes valid byte slices or null/0.
    let (pkg, tag) = unsafe { (slice_from_raw(pkg_ptr, pkg_len), slice_from_raw(tag_ptr, tag_len)) };
    eng.note_op_fast(
        uid,
        user_id,
        pkg,
        tag,
        op,
        switch_op,
        uid_state,
        op_flags,
        note_time_ms,
        duration_ms,
        count,
    )
}

#[no_mangle]
pub extern "C" fn yasvara_appops_record_access(
    uid: u32,
    pkg_id: u32,
    tag_hash: u64,
    op: i32,
    uid_state: i32,
    op_flags: i32,
    note_time_ms: i64,
    duration_ms: i64,
    count: i32,
    force_overwrite: bool,
) -> i32 {
    let Some(eng) = engine() else {
        return STATUS_INVALID;
    };
    eng.events.record_access(
        uid,
        pkg_id,
        tag_hash,
        op,
        uid_state,
        op_flags,
        note_time_ms,
        duration_ms,
        count,
        force_overwrite,
    )
}

#[no_mangle]
pub extern "C" fn yasvara_appops_record_reject(
    uid: u32,
    pkg_id: u32,
    tag_hash: u64,
    op: i32,
    uid_state: i32,
    op_flags: i32,
    note_time_ms: i64,
    count: i32,
) -> i32 {
    let Some(eng) = engine() else {
        return STATUS_INVALID;
    };
    eng.events.record_reject(uid, pkg_id, tag_hash, op, uid_state, op_flags, note_time_ms, count)
}

/// Flushes off-heap `AttributedOp` events into `out_packed`.
///
/// # Safety
/// `out_packed` must be null or valid for writing `out_cap_i64` `i64` elements.
#[no_mangle]
pub unsafe extern "C" fn yasvara_appops_flush_events(
    uid: u32,
    pkg_id: u32,
    tag_hash: u64,
    op: i32,
    bucket_mask: u64,
    out_packed: *mut i64,
    out_cap_i64: usize,
) -> i32 {
    let Some(eng) = engine() else {
        return 0;
    };
    if out_packed.is_null() || out_cap_i64 < 5 {
        return 0;
    }
    // SAFETY: Caller guarantees `out_packed` is writable for `out_cap_i64` i64s.
    let out = unsafe { slice::from_raw_parts_mut(out_packed, out_cap_i64) };
    eng.events.flush_events(uid, pkg_id, tag_hash, op, bucket_mask, out) as i32
}

#[no_mangle]
pub extern "C" fn yasvara_appops_merge_events(
    uid: u32,
    pkg_id: u32,
    dst_tag_hash: u64,
    dst_bucket_mask: u64,
    src_tag_hash: u64,
    src_bucket_mask: u64,
    op: i32,
) -> u64 {
    let Some(eng) = engine() else {
        return dst_bucket_mask;
    };
    eng.events.merge_events(
        uid,
        pkg_id,
        dst_tag_hash,
        dst_bucket_mask,
        src_tag_hash,
        src_bucket_mask,
        op,
    )
}

#[no_mangle]
pub extern "C" fn yasvara_appops_evict_pkg_events(uid: u32, pkg_id: u32) {
    if let Some(eng) = engine() {
        eng.events.evict_pkg(uid, pkg_id);
    }
}

#[no_mangle]
pub extern "C" fn yasvara_appops_evict_uid_events(uid: u32) {
    if let Some(eng) = engine() {
        eng.events.evict_uid(uid);
    }
}
