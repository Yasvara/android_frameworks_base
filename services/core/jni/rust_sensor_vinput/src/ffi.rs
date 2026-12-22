// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

//! C FFI surface for `libyasvara_sensor_vinput`.

use core::slice;

use crate::{
    copy_additional_info, filter_gamepad_axes, power_user_activity_params,
    validate_and_copy_sensor_event,
};

#[no_mangle]
pub unsafe extern "C" fn yasvara_sensor_validate_and_copy_event(
    sensor_type: i32,
    src_values: *const f32,
    values_len: i32,
    dst_data: *mut f32,
) -> bool {
    if src_values.is_null() || dst_data.is_null() || values_len < 0 {
        return false;
    }
    let len = values_len as usize;
    // SAFETY: Caller guarantees `src_values` points to `len` readable floats and `dst_data` to 16 writable floats.
    let src = unsafe { slice::from_raw_parts(src_values, len) };
    // SAFETY: Caller guarantees `dst_data` points to 16 writable floats.
    let dst = unsafe { &mut *(dst_data as *mut [f32; 16]) };
    validate_and_copy_sensor_event(sensor_type, src, dst)
}

#[no_mangle]
pub unsafe extern "C" fn yasvara_sensor_copy_additional_info(
    src_values: *const f32,
    values_len: i32,
    dst_data: *mut f32,
) -> bool {
    if !(0..=14).contains(&values_len) {
        return false;
    }
    if values_len == 0 {
        return true;
    }
    if src_values.is_null() || dst_data.is_null() {
        return false;
    }
    let len = values_len as usize;
    // SAFETY: Caller guarantees `src_values` points to `len` readable floats.
    let src = unsafe { slice::from_raw_parts(src_values, len) };
    // SAFETY: Caller guarantees `dst_data` points to 14 writable floats.
    let dst = unsafe { &mut *(dst_data as *mut [f32; 14]) };
    copy_additional_info(src, dst)
}

#[no_mangle]
pub unsafe extern "C" fn yasvara_vinput_filter_gamepad_axes(
    raw_axes: *const f32,
    out_axes: *mut i32,
    out_vals: *mut f32,
) -> usize {
    if raw_axes.is_null() || out_axes.is_null() || out_vals.is_null() {
        return 0;
    }
    // SAFETY: Caller guarantees 8-element arrays for all three pointers.
    let raw = unsafe { &*(raw_axes as *const [f32; 8]) };
    // SAFETY: Caller guarantees 8 writable `i32`s.
    let axes = unsafe { &mut *(out_axes as *mut [i32; 8]) };
    // SAFETY: Caller guarantees 8 writable `f32`s.
    let vals = unsafe { &mut *(out_vals as *mut [f32; 8]) };
    filter_gamepad_axes(raw, axes, vals)
}

#[no_mangle]
pub unsafe extern "C" fn yasvara_power_user_activity_params(
    event_time_ns: i64,
    now_ns: i64,
    event_type: i32,
    event_last: i32,
    key_code: i32,
    no_button_lights_flag: i32,
    out_flags: *mut i32,
) -> i64 {
    let (ms, flags) = power_user_activity_params(
        event_time_ns,
        now_ns,
        event_type,
        event_last,
        key_code,
        no_button_lights_flag,
    );
    if !out_flags.is_null() {
        // SAFETY: Non-null `out_flags` checked above.
        unsafe {
            *out_flags = flags;
        }
    }
    ms
}
