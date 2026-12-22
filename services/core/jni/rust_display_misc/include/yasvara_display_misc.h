// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

#pragma once

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

/// Filters positive HDR output types (optionally requiring `adds_latency[i]`),
/// deduplicates via AArch64 NEON, sorts ascending, and writes into `out[0..out_cap]`.
/// Returns number of unique types written (capped at `out_cap`).
size_t yasvara_display_collect_unique_hdr_types(const int32_t* output_types,
                                                const bool* adds_latency,
                                                size_t len,
                                                bool require_latency,
                                                int32_t* out,
                                                size_t out_cap);

/// Copies `len` int32_t values via AArch64 NEON 4-wide vectors.
void yasvara_display_copy_i32_neon(int32_t* dst, const int32_t* src, size_t len);

/// Copies `len` uint64_t display IDs into int64_t buffer via AArch64 NEON 2-wide vectors.
void yasvara_display_copy_u64_to_i64(int64_t* dst, const uint64_t* src, size_t len);

/// Validates wall-clock `millis` and splits into `(out_sec, out_usec)`.
/// Returns false if `millis <= 0` or overflows `int64_t` seconds.
bool yasvara_clock_millis_to_timeval(int64_t millis, int64_t* out_sec, int64_t* out_usec);

#ifdef __cplusplus
}
#endif
