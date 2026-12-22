// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

//! Pure C ABI boundary for `libyasvara_snapshot`. Zero business logic.

use core::ffi::c_void;
use core::mem::{align_of, size_of};
use core::slice;

use crate::jpeg::{self, WriteFn};
use crate::neon;
use crate::proto::{encode_task_snapshot_proto, YasvaraTaskSnapshotMeta};

/// # Safety
/// `out` must be a valid writable pointer to at least 2 `usize` elements.
#[no_mangle]
pub unsafe extern "C" fn yasvara_snapshot_abi_sizes(out: *mut usize) {
    if out.is_null() {
        return;
    }
    // SAFETY: per this function's contract.
    let s = unsafe { slice::from_raw_parts_mut(out, 2) };
    s[0] = size_of::<YasvaraTaskSnapshotMeta>();
    s[1] = align_of::<YasvaraTaskSnapshotMeta>();
}

/// # Safety
/// `meta` must point to a valid `YasvaraTaskSnapshotMeta`.
/// `top_component_utf8` must be valid for `top_component_len` bytes when `top_component_len > 0`.
/// `out_buf` must be valid for `out_cap` writable bytes.
#[no_mangle]
pub unsafe extern "C" fn yasvara_snapshot_encode_proto(
    meta: *const YasvaraTaskSnapshotMeta,
    top_component_utf8: *const u8,
    top_component_len: usize,
    out_buf: *mut u8,
    out_cap: usize,
) -> usize {
    if meta.is_null() || out_buf.is_null() || out_cap == 0 {
        return 0;
    }
    let comp = if top_component_len == 0 {
        &[]
    } else if top_component_utf8.is_null() {
        return 0;
    } else {
        // SAFETY: per this function's contract.
        unsafe { slice::from_raw_parts(top_component_utf8, top_component_len) }
    };
    // SAFETY: per this function's contract.
    let meta_ref = unsafe { &*meta };
    // SAFETY: per this function's contract.
    let out = unsafe { slice::from_raw_parts_mut(out_buf, out_cap) };
    encode_task_snapshot_proto(meta_ref, comp, out).unwrap_or(0)
}

/// # Safety
/// `src_rgba` must be valid for `pixel_count * 4` bytes; `dst_rgb` for `pixel_count * 3` bytes.
#[no_mangle]
pub unsafe extern "C" fn yasvara_rgba8888_to_rgb888_row(
    src_rgba: *const u8,
    dst_rgb: *mut u8,
    pixel_count: usize,
) {
    if pixel_count == 0 || src_rgba.is_null() || dst_rgb.is_null() {
        return;
    }
    let Some(src_len) = pixel_count.checked_mul(4) else { return; };
    let Some(dst_len) = pixel_count.checked_mul(3) else { return; };
    // SAFETY: per this function's contract.
    let src = unsafe { slice::from_raw_parts(src_rgba, src_len) };
    // SAFETY: per this function's contract.
    let dst = unsafe { slice::from_raw_parts_mut(dst_rgb, dst_len) };
    neon::rgba8888_to_rgb888_row(src, dst, pixel_count);
}

/// # Safety
/// `src_rgb565` must be valid for `pixel_count` `u16`s; `dst_rgb` for `pixel_count * 3` bytes.
#[no_mangle]
pub unsafe extern "C" fn yasvara_rgb565_to_rgb888_row(
    src_rgb565: *const u16,
    dst_rgb: *mut u8,
    pixel_count: usize,
) {
    if pixel_count == 0 || src_rgb565.is_null() || dst_rgb.is_null() {
        return;
    }
    let Some(dst_len) = pixel_count.checked_mul(3) else { return; };
    // SAFETY: per this function's contract.
    let src = unsafe { slice::from_raw_parts(src_rgb565, pixel_count) };
    // SAFETY: per this function's contract.
    let dst = unsafe { slice::from_raw_parts_mut(dst_rgb, dst_len) };
    neon::rgb565_to_rgb888_row(src, dst, pixel_count);
}

