// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

use core::slice;

use crate::neon;

pub const YASVARA_INPUT_IDSET_CAP: usize = 64;
pub const YASVARA_INPUT_MAX_VIBRATE_MS: i64 = 100_000;

pub const YASVARA_INPUT_FLAG_POINTER_GESTURES: u32 = 1 << 0;
pub const YASVARA_INPUT_FLAG_STYLUS_BUTTON_MOTION: u32 = 1 << 1;
pub const YASVARA_INPUT_FLAG_MOUSE_SCROLL_ACCEL: u32 = 1 << 2;
pub const YASVARA_INPUT_FLAG_MOUSE_REVERSE_SCROLL: u32 = 1 << 3;
pub const YASVARA_INPUT_FLAG_MOUSE_SWAP_PRIMARY: u32 = 1 << 4;
pub const YASVARA_INPUT_FLAG_SLATE_DEVICE_STATE: u32 = 1 << 5;
pub const YASVARA_INPUT_FLAG_MOUSE_POINTER_ACCEL: u32 = 1 << 6;
pub const YASVARA_INPUT_FLAG_TOUCHPAD_NATURAL_SCROLL: u32 = 1 << 7;
pub const YASVARA_INPUT_FLAG_TOUCHPAD_TAP_TO_CLICK: u32 = 1 << 8;
pub const YASVARA_INPUT_FLAG_TOUCHPAD_TAP_DRAGGING: u32 = 1 << 9;
pub const YASVARA_INPUT_FLAG_TOUCHPAD_NOTIFY_HW_STATE: u32 = 1 << 10;
pub const YASVARA_INPUT_FLAG_TOUCHPAD_RIGHT_CLICK_ZONE: u32 = 1 << 11;
pub const YASVARA_INPUT_FLAG_TOUCHPAD_THREE_FINGER_TAP: u32 = 1 << 12;
pub const YASVARA_INPUT_FLAG_TOUCHPAD_SYSTEM_GESTURES: u32 = 1 << 13;
pub const YASVARA_INPUT_FLAG_TOUCHPAD_ACCEL: u32 = 1 << 14;
pub const YASVARA_INPUT_FLAG_TOUCHPADS_ENABLED: u32 = 1 << 15;
pub const YASVARA_INPUT_FLAG_STYLUS_POINTER_ICON: u32 = 1 << 16;
pub const YASVARA_INPUT_FLAG_IME_CONNECTION_ACTIVE: u32 = 1 << 17;

const DEFAULT_FLAGS: u32 = YASVARA_INPUT_FLAG_POINTER_GESTURES
    | YASVARA_INPUT_FLAG_STYLUS_BUTTON_MOTION
    | YASVARA_INPUT_FLAG_MOUSE_SCROLL_ACCEL
    | YASVARA_INPUT_FLAG_MOUSE_POINTER_ACCEL
    | YASVARA_INPUT_FLAG_TOUCHPAD_NATURAL_SCROLL
    | YASVARA_INPUT_FLAG_TOUCHPAD_TAP_TO_CLICK
    | YASVARA_INPUT_FLAG_TOUCHPAD_SYSTEM_GESTURES
    | YASVARA_INPUT_FLAG_TOUCHPAD_ACCEL
    | YASVARA_INPUT_FLAG_TOUCHPADS_ENABLED;

#[repr(C, align(64))]
pub struct YasvaraInputIdSet {
    pub items: [i32; YASVARA_INPUT_IDSET_CAP],
    pub len: u32,
    pub _pad: [u32; 15],
}

impl YasvaraInputIdSet {
    pub const fn empty() -> Self {
        Self {
            items: [0; YASVARA_INPUT_IDSET_CAP],
            len: 0,
            _pad: [0; 15],
        }
    }
}

#[repr(C, align(64))]
pub struct YasvaraInputConfigState {
    pub flags: u32,
    pub pointer_speed: i32,
    pub mouse_scrolling_speed: i32,
    pub touchpad_pointer_speed: i32,
    pub volume_keys_rotation_mode: i32,
    pub pointer_display_id: i32,
    pub _pad: [u32; 10],
    pub displays_with_lights_out: YasvaraInputIdSet,
    pub displays_with_mouse_scaling_disabled: YasvaraInputIdSet,
    pub disabled_input_devices: YasvaraInputIdSet,
}

