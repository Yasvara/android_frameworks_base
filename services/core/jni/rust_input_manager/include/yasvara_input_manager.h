// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0
#pragma once

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

#define YASVARA_INPUT_IDSET_CAP 64u
#define YASVARA_INPUT_MAX_VIBRATE_MS 100000LL

// Boolean configuration flag bits packed inside YasvaraInputConfigState.flags
#define YASVARA_INPUT_FLAG_POINTER_GESTURES              (1u << 0)
#define YASVARA_INPUT_FLAG_STYLUS_BUTTON_MOTION          (1u << 1)
#define YASVARA_INPUT_FLAG_MOUSE_SCROLL_ACCEL            (1u << 2)
#define YASVARA_INPUT_FLAG_MOUSE_REVERSE_SCROLL          (1u << 3)
#define YASVARA_INPUT_FLAG_MOUSE_SWAP_PRIMARY            (1u << 4)
#define YASVARA_INPUT_FLAG_SLATE_DEVICE_STATE            (1u << 5)
#define YASVARA_INPUT_FLAG_MOUSE_POINTER_ACCEL           (1u << 6)
#define YASVARA_INPUT_FLAG_TOUCHPAD_NATURAL_SCROLL       (1u << 7)
#define YASVARA_INPUT_FLAG_TOUCHPAD_TAP_TO_CLICK         (1u << 8)
#define YASVARA_INPUT_FLAG_TOUCHPAD_TAP_DRAGGING         (1u << 9)
#define YASVARA_INPUT_FLAG_TOUCHPAD_NOTIFY_HW_STATE      (1u << 10)
#define YASVARA_INPUT_FLAG_TOUCHPAD_RIGHT_CLICK_ZONE     (1u << 11)
#define YASVARA_INPUT_FLAG_TOUCHPAD_THREE_FINGER_TAP     (1u << 12)
#define YASVARA_INPUT_FLAG_TOUCHPAD_SYSTEM_GESTURES      (1u << 13)
#define YASVARA_INPUT_FLAG_TOUCHPAD_ACCEL                (1u << 14)
#define YASVARA_INPUT_FLAG_TOUCHPADS_ENABLED             (1u << 15)
#define YASVARA_INPUT_FLAG_STYLUS_POINTER_ICON           (1u << 16)
#define YASVARA_INPUT_FLAG_IME_CONNECTION_ACTIVE         (1u << 17)

typedef struct __attribute__((aligned(64))) YasvaraInputIdSet {
    int32_t items[YASVARA_INPUT_IDSET_CAP];
    uint32_t len;
    uint32_t _pad[15];
} YasvaraInputIdSet;

typedef struct __attribute__((aligned(64))) YasvaraInputConfigState {
    uint32_t flags;
    int32_t pointer_speed;
    int32_t mouse_scrolling_speed;
    int32_t touchpad_pointer_speed;
    int32_t volume_keys_rotation_mode;
    int32_t pointer_display_id;
    uint32_t _pad[10];
    YasvaraInputIdSet displays_with_lights_out;
    YasvaraInputIdSet displays_with_mouse_scaling_disabled;
    YasvaraInputIdSet disabled_input_devices;
} YasvaraInputConfigState;

void yasvara_input_config_init(YasvaraInputConfigState* state);
bool yasvara_input_config_set_flag(YasvaraInputConfigState* state, uint32_t bit, bool enabled);
bool yasvara_input_config_get_flag(const YasvaraInputConfigState* state, uint32_t bit);

bool yasvara_input_idset_contains(const YasvaraInputIdSet* set, int32_t id);
bool yasvara_input_idset_insert(YasvaraInputIdSet* set, int32_t id);
bool yasvara_input_idset_remove(YasvaraInputIdSet* set, int32_t id);
uint32_t yasvara_input_idset_len(const YasvaraInputIdSet* set);

float yasvara_input_wheel_scale(int32_t mouse_scrolling_speed, bool accel_enabled);

void yasvara_input_clamp_vibrate_pattern(
        const int64_t* durations_in,
        const int32_t* amplitudes_in,
        size_t len,
        int64_t* durations_out,
        uint8_t* amplitudes_out);

void yasvara_input_clamp_vibrate_durations(
        const int64_t* durations_in,
        size_t len,
        int64_t* durations_out);

bool yasvara_input_parse_u8_port(const uint8_t* ptr, size_t len, uint8_t* out_port);
size_t yasvara_input_find_comma(const uint8_t* ptr, size_t len);

void yasvara_input_validate_affine_6(const float* in_matrix, float* out_matrix);
uint32_t yasvara_input_remap_hash(const int32_t* from_codes, const int32_t* to_codes, size_t len);
uint32_t yasvara_input_apply_intercept_actions(
        int32_t wm_actions,
        uint32_t policy_flags,
        int32_t pass_to_user_action,
        uint32_t pass_to_user_flag);

#ifdef __cplusplus
}
#endif
