// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

//! C FFI surface for `libyasvara_pm_dataloader`.

use core::slice;

use crate::{
    decode_block_header, encode_request_command, file_id_to_index, file_index_to_id,
    is_okay_handshake, neon, verity_tree_size, YasvaraPmBlockHeader, YasvaraPmFileIdxSet,
    YASVARA_PM_HDR_INVALID,
};

#[no_mangle]
pub unsafe extern "C" fn yasvara_pm_decode_block_header(
    data: *const u8,
    len: usize,
    out_header: *mut YasvaraPmBlockHeader,
) -> i32 {
    if data.is_null() || out_header.is_null() {
        return YASVARA_PM_HDR_INVALID;
    }
    // SAFETY: Caller guarantees `data` points to `len` readable bytes and `out_header` is valid.
    let bytes = unsafe { slice::from_raw_parts(data, len) };
    let (status, header) = decode_block_header(bytes);
    // SAFETY: `out_header` is non-null and properly aligned per C ABI.
    unsafe {
        *out_header = header;
    }
    status
}

#[no_mangle]
pub unsafe extern "C" fn yasvara_pm_encode_request_command(
    request_type: i16,
    file_idx: i16,
    block_idx: i32,
    out_buf: *mut u8,
) {
    if out_buf.is_null() {
        return;
    }
    let encoded = encode_request_command(request_type, file_idx, block_idx);
    // SAFETY: Caller guarantees `out_buf` points to at least 12 writable bytes.
    unsafe {
        core::ptr::copy_nonoverlapping(encoded.as_ptr(), out_buf, 12);
    }
}

#[no_mangle]
pub extern "C" fn yasvara_pm_verity_tree_size(file_size: i64) -> i64 {
    verity_tree_size(file_size)
}

#[no_mangle]
pub unsafe extern "C" fn yasvara_pm_file_id_to_index(file_id: *const u8) -> i16 {
    if file_id.is_null() {
        return -1;
    }
    // SAFETY: Caller guarantees `file_id` points to 16 readable bytes.
    let bytes = unsafe { slice::from_raw_parts(file_id, 16) };
    let mut arr = [0u8; 16];
    arr.copy_from_slice(bytes);
    file_id_to_index(&arr)
}

#[no_mangle]
pub unsafe extern "C" fn yasvara_pm_file_index_to_id(
    mode: i8,
    file_idx: i16,
    out_file_id: *mut u8,
) -> bool {
    if out_file_id.is_null() {
        return false;
    }
    let out = file_index_to_id(mode, file_idx);
    // SAFETY: Caller guarantees `out_file_id` points to 16 writable bytes.
    unsafe {
        core::ptr::copy_nonoverlapping(out.as_ptr(), out_file_id, 16);
    }
    true
}

#[no_mangle]
pub unsafe extern "C" fn yasvara_pm_is_okay_handshake(buf: *const u8) -> bool {
    if buf.is_null() {
        return false;
    }
    // SAFETY: Caller guarantees `buf` points to 4 readable bytes.
    let bytes = unsafe { slice::from_raw_parts(buf, 4) };
    is_okay_handshake(bytes)
}

#[no_mangle]
pub unsafe extern "C" fn yasvara_pm_file_set_init(set: *mut YasvaraPmFileIdxSet) {
    if set.is_null() {
        return;
    }
    // SAFETY: Caller guarantees `set` is valid for writes.
    unsafe {
        (*set).len = 0;
    }
}

#[no_mangle]
pub unsafe extern "C" fn yasvara_pm_file_set_insert(
    set: *mut YasvaraPmFileIdxSet,
    file_idx: i16,
) -> bool {
    if set.is_null() {
        return false;
    }
    // SAFETY: Caller guarantees exclusive mutable access to `set`.
    let s = unsafe { &mut *set };
    s.insert(file_idx)
}

#[no_mangle]
pub unsafe extern "C" fn yasvara_pm_file_set_erase(
    set: *mut YasvaraPmFileIdxSet,
    file_idx: i16,
) -> bool {
    if set.is_null() {
        return false;
    }
    // SAFETY: Caller guarantees exclusive mutable access to `set`.
    let s = unsafe { &mut *set };
    s.erase(file_idx)
}

#[no_mangle]
pub unsafe extern "C" fn yasvara_pm_file_set_contains(
    set: *const YasvaraPmFileIdxSet,
    file_idx: i16,
) -> bool {
    if set.is_null() {
        return false;
    }
    // SAFETY: Caller guarantees valid read access to `set`.
    let s = unsafe { &*set };
    s.contains(file_idx)
}

#[no_mangle]
pub unsafe extern "C" fn yasvara_pm_crc32c(data: *const u8, len: usize, init: u32) -> u32 {
    if data.is_null() || len == 0 {
        return init;
    }
    // SAFETY: Caller guarantees `data` points to `len` readable bytes.
    let bytes = unsafe { slice::from_raw_parts(data, len) };
    neon::crc32c_bytes(bytes, init)
}
