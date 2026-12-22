// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

#pragma once

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

#define YASVARA_BQ_FLAG_URGENT ((uint8_t)0x01u)
#define YASVARA_BQ_FLAG_WARM   ((uint8_t)0x02u)

typedef struct YasvaraBroadcastHeapConfig {
    uint32_t max_queues;  // e.g. 1024
    uint32_t table_cap;   // power of 2, >= max_queues * 2
} YasvaraBroadcastHeapConfig;

#ifdef __cplusplus
static_assert(sizeof(YasvaraBroadcastHeapConfig) == 8, "YasvaraBroadcastHeapConfig size");
static_assert(alignof(YasvaraBroadcastHeapConfig) == 4, "YasvaraBroadcastHeapConfig align");
#else
_Static_assert(sizeof(YasvaraBroadcastHeapConfig) == 8, "YasvaraBroadcastHeapConfig size");
#endif

/// Writes ABI parity pairs [size, align] for YasvaraBroadcastHeapConfig.
void yasvara_broadcast_queue_abi_sizes(size_t out[2]);

/// Returns required 64-byte-aligned arena bytes, or 0 if config is invalid.
size_t yasvara_broadcast_heap_bytes(const YasvaraBroadcastHeapConfig* cfg);

/// Initializes a 64-byte-aligned indexed min-heap + CRC32C lookup arena. Returns 0 on success.
int32_t yasvara_broadcast_heap_init(
    uint8_t* arena,
    size_t arena_len,
    const YasvaraBroadcastHeapConfig* cfg);

/// Inserts or updates `queue_id` with `runnable_at` key and `flags`. Returns 0 on success.
int32_t yasvara_broadcast_heap_upsert(
    uint8_t* arena,
    size_t arena_len,
    uint32_t queue_id,
    int64_t runnable_at,
    uint8_t flags);

/// Removes `queue_id` from the min-heap in O(log N). Returns 0 on success.
int32_t yasvara_broadcast_heap_remove(
    uint8_t* arena,
    size_t arena_len,
    uint32_t queue_id);

/// Returns current number of runnable queues in the heap.
uint32_t yasvara_broadcast_heap_len(const uint8_t* arena, size_t arena_len);

/// Peeks the minimum `runnable_at` queue_id in O(1), or returns -1 if empty.
int32_t yasvara_broadcast_heap_peek_min(
    const uint8_t* arena,
    size_t arena_len,
    int64_t* out_runnable_at,
    uint8_t* out_flags);

/// Hand-written AArch64 NEON 16-wide urgent-flag scanner.
/// Finds the urgent (`FLAG_URGENT`) queue with minimum `runnable_at`.
/// Returns queue_id >= 0, or -1 if no urgent queue exists in the heap.
int32_t yasvara_broadcast_heap_find_min_urgent(
    const uint8_t* arena,
    size_t arena_len,
    int64_t* out_runnable_at);

/// ARMv8 CRC32C `(uid, name_hash) -> queue_id` table insert/update. Returns 0 on success.
int32_t yasvara_broadcast_uid_table_put(
    uint8_t* arena,
    size_t arena_len,
    uint32_t uid,
    uint32_t name_hash,
    uint32_t queue_id);

/// ARMv8 CRC32C `(uid, name_hash) -> queue_id` table lookup. Returns queue_id >= 0, or -1 if absent.
int32_t yasvara_broadcast_uid_table_get(
    const uint8_t* arena,
    size_t arena_len,
    uint32_t uid,
    uint32_t name_hash);

/// ARMv8 CRC32C `(uid, name_hash)` table remove (tombstone). Returns 0 on success.
int32_t yasvara_broadcast_uid_table_remove(
    uint8_t* arena,
    size_t arena_len,
    uint32_t uid,
    uint32_t name_hash);

#ifdef __cplusplus
}
#endif
