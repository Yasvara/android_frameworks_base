// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

//! C FFI surface for `libyasvara_media_hal`.

use core::ffi::c_char;
use core::slice;

use crate::{
    aidl_to_native_audio_type, deemphasis_for_region, format_alsa, format_ipv4, format_ipv6,
    format_mac, map_regions, neon, program_info_flags, rds_for_region, YasvaraRadioBandInput,
    YasvaraRadioMappedBand,
};

#[no_mangle]
pub unsafe extern "C" fn yasvara_radio_map_regions(
    bands: *const YasvaraRadioBandInput,
    bands_len: usize,
    out: *mut YasvaraRadioMappedBand,
    out_cap: usize,
) -> usize {
    if bands.is_null() || bands_len == 0 {
        return 0;
    }
    // SAFETY: Caller guarantees `bands` points to `bands_len` readable entries.
    let band_slice = unsafe { slice::from_raw_parts(bands, bands_len) };
    let out_slice = if out.is_null() || out_cap == 0 {
        &mut [][..]
    } else {
        // SAFETY: Caller guarantees `out` points to `out_cap` writable entries.
        unsafe { slice::from_raw_parts_mut(out, out_cap) }
    };
    map_regions(band_slice, out_slice)
}

#[no_mangle]
pub extern "C" fn yasvara_radio_rds_for_region(rds: bool, region: i32) -> u32 {
    rds_for_region(rds, region)
}

#[no_mangle]
pub extern "C" fn yasvara_radio_deemphasis_for_region(region: i32) -> u32 {
    deemphasis_for_region(region)
}

#[no_mangle]
pub extern "C" fn yasvara_radio_program_info_flags(
    base_flags: i32,
    tuned: bool,
    stereo: bool,
) -> i32 {
    program_info_flags(base_flags, tuned, stereo)
}

#[no_mangle]
pub unsafe extern "C" fn yasvara_radio_copy_u32_to_i32(
    dst: *mut i32,
    src: *const u32,
    len: usize,
) {
    if dst.is_null() || src.is_null() || len == 0 {
        return;
    }
    // SAFETY: Caller guarantees non-overlapping valid buffers of length `len`.
    let d = unsafe { slice::from_raw_parts_mut(dst, len) };
    // SAFETY: Caller guarantees valid readable buffer of length `len`.
    let s = unsafe { slice::from_raw_parts(src, len) };
    neon::copy_u32_to_i32_neon(d, s);
}

#[no_mangle]
pub unsafe extern "C" fn yasvara_radio_copy_u64_to_i64(
    dst: *mut i64,
    src: *const u64,
    len: usize,
) {
    if dst.is_null() || src.is_null() || len == 0 {
        return;
    }
    // SAFETY: Caller guarantees non-overlapping valid buffers of length `len`.
    let d = unsafe { slice::from_raw_parts_mut(dst, len) };
    // SAFETY: Caller guarantees valid readable buffer of length `len`.
    let s = unsafe { slice::from_raw_parts(src, len) };
    neon::copy_u64_to_i64_neon(d, s);
}

#[no_mangle]
pub unsafe extern "C" fn yasvara_tv_aidl_to_native_audio_type(
    aidl_type: i32,
    connection: *const c_char,
    connection_len: usize,
) -> u32 {
    let conn = if connection.is_null() || connection_len == 0 {
        &[][..]
    } else {
        // SAFETY: Caller guarantees `connection` points to `connection_len` readable bytes.
        unsafe { slice::from_raw_parts(connection as *const u8, connection_len) }
    };
    aidl_to_native_audio_type(aidl_type, conn)
}

#[no_mangle]
pub unsafe extern "C" fn yasvara_tv_format_mac(
    addr: *const u8,
    len: usize,
    out_buf: *mut c_char,
    out_cap: usize,
) -> usize {
    if out_buf.is_null() || out_cap == 0 {
        return 0;
    }
    let src = if addr.is_null() || len == 0 {
        &[][..]
    } else {
        // SAFETY: Caller guarantees `addr` points to `len` readable bytes.
        unsafe { slice::from_raw_parts(addr, len) }
    };
    // SAFETY: Caller guarantees `out_buf` points to `out_cap` writable bytes.
    let dst = unsafe { slice::from_raw_parts_mut(out_buf as *mut u8, out_cap) };
    format_mac(src, dst)
}

#[no_mangle]
pub unsafe extern "C" fn yasvara_tv_format_ipv4(
    addr: *const u8,
    len: usize,
    out_buf: *mut c_char,
    out_cap: usize,
) -> usize {
    if out_buf.is_null() || out_cap == 0 {
        return 0;
    }
    let src = if addr.is_null() || len == 0 {
        &[][..]
    } else {
        // SAFETY: Caller guarantees `addr` points to `len` readable bytes.
        unsafe { slice::from_raw_parts(addr, len) }
    };
    // SAFETY: Caller guarantees `out_buf` points to `out_cap` writable bytes.
    let dst = unsafe { slice::from_raw_parts_mut(out_buf as *mut u8, out_cap) };
    format_ipv4(src, dst)
}

#[no_mangle]
pub unsafe extern "C" fn yasvara_tv_format_ipv6(
    addr: *const i32,
    len: usize,
    out_buf: *mut c_char,
    out_cap: usize,
) -> usize {
    if out_buf.is_null() || out_cap == 0 {
        return 0;
    }
    let src = if addr.is_null() || len == 0 {
        &[][..]
    } else {
        // SAFETY: Caller guarantees `addr` points to `len` readable `i32`s.
        unsafe { slice::from_raw_parts(addr, len) }
    };
    // SAFETY: Caller guarantees `out_buf` points to `out_cap` writable bytes.
    let dst = unsafe { slice::from_raw_parts_mut(out_buf as *mut u8, out_cap) };
    format_ipv6(src, dst)
}

#[no_mangle]
pub unsafe extern "C" fn yasvara_tv_format_alsa(
    card: i32,
    device: i32,
    out_buf: *mut c_char,
    out_cap: usize,
) -> usize {
    if out_buf.is_null() || out_cap == 0 {
        return 0;
    }
    // SAFETY: Caller guarantees `out_buf` points to `out_cap` writable bytes.
    let dst = unsafe { slice::from_raw_parts_mut(out_buf as *mut u8, out_cap) };
    format_alsa(card, device, dst)
}

#[no_mangle]
pub unsafe extern "C" fn yasvara_tv_find_stream_id(
    stream_ids: *const i32,
    len: usize,
    target: i32,
) -> i32 {
    if stream_ids.is_null() || len == 0 {
        return -1;
    }
    // SAFETY: Caller guarantees `stream_ids` points to `len` readable `i32`s.
    let ids = unsafe { slice::from_raw_parts(stream_ids, len) };
    match neon::find_i32_neon(ids, target) {
        Some(idx) => idx as i32,
        None => -1,
    }
}
