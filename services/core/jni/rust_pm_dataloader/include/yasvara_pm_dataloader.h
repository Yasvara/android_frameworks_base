// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

#pragma once

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

#define YASVARA_PM_HEADER_SIZE 10
#define YASVARA_PM_COMMAND_SIZE 12
#define YASVARA_PM_FILE_ID_SIZE 16
#define YASVARA_PM_FILE_SET_CAPACITY 512

#define YASVARA_PM_HDR_OK 0
#define YASVARA_PM_HDR_STOP 1
#define YASVARA_PM_HDR_INVALID -1

typedef struct YasvaraPmBlockHeader {
    int16_t file_idx;
    int8_t block_type;
    int8_t compression_type;
    int32_t block_idx;
    int16_t block_size;
} YasvaraPmBlockHeader;

typedef struct __attribute__((aligned(16))) YasvaraPmFileIdxSet {
    int16_t items[YASVARA_PM_FILE_SET_CAPACITY];
    uint32_t len;
} YasvaraPmFileIdxSet;

/// Decodes a 10-byte big-endian IncFS streaming block header.
/// Returns YASVARA_PM_HDR_OK (0), YASVARA_PM_HDR_STOP (1), or YASVARA_PM_HDR_INVALID (-1).
int32_t yasvara_pm_decode_block_header(const uint8_t* data, size_t len,
                                       YasvaraPmBlockHeader* out_header);

/// Encodes a 12-byte big-endian IncFS streaming RequestCommand ("INCR" magic).
void yasvara_pm_encode_request_command(int16_t request_type, int16_t file_idx,
                                       int32_t block_idx, uint8_t out_buf[12]);

/// Computes the SHA-256 IncFS verity tree size in bytes for a file of `file_size` bytes.
int64_t yasvara_pm_verity_tree_size(int64_t file_size);

/// Parses a 16-byte IncFsFileId (`mode` + ASCII decimal `fileIdx`) into a FileIdx.
/// Returns -1 if mode is invalid or ASCII parse fails / overflows int16_t.
int16_t yasvara_pm_file_id_to_index(const uint8_t file_id[16]);

/// Formats a MetadataMode + FileIdx into a 16-byte zero-padded IncFsFileId.
/// Returns true on success.
bool yasvara_pm_file_index_to_id(int8_t mode, int16_t file_idx, uint8_t out_file_id[16]);

/// Checks whether a 4-byte buffer matches the "OKAY" adb streaming handshake.
bool yasvara_pm_is_okay_handshake(const uint8_t buf[4]);

/// Initializes a flat NEON-accelerated FileIdx set.
void yasvara_pm_file_set_init(YasvaraPmFileIdxSet* set);

/// Inserts `file_idx` into the set. Returns true if newly inserted, false if already present or full.
bool yasvara_pm_file_set_insert(YasvaraPmFileIdxSet* set, int16_t file_idx);

/// Erases `file_idx` from the set. Returns true if removed.
bool yasvara_pm_file_set_erase(YasvaraPmFileIdxSet* set, int16_t file_idx);

/// Checks if `file_idx` is in the set using AArch64 NEON 8-way parallel scan.
bool yasvara_pm_file_set_contains(const YasvaraPmFileIdxSet* set, int16_t file_idx);

/// Computes hardware-accelerated ARMv8 CRC32C over `data[0..len]`.
uint32_t yasvara_pm_crc32c(const uint8_t* data, size_t len, uint32_t init);

#ifdef __cplusplus
}
#endif
