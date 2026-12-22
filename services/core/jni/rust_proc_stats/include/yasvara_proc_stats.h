// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

#pragma once

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

typedef struct YasvaraPidStat {
    uint64_t utime;
    uint64_t stime;
    uint64_t minflt;
    uint64_t majflt;
    int32_t ppid;
    uint32_t _pad;
} YasvaraPidStat;

typedef struct YasvaraProcStatTotals {
    uint64_t user;
    uint64_t nice;
    uint64_t system;
    uint64_t idle;
    uint64_t iowait;
    uint64_t irq;
    uint64_t softirq;
    uint64_t _reserved;
} YasvaraProcStatTotals;

typedef struct YasvaraProcArenaConfig {
    uint32_t max_pids;   // e.g. 2048
    uint32_t table_cap;  // power of 2, >= max_pids * 2
} YasvaraProcArenaConfig;

typedef struct YasvaraProcDelta {
    uint64_t d_utime;
    uint64_t d_stime;
    uint64_t d_minflt;
    uint64_t d_majflt;
} YasvaraProcDelta;

#ifdef __cplusplus
static_assert(sizeof(YasvaraPidStat) == 40, "YasvaraPidStat size");
static_assert(alignof(YasvaraPidStat) == 8, "YasvaraPidStat align");
static_assert(sizeof(YasvaraProcStatTotals) == 64, "YasvaraProcStatTotals size");
static_assert(alignof(YasvaraProcStatTotals) == 8, "YasvaraProcStatTotals align");
static_assert(sizeof(YasvaraProcArenaConfig) == 8, "YasvaraProcArenaConfig size");
static_assert(sizeof(YasvaraProcDelta) == 32, "YasvaraProcDelta size");
#else
_Static_assert(sizeof(YasvaraPidStat) == 40, "YasvaraPidStat size");
_Static_assert(sizeof(YasvaraProcStatTotals) == 64, "YasvaraProcStatTotals size");
_Static_assert(sizeof(YasvaraProcArenaConfig) == 8, "YasvaraProcArenaConfig size");
_Static_assert(sizeof(YasvaraProcDelta) == 32, "YasvaraProcDelta size");
#endif

/// Writes ABI parity pairs [size, align] for PidStat, ProcStatTotals, ArenaConfig, ProcDelta.
void yasvara_proc_stats_abi_sizes(size_t out[8]);

/// Parses `/proc/<pid>/stat` buffer using NEON reverse-`')'` scan + fast decimal parser.
/// Returns `true` on success.
bool yasvara_proc_stats_parse_pid_stat(
    const uint8_t* buf,
    size_t len,
    YasvaraPidStat* out_stat);

/// Parses `/proc/<pid>/schedstat` buffer (`<run_ns> <wait_ns> <slices>`).
/// Writes `<wait_ns>` to `*out_wait_ns`. Returns `true` on success.
bool yasvara_proc_stats_parse_schedstat(
    const uint8_t* buf,
    size_t len,
    uint64_t* out_wait_ns);

/// Parses the first `cpu ` aggregate line of `/proc/stat`.
/// Returns `true` on success.
bool yasvara_proc_stats_parse_proc_stat(
    const uint8_t* buf,
    size_t len,
    YasvaraProcStatTotals* out_totals);

/// Returns required 64-byte-aligned arena size in bytes, or 0 if invalid.
size_t yasvara_proc_stats_arena_bytes(const YasvaraProcArenaConfig* cfg);

/// Initializes a 64-byte-aligned PID delta SoA arena. Returns 0 on success.
int32_t yasvara_proc_stats_arena_init(
    uint8_t* arena,
    size_t arena_len,
    const YasvaraProcArenaConfig* cfg);

/// Inserts/updates `pid` with `(utime, stime, minflt, majflt)`, runs NEON `u64x2`
/// monotonic delta, and writes `out_delta`. Sets `*out_nonzero` if any delta > 0.
/// Returns 0 on success.
int32_t yasvara_proc_stats_diff_pid(
    uint8_t* arena,
    size_t arena_len,
    uint32_t pid,
    const YasvaraPidStat* cur,
    YasvaraProcDelta* out_delta,
    bool* out_nonzero);

/// Removes `pid` from the SoA arena (tombstone + O(1) slot recycle).
int32_t yasvara_proc_stats_remove_pid(
    uint8_t* arena,
    size_t arena_len,
    uint32_t pid);

#ifdef __cplusplus
}
#endif
