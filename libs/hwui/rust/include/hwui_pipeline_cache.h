/*
 * Copyright (C) 2026 The Android Open Source Project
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

#pragma once

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

typedef struct HwuiPipelineCacheStore HwuiPipelineCacheStore;

typedef struct HwuiPipelineCacheLoaded {
    const uint8_t* key_ptr;
    size_t key_len;
    const uint8_t* data_ptr;
    size_t data_len;
    void* release_ctx;
} HwuiPipelineCacheLoaded;

typedef struct HwuiPipelineCacheStats {
    size_t size_bytes;
    uint64_t file_open_failed_count;
    uint64_t file_write_failed_count;
    uint64_t zero_byte_write_count;
    uint64_t partial_write_count;
} HwuiPipelineCacheStats;

// Loads and validates a pipeline cache file into an owned heap buffer.
// On success, returns true and populates `out`. The caller MUST eventually
// release `out->release_ctx` via `hwui_vk_rs_pipeline_cache_release_buffer`.
bool hwui_vk_rs_pipeline_cache_load(const char* path, HwuiPipelineCacheLoaded* out);

// Releases the owned buffer allocated by `hwui_vk_rs_pipeline_cache_load`.
// Safe to call with NULL.
void hwui_vk_rs_pipeline_cache_release_buffer(void* release_ctx);

// Creates a background atomic writer for `path` with write coalescing throttled
// by `throttle_ms` milliseconds. Returns NULL if `path` is NULL or empty.
HwuiPipelineCacheStore* hwui_vk_rs_pipeline_cache_store_create(const char* path,
                                                               uint64_t throttle_ms);

// Schedules an asynchronous atomic write of `(key, data)`. Rapid calls within
// the throttle window coalesce so only the latest snapshot is written.
void hwui_vk_rs_pipeline_cache_store_schedule(HwuiPipelineCacheStore* store,
                                              const uint8_t* key_ptr, size_t key_len,
                                              const uint8_t* data_ptr, size_t data_len);

// Immediately flushes any pending scheduled write and blocks until it completes.
void hwui_vk_rs_pipeline_cache_store_flush(HwuiPipelineCacheStore* store);

// Copies current atomic writer statistics into `out`.
void hwui_vk_rs_pipeline_cache_store_get_stats(const HwuiPipelineCacheStore* store,
                                               HwuiPipelineCacheStats* out);

// Stops the background writer thread, joins it, and frees `store`.
// Safe to call with NULL.
void hwui_vk_rs_pipeline_cache_store_destroy(HwuiPipelineCacheStore* store);

// ARMv8.2 NEON 4-wide 64-bit pointer scanner for flat HWUI pinned image tables.
// Returns the first matching index in `ptrs[0..len]`, or -1 if absent.
int32_t hwui_vk_rs_neon_find_ptr_u64(const uintptr_t* ptrs, size_t len, uintptr_t needle);

#ifdef __cplusplus
}  // extern "C"
#endif
