/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */

#pragma once

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

/**
 * Parsed counters from cgroup v2 `memory.events` or `memory.events.local`.
 * Member names match the kernel keys verbatim.
 */
typedef struct YasvaraMemoryEvents {
    int64_t low;
    int64_t high;
    int64_t max;
    int64_t oom;
    int64_t oom_kill;
    int64_t oom_group_kill;
} YasvaraMemoryEvents;

/**
 * Parsed counters from cgroup v2 `memory.stat`.
 * `anon` and `shmem` are required for a valid parse; additional fields (`file`,
 * `kernel`, `slab`, `inactive_anon`, `active_anon`, `inactive_file`,
 * `active_file`) are populated when present and left at 0 otherwise.
 */
typedef struct YasvaraMemoryStat {
    int64_t anon;
    int64_t shmem;
    int64_t file;
    int64_t kernel;
    int64_t slab;
    int64_t inactive_anon;
    int64_t active_anon;
    int64_t inactive_file;
    int64_t active_file;
} YasvaraMemoryStat;

/**
 * Parse cgroup v2 `memory.events` / `memory.events.local` bytes without
 * allocating. Returns true iff all 6 counters (`low`, `high`, `max`, `oom`,
 * `oom_kill`, `oom_group_kill`) are present and valid signed 64-bit integers.
 */
bool yasvara_parse_memory_events(const uint8_t* data, size_t len,
                                 YasvaraMemoryEvents* out);

/**
 * Parse cgroup v2 `memory.stat` bytes without allocating. Returns true iff
 * both `anon` and `shmem` are present and valid signed 64-bit integers.
 */
bool yasvara_parse_memory_stat(const uint8_t* data, size_t len,
                               YasvaraMemoryStat* out);

/**
 * Parse a single-value cgroup v2 file such as `memory.current`,
 * `memory.swap.current`, `memory.high`, `memory.max`, or `memory.swap.max`.
 *
 * Accepts either the literal `"max"` (sets `*out_value = -1` and
 * `*out_is_max = true` if non-null) or a base-10 signed 64-bit integer
 * (sets `*out_value` and `*out_is_max = false`). Leading and trailing ASCII
 * whitespace is ignored. Returns false on empty, malformed, or overflowing
 * input (leaving `*out_value = 0` and `*out_is_max = false`).
 */
bool yasvara_parse_cgroup_limit(const uint8_t* data, size_t len,
                                int64_t* out_value, bool* out_is_max);

/**
 * Parse a cgroup v2 per-process directory name of the form `pid_<pid>` without
 * allocating. Returns true iff the name begins with `"pid_"` followed by a
 * valid base-10 32-bit signed integer.
 */
bool yasvara_parse_pid_dirname(const uint8_t* data, size_t len,
                               int32_t* out_pid);

#ifdef __cplusplus
}
#endif
