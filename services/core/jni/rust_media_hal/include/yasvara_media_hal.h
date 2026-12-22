// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

#pragma once

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

typedef struct YasvaraRadioBandInput {
    uint32_t band_type;
    uint32_t lower_limit;
    uint32_t upper_limit;
    const uint32_t* spacings;
    size_t spacings_len;
    uint32_t fm_deemphasis;
    uint32_t fm_rds;
} YasvaraRadioBandInput;

typedef struct YasvaraRadioMappedBand {
    int32_t region;
    uint32_t source_band_index;
    uint32_t lower_limit;
    uint32_t upper_limit;
    uint32_t spacing;
    uint32_t fm_deemphasis;
    uint32_t fm_rds;
} YasvaraRadioMappedBand;

/// Maps HAL tuner BandConfigs to regional band configs using the static zero-alloc table + NEON spacing scan.
/// Returns total number of mapped entries (even if > out_cap, allowing exact sizing).
size_t yasvara_radio_map_regions(const YasvaraRadioBandInput* bands, size_t bands_len,
                                 YasvaraRadioMappedBand* out, size_t out_cap);

/// Maps (rds_enabled, Region) -> V1_0::Rds bitmask.
uint32_t yasvara_radio_rds_for_region(bool rds, int32_t region);

/// Maps Region -> V1_0::Deemphasis bitmask.
uint32_t yasvara_radio_deemphasis_for_region(int32_t region);

/// Combines HAL 1.1 base flags with HAL 1.0 tuned/stereo booleans.
int32_t yasvara_radio_program_info_flags(int32_t base_flags, bool tuned, bool stereo);

/// Copies `len` u32 elements into i32 buffer via AArch64 NEON 4-wide vectors.
void yasvara_radio_copy_u32_to_i32(int32_t* dst, const uint32_t* src, size_t len);

/// Copies `len` u64 elements into i64 buffer via AArch64 NEON 2-wide vectors.
void yasvara_radio_copy_u64_to_i64(int64_t* dst, const uint64_t* src, size_t len);

/// Maps AIDL (AudioDeviceType, connection string) to native audio_devices_t without std::map.
uint32_t yasvara_tv_aidl_to_native_audio_type(int32_t aidl_type, const char* connection,
                                              size_t connection_len);

/// Zero-alloc MAC address formatter ("AA:BB:CC:..."). Writes NUL-terminated string, returns length.
size_t yasvara_tv_format_mac(const uint8_t* addr, size_t len, char* out_buf, size_t out_cap);

/// Zero-alloc IPv4 address formatter ("A.B.C.D"). Writes NUL-terminated string, returns length.
size_t yasvara_tv_format_ipv4(const uint8_t* addr, size_t len, char* out_buf, size_t out_cap);

/// Zero-alloc IPv6 address formatter ("XXXX:XXXX:..."). Writes NUL-terminated string, returns length.
size_t yasvara_tv_format_ipv6(const int32_t* addr, size_t len, char* out_buf, size_t out_cap);

/// Zero-alloc ALSA address formatter ("card=X;device=Y"). Writes NUL-terminated string, returns length.
size_t yasvara_tv_format_alsa(int32_t card, int32_t device, char* out_buf, size_t out_cap);

/// AArch64 NEON 4-wide i32 scan for matching streamId; returns index or -1 if not found.
int32_t yasvara_tv_find_stream_id(const int32_t* stream_ids, size_t len, int32_t target);

#ifdef __cplusplus
}
#endif
