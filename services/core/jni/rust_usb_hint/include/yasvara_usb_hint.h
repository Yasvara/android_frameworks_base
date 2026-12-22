// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

#pragma once

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

#define YASVARA_USB_STATE_UNKNOWN 0u
#define YASVARA_USB_STATE_DISCONNECTED 1u
#define YASVARA_USB_STATE_CONNECTED 2u
#define YASVARA_USB_STATE_CONFIGURED 3u
#define YASVARA_USB_STATE_SUSPENDED 4u

#define YASVARA_USB_FN_OTHER 0u
#define YASVARA_USB_FN_MTP 1u
#define YASVARA_USB_FN_PTP 2u

typedef struct YasvaraWorkDurationPair {
    int64_t timestamp_nanos;
    int64_t duration_nanos;
} YasvaraWorkDurationPair;

/// Parses a NUL-terminated or bounded sysfs UDC state string into a YASVARA_USB_STATE_* code.
uint8_t yasvara_usb_parse_gadget_state(const char* state, size_t max_len);

/// Returns the static NUL-terminated Java state string for DISCONNECTED/CONNECTED/CONFIGURED, or NULL.
const char* yasvara_usb_gadget_state_name(uint8_t state_code);

/// Classifies USB control function name ("mtp" -> 1, "ptp" -> 2, other -> 0).
uint8_t yasvara_usb_classify_control_fn(const char* fn_name, size_t max_len);

/// AArch64 NEON-accelerated suffix check for ALSA mixer control names.
bool yasvara_usb_alsa_ends_with(const char* name, const char* suffix);

/// Copies `len` int32_t TIDs using AArch64 NEON 4-wide vectors and returns their ARMv8 CRC32C hash.
uint32_t yasvara_hint_copy_tids_and_hash(int32_t* dst, const int32_t* src, size_t len);

/// Interleaves `timestamps[i]` and `durations[i]` into `out_pairs[i]` using AArch64 NEON vst2q_s64.
void yasvara_hint_zip_work_durations(YasvaraWorkDurationPair* out_pairs,
                                     const int64_t* durations,
                                     const int64_t* timestamps,
                                     size_t len);

#ifdef __cplusplus
}
#endif
