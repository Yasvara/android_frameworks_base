// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

//! Safe, bounds-checked Rust binary header, PNG chunk, IDMAP v2, and
//! hardware-accelerated CRC32 validator for `frameworks/base/libs/androidfw`.

#![allow(clippy::missing_safety_doc)]

use core::slice;

// ---------------------------------------------------------------------------
// Hardware-accelerated IEEE 802.3 CRC32 (4-way PMULL + ARMv8 __crc32d)
// ---------------------------------------------------------------------------

/// Computes hardware-accelerated IEEE 802.3 CRC32 (0xEDB88320) delegating to
/// `yasvara_hw::simd::crc32_hw` (4-way PMULL + `__crc32d` on AArch64, scalar
/// fallback on non-AArch64 hosts).
#[no_mangle]
pub unsafe extern "C" fn yasvara_androidfw_crc32(init: u32, data: *const u8, len: usize) -> u32 {
    if data.is_null() || len == 0 {
        return init;
    }
    // SAFETY: Caller guarantees `data` is valid for `len` bytes.
    let bytes = slice::from_raw_parts(data, len);
    yasvara_hw::simd::crc32_hw(init, bytes)
}

// ---------------------------------------------------------------------------
// PNG chunk scanner, stripper & CRC32 verifier
// ---------------------------------------------------------------------------

pub const YASVARA_PNG_OK: i32 = 0;
pub const YASVARA_PNG_ERR_NULL: i32 = -1;
pub const YASVARA_PNG_ERR_BAD_SIGNATURE: i32 = -2;
pub const YASVARA_PNG_ERR_TRUNCATED_HEADER: i32 = -3;
pub const YASVARA_PNG_ERR_CHUNK_TOO_LARGE: i32 = -4;
pub const YASVARA_PNG_ERR_CRC_MISMATCH: i32 = -5;
pub const YASVARA_PNG_ERR_BUFFER_TOO_SMALL: i32 = -6;

const PNG_SIGNATURE: [u8; 8] = [0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A];
const PNG_MIN_CHUNK_SIZE: usize = 12; // length (4) + type (4) + crc32 (4)

const PNG_CHUNK_IHDR: u32 = u32::from_be_bytes(*b"IHDR");
const PNG_CHUNK_IDAT: u32 = u32::from_be_bytes(*b"IDAT");
const PNG_CHUNK_IEND: u32 = u32::from_be_bytes(*b"IEND");
const PNG_CHUNK_PLTE: u32 = u32::from_be_bytes(*b"PLTE");
const PNG_CHUNK_TRNS: u32 = u32::from_be_bytes(*b"tRNS");
const PNG_CHUNK_SRGB: u32 = u32::from_be_bytes(*b"sRGB");

#[inline]
const fn is_png_chunk_allowed(chunk_type: u32) -> bool {
    matches!(
        chunk_type,
        PNG_CHUNK_IHDR
            | PNG_CHUNK_IDAT
            | PNG_CHUNK_IEND
            | PNG_CHUNK_PLTE
            | PNG_CHUNK_TRNS
            | PNG_CHUNK_SRGB
    )
}

#[inline]
fn read_be_u32(buf: &[u8], offset: usize) -> Option<u32> {
    let end = offset.checked_add(4)?;
    let bytes: [u8; 4] = buf.get(offset..end)?.try_into().ok()?;
    Some(u32::from_be_bytes(bytes))
}

#[repr(C)]
#[derive(Debug, Default, Clone, Copy, PartialEq, Eq)]
pub struct YasvaraPngWindowResult {
    pub window_start: usize,
    pub window_end: usize,
    pub effective_data_len: usize,
    pub hit_iend: bool,
    pub err_chunk_type: u32,
    pub err_chunk_len: u32,
    pub err_offset: usize,
    pub err_expected_crc: u32,
    pub err_actual_crc: u32,
}

/// Safe slice-based PNG signature check.
#[inline]
pub fn png_has_signature(data: &[u8]) -> bool {
    data.len() >= PNG_SIGNATURE.len() && data[..PNG_SIGNATURE.len()] == PNG_SIGNATURE
}

/// Safe slice-based single PNG chunk CRC32 verifier (`[len:4][type:4][data:len][crc:4]`).
pub fn png_verify_chunk_crc(chunk: &[u8]) -> bool {
    if chunk.len() < PNG_MIN_CHUNK_SIZE {
        return false;
    }
    let Some(chunk_len) = read_be_u32(chunk, 0) else {
        return false;
    };
    let Some(total_len) = (chunk_len as usize).checked_add(PNG_MIN_CHUNK_SIZE) else {
        return false;
    };
    if chunk.len() != total_len {
        return false;
    }
    let crc_offset = total_len - 4;
    let Some(expected_crc) = read_be_u32(chunk, crc_offset) else {
        return false;
    };
    let actual_crc = yasvara_hw::simd::crc32_hw(0, &chunk[4..crc_offset]);
    actual_crc == expected_crc
}

