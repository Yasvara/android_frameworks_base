//
// Copyright (C) 2026 Yasvara OS
//
// Licensed under the Apache License, Version 2.0 (the "License");
// you may not use this file except in compliance with the License.
// You may obtain a copy of the License at
//
//      http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing, software
// distributed under the License is distributed on an "AS IS" BASIS,
// WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
// See the License for the specific language governing permissions and
// limitations under the License.
//

//! Safe, bounds-checked Rust implementation of protobuf varint/wire-format
//! and chunked `EncodedBuffer` hot-path helpers for `libprotoutil`.

use std::slice;

/// Field ID bit shift in protobuf wire tags.
pub const FIELD_ID_SHIFT: u32 = 3;
/// Wire type bit mask (lowest 3 bits).
pub const WIRE_TYPE_MASK: u32 = (1 << FIELD_ID_SHIFT) - 1;
/// Wire type for length-delimited fields.
pub const WIRE_TYPE_LENGTH_DELIMITED: u32 = 2;
/// Maximum encoded length of a 64-bit unsigned varint.
pub const MAX_VARINT_LEN: usize = 10;

/// Errors returned when decoding a protobuf varint.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum VarintError {
    /// Input ended before a terminating byte (MSB == 0) was encountered.
    Truncated,
    /// Encoded varint exceeds 64 bits (more than 10 bytes or 10th byte > 0x01).
    Overflow,
}

/// Extract the 3-bit wire type from a protobuf tag varint.
#[inline]
pub const fn read_wire_type(varint: u32) -> u8 {
    (varint & WIRE_TYPE_MASK) as u8
}

/// Extract the field ID from a protobuf tag varint.
#[inline]
pub const fn read_field_id(varint: u32) -> u32 {
    varint >> FIELD_ID_SHIFT
}

/// Compute the encoded varint byte length (1..=10) in O(1) without branches.
#[inline]
pub const fn get_varint_size(val: u64) -> usize {
    let highest_bit = 63 - (val | 1).leading_zeros();
    (highest_bit / 7 + 1) as usize
}

/// Encode `val` as a protobuf base-128 varint into `buf`.
///
/// Returns `Some(bytes_written)` on success, or `None` if `buf` is too small
/// (leaving `buf` unmodified).
#[inline]
pub fn write_raw_varint(buf: &mut [u8], mut val: u64) -> Option<usize> {
    let needed = get_varint_size(val);
    if buf.len() < needed {
        return None;
    }
    for slot in &mut buf[..needed - 1] {
        *slot = ((val & 0x7F) as u8) | 0x80;
        val >>= 7;
    }
    buf[needed - 1] = val as u8;
    Some(needed)
}

/// Encode a length-delimited field tag followed by its byte length into `buf`.
///
/// Returns `Some(total_bytes_written)` on success, or `None` if `buf` is too small
/// (leaving `buf` unmodified).
#[inline]
pub fn write_length_delimited_tag_header(
    buf: &mut [u8],
    field_id: u32,
    size: usize,
) -> Option<usize> {
    let tag = (field_id.wrapping_shl(FIELD_ID_SHIFT) | WIRE_TYPE_LENGTH_DELIMITED) as u64;
    let size_u64 = size as u64;
    let tag_len = get_varint_size(tag);
    let size_len = get_varint_size(size_u64);
    if buf.len() < tag_len + size_len {
        return None;
    }
    let n1 = write_raw_varint(buf, tag)?;
    let n2 = write_raw_varint(&mut buf[n1..], size_u64)?;
    Some(n1 + n2)
}

/// Decode a base-128 varint from `buf`.
///
/// Rejects truncated inputs and 64-bit overflows (10th byte > `0x01` or > 10 bytes).
#[inline]
pub fn read_raw_varint(buf: &[u8]) -> Result<(u64, usize), VarintError> {
    let mut val: u64 = 0;
    let mut shift: u32 = 0;
    for (idx, &byte) in buf.iter().enumerate() {
        if idx == MAX_VARINT_LEN - 1 {
            if byte > 0x01 {
                return Err(VarintError::Overflow);
            }
            val |= ((byte & 0x01) as u64) << 63;
            return Ok((val, MAX_VARINT_LEN));
        }
        val |= ((byte & 0x7F) as u64) << shift;
        if (byte & 0x80) == 0 {
            return Ok((val, idx + 1));
        }
        shift += 7;
    }
    Err(VarintError::Truncated)
}