impl YasvaraInputConfigState {
    pub const fn default_state() -> Self {
        Self {
            flags: DEFAULT_FLAGS,
            pointer_speed: 0,
            mouse_scrolling_speed: 0,
            touchpad_pointer_speed: 0,
            volume_keys_rotation_mode: 0,
            pointer_display_id: 0,
            _pad: [0; 10],
            displays_with_lights_out: YasvaraInputIdSet::empty(),
            displays_with_mouse_scaling_disabled: YasvaraInputIdSet::empty(),
            disabled_input_devices: YasvaraInputIdSet::empty(),
        }
    }

    #[inline]
    pub fn set_flag(&mut self, bit: u32, enabled: bool) -> bool {
        let old = self.flags;
        let new = if enabled { old | bit } else { old & !bit };
        self.flags = new;
        old != new
    }

    #[inline]
    pub fn get_flag(&self, bit: u32) -> bool {
        (self.flags & bit) != 0
    }
}

#[no_mangle]
pub unsafe extern "C" fn yasvara_input_config_init(state: *mut YasvaraInputConfigState) {
    if state.is_null() {
        return;
    }
    // SAFETY: Caller passes a valid non-null mutable pointer to YasvaraInputConfigState.
    unsafe {
        *state = YasvaraInputConfigState::default_state();
    }
}

#[no_mangle]
pub unsafe extern "C" fn yasvara_input_config_set_flag(
    state: *mut YasvaraInputConfigState,
    bit: u32,
    enabled: bool,
) -> bool {
    if state.is_null() {
        return false;
    }
    // SAFETY: Caller passes a valid non-null mutable pointer to YasvaraInputConfigState.
    unsafe { (*state).set_flag(bit, enabled) }
}

#[no_mangle]
pub unsafe extern "C" fn yasvara_input_config_get_flag(
    state: *const YasvaraInputConfigState,
    bit: u32,
) -> bool {
    if state.is_null() {
        return false;
    }
    // SAFETY: Caller passes a valid non-null pointer to YasvaraInputConfigState.
    unsafe { (*state).get_flag(bit) }
}

#[no_mangle]
pub unsafe extern "C" fn yasvara_input_idset_contains(
    set: *const YasvaraInputIdSet,
    id: i32,
) -> bool {
    if set.is_null() {
        return false;
    }
    // SAFETY: Caller passes a valid non-null pointer to YasvaraInputIdSet.
    unsafe { neon::idset_contains(&*set, id) }
}

#[no_mangle]
pub unsafe extern "C" fn yasvara_input_idset_insert(
    set: *mut YasvaraInputIdSet,
    id: i32,
) -> bool {
    if set.is_null() {
        return false;
    }
    // SAFETY: Caller passes a valid non-null mutable pointer to YasvaraInputIdSet.
    unsafe { neon::idset_insert(&mut *set, id) }
}

#[no_mangle]
pub unsafe extern "C" fn yasvara_input_idset_remove(
    set: *mut YasvaraInputIdSet,
    id: i32,
) -> bool {
    if set.is_null() {
        return false;
    }
    // SAFETY: Caller passes a valid non-null mutable pointer to YasvaraInputIdSet.
    unsafe { neon::idset_remove(&mut *set, id) }
}

#[no_mangle]
pub unsafe extern "C" fn yasvara_input_idset_len(set: *const YasvaraInputIdSet) -> u32 {
    if set.is_null() {
        return 0;
    }
    // SAFETY: Caller passes a valid non-null pointer to YasvaraInputIdSet.
    unsafe { (*set).len }
}

#[no_mangle]
pub extern "C" fn yasvara_input_wheel_scale(
    mouse_scrolling_speed: i32,
    accel_enabled: bool,
) -> f32 {
    neon::wheel_scale(mouse_scrolling_speed, accel_enabled)
}