/// Safe slice-based PNG chunk window scanner matching `PngChunkFilter::Next`.
pub fn png_next_window(
    data: &[u8],
    current_offset: usize,
    verify_crc: bool,
) -> (i32, YasvaraPngWindowResult) {
    let mut res = YasvaraPngWindowResult {
        window_start: current_offset,
        window_end: current_offset,
        effective_data_len: data.len(),
        hit_iend: false,
        err_chunk_type: 0,
        err_chunk_len: 0,
        err_offset: 0,
        err_expected_crc: 0,
        err_actual_crc: 0,
    };

    if current_offset > data.len() {
        res.err_offset = current_offset;
        return (YASVARA_PNG_ERR_TRUNCATED_HEADER, res);
    }

    while res.window_end < data.len() {
        let remaining = data.len() - res.window_end;
        if remaining < PNG_MIN_CHUNK_SIZE {
            res.err_offset = res.window_end;
            return (YASVARA_PNG_ERR_TRUNCATED_HEADER, res);
        }

        let Some(chunk_len_u32) = read_be_u32(data, res.window_end) else {
            res.err_offset = res.window_end;
            return (YASVARA_PNG_ERR_TRUNCATED_HEADER, res);
        };
        let Some(chunk_type) = read_be_u32(data, res.window_end + 4) else {
            res.err_offset = res.window_end;
            return (YASVARA_PNG_ERR_TRUNCATED_HEADER, res);
        };

        let chunk_len = chunk_len_u32 as usize;
        let max_payload = remaining - PNG_MIN_CHUNK_SIZE;
        if chunk_len > max_payload {
            res.err_chunk_type = chunk_type;
            res.err_chunk_len = chunk_len_u32;
            res.err_offset = res.window_end + PNG_MIN_CHUNK_SIZE;
            return (YASVARA_PNG_ERR_CHUNK_TOO_LARGE, res);
        }

        let chunk_total = PNG_MIN_CHUNK_SIZE + chunk_len;
        let next_end = res.window_end + chunk_total;

        if is_png_chunk_allowed(chunk_type) {
            if verify_crc {
                let crc_offset = next_end - 4;
                let Some(expected_crc) = read_be_u32(data, crc_offset) else {
                    res.err_offset = res.window_end;
                    return (YASVARA_PNG_ERR_TRUNCATED_HEADER, res);
                };
                let actual_crc = yasvara_hw::simd::crc32_hw(0, &data[res.window_end + 4..crc_offset]);
                if actual_crc != expected_crc {
                    res.err_chunk_type = chunk_type;
                    res.err_chunk_len = chunk_len_u32;
                    res.err_offset = res.window_end;
                    res.err_expected_crc = expected_crc;
                    res.err_actual_crc = actual_crc;
                    return (YASVARA_PNG_ERR_CRC_MISMATCH, res);
                }
            }

            res.window_end = next_end;
            if chunk_type == PNG_CHUNK_IEND {
                // Truncate any trailing garbage after IEND (b/38169876).
                res.effective_data_len = res.window_end;
                res.hit_iend = true;
                break;
            }
        } else {
            if res.window_start != res.window_end {
                break;
            }
            res.window_end = next_end;
            res.window_start = next_end;
        }
    }

    (YASVARA_PNG_OK, res)
}

/// Safe slice-based one-shot PNG chunk stripper & optional CRC32 verifier.
pub fn png_strip_chunks(input: &[u8], output: &mut [u8], verify_crc: bool) -> Result<usize, i32> {
    if !png_has_signature(input) {
        return Err(YASVARA_PNG_ERR_BAD_SIGNATURE);
    }
    if output.len() < PNG_SIGNATURE.len() {
        return Err(YASVARA_PNG_ERR_BUFFER_TOO_SMALL);
    }
    output[..PNG_SIGNATURE.len()].copy_from_slice(&PNG_SIGNATURE);
    let mut written = PNG_SIGNATURE.len();
    let mut offset = PNG_SIGNATURE.len();

    while offset < input.len() {
        let (status, win) = png_next_window(input, offset, verify_crc);
        if status != YASVARA_PNG_OK {
            return Err(status);
        }
        let span = &input[win.window_start..win.window_end];
        if !span.is_empty() {
            let new_written = written
                .checked_add(span.len())
                .ok_or(YASVARA_PNG_ERR_BUFFER_TOO_SMALL)?;
            if new_written > output.len() {
                return Err(YASVARA_PNG_ERR_BUFFER_TOO_SMALL);
            }
            output[written..new_written].copy_from_slice(span);
            written = new_written;
        }
        offset = win.window_end;
        if win.hit_iend || win.window_start == win.window_end {
            break;
        }
    }

    Ok(written)
}

#[no_mangle]
pub unsafe extern "C" fn yasvara_png_has_signature(data: *const u8, len: usize) -> bool {
    if data.is_null() || len < PNG_SIGNATURE.len() {
        return false;
    }
    let bytes = slice::from_raw_parts(data, len);
    png_has_signature(bytes)
}