/// ZigZag-encode a signed 32-bit integer to an unsigned 32-bit integer.
#[inline]
pub const fn zigzag_encode32(val: i32) -> u32 {
    ((val << 1) ^ (val >> 31)) as u32
}

/// ZigZag-decode an unsigned 32-bit integer back to a signed 32-bit integer.
#[inline]
pub const fn zigzag_decode32(val: u32) -> i32 {
    ((val >> 1) as i32) ^ -((val & 1) as i32)
}

/// ZigZag-encode a signed 64-bit integer to an unsigned 64-bit integer.
#[inline]
pub const fn zigzag_encode64(val: i64) -> u64 {
    ((val << 1) ^ (val >> 63)) as u64
}

/// ZigZag-decode an unsigned 64-bit integer back to a signed 64-bit integer.
#[inline]
pub const fn zigzag_decode64(val: u64) -> i64 {
    ((val >> 1) as i64) ^ -((val & 1) as i64)
}

/// Write a varint into a sequence of fixed-size mutable byte chunks.
///
/// Advances `(*index, *offset)` and returns bytes written, or `None` if out of bounds
/// or insufficient capacity.
pub fn chunked_write_raw_varint(
    chunks: &mut [&mut [u8]],
    chunk_size: usize,
    index: &mut usize,
    offset: &mut usize,
    val: u64,
) -> Option<usize> {
    if chunk_size == 0 || *index >= chunks.len() || *offset >= chunk_size {
        return None;
    }
    let needed = get_varint_size(val);
    let pos = (*index).checked_mul(chunk_size)?.checked_add(*offset)?;
    let cap = chunks.len().checked_mul(chunk_size)?;
    if pos.checked_add(needed)? > cap {
        return None;
    }

    // Fast path: entire varint fits within the current chunk.
    let cur_chunk = chunks.get_mut(*index)?;
    if cur_chunk.len() < chunk_size {
        return None;
    }
    if chunk_size - *offset >= needed {
        let written = write_raw_varint(&mut cur_chunk[*offset..chunk_size], val)?;
        let new_off = *offset + written;
        if new_off == chunk_size {
            *index += 1;
            *offset = 0;
        } else {
            *offset = new_off;
        }
        return Some(written);
    }

    // Slow path: encode into stack scratch buffer and copy across chunk boundaries.
    let mut tmp = [0u8; MAX_VARINT_LEN];
    let written = write_raw_varint(&mut tmp, val)?;
    let mut remaining = &tmp[..written];
    let mut cur_idx = *index;
    let mut cur_off = *offset;
    while !remaining.is_empty() {
        let chunk = chunks.get_mut(cur_idx)?;
        if chunk.len() < chunk_size {
            return None;
        }
        let take = (chunk_size - cur_off).min(remaining.len());
        chunk[cur_off..cur_off + take].copy_from_slice(&remaining[..take]);
        remaining = &remaining[take..];
        cur_off += take;
        if cur_off == chunk_size {
            cur_idx += 1;
            cur_off = 0;
        }
    }
    *index = cur_idx;
    *offset = cur_off;
    Some(written)
}

/// Read a varint from a sequence of fixed-size byte chunks within `[0, total_len)`.
pub fn chunked_read_raw_varint(
    chunks: &[&[u8]],
    chunk_size: usize,
    total_len: usize,
    start_pos: usize,
) -> Result<(u64, usize), VarintError> {
    if chunk_size == 0 || start_pos >= total_len {
        return Err(VarintError::Truncated);
    }
    let cap = match chunks.len().checked_mul(chunk_size) {
        Some(c) => c,
        None => return Err(VarintError::Truncated),
    };
    let effective_len = total_len.min(cap);
    if start_pos >= effective_len {
        return Err(VarintError::Truncated);
    }

    let start_idx = start_pos / chunk_size;
    let start_off = start_pos % chunk_size;
    let first_chunk = match chunks.get(start_idx) {
        Some(c) if c.len() >= chunk_size => c,
        _ => return Err(VarintError::Truncated),
    };
    let avail_in_chunk = (chunk_size - start_off).min(effective_len - start_pos);

    // Fast path: decode directly from the current chunk slice.
    match read_raw_varint(&first_chunk[start_off..start_off + avail_in_chunk]) {
        Ok(res) => return Ok(res),
        Err(VarintError::Overflow) => return Err(VarintError::Overflow),
        Err(VarintError::Truncated) => {
            if start_pos + avail_in_chunk >= effective_len {
                return Err(VarintError::Truncated);
            }
        }
    }

    // Slow path: gather up to MAX_VARINT_LEN bytes across chunk boundaries.
    let to_copy = MAX_VARINT_LEN.min(effective_len - start_pos);
    let mut tmp = [0u8; MAX_VARINT_LEN];
    let mut copied = 0;
    let mut cur_idx = start_idx;
    let mut cur_off = start_off;
    while copied < to_copy {
        let chunk = match chunks.get(cur_idx) {
            Some(c) if c.len() >= chunk_size => c,
            _ => return Err(VarintError::Truncated),
        };
        let take = (chunk_size - cur_off).min(to_copy - copied);
        tmp[copied..copied + take].copy_from_slice(&chunk[cur_off..cur_off + take]);
        copied += take;
        cur_off += take;
        if cur_off == chunk_size {
            cur_idx += 1;
            cur_off = 0;
        }
    }
    read_raw_varint(&tmp[..copied])
}

