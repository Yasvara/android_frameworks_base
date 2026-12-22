// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

#pragma once

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

/// Evaluates `count` PSI epoll events (`event_masks[i]`, `levels[i]`).
/// Returns highest pressure level >= 0, or -1 if any event has `(err_hup_mask)` set.
int32_t yasvara_psi_eval_events(
    const uint32_t* event_masks,
    const uint32_t* levels,
    size_t count,
    uint32_t err_hup_mask);

/// Packs binder freeze flags from `sync_received` and `async_received` into Android's
/// `SYNC_RECEIVED_WHILE_FROZEN | ASYNC_RECEIVED_WHILE_FROZEN | TXNS_PENDING_WHILE_FROZEN`.
int32_t yasvara_freezer_pack_binder_info(uint32_t sync_received, uint32_t async_received);

/// Returns true iff `state_byte` is valid cgroup.freeze ASCII `'0'` or `'1'`.
bool yasvara_freezer_validate_state_byte(uint8_t state_byte);

/// AArch64 NEON `vceqq_u32` + `vminvq_u32` batch check: returns true iff all `types[0..count]`
/// equal `expected_type`.
bool yasvara_oom_validate_event_types(
    const uint32_t* types,
    size_t count,
    uint32_t expected_type);

#ifdef __cplusplus
}
#endif
