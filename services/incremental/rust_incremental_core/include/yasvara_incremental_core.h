// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

#ifndef YASVARA_INCREMENTAL_CORE_H_
#define YASVARA_INCREMENTAL_CORE_H_

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>
#include <sys/types.h>

#ifdef __cplusplus
extern "C" {
#endif

typedef struct {
    int32_t file_fd;
    int32_t page_index;
    int32_t compression;
    int32_t kind;
    uint32_t data_size;
    const char* data;
} YasvaraIncFsDataBlock;

bool yasvara_incfs_path_less(const uint8_t* l, size_t l_len, const uint8_t* r, size_t r_len);

bool yasvara_incfs_path_starts_with(const uint8_t* path, size_t path_len,
                                    const uint8_t* prefix, size_t prefix_len);

bool yasvara_incfs_path_relativize(const uint8_t* parent, size_t parent_len,
                                   const uint8_t* nested, size_t nested_len,
                                   size_t* out_offset, size_t* out_len);

void yasvara_incfs_path_prepare_component(const uint8_t* path, size_t len, bool trim_all,
                                          size_t* out_offset, size_t* out_len);

/* Returns: 0=empty, 1="/", 2=slice [out_offset..out_offset+out_len] */
uint8_t yasvara_incfs_path_basename(const uint8_t* path, size_t len,
                                    size_t* out_offset, size_t* out_len);

/* Returns: 0=empty, 1="/", 2=".", 3=slice [out_offset..out_offset+out_len] */
uint8_t yasvara_incfs_path_dirname(const uint8_t* path, size_t len,
                                   size_t* out_offset, size_t* out_len);

/* Returns normalized byte length, 0 for empty/invalid, or -1 if out_cap is insufficient. */
ssize_t yasvara_incfs_path_normalize(const uint8_t* base, size_t base_len,
                                     const uint8_t* path, size_t path_len,
                                     uint8_t* out, size_t out_cap);

bool yasvara_incfs_is_block_aligned(size_t size, size_t block_size);

size_t yasvara_incfs_count_blocks(size_t data_len, size_t block_size);

size_t yasvara_incfs_fill_data_blocks(YasvaraIncFsDataBlock* out_blocks, size_t max_blocks,
                                      int32_t file_fd, const char* data, size_t data_len,
                                      uint32_t block_size, int32_t compression, int32_t kind);

int64_t yasvara_incfs_sum_block_ranges_neon(const int32_t* begin_end_pairs, size_t num_ranges);

int32_t yasvara_incfs_from_binder_status(int32_t exception_code, int32_t ex_service_specific,
                                         int32_t service_specific_err, int32_t efault,
                                         int32_t eio);

uint32_t yasvara_incfs_crc32c(const uint8_t* data, size_t len);

#ifdef __cplusplus
}
#endif

#endif  // YASVARA_INCREMENTAL_CORE_H_