/// Edit a little-endian 32-bit integer in place at byte offset `pos` across chunks.
pub fn chunked_edit_raw_fixed32(
    chunks: &mut [&mut [u8]],
    chunk_size: usize,
    pos: usize,
    val: u32,
) -> bool {
    if chunk_size == 0 {
        return false;
    }
    let end = match pos.checked_add(4) {
        Some(e) => e,
        None => return false,
    };
    let cap = match chunks.len().checked_mul(chunk_size) {
        Some(c) => c,
        None => return false,
    };
    if end > cap {
        return false;
    }

    let bytes = val.to_le_bytes();
    let mut cur_idx = pos / chunk_size;
    let mut cur_off = pos % chunk_size;

    // Fast path: all 4 bytes reside in a single chunk.
    if chunk_size - cur_off >= 4 {
        let chunk = match chunks.get_mut(cur_idx) {
            Some(c) if c.len() >= chunk_size => c,
            _ => return false,
        };
        chunk[cur_off..cur_off + 4].copy_from_slice(&bytes);
        return true;
    }

    // Slow path: split across chunk boundaries.
    let mut remaining = &bytes[..];
    while !remaining.is_empty() {
        let chunk = match chunks.get_mut(cur_idx) {
            Some(c) if c.len() >= chunk_size => c,
            _ => return false,
        };
        let take = (chunk_size - cur_off).min(remaining.len());
        chunk[cur_off..cur_off + take].copy_from_slice(&remaining[..take]);
        remaining = &remaining[take..];
        cur_off += take;
        if cur_off == chunk_size {
            cur_idx += 1;
            cur_off = 0;
        }
    }
    true
}

// ============================================================================
// C FFI exports
// ============================================================================

#[unsafe(no_mangle)]
pub extern "C" fn yasvara_proto_read_wire_type(varint: u32) -> u8 {
    read_wire_type(varint)
}

#[unsafe(no_mangle)]
pub extern "C" fn yasvara_proto_read_field_id(varint: u32) -> u32 {
    read_field_id(varint)
}

#[unsafe(no_mangle)]
pub extern "C" fn yasvara_proto_get_varint_size(val: u64) -> usize {
    get_varint_size(val)
}

/// # Safety
/// `buf` must be valid for writes of `buf_len` bytes, or null (in which case 0 is returned).
#[unsafe(no_mangle)]
pub unsafe extern "C" fn yasvara_proto_write_raw_varint(
    buf: *mut u8,
    buf_len: usize,
    val: u64,
) -> usize {
    if buf.is_null() || buf_len == 0 {
        return 0;
    }
    // SAFETY: Caller guarantees `buf` points to `buf_len` writable bytes.
    let out = unsafe { slice::from_raw_parts_mut(buf, buf_len) };
    write_raw_varint(out, val).unwrap_or(0)
}

/// # Safety
/// `buf` must be valid for writes of `buf_len` bytes, or null (in which case 0 is returned).
#[unsafe(no_mangle)]
pub unsafe extern "C" fn yasvara_proto_write_length_delimited_tag_header(
    buf: *mut u8,
    buf_len: usize,
    field_id: u32,
    size: usize,
) -> usize {
    if buf.is_null() || buf_len == 0 {
        return 0;
    }
    // SAFETY: Caller guarantees `buf` points to `buf_len` writable bytes.
    let out = unsafe { slice::from_raw_parts_mut(buf, buf_len) };
    write_length_delimited_tag_header(out, field_id, size).unwrap_or(0)
}

