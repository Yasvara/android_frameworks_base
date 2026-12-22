// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

//! C FFI surface for `libyasvara_usb_hint`.

use core::ffi::c_char;
use core::slice;

use crate::{
    alsa_ends_with, classify_control_fn, gadget_state_name_cstr, neon, parse_gadget_state,
    YasvaraWorkDurationPair, YASVARA_USB_FN_OTHER, YASVARA_USB_STATE_UNKNOWN,
};

#[inline]
unsafe fn bounded_cstr_bytes<'a>(ptr: *const c_char, max_len: usize) -> &'a [u8] {
    let mut len = 0usize;
    while len < max_len {
        // SAFETY: Caller guarantees `ptr` is readable up to the first NUL or `max_len`.
        if unsafe { *ptr.add(len) } == 0 {
            break;
        }
        len += 1;
    }
    // SAFETY: `len <= max_len` readable bytes from `ptr`.
    unsafe { slice::from_raw_parts(ptr as *const u8, len) }
}

#[inline]
unsafe fn cstr_bytes<'a>(ptr: *const c_char) -> &'a [u8] {
    let mut len = 0usize;
    while len < 4096 {
        // SAFETY: Caller guarantees `ptr` is a valid NUL-terminated C string.
        if unsafe { *ptr.add(len) } == 0 {
            break;
        }
        len += 1;
    }
    // SAFETY: `len` readable bytes from `ptr`.
    unsafe { slice::from_raw_parts(ptr as *const u8, len) }
}

#[no_mangle]
pub unsafe extern "C" fn yasvara_usb_parse_gadget_state(
    state: *const c_char,
    max_len: usize,
) -> u8 {
    if state.is_null() || max_len == 0 {
        return YASVARA_USB_STATE_UNKNOWN;
    }
    // SAFETY: Non-null `state` checked above.
    let bytes = unsafe { bounded_cstr_bytes(state, max_len) };
    parse_gadget_state(bytes)
}

#[no_mangle]
pub extern "C" fn yasvara_usb_gadget_state_name(state_code: u8) -> *const c_char {
    match gadget_state_name_cstr(state_code) {
        Some(b) => b.as_ptr() as *const c_char,
        None => core::ptr::null(),
    }
}

#[no_mangle]
pub unsafe extern "C" fn yasvara_usb_classify_control_fn(
    fn_name: *const c_char,
    max_len: usize,
) -> u8 {
    if fn_name.is_null() || max_len == 0 {
        return YASVARA_USB_FN_OTHER;
    }
    // SAFETY: Non-null `fn_name` checked above.
    let bytes = unsafe { bounded_cstr_bytes(fn_name, max_len) };
    classify_control_fn(bytes)
}

#[no_mangle]
pub unsafe extern "C" fn yasvara_usb_alsa_ends_with(
    name: *const c_char,
    suffix: *const c_char,
) -> bool {
    if name.is_null() || suffix.is_null() {
        return false;
    }
    // SAFETY: Both pointers are non-null NUL-terminated C strings per caller contract.
    let name_bytes = unsafe { cstr_bytes(name) };
    // SAFETY: Non-null NUL-terminated C string per caller contract.
    let suffix_bytes = unsafe { cstr_bytes(suffix) };
    alsa_ends_with(name_bytes, suffix_bytes)
}

#[no_mangle]
pub unsafe extern "C" fn yasvara_hint_copy_tids_and_hash(
    dst: *mut i32,
    src: *const i32,
    len: usize,
) -> u32 {
    if dst.is_null() || src.is_null() || len == 0 {
        return 0;
    }
    // SAFETY: Caller guarantees `dst` and `src` point to `len` valid non-overlapping `i32`s.
    let dst_slice = unsafe { slice::from_raw_parts_mut(dst, len) };
    // SAFETY: Caller guarantees `src` points to `len` readable `i32`s.
    let src_slice = unsafe { slice::from_raw_parts(src, len) };
    neon::copy_tids_and_hash_neon(dst_slice, src_slice)
}

#[no_mangle]
pub unsafe extern "C" fn yasvara_hint_zip_work_durations(
    out_pairs: *mut YasvaraWorkDurationPair,
    durations: *const i64,
    timestamps: *const i64,
    len: usize,
) {
    if out_pairs.is_null() || durations.is_null() || timestamps.is_null() || len == 0 {
        return;
    }
    // SAFETY: Caller guarantees valid slices of length `len`.
    let out_slice = unsafe { slice::from_raw_parts_mut(out_pairs, len) };
    // SAFETY: Caller guarantees valid slice of length `len`.
    let dur_slice = unsafe { slice::from_raw_parts(durations, len) };
    // SAFETY: Caller guarantees valid slice of length `len`.
    let ts_slice = unsafe { slice::from_raw_parts(timestamps, len) };
    neon::zip_work_durations_neon(out_slice, dur_slice, ts_slice);
}
