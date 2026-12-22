// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

#pragma once

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

typedef struct YasvaraAnrHeapConfig {
    uint32_t max_timers;  // e.g. 4096
    uint32_t table_cap;   // power of 2, >= max_timers * 2
} YasvaraAnrHeapConfig;

typedef struct YasvaraAnrEntry {
    int64_t scheduled_ns;
    uint64_t service_ptr;
    uint32_t timer_id;
    uint32_t _pad;
} YasvaraAnrEntry;

#ifdef __cplusplus
static_assert(sizeof(YasvaraAnrHeapConfig) == 8, "YasvaraAnrHeapConfig size");
static_assert(sizeof(YasvaraAnrEntry) == 24, "YasvaraAnrEntry size");
static_assert(alignof(YasvaraAnrEntry) == 8, "YasvaraAnrEntry align");
#else
_Static_assert(sizeof(YasvaraAnrHeapConfig) == 8, "YasvaraAnrHeapConfig size");
_Static_assert(sizeof(YasvaraAnrEntry) == 24, "YasvaraAnrEntry size");
#endif

void yasvara_anr_timer_abi_sizes(size_t out[4]);

size_t yasvara_anr_heap_bytes(const YasvaraAnrHeapConfig* cfg);

int32_t yasvara_anr_heap_init(
    uint8_t* arena,
    size_t arena_len,
    const YasvaraAnrHeapConfig* cfg);

int32_t yasvara_anr_heap_insert(
    uint8_t* arena,
    size_t arena_len,
    int64_t scheduled_ns,
    uint32_t timer_id,
    uint64_t service_ptr);

bool yasvara_anr_heap_remove(
    uint8_t* arena,
    size_t arena_len,
    uint32_t timer_id);

uint32_t yasvara_anr_heap_remove_by_service(
    uint8_t* arena,
    size_t arena_len,
    uint64_t service_ptr);

uint32_t yasvara_anr_heap_len(const uint8_t* arena, size_t arena_len);

bool yasvara_anr_heap_peek_min(
    const uint8_t* arena,
    size_t arena_len,
    YasvaraAnrEntry* out_entry);

uint32_t yasvara_anr_heap_pop_expired(
    uint8_t* arena,
    size_t arena_len,
    int64_t now_ns,
    YasvaraAnrEntry* out_entries,
    uint32_t out_cap);

bool yasvara_anr_parse_schedstat_pair(
    const uint8_t* buf,
    size_t len,
    int64_t* out_cpu_time_ns,
    int64_t* out_cpu_delay_ns);

#ifdef __cplusplus
}
#endif
