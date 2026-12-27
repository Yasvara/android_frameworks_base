// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

#pragma once

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

// Standard Android 17 AppOps constants
#define YASVARA_APPOPS_NUM_OPS 183
#define YASVARA_APPOPS_MODE_ALLOWED 0
#define YASVARA_APPOPS_MODE_IGNORED 1
#define YASVARA_APPOPS_MODE_ERRORED 2
#define YASVARA_APPOPS_MODE_DEFAULT 3
#define YASVARA_APPOPS_MODE_FOREGROUND 4
#define YASVARA_APPOPS_MODE_MISS (-1)

#define YASVARA_APPOPS_STATUS_OK 0
#define YASVARA_APPOPS_STATUS_INVALID (-1)
#define YASVARA_APPOPS_STATUS_FULL (-2)

// Engine lifecycle & configuration
bool yasvara_appops_init(void);
void yasvara_appops_set_default_modes(const uint8_t* defaults, size_t len);
void yasvara_appops_set_resettable_ops(const uint8_t* resettable_flags, size_t len);
void yasvara_appops_set_restriction_mask(uint64_t mask0, uint64_t mask1, uint64_t mask2);
bool yasvara_appops_is_op_restricted(int32_t op);

// Epoch coherency
uint64_t yasvara_appops_get_epoch(void);
uint64_t yasvara_appops_bump_epoch(void);

// Wait-free hot-path mode lookups (zero mutex, zero heap alloc)
int32_t yasvara_appops_check_uid_mode(uint32_t uid, int32_t op);
int32_t yasvara_appops_check_pkg_mode(
    uint32_t user_or_uid, const uint8_t* pkg_ptr, size_t pkg_len, int32_t op);
int32_t yasvara_appops_check_op(
    uint32_t uid, uint32_t user_id, const uint8_t* pkg_ptr, size_t pkg_len, int32_t op);

// Epoch-guarded cache fills & direct mutations
void yasvara_appops_put_uid_mode_if_epoch(
    uint32_t uid, int32_t op, int32_t mode, uint64_t expected_epoch);
void yasvara_appops_put_pkg_mode_if_epoch(
    uint32_t user_or_uid,
    const uint8_t* pkg_ptr,
    size_t pkg_len,
    int32_t op,
    int32_t mode,
    uint64_t expected_epoch);
void yasvara_appops_set_uid_mode(uint32_t uid, int32_t op, int32_t mode);
void yasvara_appops_set_pkg_mode(
    uint32_t user_or_uid, const uint8_t* pkg_ptr, size_t pkg_len, int32_t op, int32_t mode);
void yasvara_appops_remove_uid(uint32_t uid);
void yasvara_appops_remove_pkg(uint32_t user_or_uid, const uint8_t* pkg_ptr, size_t pkg_len);
void yasvara_appops_reset_all_modes(void);

// Wait-free package verification cache (eliminates synchronized(this) + PVR alloc)
int32_t yasvara_appops_verify_cache_check(
    uint32_t uid,
    const uint8_t* pkg_ptr,
    size_t pkg_len,
    const uint8_t* tag_ptr,
    size_t tag_len);
void yasvara_appops_verify_cache_put(
    uint32_t uid,
    const uint8_t* pkg_ptr,
    size_t pkg_len,
    const uint8_t* tag_ptr,
    size_t tag_len,
    uint32_t flags,
    uint64_t expected_epoch);
void yasvara_appops_verify_cache_invalidate_uid(uint32_t uid);
void yasvara_appops_verify_cache_invalidate_pkg(
    uint32_t uid, const uint8_t* pkg_ptr, size_t pkg_len);

// Interning & hashing for AttributedOp off-heap event ring
uint32_t yasvara_appops_intern_pkg(const uint8_t* pkg_ptr, size_t pkg_len);
uint64_t yasvara_appops_hash_tag(const uint8_t* tag_ptr, size_t tag_len);

// Combined fast-path noteOp: checks mode + updates off-heap EventSlot in one call.
// Returns packed jlong: bits 0..7 = mode (or 0xFF on miss), bits 8..15 = status flags.
int64_t yasvara_appops_note_op(
    uint32_t uid,
    uint32_t user_id,
    const uint8_t* pkg_ptr,
    size_t pkg_len,
    const uint8_t* tag_ptr,
    size_t tag_len,
    int32_t op,
    int32_t switch_op,
    int32_t uid_state,
    int32_t op_flags,
    int64_t note_time_ms,
    int64_t duration_ms,
    int32_t count);

// Off-heap AttributedOp timestamp & reject ring buffer operations
int32_t yasvara_appops_record_access(
    uint32_t uid,
    uint32_t pkg_id,
    uint64_t tag_hash,
    int32_t op,
    int32_t uid_state,
    int32_t op_flags,
    int64_t note_time_ms,
    int64_t duration_ms,
    int32_t count,
    bool force_overwrite);
int32_t yasvara_appops_record_reject(
    uint32_t uid,
    uint32_t pkg_id,
    uint64_t tag_hash,
    int32_t op,
    int32_t uid_state,
    int32_t op_flags,
    int64_t note_time_ms,
    int32_t count);

// Flush active buckets indicated by `bucket_mask` into `out_packed` (5 int64s per entry:
// [uid_state_and_flags, access_time, access_duration, reject_time, present_bits]).
// Returns number of flushed entries (each occupying 5 int64 elements in out_packed).
int32_t yasvara_appops_flush_events(
    uint32_t uid,
    uint32_t pkg_id,
    uint64_t tag_hash,
    int32_t op,
    uint64_t bucket_mask,
    int64_t* out_packed,
    size_t out_cap_i64);

// Merge all buckets in `src_bucket_mask` from src_tag_hash into dst_tag_hash (keeping max time).
// Returns updated dst_bucket_mask.
uint64_t yasvara_appops_merge_events(
    uint32_t uid,
    uint32_t pkg_id,
    uint64_t dst_tag_hash,
    uint64_t dst_bucket_mask,
    uint64_t src_tag_hash,
    uint64_t src_bucket_mask,
    int32_t op);

void yasvara_appops_evict_pkg_events(uint32_t uid, uint32_t pkg_id);
void yasvara_appops_evict_uid_events(uint32_t uid);

#ifdef __cplusplus
}
#endif
