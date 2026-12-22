// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

//! C ABI exports for `libyasvara_usb_fuse`.

use core::slice;

use crate::neon::{
    clean_ucs2_len, fuse_mount_hash, validate_fuse_header, validate_usb_descriptors,
};

/// # Safety
/// `raw` must be valid for `len` readable bytes.
#[no_mangle]
pub unsafe extern "C" fn yasvara_usb_validate_descriptors(raw: *const u8, len: usize) -> usize {
    if raw.is_null() || len == 0 {
        return 0;
    }
    // SAFETY: Caller guarantees `raw` spans `len` readable bytes.
    let s = unsafe { slice::from_raw_parts(raw, len) };
    validate_usb_descriptors(s)
}

/// # Safety
/// `ucs2` must be valid for `num_chars` readable `u16` elements.
#[no_mangle]
pub unsafe extern "C" fn yasvara_usb_clean_ucs2_len(ucs2: *const u16, num_chars: usize) -> usize {
    if ucs2.is_null() || num_chars == 0 {
        return 0;
    }
    // SAFETY: Caller guarantees `ucs2` spans `num_chars` readable `u16` elements.
    let s = unsafe { slice::from_raw_parts(ucs2, num_chars) };
    clean_ucs2_len(s)
}

#[no_mangle]
pub extern "C" fn yasvara_fuse_validate_header(
    packet_len: u32,
    opcode: u32,
    max_packet: u32,
) -> bool {
    validate_fuse_header(packet_len, opcode, max_packet)
}

#[no_mangle]
pub extern "C" fn yasvara_fuse_mount_hash(mount_id: i32) -> u32 {
    fuse_mount_hash(mount_id)
}
