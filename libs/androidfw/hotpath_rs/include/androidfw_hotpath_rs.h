/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */

#pragma once

#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

/**
 * NEON128-accelerated zero-allocation streaming comparison of a UTF-8 string
 * against a UTF-16 string in strzcmp16() lexicographical order.
 * Eliminates per-call std::vector<char16_t> conversion in ResStringPool::indexOfString.
 */
int32_t androidfw_rs_cmp_utf8_utf16(const uint8_t* u8_ptr, size_t u8_len, const uint16_t* u16_ptr,
                                    size_t u16_len);

/**
 * NEON128-accelerated strzcmp16() over two UTF-16 strings (NUL-stopping within bounds).
 */
int32_t androidfw_rs_strzcmp16(const uint16_t* s1, size_t n1, const uint16_t* s2, size_t n2);

/**
 * NEON128-accelerated lookup in a verified contiguous array of sorted
 * ResTable_sparseTypeEntry ({ uint16_t idx; uint16_t offset; } LE pairs).
 * Returns 1 and writes (offset * 4) to *out_offset on match, or 0 if absent.
 */
uint8_t androidfw_rs_sparse_entry_find(const uint32_t* entries, size_t count, uint16_t target_idx,
                                       uint32_t* out_offset);

#ifdef __cplusplus
}
#endif
