// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

#pragma once

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

// Exact AOSP IntentFilter match score & error constants
#define YASVARA_IR_MATCH_CATEGORY_EMPTY 0x00100000
#define YASVARA_IR_MATCH_CATEGORY_SCHEME 0x00200000
#define YASVARA_IR_MATCH_CATEGORY_HOST 0x00300000
#define YASVARA_IR_MATCH_CATEGORY_PORT 0x00400000
#define YASVARA_IR_MATCH_CATEGORY_PATH 0x00500000
#define YASVARA_IR_MATCH_CATEGORY_SSP 0x00580000
#define YASVARA_IR_MATCH_CATEGORY_TYPE 0x00600000
#define YASVARA_IR_MATCH_ADJUSTMENT_NORMAL 0x00008000

#define YASVARA_IR_NO_MATCH_TYPE (-1)
#define YASVARA_IR_NO_MATCH_DATA (-2)
#define YASVARA_IR_NO_MATCH_ACTION (-3)
#define YASVARA_IR_NO_MATCH_CATEGORY (-4)
#define YASVARA_IR_NO_MATCH_EXTRAS (-5)

typedef struct YasvaraByteSlice {
    const uint8_t* ptr;
    size_t len;
    bool present;  // Distinguishes null (false) from empty string "" (true, len=0)
} YasvaraByteSlice;

typedef struct YasvaraIntentQuery {
    YasvaraByteSlice action;
    YasvaraByteSlice resolved_type;
    YasvaraByteSlice scheme;
    YasvaraByteSlice host;
    YasvaraByteSlice path;
    YasvaraByteSlice ssp;
    YasvaraByteSlice query;
    YasvaraByteSlice fragment;
    const YasvaraByteSlice* categories;
    size_t category_count;
    int32_t port;
    bool has_data_uri;
    bool default_only;
} YasvaraIntentQuery;

// Builds an immutable Arc<ResolverSnapshot> from a flat binary wire stream.
// Returns opaque non-zero handle on success, 0 on error.
uint64_t yasvara_ir_build_snapshot(const uint8_t* wire_ptr, size_t wire_len);

// Increments Arc reference count in O(1) for zero-copy ComponentResolverSnapshot sharing.
uint64_t yasvara_ir_clone_snapshot(uint64_t handle);

// Releases one Arc reference. Safe to call with handle == 0.
void yasvara_ir_release_snapshot(uint64_t handle);

// Executes zero-allocation intent matching against the immutable snapshot.
// Writes packed [filterIdx0, matchScore0, filterIdx1, matchScore1, ...] into `out_pairs`.
// Returns total number of int32 elements required (`2 * matchCount`). If return value > out_cap_i32,
// `out_pairs` was filled up to `(out_cap_i32 & ~1)` and caller may grow buffer and re-query.
// Returns -1 on invalid handle/query.
int32_t yasvara_ir_query(
    uint64_t handle,
    const YasvaraIntentQuery* query,
    int32_t* out_pairs,
    size_t out_cap_i32);

// Diagnostic stats for verification/logging.
void yasvara_ir_snapshot_stats(
    uint64_t handle, uint32_t* out_filter_count, uint32_t* out_slab_bytes);

#ifdef __cplusplus
}
#endif
