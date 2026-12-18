/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */

#pragma once

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>
#include <sys/uio.h>

#ifdef __cplusplus
extern "C" {
#endif

#define YASVARA_COMPACT_ACTION_FILE_FLAG 1
#define YASVARA_COMPACT_ACTION_ANON_FLAG 2

#define YASVARA_VMA_ADVICE_NONE (-1)
#define YASVARA_VMA_ADVICE_COLD 20    /* MADV_COLD */
#define YASVARA_VMA_ADVICE_PAGEOUT 21 /* MADV_PAGEOUT */

#define YASVARA_PROT_READ 0x1u
#define YASVARA_PROT_WRITE 0x2u
#define YASVARA_PROT_EXEC 0x4u

typedef struct YasvaraVmaRange {
    uint64_t start;
    uint64_t end;
} YasvaraVmaRange;

typedef struct YasvaraVmaBatchCursor {
    size_t current_index;
    uint64_t current_offset;
} YasvaraVmaBatchCursor;

typedef struct YasvaraVmaBatch {
    size_t offset;
    size_t count;
    uint64_t total_bytes;
} YasvaraVmaBatch;

typedef struct YasvaraMapsClassifyResult {
    size_t pageout_count;
    size_t cold_count;
    bool ok;
} YasvaraMapsClassifyResult;

typedef struct YasvaraSmapsRollup {
    uint64_t rss_kb;
    uint64_t pss_kb;
    uint64_t shared_clean_kb;
    uint64_t shared_dirty_kb;
    uint64_t private_clean_kb;
    uint64_t private_dirty_kb;
    uint64_t swap_kb;
    uint64_t swap_pss_kb;
    bool ok;
} YasvaraSmapsRollup;

/*
 * Classifies a VMA for process_madvise compaction.
 * Returns YASVARA_VMA_ADVICE_PAGEOUT, YASVARA_VMA_ADVICE_COLD, or YASVARA_VMA_ADVICE_NONE.
 */
int yasvara_vma_get_advice(int compaction_flags, uint16_t vma_flags, uint64_t inode,
                           bool is_shared);

/*
 * Populates the next batch of struct iovec entries from source_vmas starting at cursor.
 * Returns true if a non-empty batch was produced, false when exhausted or invalid.
 */
bool yasvara_vma_next_batch(const YasvaraVmaRange* source_vmas, size_t source_len,
                            YasvaraVmaBatchCursor* cursor, struct iovec* dest_iovecs,
                            size_t dest_cap, size_t max_vmas_per_batch,
                            uint64_t max_bytes_per_batch, YasvaraVmaBatch* out_batch);

/*
 * Consumes up to bytes_to_consume bytes from batch, advancing batch->offset and
 * partially adjusting dest_iovecs[batch->offset] if a VMA is only partially consumed.
 * Returns the exact number of bytes consumed.
 */
uint64_t yasvara_vma_consume_batch(struct iovec* dest_iovecs, size_t dest_cap,
                                   YasvaraVmaBatch* batch, uint64_t bytes_to_consume);

/*
 * Single-pass zero-alloc parser for /proc/<pid>/maps contents that classifies VMAs
 * directly into pageout_out and cold_out range arrays.
 * Always reports the total matched counts in the returned struct so the caller can
 * grow buffers and re-parse without re-reading /proc if either count exceeds capacity.
 */
YasvaraMapsClassifyResult yasvara_parse_maps_and_classify(const uint8_t* maps_buf, size_t maps_len,
                                                          int compaction_flags,
                                                          YasvaraVmaRange* pageout_out,
                                                          size_t pageout_cap,
                                                          YasvaraVmaRange* cold_out,
                                                          size_t cold_cap);

/*
 * Zero-alloc parser for /proc/<pid>/smaps_rollup contents (values in kB).
 */
YasvaraSmapsRollup yasvara_parse_smaps_rollup(const uint8_t* buf, size_t len);

#ifdef __cplusplus
}
#endif
