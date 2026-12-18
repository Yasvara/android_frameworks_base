/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */

#ifndef YASVARA_ARSC_HW_H_
#define YASVARA_ARSC_HW_H_

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

/* ---------------------------------------------------------------------------
 * Hardware-accelerated IEEE 802.3 CRC32 (4-way PMULL + ARMv8 __crc32d)
 * ------------------------------------------------------------------------- */

/**
 * Computes hardware-accelerated IEEE 802.3 CRC32 (polynomial 0xEDB88320) via
 * `yasvara_hw::simd::crc32_hw` (4-way PMULL folding + `__crc32d` with scalar
 * fallback on non-AArch64 hosts).
 * Pass `init = 0` for a fresh buffer, or the previous return value to chain.
 * Returns `init` safely if `data` is NULL or `len == 0`.
 */
uint32_t yasvara_androidfw_crc32(uint32_t init, const uint8_t* data, size_t len);

/* ---------------------------------------------------------------------------
 * Safe bounds-checked PNG chunk scanner, stripper & CRC32 verifier
 * ------------------------------------------------------------------------- */

enum {
    YASVARA_PNG_OK = 0,
    YASVARA_PNG_ERR_NULL = -1,
    YASVARA_PNG_ERR_BAD_SIGNATURE = -2,
    YASVARA_PNG_ERR_TRUNCATED_HEADER = -3,
    YASVARA_PNG_ERR_CHUNK_TOO_LARGE = -4,
    YASVARA_PNG_ERR_CRC_MISMATCH = -5,
    YASVARA_PNG_ERR_BUFFER_TOO_SMALL = -6,
};

/**
 * Result of scanning the next contiguous window of allowed PNG chunks starting
 * at `current_offset` in `yasvara_png_next_window`.
 */
typedef struct YasvaraPngWindowResult {
    size_t window_start;
    size_t window_end;
    /** Truncated data length if an IEND chunk was encountered (else original data_len). */
    size_t effective_data_len;
    /** True if an IEND chunk terminated this window (trailing bytes must be ignored). */
    bool hit_iend;
    /** Error diagnostic fields populated on non-zero return codes. */
    uint32_t err_chunk_type;
    uint32_t err_chunk_len;
    size_t err_offset;
    uint32_t err_expected_crc;
    uint32_t err_actual_crc;
} YasvaraPngWindowResult;

/**
 * Returns true if `data[0..len]` begins with the 8-byte PNG signature.
 */
bool yasvara_png_has_signature(const uint8_t* data, size_t len);

/**
 * Verifies the IEEE CRC32 of a single complete PNG chunk buffer
 * `[length:4][type:4][payload:length][crc:4]` using `yasvara_hw::simd::crc32_hw`.
 */
bool yasvara_png_verify_chunk_crc(const uint8_t* chunk_data, size_t chunk_total_len);

/**
 * Advances a bounds-checked PNG chunk filter window from `current_offset`
 * across consecutive allow-listed chunks (IHDR, IDAT, IEND, PLTE, tRNS, sRGB),
 * skipping disallowed chunks safely without raw pointer arithmetic or integer
 * overflow. When `verify_crc` is true, validates every kept chunk's CRC32 via
 * `yasvara_hw::simd::crc32_hw`.
 *
 * Returns `YASVARA_PNG_OK` on success (window may be empty if EOF was reached),
 * or a negative `YASVARA_PNG_ERR_*` status code with diagnostics in `*out`.
 */
int32_t yasvara_png_next_window(const uint8_t* data,
                                size_t data_len,
                                size_t current_offset,
                                bool verify_crc,
                                YasvaraPngWindowResult* out);

/**
 * One-shot bounds-checked PNG chunk stripper & optional CRC32 verifier.
 * Copies the 8-byte PNG signature and all allow-listed chunks (up to and
 * including IEND) from `input[0..input_len]` into `output[0..output_cap]`.
 * Writes the exact output byte count to `*out_written`.
 */
int32_t yasvara_png_strip_chunks(const uint8_t* input,
                                 size_t input_len,
                                 uint8_t* output,
                                 size_t output_cap,
                                 size_t* out_written,
                                 bool verify_crc);

/* ---------------------------------------------------------------------------
 * Safe bounds-checked IDMAP v2 binary header & section layout validator
 * ------------------------------------------------------------------------- */

enum {
    YASVARA_IDMAP_OK = 0,
    YASVARA_IDMAP_ERR_NULL = -1,
    YASVARA_IDMAP_ERR_UNALIGNED = -2,
    YASVARA_IDMAP_ERR_TRUNCATED = -3,
    YASVARA_IDMAP_ERR_BAD_MAGIC = -4,
    YASVARA_IDMAP_ERR_BAD_VERSION = -5,
    YASVARA_IDMAP_ERR_NONZERO_PADDING = -6,
    YASVARA_IDMAP_ERR_OVERFLOW = -7,
    YASVARA_IDMAP_ERR_TRAILING_BYTES = -8,
    YASVARA_IDMAP_ERR_INVALID_INDEX = -9,
    YASVARA_IDMAP_ERR_INVALID_STRUCT_SIZE = -10,
};

/**
 * Verified byte offsets and element counts for a parsed IDMAP v2 image.
 * Every `[offset, offset + size]` span is guaranteed 4-byte aligned and
 * strictly within `[0, data_len]` when `yasvara_idmap_validate_header`
 * returns `YASVARA_IDMAP_OK`.
 */
typedef struct YasvaraIdmapLayout {
    uint32_t magic;
    uint32_t version;
    uint32_t target_crc32;
    uint32_t overlay_crc32;

    size_t target_path_offset;
    size_t target_path_len;
    size_t overlay_path_offset;
    size_t overlay_path_len;

    uint32_t constraint_count;
    size_t constraints_offset;

    size_t data_header_offset;

    uint32_t target_entry_count;
    size_t target_entries_target_id_offset;
    size_t target_entries_overlay_id_offset;

    uint32_t target_inline_entry_count;
    size_t target_inline_target_id_offset;
    size_t target_inline_entry_offset;

    uint32_t target_inline_entry_value_count;
    size_t target_inline_values_offset;

    uint32_t configuration_count;
    size_t configurations_offset;

    uint32_t overlay_entry_count;
    size_t overlay_entries_overlay_id_offset;
    size_t overlay_entries_target_id_offset;

    size_t string_pool_offset;
    size_t string_pool_len;

    /** Diagnostic field: remaining trailing bytes when YASVARA_IDMAP_ERR_TRAILING_BYTES. */
    size_t trailing_bytes;
} YasvaraIdmapLayout;

/**
 * Validates an entire IDMAP v2 binary buffer (4-byte alignment, magic, version,
 * 4-byte zero-padded header strings, constraints, data header, target/inline/
 * overlay entry tables, inline value & config indices, string pool bounds, and
 * zero trailing bytes) with checked arithmetic.
 *
 * `inline_value_size` must be `sizeof(Idmap_target_entry_inline_value)` and
 * `config_desc_size` must be `sizeof(ConfigDescription)`.
 */
int32_t yasvara_idmap_validate_header(const uint8_t* data,
                                      size_t data_len,
                                      uint32_t expected_magic,
                                      uint32_t expected_version,
                                      size_t inline_value_size,
                                      size_t config_desc_size,
                                      YasvaraIdmapLayout* out);

#ifdef __cplusplus
}
#endif

#endif /* YASVARA_ARSC_HW_H_ */
