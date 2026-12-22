// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

#pragma once

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

typedef struct YasvaraCpuStatsConfig {
    uint32_t max_uids;     // e.g. 1024
    uint32_t state_count;  // actual brackets / scaling steps (<= state_stride)
    uint32_t state_stride; // rounded up to multiple of 8 u64s (64B cache line align)
    uint32_t table_cap;    // power of 2, >= max_uids * 2
} YasvaraCpuStatsConfig;

typedef struct YasvaraUidBucket {
    uint32_t uid;          // 0xFFFFFFFF = EMPTY, 0xFFFFFFFE = TOMBSTONE
    uint32_t row_idx;      // index into SoA arrays
} YasvaraUidBucket;

typedef struct YasvaraCpuStatsHeader {
    uint32_t magic;            // 0x59435055 ('YCPU')
    uint32_t version;          // 1
    uint32_t max_uids;
    uint32_t state_count;
    uint32_t state_stride;
    uint32_t table_cap;
    uint32_t table_mask;
    uint32_t live_count;
    uint32_t tombstone_count;
    uint32_t free_top;
    uint32_t high_water_row;
    uint32_t _reserved0;
    uint64_t epoch;
    uint64_t _reserved1;
} YasvaraCpuStatsHeader;

#ifdef __cplusplus
static_assert(sizeof(YasvaraCpuStatsConfig) == 16, "YasvaraCpuStatsConfig size");
static_assert(alignof(YasvaraCpuStatsConfig) == 4, "YasvaraCpuStatsConfig align");
static_assert(sizeof(YasvaraUidBucket) == 8, "YasvaraUidBucket size");
static_assert(alignof(YasvaraUidBucket) == 4, "YasvaraUidBucket align");
static_assert(sizeof(YasvaraCpuStatsHeader) == 64, "YasvaraCpuStatsHeader size");
static_assert(alignof(YasvaraCpuStatsHeader) == 8, "YasvaraCpuStatsHeader align");
#else
_Static_assert(sizeof(YasvaraCpuStatsConfig) == 16, "YasvaraCpuStatsConfig size");
_Static_assert(sizeof(YasvaraUidBucket) == 8, "YasvaraUidBucket size");
_Static_assert(sizeof(YasvaraCpuStatsHeader) == 64, "YasvaraCpuStatsHeader size");
#endif

typedef enum YasvaraCpuStatsStatus {
    YASVARA_CPU_STATUS_OK = 0,
    YASVARA_CPU_STATUS_TRUNCATED = 1,
    YASVARA_CPU_STATUS_NULL = 2,
    YASVARA_CPU_STATUS_INVALID_ARG = 3,
    YASVARA_CPU_STATUS_TABLE_FULL = 4,
    YASVARA_CPU_STATUS_CORRUPT_HEADER = 5,
    YASVARA_CPU_STATUS_OUT_OF_BOUNDS = 6,
} YasvaraCpuStatsStatus;

/// Writes ABI parity pairs into `out[0..6]`:
/// [0,1] Config (size, align), [2,3] Bucket (size, align), [4,5] Header (size, align).
void yasvara_cpu_stats_abi_sizes(size_t out[6]);

/// Returns required arena byte size (64-byte aligned) for `cfg`, or 0 if invalid/overflow.
size_t yasvara_cpu_stats_arena_bytes(const YasvaraCpuStatsConfig* cfg);

/// Initializes a caller-provided 64-byte-aligned arena of length `arena_len`.
int32_t yasvara_cpu_stats_init(
    uint8_t* arena,
    size_t arena_len,
    const YasvaraCpuStatsConfig* cfg);

/// Division-free ns -> ms conversion (`x / 1_000_000`) for `len` u64 elements.
void yasvara_cpu_stats_ns_to_ms(
    const uint64_t* src_ns,
    uint64_t* dst_ms,
    size_t len);

/// Hand-written NEON monotonic delta (`delta = cur > prev ? cur - prev : 0`),
/// updating `prev[i] = cur[i]` in-place. Returns `true` if any delta is non-zero.
bool yasvara_cpu_stats_monotonic_delta(
    const uint64_t* cur,
    uint64_t* prev_inout,
    uint64_t* delta_out,
    size_t len,
    uint64_t* out_total);

/// Combines `src_ns[0..step_count]` into `out_brackets_ms[0..bracket_count]` using
/// `bracket_map[0..step_count]` (with division-free ns->ms conversion).
/// Note: adds into `out_brackets_ms` (caller zeroes before first cluster).
int32_t yasvara_cpu_stats_combine_ns_chunk(
    const uint64_t* src_ns,
    size_t chunk_len,
    const int32_t* bracket_map,
    size_t map_len,
    size_t step_offset,
    uint64_t* out_brackets_ms,
    size_t bracket_count);

/// Looks up or inserts `uid` in the native SoA arena (ARMv8 CRC32 hash), runs NEON
/// monotonic delta against stored `last_times[uid]`, updates `last_times[uid]` in-place,
/// and writes `delta_out[0..state_count]` (clamped >= 0).
/// Sets `*out_any_nonzero = true` iff at least one state had a positive delta.
int32_t yasvara_cpu_stats_diff_uid(
    uint8_t* arena,
    size_t arena_len,
    uint32_t uid,
    const uint64_t* cur_ms,
    size_t state_count,
    int64_t* delta_out,
    bool* out_any_nonzero);

/// Removes a single UID (tombstone + O(1) row recycle).
int32_t yasvara_cpu_stats_remove_uid(
    uint8_t* arena,
    size_t arena_len,
    uint32_t uid);

/// Removes all UIDs in inclusive range `[start_uid, end_uid]`.
int32_t yasvara_cpu_stats_remove_uids_in_range(
    uint8_t* arena,
    size_t arena_len,
    uint32_t start_uid,
    uint32_t end_uid);

/// Clears all entries and resets tombstones/freelist without releasing the arena.
int32_t yasvara_cpu_stats_clear(uint8_t* arena, size_t arena_len);

/// Reads current `live_count` and `tombstone_count` for telemetry/tests.
int32_t yasvara_cpu_stats_stats(
    const uint8_t* arena,
    size_t arena_len,
    uint32_t* out_live,
    uint32_t* out_tombstones);

/// Hand-written NEON ASCII parser for `/proc/.../time_in_state` (`<freq_khz> <ticks_10ms>\n`).
/// Skips non-digit header lines (e.g. `cpu0`). Multiplies ticks by 10 to produce ms.
/// Returns number of `(freq, time_ms)` pairs parsed (up to `max_entries`).
size_t yasvara_cpu_stats_parse_time_in_state(
    const uint8_t* buf,
    size_t buf_len,
    uint64_t* out_freqs_khz,
    uint64_t* out_times_ms,
    size_t max_entries);

#ifdef __cplusplus
}
#endif