/// # Safety
/// `buf` must be valid for reads of `buf_len` bytes, and `out_val` must be valid for writes.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn yasvara_proto_read_raw_varint(
    buf: *const u8,
    buf_len: usize,
    out_val: *mut u64,
) -> usize {
    if out_val.is_null() {
        return 0;
    }
    if buf.is_null() || buf_len == 0 {
        // SAFETY: `out_val` was checked non-null.
        unsafe { *out_val = 0 };
        return 0;
    }
    // SAFETY: Caller guarantees `buf` points to `buf_len` readable bytes.
    let input = unsafe { slice::from_raw_parts(buf, buf_len) };
    match read_raw_varint(input) {
        Ok((val, consumed)) => {
            // SAFETY: `out_val` was checked non-null.
            unsafe { *out_val = val };
            consumed
        }
        Err(_) => {
            // SAFETY: `out_val` was checked non-null.
            unsafe { *out_val = 0 };
            0
        }
    }
}

#[unsafe(no_mangle)]
pub extern "C" fn yasvara_proto_zigzag_encode32(val: i32) -> u32 {
    zigzag_encode32(val)
}

#[unsafe(no_mangle)]
pub extern "C" fn yasvara_proto_zigzag_decode32(val: u32) -> i32 {
    zigzag_decode32(val)
}

#[unsafe(no_mangle)]
pub extern "C" fn yasvara_proto_zigzag_encode64(val: i64) -> u64 {
    zigzag_encode64(val)
}

#[unsafe(no_mangle)]
pub extern "C" fn yasvara_proto_zigzag_decode64(val: u64) -> i64 {
    zigzag_decode64(val)
}

/// # Safety
/// - `chunks` must point to `num_chunks` pointers, each pointing to `chunk_size` writable bytes.
/// - `io_index` and `io_offset` must be valid non-null pointers.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn yasvara_proto_chunked_write_raw_varint(
    chunks: *const *mut u8,
    num_chunks: usize,
    chunk_size: usize,
    io_index: *mut usize,
    io_offset: *mut usize,
    val: u64,
) -> usize {
    if chunks.is_null() || io_index.is_null() || io_offset.is_null() || num_chunks == 0 || chunk_size == 0 {
        return 0;
    }
    // SAFETY: `io_index` and `io_offset` are non-null and valid per contract.
    let (mut idx, mut off) = unsafe { (*io_index, *io_offset) };
    if idx >= num_chunks || off >= chunk_size {
        return 0;
    }
    let needed = get_varint_size(val);
    let pos = match idx.checked_mul(chunk_size).and_then(|p| p.checked_add(off)) {
        Some(p) => p,
        None => return 0,
    };
    let cap = match num_chunks.checked_mul(chunk_size) {
        Some(c) => c,
        None => return 0,
    };
    if pos.checked_add(needed).map_or(true, |end| end > cap) {
        return 0;
    }

    // SAFETY: Caller guarantees `chunks` has `num_chunks` entries.
    let ptrs = unsafe { slice::from_raw_parts(chunks, num_chunks) };

    // Fast path: fits inside the current chunk without touching other chunks.
    if chunk_size - off >= needed {
        let ptr = ptrs[idx];
        if ptr.is_null() {
            return 0;
        }
        // SAFETY: `ptr` points to `chunk_size` writable bytes.
        let chunk = unsafe { slice::from_raw_parts_mut(ptr, chunk_size) };
        let written = match write_raw_varint(&mut chunk[off..chunk_size], val) {
            Some(n) => n,
            None => return 0,
        };
        off += written;
        if off == chunk_size {
            idx += 1;
            off = 0;
        }
        // SAFETY: `io_index` and `io_offset` are valid writable pointers.
        unsafe {
            *io_index = idx;
            *io_offset = off;
        }
        return written;
    }

    // Slow path: spans chunk boundaries.
    let mut tmp = [0u8; MAX_VARINT_LEN];
    let written = match write_raw_varint(&mut tmp, val) {
        Some(n) => n,
        None => return 0,
    };
    let mut remaining = &tmp[..written];
    while !remaining.is_empty() {
        if idx >= num_chunks {
            return 0;
        }
        let ptr = ptrs[idx];
        if ptr.is_null() {
            return 0;
        }
        // SAFETY: `ptr` points to `chunk_size` writable bytes.
        let chunk = unsafe { slice::from_raw_parts_mut(ptr, chunk_size) };
        let take = (chunk_size - off).min(remaining.len());
        chunk[off..off + take].copy_from_slice(&remaining[..take]);
        remaining = &remaining[take..];
        off += take;
        if off == chunk_size {
            idx += 1;
            off = 0;
        }
    }
    // SAFETY: `io_index` and `io_offset` are valid writable pointers.
    unsafe {
        *io_index = idx;
        *io_offset = off;
    }
    written
}

