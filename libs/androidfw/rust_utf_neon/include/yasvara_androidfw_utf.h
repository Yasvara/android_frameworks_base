/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */

#ifndef YASVARA_ANDROIDFW_UTF_H
#define YASVARA_ANDROIDFW_UTF_H

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>
#include <sys/types.h>

#ifdef __cplusplus
extern "C" {
#endif

/**
 * Computes the number of UTF-16 code units required to represent the UTF-8
 * input, matching libutils `utf8_to_utf16_length(src, src_len, false)`.
 * Returns -1 on null input, truncated multi-byte sequence, or ssize_t overflow.
 */
ssize_t yasvara_utf8_to_utf16_len(const uint8_t* src, size_t src_len);

/**
 * Converts UTF-8 bytes into UTF-16 code units (without writing a trailing NUL),
 * matching libutils `utf8_to_utf16_no_null_terminator`.
 * Returns the number of UTF-16 code units written to `dst`.
 */
size_t yasvara_utf8_to_utf16(const uint8_t* src, size_t src_len, uint16_t* dst, size_t dst_len);

/**
 * Computes the number of UTF-8 bytes required to represent the UTF-16 input,
 * matching libutils `utf16_to_utf8_length(src, src_len)`.
 * Returns -1 on null/empty input or ssize_t overflow.
 */
ssize_t yasvara_utf16_to_utf8_len(const uint16_t* src, size_t src_len);

/**
 * Converts UTF-16 code units into UTF-8 bytes (without writing a trailing NUL),
 * matching libutils `utf16_to_utf8`.
 * Returns the number of UTF-8 bytes written to `dst`.
 */
size_t yasvara_utf16_to_utf8(const uint16_t* src, size_t src_len, uint8_t* dst, size_t dst_len);

/**
 * Scans UTF-8 bytes for any byte matching `(b & 0xF0) == 0xF0` (4-byte UTF-8
 * lead byte). When false, the string requires no Modified UTF-8 expansion.
 */
bool yasvara_utf8_needs_modified_utf8(const uint8_t* src, size_t src_len);

#ifdef __cplusplus
}
#endif

#endif  // YASVARA_ANDROIDFW_UTF_H
