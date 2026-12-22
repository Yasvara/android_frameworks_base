// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

//! C ABI exports for `libyasvara_mem_pressure`.

use core::slice;

use crate::neon::{
    eval_psi_events, pack_binder_freeze_info, validate_freezer_state_byte,
    validate_oom_event_types,
};

/// # Safety
/// `event_masks` and `levels` must be valid for `count` `u32` elements.
#[no_mangle]
pub unsafe extern "C" fn yasvara_psi_eval_events(
    event_masks: *const u32,
    levels: *const u32,
    count: usize,
    err_hup_mask: u32,
) -> i32 {
    if count == 0 {
        return 0;
    }
    if event_masks.is_null() || levels.is_null() {
        return -1;
    }
    // SAFETY: Caller guarantees both pointers span `count` readable `u32` elements.
    let (m, l) = unsafe {
        (
            slice::from_raw_parts(event_masks, count),
            slice::from_raw_parts(levels, count),
        )
    };
    eval_psi_events(m, l, err_hup_mask)
}

#[no_mangle]
pub extern "C" fn yasvara_freezer_pack_binder_info(
    sync_received: u32,
    async_received: u32,
) -> i32 {
    pack_binder_freeze_info(sync_received, async_received)
}

#[no_mangle]
pub extern "C" fn yasvara_freezer_validate_state_byte(state_byte: u8) -> bool {
    validate_freezer_state_byte(state_byte)
}

/// # Safety
/// `types` must be valid for `count` readable `u32` elements.
#[no_mangle]
pub unsafe extern "C" fn yasvara_oom_validate_event_types(
    types: *const u32,
    count: usize,
    expected_type: u32,
) -> bool {
    if count == 0 {
        return true;
    }
    if types.is_null() {
        return false;
    }
    // SAFETY: Caller guarantees `types` spans `count` readable `u32` elements.
    let s = unsafe { slice::from_raw_parts(types, count) };
    validate_oom_event_types(s, expected_type)
}
