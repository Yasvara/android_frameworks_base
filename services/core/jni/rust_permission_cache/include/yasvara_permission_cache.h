// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

#pragma once

#include <stdbool.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

// Initializes the global off-heap wait-free permission cache singleton.
bool yasvara_perm_init(void);

// Returns the current global invalidation epoch (Acquire ordering).
uint64_t yasvara_perm_get_epoch(void);

// Atomically increments the global invalidation epoch via LSE `ldaddal`, invalidating all
// cached entries in O(1). Returns the new epoch.
uint64_t yasvara_perm_bump_epoch(void);

// Wait-free permission lookup for `(user_id, app_id, perm_id)`.
// Returns:  0 = GRANTED, -1 = DENIED, -2 = MISS.
int32_t yasvara_perm_check(int32_t user_id, int32_t app_id, int32_t perm_id);

// Epoch-guarded lock-free cache fill.
// `result`: 0 = GRANTED, -1 = DENIED. Silently dropped if `expected_epoch != current_epoch`.
void yasvara_perm_put_if_epoch(
    int32_t user_id,
    int32_t app_id,
    int32_t perm_id,
    int32_t result,
    uint64_t expected_epoch);

#ifdef __cplusplus
}  // extern "C"
#endif