#[no_mangle]
pub unsafe extern "C" fn yasvara_png_verify_chunk_crc(
    chunk_data: *const u8,
    chunk_total_len: usize,
) -> bool {
    if chunk_data.is_null() || chunk_total_len < PNG_MIN_CHUNK_SIZE {
        return false;
    }
    let bytes = slice::from_raw_parts(chunk_data, chunk_total_len);
    png_verify_chunk_crc(bytes)
}

#[no_mangle]
pub unsafe extern "C" fn yasvara_png_next_window(
    data: *const u8,
    data_len: usize,
    current_offset: usize,
    verify_crc: bool,
    out: *mut YasvaraPngWindowResult,
) -> i32 {
    if out.is_null() || (data.is_null() && data_len > 0) {
        return YASVARA_PNG_ERR_NULL;
    }
    let bytes = if data_len == 0 {
        &[]
    } else {
        slice::from_raw_parts(data, data_len)
    };
    let (status, res) = png_next_window(bytes, current_offset, verify_crc);
    *out = res;
    status
}

#[no_mangle]
pub unsafe extern "C" fn yasvara_png_strip_chunks(
    input: *const u8,
    input_len: usize,
    output: *mut u8,
    output_cap: usize,
    out_written: *mut usize,
    verify_crc: bool,
) -> i32 {
    if input.is_null() || output.is_null() || out_written.is_null() {
        return YASVARA_PNG_ERR_NULL;
    }
    let in_slice = slice::from_raw_parts(input, input_len);
    let out_slice = slice::from_raw_parts_mut(output, output_cap);
    match png_strip_chunks(in_slice, out_slice, verify_crc) {
        Ok(written) => {
            *out_written = written;
            YASVARA_PNG_OK
        }
        Err(code) => {
            *out_written = 0;
            code
        }
    }
}

// ---------------------------------------------------------------------------
// IDMAP v2 binary header & section bounds validator
// ---------------------------------------------------------------------------

pub const YASVARA_IDMAP_OK: i32 = 0;
pub const YASVARA_IDMAP_ERR_NULL: i32 = -1;
pub const YASVARA_IDMAP_ERR_UNALIGNED: i32 = -2;
pub const YASVARA_IDMAP_ERR_TRUNCATED: i32 = -3;
pub const YASVARA_IDMAP_ERR_BAD_MAGIC: i32 = -4;
pub const YASVARA_IDMAP_ERR_BAD_VERSION: i32 = -5;
pub const YASVARA_IDMAP_ERR_NONZERO_PADDING: i32 = -6;
pub const YASVARA_IDMAP_ERR_OVERFLOW: i32 = -7;
pub const YASVARA_IDMAP_ERR_TRAILING_BYTES: i32 = -8;
pub const YASVARA_IDMAP_ERR_INVALID_INDEX: i32 = -9;
pub const YASVARA_IDMAP_ERR_INVALID_STRUCT_SIZE: i32 = -10;

const IDMAP_HEADER_SIZE: usize = 24; // 6 x u32
const IDMAP_CONSTRAINT_SIZE: usize = 8; // 2 x u32
const IDMAP_DATA_HEADER_SIZE: usize = 24; // 6 x u32
const IDMAP_INLINE_ENTRY_SIZE: usize = 8; // 2 x u32

#[repr(C)]
#[derive(Debug, Default, Clone, Copy, PartialEq, Eq)]
pub struct YasvaraIdmapLayout {
    pub magic: u32,
    pub version: u32,
    pub target_crc32: u32,
    pub overlay_crc32: u32,

    pub target_path_offset: usize,
    pub target_path_len: usize,
    pub overlay_path_offset: usize,
    pub overlay_path_len: usize,

    pub constraint_count: u32,
    pub constraints_offset: usize,

    pub data_header_offset: usize,

    pub target_entry_count: u32,
    pub target_entries_target_id_offset: usize,
    pub target_entries_overlay_id_offset: usize,

    pub target_inline_entry_count: u32,
    pub target_inline_target_id_offset: usize,
    pub target_inline_entry_offset: usize,

    pub target_inline_entry_value_count: u32,
    pub target_inline_values_offset: usize,

    pub configuration_count: u32,
    pub configurations_offset: usize,

    pub overlay_entry_count: u32,
    pub overlay_entries_overlay_id_offset: usize,
    pub overlay_entries_target_id_offset: usize,

    pub string_pool_offset: usize,
    pub string_pool_len: usize,

    pub trailing_bytes: usize,
}

struct IdmapCursor<'a> {
    data: &'a [u8],
    pos: usize,
}

impl<'a> IdmapCursor<'a> {
    #[inline]
    fn new(data: &'a [u8]) -> Self {
        Self { data, pos: 0 }
    }

    #[inline]
    fn remaining(&self) -> usize {
        self.data.len() - self.pos
    }

