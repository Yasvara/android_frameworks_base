// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

//! Pure `#![no_std]` Rust core for SensorService, VirtualInputDeviceController, and PowerManagerService.

#![cfg_attr(not(test), no_std)]
#![allow(missing_docs, clippy::missing_safety_doc)]

pub mod ffi;
pub mod neon;

// hardware/sensors-base.h constants
const SENSOR_TYPE_ACCELEROMETER: i32 = 1;
const SENSOR_TYPE_MAGNETIC_FIELD: i32 = 2;
const SENSOR_TYPE_ORIENTATION: i32 = 3;
const SENSOR_TYPE_GYROSCOPE: i32 = 4;
const SENSOR_TYPE_LIGHT: i32 = 5;
const SENSOR_TYPE_PRESSURE: i32 = 6;
const SENSOR_TYPE_TEMPERATURE: i32 = 7;
const SENSOR_TYPE_PROXIMITY: i32 = 8;
const SENSOR_TYPE_GRAVITY: i32 = 9;
const SENSOR_TYPE_LINEAR_ACCELERATION: i32 = 10;
const SENSOR_TYPE_RELATIVE_HUMIDITY: i32 = 12;
const SENSOR_TYPE_AMBIENT_TEMPERATURE: i32 = 13;
const SENSOR_TYPE_SIGNIFICANT_MOTION: i32 = 17;
const SENSOR_TYPE_STEP_DETECTOR: i32 = 18;
const SENSOR_TYPE_TILT_DETECTOR: i32 = 22;
const SENSOR_TYPE_WAKE_GESTURE: i32 = 23;
const SENSOR_TYPE_GLANCE_GESTURE: i32 = 24;
const SENSOR_TYPE_PICK_UP_GESTURE: i32 = 25;
const SENSOR_TYPE_WRIST_TILT_GESTURE: i32 = 26;
const SENSOR_TYPE_DEVICE_ORIENTATION: i32 = 27;
const SENSOR_TYPE_STATIONARY_DETECT: i32 = 29;
const SENSOR_TYPE_MOTION_DETECT: i32 = 30;
const SENSOR_TYPE_HEART_BEAT: i32 = 31;
const SENSOR_TYPE_LOW_LATENCY_OFFBODY_DETECT: i32 = 34;

// android/input.h gamepad axes
const GAMEPAD_AXIS_IDS: [i32; 8] = [
    0,  // AMOTION_EVENT_AXIS_X
    1,  // AMOTION_EVENT_AXIS_Y
    11, // AMOTION_EVENT_AXIS_Z
    14, // AMOTION_EVENT_AXIS_RZ
    15, // AMOTION_EVENT_AXIS_HAT_X
    16, // AMOTION_EVENT_AXIS_HAT_Y
    17, // AMOTION_EVENT_AXIS_LTRIGGER
    18, // AMOTION_EVENT_AXIS_RTRIGGER
];

// android/keycodes.h
const AKEYCODE_VOLUME_UP: i32 = 24;
const AKEYCODE_VOLUME_DOWN: i32 = 25;

/// Validates `src.len()` for `sensor_type` and copies values into `dst` via AArch64 NEON.
#[inline]
pub fn validate_and_copy_sensor_event(sensor_type: i32, src: &[f32], dst: &mut [f32; 16]) -> bool {
    match sensor_type {
        SENSOR_TYPE_ACCELEROMETER
        | SENSOR_TYPE_MAGNETIC_FIELD
        | SENSOR_TYPE_ORIENTATION
        | SENSOR_TYPE_GYROSCOPE
        | SENSOR_TYPE_GRAVITY
        | SENSOR_TYPE_LINEAR_ACCELERATION => {
            if src.len() != 3 {
                return false;
            }
            dst[0] = src[0];
            dst[1] = src[1];
            dst[2] = src[2];
            true
        }
        SENSOR_TYPE_DEVICE_ORIENTATION
        | SENSOR_TYPE_LIGHT
        | SENSOR_TYPE_PRESSURE
        | SENSOR_TYPE_TEMPERATURE
        | SENSOR_TYPE_PROXIMITY
        | SENSOR_TYPE_RELATIVE_HUMIDITY
        | SENSOR_TYPE_AMBIENT_TEMPERATURE
        | SENSOR_TYPE_SIGNIFICANT_MOTION
        | SENSOR_TYPE_STEP_DETECTOR
        | SENSOR_TYPE_TILT_DETECTOR
        | SENSOR_TYPE_WAKE_GESTURE
        | SENSOR_TYPE_GLANCE_GESTURE
        | SENSOR_TYPE_PICK_UP_GESTURE
        | SENSOR_TYPE_WRIST_TILT_GESTURE
        | SENSOR_TYPE_STATIONARY_DETECT
        | SENSOR_TYPE_MOTION_DETECT
        | SENSOR_TYPE_HEART_BEAT
        | SENSOR_TYPE_LOW_LATENCY_OFFBODY_DETECT => {
            if src.len() != 1 {
                return false;
            }
            dst[0] = src[0];
            true
        }
        _ => {
            if src.len() > 16 {
                return false;
            }
            neon::copy_f32_neon(&mut dst[..src.len()], src);
            true
        }
    }
}

/// Validates `src.len() <= 14` and copies additional-info floats via AArch64 NEON.
#[inline]
pub fn copy_additional_info(src: &[f32], dst: &mut [f32; 14]) -> bool {
    if src.len() > 14 {
        return false;
    }
    neon::copy_f32_neon(&mut dst[..src.len()], src);
    true
}

