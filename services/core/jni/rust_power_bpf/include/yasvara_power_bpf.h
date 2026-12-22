// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0
#pragma once

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

// Mirrors bpf_wattson.h `struct process_key`
typedef struct YasvaraWattsonKey {
    uint32_t tgid;
    uint64_t start_time;
} YasvaraWattsonKey;

// Mirrors bpf_wattson.h `struct process_attribution`
typedef struct YasvaraWattsonAttrib {
    uint64_t duration;
    uint64_t energy;
} YasvaraWattsonAttrib;

// Mirrors BpfMapKeyType in BpfMapReader.h
#define YASVARA_BPF_KEY_INFER  (-1)
#define YASVARA_BPF_KEY_INT32  0
#define YASVARA_BPF_KEY_INT64  1
#define YASVARA_BPF_KEY_STRING 2
#define YASVARA_BPF_KEY_NO_KEY 3

typedef struct YasvaraBpfMapSpec {
    int32_t resolved_key_type;
    uint32_t num_buckets;
    bool valid;
} YasvaraBpfMapSpec;

// Wattson PowerAttributionService: NEON per-CPU u64x2 reduction + (key, energy, duration) flatten
size_t yasvara_wattson_reduce_batch(
        const YasvaraWattsonKey* keys,
        const YasvaraWattsonAttrib* values_flat,
        size_t batch_count,
        size_t max_cpus,
        int64_t* out_triples);

// Wattson PowerAttributionService: zero-alloc CPU-to-policy deduplicate/sort/remap
void yasvara_wattson_compress_topology(
        const int32_t* cpu_to_policy,
        size_t num_cpus,
        size_t max_policies,
        uint8_t* out_cpu_to_policy);

// HardwarePropertiesManagerService: NEON 4-lane float NaN -> undefined_temp sanitizer
void yasvara_hwprops_finalize_temps(
        const float* in_temps,
        size_t len,
        float undefined_temp,
        float* out_temps);

// BpfMapReader: validate key/value sizes and infer key type
YasvaraBpfMapSpec yasvara_bpf_validate_and_infer_key(
        uint32_t key_size,
        uint32_t value_size,
        uint32_t bucket_size,
        int32_t requested_key_type,
        uint32_t max_entries);

// BpfMapReader: NEON 16-byte NUL-terminated string length scan
size_t yasvara_bpf_strnlen(const uint8_t* ptr, size_t max_len);

// PowerStatsService: NEON 4-lane PowerEntity ID search (-1 if not found)
int32_t yasvara_power_stats_find_entity_idx(
        const int32_t* entity_ids,
        size_t len,
        int32_t target_id);

// PowerStatsService: NEON 4-lane i32 -> u32 copy + ARMv8 CRC32C fingerprint
uint32_t yasvara_power_stats_copy_u32_ids(
        const int32_t* src,
        size_t len,
        uint32_t* dst);

#ifdef __cplusplus
}
#endif
