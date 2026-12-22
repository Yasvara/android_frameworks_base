// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

#pragma once

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

typedef struct YasvaraByteSlice {
    const uint8_t* ptr;
    size_t len;
} YasvaraByteSlice;

#ifdef __cplusplus
static_assert(sizeof(YasvaraByteSlice) == 16, "YasvaraByteSlice size");
#else
_Static_assert(sizeof(YasvaraByteSlice) == 16, "YasvaraByteSlice size");
#endif

void yasvara_battery_stats_abi_sizes(size_t out[2]);

/// Zero-alloc AArch64 NEON 16-byte-wide wakeup-reason joiner with `:` delimiter.
/// Always NUL-terminates `out_buf` when `out_cap > 0` and returns written length (excluding NUL).
size_t yasvara_battery_join_wakeup_reasons(
    const YasvaraByteSlice* parts,
    size_t num_parts,
    uint8_t* out_buf,
    size_t out_cap);

/// AArch64 NEON `u64x2` bounds check: returns true iff `timestamp <= INT64_MAX && energy <= INT64_MAX`.
bool yasvara_battery_rail_sample_valid(uint64_t timestamp, uint64_t energy);

/// ARMv8 CRC32C rail index hash.
uint32_t yasvara_battery_rail_hash(uint32_t rail_index);

#ifdef __cplusplus
}
#endif