    #[inline]
    fn read_u32_le(&mut self) -> Result<u32, i32> {
        if (self.pos & 3) != 0 {
            return Err(YASVARA_IDMAP_ERR_UNALIGNED);
        }
        let end = self.pos.checked_add(4).ok_or(YASVARA_IDMAP_ERR_OVERFLOW)?;
        let bytes: [u8; 4] = self
            .data
            .get(self.pos..end)
            .ok_or(YASVARA_IDMAP_ERR_TRUNCATED)?
            .try_into()
            .map_err(|_| YASVARA_IDMAP_ERR_TRUNCATED)?;
        self.pos = end;
        Ok(u32::from_le_bytes(bytes))
    }

    #[inline]
    fn advance_array(&mut self, elem_size: usize, count: u32) -> Result<usize, i32> {
        if (self.pos & 3) != 0 {
            return Err(YASVARA_IDMAP_ERR_UNALIGNED);
        }
        let byte_len = elem_size
            .checked_mul(count as usize)
            .ok_or(YASVARA_IDMAP_ERR_OVERFLOW)?;
        let end = self
            .pos
            .checked_add(byte_len)
            .ok_or(YASVARA_IDMAP_ERR_OVERFLOW)?;
        if end > self.data.len() {
            return Err(YASVARA_IDMAP_ERR_TRUNCATED);
        }
        let start = self.pos;
        self.pos = end;
        Ok(start)
    }

    /// Reads a 4-byte-aligned, length-prefixed string with strict bounds-checked
    /// zero-padding to the next 4-byte boundary.
    fn read_padded_string(&mut self) -> Result<(usize, usize), i32> {
        let len = self.read_u32_le()? as usize;
        let start = self.pos;
        let end = start.checked_add(len).ok_or(YASVARA_IDMAP_ERR_OVERFLOW)?;
        if end > self.data.len() {
            return Err(YASVARA_IDMAP_ERR_TRUNCATED);
        }
        let padding = (4 - (end & 3)) & 3;
        let padded_end = end.checked_add(padding).ok_or(YASVARA_IDMAP_ERR_OVERFLOW)?;
        let pad_slice = self
            .data
            .get(end..padded_end)
            .ok_or(YASVARA_IDMAP_ERR_TRUNCATED)?;
        if pad_slice.iter().any(|&b| b != 0) {
            return Err(YASVARA_IDMAP_ERR_NONZERO_PADDING);
        }
        self.pos = padded_end;
        Ok((start, len))
    }
}

