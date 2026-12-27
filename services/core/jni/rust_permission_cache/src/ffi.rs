// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

//! C ABI FFI layer for `libyasvara_permission_cache`.

use std::sync::OnceLock;

use crate::table::{PermissionCache, RESULT_MISS};

static CACHE: OnceLock<PermissionCache> = OnceLock::new();

#[inline(always)]
fn cache() -> Option<&'static PermissionCache> {
    CACHE.get()
}

#[no_mangle]
pub extern "C" fn yasvara_perm_init() -> bool {
    let _ = CACHE.get_or_init(PermissionCache::new);
    true
}

#[no_mangle]
pub extern "C" fn yasvara_perm_get_epoch() -> u64 {
    cache().map_or(0, |c| c.get_epoch())
}

#[no_mangle]
pub extern "C" fn yasvara_perm_bump_epoch() -> u64 {
    cache().map_or(0, |c| c.bump_epoch())
}

#[no_mangle]
pub extern "C" fn yasvara_perm_check(user_id: i32, app_id: i32, perm_id: i32) -> i32 {
    cache().map_or(RESULT_MISS, |c| c.check(user_id, app_id, perm_id))
}

#[no_mangle]
pub extern "C" fn yasvara_perm_put_if_epoch(
    user_id: i32,
    app_id: i32,
    perm_id: i32,
    result: i32,
    expected_epoch: u64,
) {
    if let Some(c) = cache() {
        c.put_if_epoch(user_id, app_id, perm_id, result, expected_epoch);
    }
}