/// Filters 8 gamepad axes via AArch64 NEON `vceqq_f32` NaN detection and compacts valid pairs.
#[inline]
pub fn filter_gamepad_axes(
    raw: &[f32; 8],
    out_axes: &mut [i32; 8],
    out_vals: &mut [f32; 8],
) -> usize {
    let mask = neon::not_nan_mask_8_neon(raw);
    let mut count = 0usize;
    let mut i = 0usize;
    while i < 8 {
        if (mask & (1u8 << i)) != 0 {
            out_axes[count] = GAMEPAD_AXIS_IDS[i];
            out_vals[count] = raw[i];
            count += 1;
        }
        i += 1;
    }
    count
}

/// Clamps future user-activity timestamps, converts `ns -> ms`, and computes volume-key flags.
#[inline]
pub const fn power_user_activity_params(
    mut event_time_ns: i64,
    now_ns: i64,
    event_type: i32,
    event_last: i32,
    key_code: i32,
    no_button_lights_flag: i32,
) -> (i64, i32) {
    if event_type >= 0 && event_type <= event_last && event_time_ns > now_ns {
        event_time_ns = now_ns;
    }
    let flags = if key_code == AKEYCODE_VOLUME_UP || key_code == AKEYCODE_VOLUME_DOWN {
        no_button_lights_flag
    } else {
        0
    };
    (event_time_ns / 1_000_000, flags)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_sensor_3axis_validation() {
        let mut dst = [0.0f32; 16];
        assert!(validate_and_copy_sensor_event(
            SENSOR_TYPE_ACCELEROMETER,
            &[1.0, 2.0, 9.8],
            &mut dst
        ));
        assert_eq!(&dst[..3], &[1.0, 2.0, 9.8]);
        assert!(!validate_and_copy_sensor_event(
            SENSOR_TYPE_GYROSCOPE,
            &[1.0, 2.0],
            &mut dst
        ));
    }

    #[test]
    fn test_sensor_1axis_validation() {
        let mut dst = [0.0f32; 16];
        assert!(validate_and_copy_sensor_event(SENSOR_TYPE_LIGHT, &[420.5], &mut dst));
        assert_eq!(dst[0], 420.5);
        assert!(!validate_and_copy_sensor_event(
            SENSOR_TYPE_PROXIMITY,
            &[1.0, 2.0],
            &mut dst
        ));
    }

    #[test]
    fn test_sensor_default_neon_copy() {
        let src = [1.0f32, 2.0, 3.0, 4.0, 5.0, 6.0, 7.0, 8.0, 9.0];
        let mut dst = [0.0f32; 16];
        assert!(validate_and_copy_sensor_event(999, &src, &mut dst));
        assert_eq!(&dst[..9], &src);
        let too_big = [0.0f32; 17];
        assert!(!validate_and_copy_sensor_event(999, &too_big, &mut dst));
    }

    #[test]
    fn test_additional_info_bounds() {
        let src = [0.5f32; 14];
        let mut dst = [0.0f32; 14];
        assert!(copy_additional_info(&src, &mut dst));
        assert_eq!(dst, src);
        let too_big = [0.5f32; 15];
        assert!(!copy_additional_info(&too_big, &mut dst));
    }

    #[test]
    fn test_filter_gamepad_axes_mixed_nans() {
        let raw = [0.5f32, f32::NAN, -0.25, f32::NAN, 1.0, 0.0, f32::NAN, 0.75];
        let mut axes = [0i32; 8];
        let mut vals = [0.0f32; 8];
        let n = filter_gamepad_axes(&raw, &mut axes, &mut vals);
        assert_eq!(n, 5);
        assert_eq!(&axes[..5], &[0, 11, 15, 16, 18]);
        assert_eq!(&vals[..5], &[0.5, -0.25, 1.0, 0.0, 0.75]);
    }

    #[test]
    fn test_filter_gamepad_axes_all_nan() {
        let raw = [f32::NAN; 8];
        let mut axes = [0i32; 8];
        let mut vals = [0.0f32; 8];
        assert_eq!(filter_gamepad_axes(&raw, &mut axes, &mut vals), 0);
    }

    #[test]
    fn test_power_user_activity_clamp_and_flags() {
        // Future timestamp gets clamped when eventType in [0, event_last]
        let (ms, flags) = power_user_activity_params(
            2_000_000_000,
            1_500_000_000,
            1,
            4,
            AKEYCODE_VOLUME_UP,
            1,
        );
        assert_eq!(ms, 1500);
        assert_eq!(flags, 1);

        // Out-of-range eventType does not clamp
        let (ms2, flags2) = power_user_activity_params(
            2_000_000_000,
            1_500_000_000,
            99,
            4,
            0,
            1,
        );
        assert_eq!(ms2, 2000);
        assert_eq!(flags2, 0);
    }

    #[test]
    fn test_ffi_null_safety() {
        // SAFETY: Verifying null-pointer guards on all FFI entry points.
        unsafe {
            assert!(!ffi::yasvara_sensor_validate_and_copy_event(
                1,
                core::ptr::null(),
                3,
                core::ptr::null_mut()
            ));
            assert!(!ffi::yasvara_sensor_copy_additional_info(
                core::ptr::null(),
                5,
                core::ptr::null_mut()
            ));
            assert_eq!(
                ffi::yasvara_vinput_filter_gamepad_axes(
                    core::ptr::null(),
                    core::ptr::null_mut(),
                    core::ptr::null_mut()
                ),
                0
            );
        }
    }
}
