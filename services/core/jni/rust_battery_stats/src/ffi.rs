// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

//! C ABI exports for `libyasvara_battery_stats`.

use core::mem::{align_of, size_of};
use core::slice;

use crate::neon::{join_wakeup_reasons, rail_hash, rail_sample_valid, YasvaraByteSlice};

const STACK_PARTS_CAP: usize = 64;

/// # Safety
/// `out` must point to 2 writable `usize` elements.
#[no_mangle]
pub unsafe extern "C" fn yasvara_battery_stats_abi_sizes(out: *mut usize) {
    if out.is_null() {
        return;
    }
    // SAFETY: Caller guarantees 2 writable `usize` slots.
    let s = unsafe { slice::from_raw_parts_mut(out, 2) };
    s[0] = size_of::<YasvaraByteSlice>();
    s[1] = align_of::<YasvaraByteSlice>();
}

/// # Safety
/// `parts` must be valid for `num_parts`; each non-empty slice valid; `out_buf` valid for `out_cap`.
#[no_mangle]
pub unsafe extern "C" fn yasvara_battery_join_wakeup_reasons(
    parts: *const YasvaraByteSlice,
    num_parts: usize,
    out_buf: *mut u8,
    out_cap: usize,
) -> usize {
    if out_buf.is_null() || out_cap == 0 {
        return 0;
    }
    // SAFETY: Caller guarantees `out_buf` spans `out_cap` writable bytes.
    let out = unsafe { slice::from_raw_parts_mut(out_buf, out_cap) };
    if parts.is_null() || num_parts == 0 {
        out[0] = 0;
        return 0;
    }
    let count = num_parts.min(STACK_PARTS_CAP);
    // SAFETY: Caller guarantees `parts[..num_parts]` are valid `YasvaraByteSlice` entries.
    let raw_parts = unsafe { slice::from_raw_parts(parts, count) };
    let mut slices: [&[u8]; STACK_PARTS_CAP] = [&[]; STACK_PARTS_CAP];
    let mut i = 0usize;
    while i < count {
        let p = raw_parts[i];
        if !p.ptr.is_null() && p.len > 0 {
            // SAFETY: Caller guarantees each `YasvaraByteSlice` points to `p.len` readable bytes.
            slices[i] = unsafe { slice::from_raw_parts(p.ptr, p.len) };
        }
        i += 1;
    }
    join_wakeup_reasons(&slices[..count], out)
}

#[no_mangle]
pub extern "C" fn yasvara_battery_rail_sample_valid(timestamp: u64, energy: u64) -> bool {
    rail_sample_valid(timestamp, energy)
}

#[no_mangle]
pub extern "C" fn yasvara_battery_rail_hash(rail_index: u32) -> u32 {
    rail_hash(rail_index)
}