/// Safe slice-based IDMAP v2 validator.
pub fn idmap_validate_header(
    data: &[u8],
    expected_magic: u32,
    expected_version: u32,
    inline_value_size: usize,
    config_desc_size: usize,
) -> (i32, YasvaraIdmapLayout) {
    let mut layout = YasvaraIdmapLayout::default();

    // Struct sizes must be non-zero multiples of 4 to preserve 4-byte alignment
    // of every subsequent IDMAP section.
    if inline_value_size < 4
        || (inline_value_size & 3) != 0
        || config_desc_size == 0
        || (config_desc_size & 3) != 0
    {
        return (YASVARA_IDMAP_ERR_INVALID_STRUCT_SIZE, layout);
    }

    if data.len() < IDMAP_HEADER_SIZE {
        return (YASVARA_IDMAP_ERR_TRUNCATED, layout);
    }

    let mut cursor = IdmapCursor::new(data);

    let magic = match cursor.read_u32_le() {
        Ok(v) => v,
        Err(e) => return (e, layout),
    };
    let version = match cursor.read_u32_le() {
        Ok(v) => v,
        Err(e) => return (e, layout),
    };
    let target_crc32 = match cursor.read_u32_le() {
        Ok(v) => v,
        Err(e) => return (e, layout),
    };
    let overlay_crc32 = match cursor.read_u32_le() {
        Ok(v) => v,
        Err(e) => return (e, layout),
    };
    // fulfilled_policies & enforce_overlayable
    if let Err(e) = cursor.read_u32_le() {
        return (e, layout);
    }
    if let Err(e) = cursor.read_u32_le() {
        return (e, layout);
    }

    layout.magic = magic;
    layout.version = version;
    layout.target_crc32 = target_crc32;
    layout.overlay_crc32 = overlay_crc32;

    if magic != expected_magic {
        return (YASVARA_IDMAP_ERR_BAD_MAGIC, layout);
    }
    if version != expected_version {
        return (YASVARA_IDMAP_ERR_BAD_VERSION, layout);
    }

    // Header strings: target_path, overlay_path, target_name, debug_info.
    match cursor.read_padded_string() {
        Ok((off, len)) => {
            layout.target_path_offset = off;
            layout.target_path_len = len;
        }
        Err(e) => return (e, layout),
    }
    match cursor.read_padded_string() {
        Ok((off, len)) => {
            layout.overlay_path_offset = off;
            layout.overlay_path_len = len;
        }
        Err(e) => return (e, layout),
    }
    if let Err(e) = cursor.read_padded_string() {
        return (e, layout);
    }
    if let Err(e) = cursor.read_padded_string() {
        return (e, layout);
    }

    // Constraints section.
    let constraint_count = match cursor.read_u32_le() {
        Ok(v) => v,
        Err(e) => return (e, layout),
    };
    layout.constraint_count = constraint_count;
    layout.constraints_offset = match cursor.advance_array(IDMAP_CONSTRAINT_SIZE, constraint_count)
    {
        Ok(off) => off,
        Err(e) => return (e, layout),
    };

    // Data block header (24 bytes).
    if cursor.remaining() < IDMAP_DATA_HEADER_SIZE {
        return (YASVARA_IDMAP_ERR_TRUNCATED, layout);
    }
    layout.data_header_offset = cursor.pos;

    let target_entry_count = match cursor.read_u32_le() {
        Ok(v) => v,
        Err(e) => return (e, layout),
    };
    let target_inline_entry_count = match cursor.read_u32_le() {
        Ok(v) => v,
        Err(e) => return (e, layout),
    };
    let target_inline_entry_value_count = match cursor.read_u32_le() {
        Ok(v) => v,
        Err(e) => return (e, layout),
    };
    let configuration_count = match cursor.read_u32_le() {
        Ok(v) => v,
        Err(e) => return (e, layout),
    };
    let overlay_entry_count = match cursor.read_u32_le() {
        Ok(v) => v,
        Err(e) => return (e, layout),
    };
    // string_pool_index_offset
    if let Err(e) = cursor.read_u32_le() {
        return (e, layout);
    }

    layout.target_entry_count = target_entry_count;
    layout.target_inline_entry_count = target_inline_entry_count;
    layout.target_inline_entry_value_count = target_inline_entry_value_count;
    layout.configuration_count = configuration_count;
    layout.overlay_entry_count = overlay_entry_count;

    // Target entries: target_id[], overlay_id[].
    layout.target_entries_target_id_offset = match cursor.advance_array(4, target_entry_count) {
        Ok(off) => off,
        Err(e) => return (e, layout),
    };
    layout.target_entries_overlay_id_offset = match cursor.advance_array(4, target_entry_count) {
        Ok(off) => off,
        Err(e) => return (e, layout),
    };

    // Target inline entries: target_id[], entry[].
    layout.target_inline_target_id_offset =
        match cursor.advance_array(4, target_inline_entry_count) {
            Ok(off) => off,
            Err(e) => return (e, layout),
        };
    layout.target_inline_entry_offset =
        match cursor.advance_array(IDMAP_INLINE_ENTRY_SIZE, target_inline_entry_count) {
            Ok(off) => off,
            Err(e) => return (e, layout),
        };

    // Target inline entry values.
    layout.target_inline_values_offset =
        match cursor.advance_array(inline_value_size, target_inline_entry_value_count) {
            Ok(off) => off,
            Err(e) => return (e, layout),
        };

    // Configurations.
    layout.configurations_offset =
        match cursor.advance_array(config_desc_size, configuration_count) {
            Ok(off) => off,
            Err(e) => return (e, layout),
        };

    // Overlay entries: overlay_id[], target_id[].
    layout.overlay_entries_overlay_id_offset = match cursor.advance_array(4, overlay_entry_count) {
        Ok(off) => off,
        Err(e) => return (e, layout),
    };
    layout.overlay_entries_target_id_offset = match cursor.advance_array(4, overlay_entry_count) {
        Ok(off) => off,
        Err(e) => return (e, layout),
    };

    // String pool (padded string blob).
    match cursor.read_padded_string() {
        Ok((off, len)) => {
            layout.string_pool_offset = off;
            layout.string_pool_len = len;
        }
        Err(e) => return (e, layout),
    }

    // Must consume the entire buffer with zero trailing bytes.
    if cursor.remaining() != 0 {
        layout.trailing_bytes = cursor.remaining();
        return (YASVARA_IDMAP_ERR_TRAILING_BYTES, layout);
    }

    // Validate inline entry index ranges and config indices upfront to prevent
    // out-of-bounds reads in `IdmapResMap::Lookup`.
    for i in 0..(target_inline_entry_count as usize) {
        let off = layout.target_inline_entry_offset + i * IDMAP_INLINE_ENTRY_SIZE;
        let start_idx = u32::from_le_bytes(data[off..off + 4].try_into().unwrap());
        let val_count = u32::from_le_bytes(data[off + 4..off + 8].try_into().unwrap());
        let Some(end_idx) = start_idx.checked_add(val_count) else {
            return (YASVARA_IDMAP_ERR_INVALID_INDEX, layout);
        };
        if end_idx > target_inline_entry_value_count {
            return (YASVARA_IDMAP_ERR_INVALID_INDEX, layout);
        }
    }

    for i in 0..(target_inline_entry_value_count as usize) {
        let off = layout.target_inline_values_offset + i * inline_value_size;
        let config_idx = u32::from_le_bytes(data[off..off + 4].try_into().unwrap());
        if config_idx >= configuration_count {
            return (YASVARA_IDMAP_ERR_INVALID_INDEX, layout);
        }
    }

    (YASVARA_IDMAP_OK, layout)
}

