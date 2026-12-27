// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

#pragma once

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

// Creates a new off-heap URI observer radix trie engine. Returns 0 on failure.
uint64_t yasvara_co_create(void);

// Destroys an engine created by `yasvara_co_create`.
void yasvara_co_destroy(uint64_t engine);

// Inserts `(handle, user_id, notify_descendants)` at the URI path parsed from `uri_utf8`.
bool yasvara_co_insert(
    uint64_t engine,
    uint32_t handle,
    const uint8_t* uri_utf8,
    size_t uri_len,
    int32_t user_id,
    bool notify_descendants);

// Removes all registrations associated with `handle` in O(1) via the reverse index and prunes
// any empty ancestor nodes. Returns the number of slots removed (0 if absent/stale).
uint32_t yasvara_co_remove_handle(uint64_t engine, uint32_t handle);

// Collects matching observer handles for `uri_utf8`.
// Returns count written into `out_handles` (>= 0), or `-(required_cap)` if `out_cap` is too small.
int32_t yasvara_co_collect(
    uint64_t engine,
    const uint8_t* uri_utf8,
    size_t uri_len,
    int32_t target_user_id,
    uint32_t notify_flags,
    int32_t sender_handle,
    bool wants_self,
    int32_t* out_handles,
    int32_t out_cap);

// Returns total live non-root trie nodes (for `dumpsys content` diagnostics).
uint32_t yasvara_co_node_count(uint64_t engine);

#ifdef __cplusplus
}  // extern "C"
#endif