/// # Safety
/// `src_row0` and `src_row1` must be valid for `src_width * 4` bytes;
/// `dst_rgb` (if non-null) for `dst_width * 3` bytes; `dst_rgba` (if non-null) for `dst_width * 4` bytes.
#[no_mangle]
pub unsafe extern "C" fn yasvara_downscale_2x_rgba8888_row(
    src_row0: *const u8,
    src_row1: *const u8,
    src_width: usize,
    dst_rgb: *mut u8,
    dst_rgba: *mut u8,
    dst_width: usize,
) {
    if dst_width == 0 || src_width < dst_width.saturating_mul(2)
        || src_row0.is_null() || src_row1.is_null()
        || (dst_rgb.is_null() && dst_rgba.is_null())
    {
        return;
    }
    let Some(src_len) = src_width.checked_mul(4) else { return; };
    let Some(rgb_len) = dst_width.checked_mul(3) else { return; };
    let Some(rgba_len) = dst_width.checked_mul(4) else { return; };
    // SAFETY: per this function's contract.
    let r0 = unsafe { slice::from_raw_parts(src_row0, src_len) };
    // SAFETY: per this function's contract.
    let r1 = unsafe { slice::from_raw_parts(src_row1, src_len) };
    let out_rgb = if dst_rgb.is_null() {
        None
    } else {
        // SAFETY: per this function's contract.
        Some(unsafe { slice::from_raw_parts_mut(dst_rgb, rgb_len) })
    };
    let out_rgba = if dst_rgba.is_null() {
        None
    } else {
        // SAFETY: per this function's contract.
        Some(unsafe { slice::from_raw_parts_mut(dst_rgba, rgba_len) })
    };
    neon::downscale_2x_rgba8888_row(r0, r1, src_width, out_rgb, out_rgba, dst_width);
}

/// # Safety
/// `src_row0` and `src_row1` must be valid for `src_width * 4` bytes;
/// `dst_rgb` (if non-null) for `dst_width * 3` bytes; `dst_rgba` (if non-null) for `dst_width * 4` bytes.
#[no_mangle]
pub unsafe extern "C" fn yasvara_downscale_bilinear_rgba8888_row(
    src_row0: *const u8,
    src_row1: *const u8,
    src_width: usize,
    fy_q8: u32,
    dst_rgb: *mut u8,
    dst_rgba: *mut u8,
    dst_width: usize,
) {
    if dst_width == 0 || src_width == 0
        || src_row0.is_null() || src_row1.is_null()
        || (dst_rgb.is_null() && dst_rgba.is_null())
    {
        return;
    }
    let Some(src_len) = src_width.checked_mul(4) else { return; };
    let Some(rgb_len) = dst_width.checked_mul(3) else { return; };
    let Some(rgba_len) = dst_width.checked_mul(4) else { return; };
    // SAFETY: per this function's contract.
    let r0 = unsafe { slice::from_raw_parts(src_row0, src_len) };
    // SAFETY: per this function's contract.
    let r1 = unsafe { slice::from_raw_parts(src_row1, src_len) };
    let out_rgb = if dst_rgb.is_null() {
        None
    } else {
        // SAFETY: per this function's contract.
        Some(unsafe { slice::from_raw_parts_mut(dst_rgb, rgb_len) })
    };
    let out_rgba = if dst_rgba.is_null() {
        None
    } else {
        // SAFETY: per this function's contract.
        Some(unsafe { slice::from_raw_parts_mut(dst_rgba, rgba_len) })
    };
    neon::downscale_bilinear_rgba8888_row(r0, r1, src_width, fy_q8, out_rgb, out_rgba, dst_width);
}

/// # Safety
/// `src_row0` and `src_row1` must be valid for `src_width` `u16`s;
/// `dst_rgb` (if non-null) for `dst_width * 3` bytes; `dst_rgb565` (if non-null) for `dst_width` `u16`s.
#[no_mangle]
pub unsafe extern "C" fn yasvara_downscale_2x_rgb565_row(
    src_row0: *const u16,
    src_row1: *const u16,
    src_width: usize,
    dst_rgb: *mut u8,
    dst_rgb565: *mut u16,
    dst_width: usize,
) {
    if dst_width == 0 || src_width < dst_width.saturating_mul(2)
        || src_row0.is_null() || src_row1.is_null()
        || (dst_rgb.is_null() && dst_rgb565.is_null())
    {
        return;
    }
    let Some(rgb_len) = dst_width.checked_mul(3) else { return; };
    // SAFETY: per this function's contract.
    let r0 = unsafe { slice::from_raw_parts(src_row0, src_width) };
    // SAFETY: per this function's contract.
    let r1 = unsafe { slice::from_raw_parts(src_row1, src_width) };
    let out_rgb = if dst_rgb.is_null() {
        None
    } else {
        // SAFETY: per this function's contract.
        Some(unsafe { slice::from_raw_parts_mut(dst_rgb, rgb_len) })
    };
    let out_565 = if dst_rgb565.is_null() {
        None
    } else {
        // SAFETY: per this function's contract.
        Some(unsafe { slice::from_raw_parts_mut(dst_rgb565, dst_width) })
    };
    neon::downscale_2x_rgb565_row(r0, r1, src_width, out_rgb, out_565, dst_width);
}