#[no_mangle]
pub unsafe extern "C" fn yasvara_idmap_validate_header(
    data: *const u8,
    data_len: usize,
    expected_magic: u32,
    expected_version: u32,
    inline_value_size: usize,
    config_desc_size: usize,
    out: *mut YasvaraIdmapLayout,
) -> i32 {
    if out.is_null() || data.is_null() {
        return YASVARA_IDMAP_ERR_NULL;
    }
    if (data as usize & 3) != 0 {
        *out = YasvaraIdmapLayout::default();
        return YASVARA_IDMAP_ERR_UNALIGNED;
    }
    // SAFETY: Caller guarantees `data` is valid for `data_len` bytes.
    let bytes = slice::from_raw_parts(data, data_len);
    let (status, layout) = idmap_validate_header(
        bytes,
        expected_magic,
        expected_version,
        inline_value_size,
        config_desc_size,
    );
    *out = layout;
    status
}

// ---------------------------------------------------------------------------
// Unit tests
// ---------------------------------------------------------------------------

#[cfg(test)]
mod tests {
    use super::*;

    fn make_png_chunk(chunk_type: &[u8; 4], payload: &[u8]) -> Vec<u8> {
        let mut out = Vec::with_capacity(12 + payload.len());
        out.extend_from_slice(&(payload.len() as u32).to_be_bytes());
        out.extend_from_slice(chunk_type);
        out.extend_from_slice(payload);
        let crc = yasvara_hw::simd::crc32_hw(0, &out[4..]);
        out.extend_from_slice(&crc.to_be_bytes());
        out
    }

    fn push_idmap_string(buf: &mut Vec<u8>, s: &[u8]) {
        buf.extend_from_slice(&(s.len() as u32).to_le_bytes());
        buf.extend_from_slice(s);
        let pad = (4 - (s.len() & 3)) & 3;
        buf.resize(buf.len() + pad, 0u8);
    }

    fn build_valid_idmap(
        magic: u32,
        version: u32,
        inline_value_size: usize,
        config_desc_size: usize,
    ) -> Vec<u8> {
        let mut buf = Vec::new();
        // Idmap_header (24 bytes)
        buf.extend_from_slice(&magic.to_le_bytes());
        buf.extend_from_slice(&version.to_le_bytes());
        buf.extend_from_slice(&0x1122_3344u32.to_le_bytes()); // target_crc32
        buf.extend_from_slice(&0x5566_7788u32.to_le_bytes()); // overlay_crc32
        buf.extend_from_slice(&1u32.to_le_bytes()); // fulfilled_policies
        buf.extend_from_slice(&1u32.to_le_bytes()); // enforce_overlayable

        // 4 header strings
        push_idmap_string(&mut buf, b"/system/framework/framework-res.apk");
        push_idmap_string(&mut buf, b"/vendor/overlay/test.apk");
        push_idmap_string(&mut buf, b"overlayable");
        push_idmap_string(&mut buf, b"");

        // 1 constraint (8 bytes)
        buf.extend_from_slice(&1u32.to_le_bytes());
        buf.extend_from_slice(&0u32.to_le_bytes()); // constraint_type
        buf.extend_from_slice(&42u32.to_le_bytes()); // constraint_value

        // Idmap_data_header (24 bytes)
        buf.extend_from_slice(&2u32.to_le_bytes()); // target_entry_count
        buf.extend_from_slice(&1u32.to_le_bytes()); // target_inline_entry_count
        buf.extend_from_slice(&1u32.to_le_bytes()); // target_inline_entry_value_count
        buf.extend_from_slice(&1u32.to_le_bytes()); // configuration_count
        buf.extend_from_slice(&2u32.to_le_bytes()); // overlay_entry_count
        buf.extend_from_slice(&10u32.to_le_bytes()); // string_pool_index_offset

        // target_entries: 2 target_ids + 2 overlay_ids
        buf.extend_from_slice(&0x7f01_0001u32.to_le_bytes());
        buf.extend_from_slice(&0x7f01_0002u32.to_le_bytes());
        buf.extend_from_slice(&0x7f02_0001u32.to_le_bytes());
        buf.extend_from_slice(&0x7f02_0002u32.to_le_bytes());

        // target_inline_entries: 1 target_id + 1 (start_value_index=0, value_count=1)
        buf.extend_from_slice(&0x7f01_0003u32.to_le_bytes());
        buf.extend_from_slice(&0u32.to_le_bytes());
        buf.extend_from_slice(&1u32.to_le_bytes());

        // target_inline_entry_values: 1 entry with config_index = 0
        let val_start = buf.len();
        buf.resize(val_start + inline_value_size, 0u8);
        buf[val_start..val_start + 4].copy_from_slice(&0u32.to_le_bytes());

        // configurations: 1 ConfigDescription
        let cfg_start = buf.len();
        buf.resize(cfg_start + config_desc_size, 0u8);

        // overlay_entries: 2 overlay_ids + 2 target_ids
        buf.extend_from_slice(&0x7f02_0001u32.to_le_bytes());
        buf.extend_from_slice(&0x7f02_0002u32.to_le_bytes());
        buf.extend_from_slice(&0x7f01_0001u32.to_le_bytes());
        buf.extend_from_slice(&0x7f01_0002u32.to_le_bytes());

        // string_pool
        push_idmap_string(&mut buf, b"pool");

        buf
    }

