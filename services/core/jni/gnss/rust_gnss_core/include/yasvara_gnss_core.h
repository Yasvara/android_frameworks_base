// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

#ifndef YASVARA_GNSS_CORE_H_
#define YASVARA_GNSS_CORE_H_

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

size_t yasvara_gnss_or_flags_neon(uint32_t* flags, size_t len, uint32_t extra_flag);

uint32_t yasvara_gnss_merge_elapsed_realtime_flags(
        uint32_t sv_flag,
        uint32_t ert_flags,
        uint32_t ert_has_ts,
        uint32_t ert_has_unc,
        uint32_t sv_has_ts,
        uint32_t sv_has_unc);

size_t yasvara_gnss_copy_i32_neon(int32_t* dst, const int32_t* src, size_t len);

size_t yasvara_gnss_copy_f64_neon(double* dst, const double* src, size_t len);

bool yasvara_gnss_validate_antenna_grid(int32_t num_rows, int32_t num_cols);

bool yasvara_gnss_nmea_checksum_ok(const uint8_t* nmea, size_t len);

uint32_t yasvara_gnss_crc32c(const uint8_t* data, size_t len);

#ifdef __cplusplus
}
#endif

#endif  // YASVARA_GNSS_CORE_H_
