/*
 * Copyright (C) 2026 The Yasvara Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

#ifndef YASVARA_KCPU_PARSER_H_
#define YASVARA_KCPU_PARSER_H_

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>
#include <sys/types.h>

#ifdef __cplusplus
extern "C" {
#endif

/**
 * Parses a `/proc/<pid>/task/<tid>/time_in_state` buffer in a single zero-alloc
 * pass, accumulating `time_ticks * jiffy_millis` directly into
 * `out_thread_cpu_times[idx]` and (when `is_selected` is true and
 * `out_selected_thread_cpu_times != NULL`) into
 * `out_selected_thread_cpu_times[idx]`.
 *
 * Cluster header lines (e.g. "cpu0", "policy0") and blank lines are skipped.
 * Returns the total number of frequency entries parsed, or -1 on invalid input.
 */
ssize_t yasvara_kcpu_parse_time_in_state(
        const uint8_t* buf,
        size_t len,
        uint64_t jiffy_millis,
        bool is_selected,
        uint64_t* out_thread_cpu_times,
        uint64_t* out_selected_thread_cpu_times,
        size_t freq_count);

/**
 * Extracts the thread `comm` name enclosed in `(...)` from a Linux
 * `/proc/<pid>/task/<tid>/stat` buffer (handling embedded spaces and nested
 * parentheses by locating the first '(' and last ')').
 *
 * Writes up to `out_cap - 1` bytes plus a NUL terminator when `out_comm != NULL`
 * and `out_cap > 0`. Returns the full byte length of `comm` (excluding NUL),
 * or -1 if the buffer is malformed.
 */
ssize_t yasvara_kcpu_extract_stat_comm(
        const uint8_t* stat_buf,
        size_t stat_len,
        uint8_t* out_comm,
        size_t out_cap);

/**
 * Checks whether the thread `comm` inside a `/proc/<pid>/task/<tid>/stat`
 * buffer starts with any of the provided `prefixes`.
 *
 * If `prefix_lens != NULL`, `prefix_lens[i]` gives the length of `prefixes[i]`.
 * If `prefix_lens == NULL`, each `prefixes[i]` is treated as NUL-terminated.
 */
bool yasvara_kcpu_stat_matches_prefix(
        const uint8_t* stat_buf,
        size_t stat_len,
        const uint8_t* const* prefixes,
        const size_t* prefix_lens,
        size_t prefix_count);

/**
 * Flattens one cluster's nanosecond CPU time-in-state slice into milliseconds
 * (`ns / 1_000_000`), writing into `out_ms[out_offset..]` up to `out_cap`.
 *
 * Returns `out_offset + cluster_len` so the caller can validate that the total
 * flattened frequency count matches `out_cap`.
 */
size_t yasvara_kcpu_flatten_cluster_ns_to_ms(
        const uint64_t* cluster_ns,
        size_t cluster_len,
        int64_t* out_ms,
        size_t out_offset,
        size_t out_cap);

/**
 * Accumulates `selected_ms[i]` into `all_ms[i]` for `0 <= i < count` in place.
 */
void yasvara_kcpu_accumulate_selected_ms(
        int64_t* all_ms,
        const int64_t* selected_ms,
        size_t count);

/**
 * Parses a MockCpuTimeInStateReader aggregation line formatted as:
 *   "aggKey:t0_0 t0_1 ...:t1_0 t1_1 ..."
 * in a single zero-alloc pass.
 *
 * - `out_agg_key`: receives parsed uint16_t aggregation key (if non-NULL).
 * - `out_times`: receives flattened uint64_t values up to `max_times` (may be NULL).
 * - `out_cluster_sizes`: receives per-cluster counts up to `max_clusters` (may be NULL).
 * - `out_cluster_count`: receives total number of clusters found (if non-NULL).
 *
 * Returns the total number of time values parsed, or -1 if malformed.
 */
ssize_t yasvara_kcpu_parse_mock_agg_line(
        const uint8_t* line,
        size_t line_len,
        uint16_t* out_agg_key,
        uint64_t* out_times,
        size_t max_times,
        size_t* out_cluster_sizes,
        size_t max_clusters,
        size_t* out_cluster_count);

#ifdef __cplusplus
}  // extern "C"
#endif

#endif  // YASVARA_KCPU_PARSER_H_