    #[test]
    fn test_crc32_ieee_standard_vector_and_chaining() {
        let data = b"123456789";
        let crc = unsafe { yasvara_androidfw_crc32(0, data.as_ptr(), data.len()) };
        assert_eq!(crc, 0xCBF4_3926);

        let part1 = unsafe { yasvara_androidfw_crc32(0, data.as_ptr(), 4) };
        let chained = unsafe { yasvara_androidfw_crc32(part1, data[4..].as_ptr(), 5) };
        assert_eq!(chained, 0xCBF4_3926);

        // Null / zero-length safety.
        assert_eq!(unsafe { yasvara_androidfw_crc32(0xDEAD_BEEF, core::ptr::null(), 10) }, 0xDEAD_BEEF);
        assert_eq!(unsafe { yasvara_androidfw_crc32(0xCAFE_BABE, data.as_ptr(), 0) }, 0xCAFE_BABE);
    }

    #[test]
    fn test_png_strip_chunks_and_crc_verification() {
        let mut png = Vec::new();
        png.extend_from_slice(&PNG_SIGNATURE);
        let ihdr = make_png_chunk(b"IHDR", &[0u8; 13]);
        let text = make_png_chunk(b"tEXt", b"Comment\0strip-me");
        let idat = make_png_chunk(b"IDAT", b"compressed-pixel-data-payload");
        let iend = make_png_chunk(b"IEND", b"");
        png.extend_from_slice(&ihdr);
        png.extend_from_slice(&text);
        png.extend_from_slice(&idat);
        png.extend_from_slice(&iend);
        png.extend_from_slice(b"trailing-garbage-b38169876");

        assert!(png_has_signature(&png));
        assert!(png_verify_chunk_crc(&ihdr));
        assert!(png_verify_chunk_crc(&idat));
        assert!(png_verify_chunk_crc(&iend));

        let mut stripped = vec![0u8; png.len()];
        let written = png_strip_chunks(&png, &mut stripped, true).expect("strip should succeed");

        let mut expected = Vec::new();
        expected.extend_from_slice(&PNG_SIGNATURE);
        expected.extend_from_slice(&ihdr);
        expected.extend_from_slice(&idat);
        expected.extend_from_slice(&iend);
        assert_eq!(&stripped[..written], expected.as_slice());

        // Corrupt a byte in IDAT payload and confirm CRC verification catches it.
        let mut corrupt = png.clone();
        let idat_payload_idx = PNG_SIGNATURE.len() + ihdr.len() + text.len() + 8;
        corrupt[idat_payload_idx] ^= 0xFF;
        assert_eq!(
            png_strip_chunks(&corrupt, &mut stripped, true),
            Err(YASVARA_PNG_ERR_CRC_MISMATCH)
        );
        // With verify_crc = false (PngChunkFilter legacy mode), it still strips cleanly.
        assert_eq!(
            png_strip_chunks(&corrupt, &mut stripped, false),
            Ok(expected.len())
        );
    }

    #[test]
    fn test_png_rejects_overflow_and_truncation() {
        let mut png = Vec::new();
        png.extend_from_slice(&PNG_SIGNATURE);
        // Chunk claiming length 0xFFFF_FFF8 (integer overflow trap in naive C++)
        png.extend_from_slice(&0xFFFF_FFF8u32.to_be_bytes());
        png.extend_from_slice(b"IHDR");
        png.extend_from_slice(&0u32.to_be_bytes());

        let (status, res) = png_next_window(&png, PNG_SIGNATURE.len(), false);
        assert_eq!(status, YASVARA_PNG_ERR_CHUNK_TOO_LARGE);
        assert_eq!(res.err_chunk_type, PNG_CHUNK_IHDR);
        assert_eq!(res.err_chunk_len, 0xFFFF_FFF8);

        // Truncated header (< 12 bytes after signature)
        let mut short_png = Vec::new();
        short_png.extend_from_slice(&PNG_SIGNATURE);
        short_png.extend_from_slice(&[0u8; 7]);
        let (status2, res2) = png_next_window(&short_png, PNG_SIGNATURE.len(), false);
        assert_eq!(status2, YASVARA_PNG_ERR_TRUNCATED_HEADER);
        assert_eq!(res2.err_offset, PNG_SIGNATURE.len());
    }

