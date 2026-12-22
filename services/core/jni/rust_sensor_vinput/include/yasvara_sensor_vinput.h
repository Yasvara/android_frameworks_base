// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

#pragma once

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

/// Validates `values_len` against `sensor_type` rules and copies floats into `dst_data[16]` via NEON.
/// Returns true if valid and copied, false if length/null check fails.
bool yasvara_sensor_validate_and_copy_event(int32_t sensor_type,
                                            const float* src_values,
                                            int32_t values_len,
                                            float dst_data[16]);

/// Validates `values_len <= 14` and copies floats into `dst_data[14]` via NEON.
bool yasvara_sensor_copy_additional_info(const float* src_values,
                                         int32_t values_len,
                                         float dst_data[14]);

/// Filters 8 gamepad axes (X, Y, Z, RZ, HAT_X, HAT_Y, LTRIGGER, RTRIGGER) using AArch64 NEON
/// `vceqq_f32` NaN detection. Writes valid pairs into `out_axes`/`out_vals` and returns count (0..=8).
size_t yasvara_vinput_filter_gamepad_axes(const float raw_axes[8],
                                          int32_t out_axes[8],
                                          float out_vals[8]);

/// Clamps future user-activity `event_time_ns` to `now_ns` when `0 <= event_type <= event_last`,
/// converts nanoseconds to milliseconds, and sets `out_flags` (e.g., NO_BUTTON_LIGHTS for volume keys).
int64_t yasvara_power_user_activity_params(int64_t event_time_ns,
                                           int64_t now_ns,
                                           int32_t event_type,
                                           int32_t event_last,
                                           int32_t key_code,
                                           int32_t no_button_lights_flag,
                                           int32_t* out_flags);

#ifdef __cplusplus
}
#endif
