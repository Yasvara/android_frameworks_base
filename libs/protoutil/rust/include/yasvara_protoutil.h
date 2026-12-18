/*
 * Copyright (C) 2026 Yasvara OS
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

#ifndef YASVARA_PROTOUTIL_H
#define YASVARA_PROTOUTIL_H

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

#define YASVARA_PROTO_MAX_VARINT_LEN 10u
#define YASVARA_PROTO_MAX_LENGTH_DELIMITED_HEADER_LEN 20u

#ifdef __cplusplus
extern "C" {
#endif

/**
 * Wire-format tag helpers.
 */
uint8_t yasvara_proto_read_wire_type(uint32_t varint);
uint32_t yasvara_proto_read_field_id(uint32_t varint);

/**
 * Returns the encoded varint byte length (1..=10) for val.
 */
size_t yasvara_proto_get_varint_size(uint64_t val);

/**
 * Bounds-checked varint encoder.
 * Writes val into buf[0..buf_len] and returns bytes written (1..=10),
 * or 0 if buf is NULL or buf_len is too small.
 */
size_t yasvara_proto_write_raw_varint(uint8_t* buf, size_t buf_len, uint64_t val);

/**
 * Bounds-checked length-delimited tag header encoder (tag + size varints).
 * Returns total bytes written (2..=20), or 0 if buf is NULL or buf_len is too small.
 */
size_t yasvara_proto_write_length_delimited_tag_header(
        uint8_t* buf, size_t buf_len, uint32_t field_id, size_t size);

/**
 * Bounds-checked varint decoder.
 * Reads a varint from buf[0..buf_len], stores the result in *out_val, and
 * returns bytes consumed (1..=10). Returns 0 on NULL pointer, truncated input,
 * or 64-bit varint overflow.
 */
size_t yasvara_proto_read_raw_varint(
        const uint8_t* buf, size_t buf_len, uint64_t* out_val);

/**
 * ZigZag signed <-> unsigned varint helpers.
 */
uint32_t yasvara_proto_zigzag_encode32(int32_t val);
int32_t yasvara_proto_zigzag_decode32(uint32_t val);
uint64_t yasvara_proto_zigzag_encode64(int64_t val);
int64_t yasvara_proto_zigzag_decode64(uint64_t val);

/**
 * Fast bounds-checked chunked varint writer for EncodedBuffer.
 * Writes val across pre-allocated chunks starting at (*io_index, *io_offset),
 * advances (*io_index, *io_offset), and returns bytes written (1..=10).
 * Returns 0 if arguments are invalid or remaining chunk capacity is insufficient.
 */
size_t yasvara_proto_chunked_write_raw_varint(
        uint8_t* const* chunks,
        size_t num_chunks,
        size_t chunk_size,
        size_t* io_index,
        size_t* io_offset,
        uint64_t val);

/**
 * Fast bounds-checked chunked varint reader for EncodedBuffer & Reader.
 * Reads a varint starting at byte position start_pos within [0, total_len),
 * stores the decoded value in *out_val, and returns bytes consumed (1..=10).
 * On truncated input or 64-bit overflow, sets *out_val = 0 and returns the
 * number of bytes scanned (up to 10 or remaining bytes in [start_pos, total_len))
 * so callers always make forward progress. Returns 0 only on invalid arguments
 * or when start_pos >= total_len.
 */
size_t yasvara_proto_chunked_read_raw_varint(
        const uint8_t* const* chunks,
        size_t num_chunks,
        size_t chunk_size,
        size_t total_len,
        size_t start_pos,
        uint64_t* out_val);

/**
 * Fast bounds-checked little-endian 32-bit in-place editor for EncodedBuffer.
 * Writes 4 bytes at byte position pos across chunks without mutating edit pointers.
 * Returns true on success, or false if pos + 4 exceeds chunk capacity or inputs are invalid.
 */
bool yasvara_proto_chunked_edit_raw_fixed32(
        uint8_t* const* chunks,
        size_t num_chunks,
        size_t chunk_size,
        size_t pos,
        uint32_t val);

#ifdef __cplusplus
}
#endif

#endif  // YASVARA_PROTOUTIL_H