    #[test]
    fn test_idmap_validate_header_valid_and_errors() {
        const MAGIC: u32 = 0x504D_4449;
        const VERSION: u32 = 0x0000_000B;
        const INLINE_VAL_SIZE: usize = 12;
        const CONFIG_DESC_SIZE: usize = 64;

        let valid = build_valid_idmap(MAGIC, VERSION, INLINE_VAL_SIZE, CONFIG_DESC_SIZE);
        let (status, layout) =
            idmap_validate_header(&valid, MAGIC, VERSION, INLINE_VAL_SIZE, CONFIG_DESC_SIZE);
        assert_eq!(status, YASVARA_IDMAP_OK);
        assert_eq!(layout.magic, MAGIC);
        assert_eq!(layout.version, VERSION);
        assert_eq!(layout.target_crc32, 0x1122_3344);
        assert_eq!(layout.overlay_crc32, 0x5566_7788);
        assert_eq!(
            &valid[layout.target_path_offset..layout.target_path_offset + layout.target_path_len],
            b"/system/framework/framework-res.apk"
        );
        assert_eq!(
            &valid[layout.overlay_path_offset..layout.overlay_path_offset + layout.overlay_path_len],
            b"/vendor/overlay/test.apk"
        );
        assert_eq!(
            &valid[layout.string_pool_offset..layout.string_pool_offset + layout.string_pool_len],
            b"pool"
        );
        assert_eq!(layout.constraint_count, 1);
        assert_eq!(layout.target_entry_count, 2);
        assert_eq!(layout.target_inline_entry_count, 1);
        assert_eq!(layout.target_inline_entry_value_count, 1);
        assert_eq!(layout.configuration_count, 1);
        assert_eq!(layout.overlay_entry_count, 2);

        // Bad magic
        let mut bad_magic = valid.clone();
        bad_magic[0] ^= 0x01;
        let (st, l) = idmap_validate_header(&bad_magic, MAGIC, VERSION, INLINE_VAL_SIZE, CONFIG_DESC_SIZE);
        assert_eq!(st, YASVARA_IDMAP_ERR_BAD_MAGIC);
        assert_eq!(l.magic, MAGIC ^ 0x01);

        // Bad version
        let mut bad_ver = valid.clone();
        bad_ver[4] = 0x0A;
        let (st, l) = idmap_validate_header(&bad_ver, MAGIC, VERSION, INLINE_VAL_SIZE, CONFIG_DESC_SIZE);
        assert_eq!(st, YASVARA_IDMAP_ERR_BAD_VERSION);
        assert_eq!(l.version, 0x0A);

        // Non-zero string padding (target_path is 35 bytes -> 1 padding byte at 24 + 4 + 35 = 63)
        let mut bad_pad = valid.clone();
        bad_pad[24 + 4 + 35] = 0xAA;
        let (st, _) = idmap_validate_header(&bad_pad, MAGIC, VERSION, INLINE_VAL_SIZE, CONFIG_DESC_SIZE);
        assert_eq!(st, YASVARA_IDMAP_ERR_NONZERO_PADDING);

        // Truncated right before string padding byte (catches original Idmap.cpp OOB read!)
        let trunc_pad = &valid[..24 + 4 + 35];
        let (st, _) = idmap_validate_header(trunc_pad, MAGIC, VERSION, INLINE_VAL_SIZE, CONFIG_DESC_SIZE);
        assert_eq!(st, YASVARA_IDMAP_ERR_TRUNCATED);

        // Trailing bytes
        let mut trailing = valid.clone();
        trailing.extend_from_slice(&[0u8; 4]);
        let (st, l) = idmap_validate_header(&trailing, MAGIC, VERSION, INLINE_VAL_SIZE, CONFIG_DESC_SIZE);
        assert_eq!(st, YASVARA_IDMAP_ERR_TRAILING_BYTES);
        assert_eq!(l.trailing_bytes, 4);

        // Out-of-bounds inline config_index
        let mut bad_cfg_idx = valid.clone();
        bad_cfg_idx[layout.target_inline_values_offset..layout.target_inline_values_offset + 4]
            .copy_from_slice(&99u32.to_le_bytes());
        let (st, _) = idmap_validate_header(&bad_cfg_idx, MAGIC, VERSION, INLINE_VAL_SIZE, CONFIG_DESC_SIZE);
        assert_eq!(st, YASVARA_IDMAP_ERR_INVALID_INDEX);

        // Unaligned pointer via FFI
        let mut unaligned = vec![0u8; valid.len() + 4];
        unaligned[1..1 + valid.len()].copy_from_slice(&valid);
        let mut out_layout = YasvaraIdmapLayout::default();
        let st = unsafe {
            yasvara_idmap_validate_header(
                unaligned.as_ptr().add(1),
                valid.len(),
                MAGIC,
                VERSION,
                INLINE_VAL_SIZE,
                CONFIG_DESC_SIZE,
                &mut out_layout,
            )
        };
        assert_eq!(st, YASVARA_IDMAP_ERR_UNALIGNED);
    }
}