/// # Safety
/// - `chunks` must point to `num_chunks` pointers, each pointing to `chunk_size` readable bytes.
/// - `out_val` must be a valid non-null writable pointer.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn yasvara_proto_chunked_read_raw_varint(
    chunks: *const *const u8,
    num_chunks: usize,
    chunk_size: usize,
    total_len: usize,
    start_pos: usize,
    out_val: *mut u64,
) -> usize {
    if out_val.is_null() {
        return 0;
    }
    if chunks.is_null() || num_chunks == 0 || chunk_size == 0 || start_pos >= total_len {
        // SAFETY: `out_val` was checked non-null.
        unsafe { *out_val = 0 };
        return 0;
    }
    let cap = match num_chunks.checked_mul(chunk_size) {
        Some(c) => c,
        None => {
            unsafe { *out_val = 0 };
            return 0;
        }
    };
    let effective_len = total_len.min(cap);
    if start_pos >= effective_len {
        unsafe { *out_val = 0 };
        return 0;
    }

    // SAFETY: Caller guarantees `chunks` has `num_chunks` entries.
    let ptrs = unsafe { slice::from_raw_parts(chunks, num_chunks) };
    let start_idx = start_pos / chunk_size;
    let start_off = start_pos % chunk_size;
    let first_ptr = ptrs[start_idx];
    if first_ptr.is_null() {
        unsafe { *out_val = 0 };
        return 0;
    }
    // SAFETY: `first_ptr` points to `chunk_size` readable bytes.
    let first_chunk = unsafe { slice::from_raw_parts(first_ptr, chunk_size) };
    let avail_in_chunk = (chunk_size - start_off).min(effective_len - start_pos);

    match read_raw_varint(&first_chunk[start_off..start_off + avail_in_chunk]) {
        Ok((val, consumed)) => {
            unsafe { *out_val = val };
            return consumed;
        }
        Err(VarintError::Overflow) => {
            unsafe { *out_val = 0 };
            return MAX_VARINT_LEN.min(avail_in_chunk);
        }
        Err(VarintError::Truncated) => {
            if start_pos + avail_in_chunk >= effective_len {
                unsafe { *out_val = 0 };
                return avail_in_chunk;
            }
        }
    }

    let to_copy = MAX_VARINT_LEN.min(effective_len - start_pos);
    let mut tmp = [0u8; MAX_VARINT_LEN];
    let mut copied = 0;
    let mut cur_idx = start_idx;
    let mut cur_off = start_off;
    while copied < to_copy {
        if cur_idx >= num_chunks {
            unsafe { *out_val = 0 };
            return copied;
        }
        let ptr = ptrs[cur_idx];
        if ptr.is_null() {
            unsafe { *out_val = 0 };
            return copied;
        }
        // SAFETY: `ptr` points to `chunk_size` readable bytes.
        let chunk = unsafe { slice::from_raw_parts(ptr, chunk_size) };
        let take = (chunk_size - cur_off).min(to_copy - copied);
        tmp[copied..copied + take].copy_from_slice(&chunk[cur_off..cur_off + take]);
        copied += take;
        cur_off += take;
        if cur_off == chunk_size {
            cur_idx += 1;
            cur_off = 0;
        }
    }

    match read_raw_varint(&tmp[..copied]) {
        Ok((val, consumed)) => {
            unsafe { *out_val = val };
            consumed
        }
        Err(_) => {
            unsafe { *out_val = 0 };
            copied
        }
    }
}