/// # Safety
/// `src_row0` and `src_row1` must be valid for `src_width` `u16`s;
/// `dst_rgb` (if non-null) for `dst_width * 3` bytes; `dst_rgb565` (if non-null) for `dst_width` `u16`s.
#[no_mangle]
pub unsafe extern "C" fn yasvara_downscale_bilinear_rgb565_row(
    src_row0: *const u16,
    src_row1: *const u16,
    src_width: usize,
    fy_q8: u32,
    dst_rgb: *mut u8,
    dst_rgb565: *mut u16,
    dst_width: usize,
) {
    if dst_width == 0 || src_width == 0
        || src_row0.is_null() || src_row1.is_null()
        || (dst_rgb.is_null() && dst_rgb565.is_null())
    {
        return;
    }
    let Some(rgb_len) = dst_width.checked_mul(3) else { return; };
    // SAFETY: per this function's contract.
    let r0 = unsafe { slice::from_raw_parts(src_row0, src_width) };
    // SAFETY: per this function's contract.
    let r1 = unsafe { slice::from_raw_parts(src_row1, src_width) };
    let out_rgb = if dst_rgb.is_null() {
        None
    } else {
        // SAFETY: per this function's contract.
        Some(unsafe { slice::from_raw_parts_mut(dst_rgb, rgb_len) })
    };
    let out_565 = if dst_rgb565.is_null() {
        None
    } else {
        // SAFETY: per this function's contract.
        Some(unsafe { slice::from_raw_parts_mut(dst_rgb565, dst_width) })
    };
    neon::downscale_bilinear_rgb565_row(r0, r1, src_width, fy_q8, out_rgb, out_565, dst_width);
}

/// # Safety
/// `src_rgba` must be valid for `((height - 1) * stride_pixels + width) * 4` readable bytes.
/// `write_fn` must be a valid non-null function pointer accepting `ctx`.
#[no_mangle]
pub unsafe extern "C" fn yasvara_encode_jpeg_rgba8888(
    src_rgba: *const u8,
    width: usize,
    height: usize,
    stride_pixels: usize,
    quality: i32,
    write_fn: Option<WriteFn>,
    ctx: *mut c_void,
) -> bool {
    let Some(wfn) = write_fn else { return false; };
    if src_rgba.is_null() || width == 0 || height == 0 || stride_pixels < width {
        return false;
    }
    let Some(total_pixels) = (height - 1)
        .checked_mul(stride_pixels)
        .and_then(|n| n.checked_add(width))
    else {
        return false;
    };
    let Some(total_bytes) = total_pixels.checked_mul(4) else {
        return false;
    };
    // SAFETY: per this function's contract.
    let src = unsafe { slice::from_raw_parts(src_rgba, total_bytes) };
    jpeg::encode_jpeg_rgba8888(src, width, height, stride_pixels, quality, wfn, ctx)
}

/// # Safety
/// `src_rgb565` must be valid for `(height - 1) * stride_pixels + width` readable `u16`s.
/// `write_fn` must be a valid non-null function pointer accepting `ctx`.
#[no_mangle]
pub unsafe extern "C" fn yasvara_encode_jpeg_rgb565(
    src_rgb565: *const u16,
    width: usize,
    height: usize,
    stride_pixels: usize,
    quality: i32,
    write_fn: Option<WriteFn>,
    ctx: *mut c_void,
) -> bool {
    let Some(wfn) = write_fn else { return false; };
    if src_rgb565.is_null() || width == 0 || height == 0 || stride_pixels < width {
        return false;
    }
    let Some(total_pixels) = (height - 1)
        .checked_mul(stride_pixels)
        .and_then(|n| n.checked_add(width))
    else {
        return false;
    };
    // SAFETY: per this function's contract.
    let src = unsafe { slice::from_raw_parts(src_rgb565, total_pixels) };
    jpeg::encode_jpeg_rgb565(src, width, height, stride_pixels, quality, wfn, ctx)
}