#[no_mangle]
pub unsafe extern "C" fn yasvara_input_clamp_vibrate_pattern(
    durations_in: *const i64,
    amplitudes_in: *const i32,
    len: usize,
    durations_out: *mut i64,
    amplitudes_out: *mut u8,
) {
    if len == 0
        || durations_in.is_null()
        || amplitudes_in.is_null()
        || durations_out.is_null()
        || amplitudes_out.is_null()
    {
        return;
    }
    // SAFETY: Caller guarantees all four buffers have at least `len` valid elements.
    unsafe {
        let d_in = slice::from_raw_parts(durations_in, len);
        let a_in = slice::from_raw_parts(amplitudes_in, len);
        let d_out = slice::from_raw_parts_mut(durations_out, len);
        let a_out = slice::from_raw_parts_mut(amplitudes_out, len);
        neon::clamp_vibrate_pattern(d_in, a_in, d_out, a_out);
    }
}

#[no_mangle]
pub unsafe extern "C" fn yasvara_input_clamp_vibrate_durations(
    durations_in: *const i64,
    len: usize,
    durations_out: *mut i64,
) {
    if len == 0 || durations_in.is_null() || durations_out.is_null() {
        return;
    }
    // SAFETY: Caller guarantees both buffers have at least `len` valid elements.
    unsafe {
        let d_in = slice::from_raw_parts(durations_in, len);
        let d_out = slice::from_raw_parts_mut(durations_out, len);
        neon::clamp_vibrate_durations(d_in, d_out);
    }
}

#[no_mangle]
pub unsafe extern "C" fn yasvara_input_parse_u8_port(
    ptr: *const u8,
    len: usize,
    out_port: *mut u8,
) -> bool {
    if ptr.is_null() || out_port.is_null() || len == 0 {
        return false;
    }
    // SAFETY: Caller guarantees `ptr` is valid for `len` bytes and `out_port` is writable.
    unsafe {
        let bytes = slice::from_raw_parts(ptr, len);
        if let Some(port) = neon::parse_u8_port(bytes) {
            *out_port = port;
            true
        } else {
            false
        }
    }
}

#[no_mangle]
pub unsafe extern "C" fn yasvara_input_find_comma(ptr: *const u8, len: usize) -> usize {
    if ptr.is_null() || len == 0 {
        return len;
    }
    // SAFETY: Caller guarantees `ptr` is valid for `len` bytes.
    unsafe {
        let bytes = slice::from_raw_parts(ptr, len);
        neon::find_comma(bytes)
    }
}

#[no_mangle]
pub unsafe extern "C" fn yasvara_input_validate_affine_6(
    in_matrix: *const f32,
    out_matrix: *mut f32,
) {
    if in_matrix.is_null() || out_matrix.is_null() {
        return;
    }
    // SAFETY: Caller guarantees both `in_matrix` and `out_matrix` point to 6 `f32` elements.
    unsafe {
        let inp = &*(in_matrix as *const [f32; 6]);
        let outp = &mut *(out_matrix as *mut [f32; 6]);
        neon::validate_affine_6(inp, outp);
    }
}

#[no_mangle]
pub unsafe extern "C" fn yasvara_input_remap_hash(
    from_codes: *const i32,
    to_codes: *const i32,
    len: usize,
) -> u32 {
    if len == 0 || from_codes.is_null() || to_codes.is_null() {
        return 0;
    }
    // SAFETY: Caller guarantees both slices have at least `len` valid `i32` elements.
    unsafe {
        let from = slice::from_raw_parts(from_codes, len);
        let to = slice::from_raw_parts(to_codes, len);
        neon::remap_hash(from, to)
    }
}

#[no_mangle]
pub extern "C" fn yasvara_input_apply_intercept_actions(
    wm_actions: i32,
    policy_flags: u32,
    pass_to_user_action: i32,
    pass_to_user_flag: u32,
) -> u32 {
    neon::apply_intercept_actions(wm_actions, policy_flags, pass_to_user_action, pass_to_user_flag)
}