/// # Safety
/// `chunks` must point to `num_chunks` pointers, each pointing to `chunk_size` writable bytes.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn yasvara_proto_chunked_edit_raw_fixed32(
    chunks: *const *mut u8,
    num_chunks: usize,
    chunk_size: usize,
    pos: usize,
    val: u32,
) -> bool {
    if chunks.is_null() || num_chunks == 0 || chunk_size == 0 {
        return false;
    }
    let end = match pos.checked_add(4) {
        Some(e) => e,
        None => return false,
    };
    let cap = match num_chunks.checked_mul(chunk_size) {
        Some(c) => c,
        None => return false,
    };
    if end > cap {
        return false;
    }

    // SAFETY: Caller guarantees `chunks` has `num_chunks` entries.
    let ptrs = unsafe { slice::from_raw_parts(chunks, num_chunks) };
    let bytes = val.to_le_bytes();
    let mut cur_idx = pos / chunk_size;
    let mut cur_off = pos % chunk_size;

    if chunk_size - cur_off >= 4 {
        let ptr = ptrs[cur_idx];
        if ptr.is_null() {
            return false;
        }
        // SAFETY: `ptr` points to `chunk_size` writable bytes.
        let chunk = unsafe { slice::from_raw_parts_mut(ptr, chunk_size) };
        chunk[cur_off..cur_off + 4].copy_from_slice(&bytes);
        return true;
    }

    let mut remaining = &bytes[..];
    while !remaining.is_empty() {
        if cur_idx >= num_chunks {
            return false;
        }
        let ptr = ptrs[cur_idx];
        if ptr.is_null() {
            return false;
        }
        // SAFETY: `ptr` points to `chunk_size` writable bytes.
        let chunk = unsafe { slice::from_raw_parts_mut(ptr, chunk_size) };
        let take = (chunk_size - cur_off).min(remaining.len());
        chunk[cur_off..cur_off + take].copy_from_slice(&remaining[..take]);
        remaining = &remaining[take..];
        cur_off += take;
        if cur_off == chunk_size {
            cur_idx += 1;
            cur_off = 0;
        }
    }
    true
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_wire_type_and_field_id() {
        assert_eq!(read_wire_type(17), 1);
        assert_eq!(read_field_id(17), 2);
        assert_eq!(read_wire_type(0), 0);
        assert_eq!(read_field_id(0), 0);
        assert_eq!(read_wire_type(u32::MAX), 7);
        assert_eq!(read_field_id(u32::MAX), u32::MAX >> 3);
    }

    #[test]
    fn test_varint_size_boundaries() {
        let cases: &[(u64, usize)] = &[
            (0, 1),
            (1, 1),
            (127, 1),
            (128, 2),
            (150, 2),
            (16383, 2),
            (16384, 3),
            (234134, 3),
            ((1u64 << 21) - 1, 3),
            (1u64 << 21, 4),
            ((1u64 << 28) - 1, 4),
            (1u64 << 28, 5),
            (u32::MAX as u64, 5),
            (u32::MAX as u64 + 1, 5),
            ((1u64 << 35) - 1, 5),
            (1u64 << 35, 6),
            ((1u64 << 63) - 1, 9),
            (1u64 << 63, 10),
            (u64::MAX - 1, 10),
            (u64::MAX, 10),
        ];
        for &(val, expected_len) in cases {
            assert_eq!(
                get_varint_size(val),
                expected_len,
                "get_varint_size({val:#x})"
            );
        }
    }

    #[test]
    fn test_varint_roundtrip_boundaries() {
        let values: &[u64] = &[
            0,
            1,
            127,
            128,
            150,
            16383,
            16384,
            234134,
            u32::MAX as u64,
            (u32::MAX as u64) + 1,
            1522865904593,
            (1u64 << 63) - 1,
            1u64 << 63,
            u64::MAX - 1,
            u64::MAX,
        ];
        for &val in values {
            let mut buf = [0xABu8; 11];
            let written = write_raw_varint(&mut buf, val).expect("write should succeed");
            assert_eq!(written, get_varint_size(val));
            assert_eq!(buf[written], 0xAB, "must not clobber trailing byte");
            let (decoded, consumed) = read_raw_varint(&buf[..written]).expect("read should succeed");
            assert_eq!(decoded, val);
            assert_eq!(consumed, written);
        }

        // Exact encoding spot checks matching protobuf_test.cpp
        let mut buf = [0xABu8; 11];
        assert_eq!(write_raw_varint(&mut buf, 150), Some(2));
        assert_eq!(&buf[..3], &[0x96, 0x01, 0xAB]);

        buf = [0xABu8; 11];
        assert_eq!(write_raw_varint(&mut buf, u64::MAX - 1), Some(10));
        assert_eq!(buf[0], 0xFE);
        assert_eq!(&buf[1..9], &[0xFF; 8]);
        assert_eq!(buf[9], 0x01);
        assert_eq!(buf[10], 0xAB);
    }

    #[test]
    fn test_varint_write_buffer_too_small() {
        let mut buf = [0xCDu8; 1];
        assert_eq!(write_raw_varint(&mut buf, 128), None);
        assert_eq!(buf, [0xCD]); // unchanged on failure

        let mut buf9 = [0xCDu8; 9];
        assert_eq!(write_raw_varint(&mut buf9, u64::MAX), None);
        assert_eq!(buf9, [0xCD; 9]);
    }

    #[test]
    fn test_varint_truncated_and_overflow() {
        // Empty
        assert_eq!(read_raw_varint(&[]), Err(VarintError::Truncated));
        // Single continuation byte
        assert_eq!(read_raw_varint(&[0x80]), Err(VarintError::Truncated));
        // 9 continuation bytes without terminator
        assert_eq!(read_raw_varint(&[0x80; 9]), Err(VarintError::Truncated));
        // 10th byte with value 0x02 (bit 64 set) -> Overflow
        let mut bad10 = [0xFFu8; 10];
        bad10[9] = 0x02;
        assert_eq!(read_raw_varint(&bad10), Err(VarintError::Overflow));
        // 11-byte varint (10th byte has continuation bit) -> Overflow
        let bad11 = [0x80, 0x80, 0x80, 0x80, 0x80, 0x80, 0x80, 0x80, 0x80, 0x80, 0x01];
        assert_eq!(read_raw_varint(&bad11), Err(VarintError::Overflow));
        // Valid 10-byte u64::MAX
        let mut max10 = [0xFFu8; 10];
        max10[9] = 0x01;
        assert_eq!(read_raw_varint(&max10), Ok((u64::MAX, 10)));
    }

    #[test]
    fn test_length_delimited_tag_header() {
        let mut header = [0xABu8; 20];
        let written = write_length_delimited_tag_header(&mut header, 3, 150).unwrap();
        assert_eq!(written, 3);
        assert_eq!(&header[..4], &[26, 0x96, 0x01, 0xAB]);

        let mut tiny = [0xABu8; 2];
        assert_eq!(write_length_delimited_tag_header(&mut tiny, 3, 150), None);
        assert_eq!(tiny, [0xAB; 2]);
    }

    #[test]
    fn test_zigzag_roundtrip() {
        let cases32: &[(i32, u32)] = &[
            (0, 0),
            (-1, 1),
            (1, 2),
            (-2, 3),
            (2147483647, 4294967294),
            (-2147483648, 4294967295),
        ];
        for &(signed, unsigned) in cases32 {
            assert_eq!(zigzag_encode32(signed), unsigned);
            assert_eq!(zigzag_decode32(unsigned), signed);
        }

        let cases64: &[(i64, u64)] = &[
            (0, 0),
            (-1, 1),
            (1, 2),
            (-2, 3),
            (i64::MAX, u64::MAX - 1),
            (i64::MIN, u64::MAX),
        ];
        for &(signed, unsigned) in cases64 {
            assert_eq!(zigzag_encode64(signed), unsigned);
            assert_eq!(zigzag_decode64(unsigned), signed);
        }
    }

    #[test]
    fn test_chunked_varint_and_edit_across_boundaries() {
        // Tiny 4-byte chunks force every multi-byte varint & fixed32 to cross boundaries.
        let mut c0 = [0u8; 4];
        let mut c1 = [0u8; 4];
        let mut c2 = [0u8; 4];
        let mut c3 = [0u8; 4];
        let mut c4 = [0u8; 4];
        let mut ptrs: [*mut u8; 5] = [
            c0.as_mut_ptr(),
            c1.as_mut_ptr(),
            c2.as_mut_ptr(),
            c3.as_mut_ptr(),
            c4.as_mut_ptr(),
        ];
        let const_ptrs: [*const u8; 5] = [
            c0.as_ptr(),
            c1.as_ptr(),
            c2.as_ptr(),
            c3.as_ptr(),
            c4.as_ptr(),
        ];

        let mut idx = 0usize;
        let mut off = 0usize;
        let n1 = unsafe {
            yasvara_proto_chunked_write_raw_varint(ptrs.as_ptr(), ptrs.len(), 4, &mut idx, &mut off, 127)
        };
        assert_eq!((n1, idx, off), (1, 0, 1));

        // 10-byte u64::MAX spans chunks 0 -> 1 -> 2
        let n2 = unsafe {
            yasvara_proto_chunked_write_raw_varint(ptrs.as_ptr(), ptrs.len(), 4, &mut idx, &mut off, u64::MAX)
        };
        assert_eq!((n2, idx, off), (10, 2, 3));

        // 5-byte u32::MAX spans chunks 2 -> 3 -> 4
        let n3 = unsafe {
            yasvara_proto_chunked_write_raw_varint(
                ptrs.as_ptr(),
                ptrs.len(),
                4,
                &mut idx,
                &mut off,
                u32::MAX as u64,
            )
        };
        assert_eq!((n3, idx, off), (5, 4, 0));

        // Total written = 16 bytes. Read them back.
        let total = 16;
        let mut v = 0u64;
        let r1 = unsafe {
            yasvara_proto_chunked_read_raw_varint(const_ptrs.as_ptr(), const_ptrs.len(), 4, total, 0, &mut v)
        };
        assert_eq!((r1, v), (1, 127));

        let r2 = unsafe {
            yasvara_proto_chunked_read_raw_varint(const_ptrs.as_ptr(), const_ptrs.len(), 4, total, 1, &mut v)
        };
        assert_eq!((r2, v), (10, u64::MAX));

        let r3 = unsafe {
            yasvara_proto_chunked_read_raw_varint(const_ptrs.as_ptr(), const_ptrs.len(), 4, total, 11, &mut v)
        };
        assert_eq!((r3, v), (5, u32::MAX as u64));

        // Truncated read at boundary (only 5 bytes left of a 10-byte varint)
        let r_trunc = unsafe {
            yasvara_proto_chunked_read_raw_varint(const_ptrs.as_ptr(), const_ptrs.len(), 4, 6, 1, &mut v)
        };
        assert_eq!((r_trunc, v), (5, 0));

        // 11-byte overflow varint across chunks advances 10 bytes and outputs 0
        let ov0 = [0x80u8; 4];
        let ov1 = [0x80u8; 4];
        let ov2 = [0x80u8; 4];
        let ov_ptrs = [ov0.as_ptr(), ov1.as_ptr(), ov2.as_ptr()];
        let r_ov = unsafe {
            yasvara_proto_chunked_read_raw_varint(ov_ptrs.as_ptr(), ov_ptrs.len(), 4, 12, 0, &mut v)
        };
        assert_eq!((r_ov, v), (10, 0));

        // Edit fixed32 across chunk 3 -> chunk 4 boundary (pos = 14)
        let ok = unsafe {
            yasvara_proto_chunked_edit_raw_fixed32(ptrs.as_ptr(), ptrs.len(), 4, 14, 0x1234_5678)
        };
        assert!(ok);
        assert_eq!(&c3[2..4], &[0x78, 0x56]);
        assert_eq!(&c4[0..2], &[0x34, 0x12]);

        // Out-of-bounds edit fails safely
        let oob = unsafe {
            yasvara_proto_chunked_edit_raw_fixed32(ptrs.as_ptr(), ptrs.len(), 4, 17, 0xDEAD_BEEF)
        };
        assert!(!oob);

        // Keep `ptrs` alive until end of test
        let _ = &mut ptrs;
    }

    #[test]
    fn test_ffi_null_and_error_handling() {
        let mut out = 999u64;
        unsafe {
            assert_eq!(yasvara_proto_write_raw_varint(std::ptr::null_mut(), 10, 42), 0);
            assert_eq!(yasvara_proto_read_raw_varint(std::ptr::null(), 10, &mut out), 0);
            assert_eq!(out, 0);
            assert_eq!(yasvara_proto_read_raw_varint([0x80u8].as_ptr(), 1, &mut out), 0);
            assert_eq!(out, 0);
            assert!(!yasvara_proto_chunked_edit_raw_fixed32(std::ptr::null(), 1, 4, 0, 1));
        }
    }
}
