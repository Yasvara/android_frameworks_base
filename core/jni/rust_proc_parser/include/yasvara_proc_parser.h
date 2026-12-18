/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */

#ifndef YASVARA_PROC_PARSER_H
#define YASVARA_PROC_PARSER_H

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

/* Sentinel written to out_str_offsets[di] when output slot di is not PROC_OUT_STRING. */
#define YASVARA_PROC_NO_STRING SIZE_MAX

typedef struct YasvaraProcLineResult {
    size_t out_count;
    bool ok;
} YasvaraProcLineResult;

/*
 * Zero-allocation, non-mutating parser for Android Process.parseProcLine / readProcFile.
 *
 * Implements exact Android Process.PROC_* semantics (PROC_TERM_MASK, PROC_ZERO_TERM,
 * PROC_SPACE_TERM, PROC_TAB_TERM, PROC_NEWLINE_TERM, PROC_COMBINE, PROC_PARENS,
 * PROC_QUOTES, PROC_CHAR, PROC_OUT_STRING, PROC_OUT_LONG, PROC_OUT_FLOAT).
 *
 * - buf[start_idx..end_idx] is never mutated.
 * - For each output slot di in 0..result.out_count:
 *   - If di < out_str_cap (and out_str_offsets / out_str_lens != NULL):
 *     - PROC_OUT_STRING sets out_str_offsets[di] = start, out_str_lens[di] = end - start.
 *     - Otherwise sets out_str_offsets[di] = YASVARA_PROC_NO_STRING, out_str_lens[di] = 0.
 *   - If di < out_longs_cap (and out_longs != NULL) and PROC_OUT_LONG is set:
 *     - Writes parsed int64_t (or first byte when PROC_CHAR is set).
 *   - If di < out_floats_cap (and out_floats != NULL) and PROC_OUT_FLOAT is set:
 *     - Writes parsed float.
 */
YasvaraProcLineResult yasvara_parse_proc_line(
    const uint8_t* buf,
    size_t start_idx,
    size_t end_idx,
    const int32_t* format,
    size_t format_len,
    size_t* out_str_offsets,
    size_t* out_str_lens,
    size_t out_str_cap,
    int64_t* out_longs,
    size_t out_longs_cap,
    float* out_floats,
    size_t out_floats_cap);

/*
 * Zero-allocation, non-mutating key-value line scanner for Android Process.readProcLines.
 *
 * Scans buf[0..buf_len] (stopping at the first NUL byte if present) line-by-line,
 * matching exact prefix keys[i][0..key_lens[i]], skipping ASCII space/tab, and parsing
 * the following base-10 integer into out_values[i].
 *
 * Zeroes out_values[0..key_count] before scanning and returns the number of matched lines
 * (stopping early once found_count == key_count).
 */
size_t yasvara_find_proc_line_kv(
    const uint8_t* buf,
    size_t buf_len,
    const uint8_t* const* keys,
    const size_t* key_lens,
    size_t key_count,
    int64_t* out_values);

#ifdef __cplusplus
}
#endif

#endif /* YASVARA_PROC_PARSER_H */
