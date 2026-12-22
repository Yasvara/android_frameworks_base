// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

#pragma once

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

/// Flat POD matching `com.android.server.wm.TaskSnapshotProto` (`windowmanager.proto`).
typedef struct YasvaraTaskSnapshotMeta {
    int64_t id;
    int32_t orientation;
    int32_t rotation;
    int32_t task_width;
    int32_t task_height;
    int32_t inset_left;
    int32_t inset_top;
    int32_t inset_right;
    int32_t inset_bottom;
    int32_t letterbox_inset_left;
    int32_t letterbox_inset_top;
    int32_t letterbox_inset_right;
    int32_t letterbox_inset_bottom;
    int32_t windowing_mode;
    int32_t appearance;
    int32_t ui_mode;
    int32_t density_dpi;
    uint8_t is_real_snapshot;
    uint8_t is_translucent;
    uint8_t _pad[2];
} YasvaraTaskSnapshotMeta;

/// Returns ABI struct size and alignment parity checks: out[0]=sizeof, out[1]=alignof.
void yasvara_snapshot_abi_sizes(size_t out[2]);

/// Encodes `YasvaraTaskSnapshotMeta` + `top_activity_component` UTF-8 bytes into canonical proto3.
/// Returns encoded byte length, or 0 on error (null pointer or `out_cap` too small).
size_t yasvara_snapshot_encode_proto(
    const YasvaraTaskSnapshotMeta* meta,
    const uint8_t* top_component_utf8,
    size_t top_component_len,
    uint8_t* out_buf,
    size_t out_cap);

/// Converts one row of RGBA_8888 / RGBX_8888 pixels (`pixel_count` pixels) into packed RGB_888.
/// `src_rgba` must have at least `pixel_count * 4` bytes; `dst_rgb` at least `pixel_count * 3` bytes.
void yasvara_rgba8888_to_rgb888_row(
    const uint8_t* src_rgba,
    uint8_t* dst_rgb,
    size_t pixel_count);

/// Converts one row of RGB_565 pixels (`pixel_count` pixels) into packed RGB_888.
/// `src_rgb565` must have at least `pixel_count * 2` bytes; `dst_rgb` at least `pixel_count * 3` bytes.
void yasvara_rgb565_to_rgb888_row(
    const uint16_t* src_rgb565,
    uint8_t* dst_rgb,
    size_t pixel_count);

/// Single-pass 2x2 box downscale of two RGBA_8888 source rows (`src_row0`, `src_row1`) into:
/// - `dst_rgb` (optional; if non-null, writes `dst_width * 3` packed RGB_888 bytes)
/// - `dst_rgba` (optional; if non-null, writes `dst_width * 4` RGBA_8888 bytes)
/// Requires `src_width >= dst_width * 2`.
void yasvara_downscale_2x_rgba8888_row(
    const uint8_t* src_row0,
    const uint8_t* src_row1,
    size_t src_width,
    uint8_t* dst_rgb,
    uint8_t* dst_rgba,
    size_t dst_width);

/// Single-pass Q8 bilinear downscale of two RGBA_8888 source rows (`src_row0`, `src_row1`)
/// with vertical weight `fy_q8` in `[0, 256]` into optional `dst_rgb` and/or `dst_rgba`.
void yasvara_downscale_bilinear_rgba8888_row(
    const uint8_t* src_row0,
    const uint8_t* src_row1,
    size_t src_width,
    uint32_t fy_q8,
    uint8_t* dst_rgb,
    uint8_t* dst_rgba,
    size_t dst_width);

/// Single-pass 2x2 box downscale of two RGB_565 source rows into optional `dst_rgb` and/or `dst_rgb565`.
void yasvara_downscale_2x_rgb565_row(
    const uint16_t* src_row0,
    const uint16_t* src_row1,
    size_t src_width,
    uint8_t* dst_rgb,
    uint16_t* dst_rgb565,
    size_t dst_width);

/// Single-pass Q8 bilinear downscale of two RGB_565 source rows (`fy_q8` in `[0, 256]`)
/// into optional `dst_rgb` and/or `dst_rgb565`.
void yasvara_downscale_bilinear_rgb565_row(
    const uint16_t* src_row0,
    const uint16_t* src_row1,
    size_t src_width,
    uint32_t fy_q8,
    uint8_t* dst_rgb,
    uint16_t* dst_rgb565,
    size_t dst_width);

/// Streaming output callback for pure-Rust baseline JFIF 4:2:0 JPEG encoding.
/// Must return `true` if all `len` bytes were written, `false` on I/O error.
typedef bool (*YasvaraWriteFn)(void* ctx, const uint8_t* data, size_t len);

/// Pure-Rust hand-written AArch64 NEON baseline JFIF 4:2:0 JPEG encoder for strided
/// `RGBA_8888` / `RGBX_8888` pixel buffers. Zero heap allocations, zero `libjpeg`.
bool yasvara_encode_jpeg_rgba8888(
    const uint8_t* src_rgba,
    size_t width,
    size_t height,
    size_t stride_pixels,
    int32_t quality,
    YasvaraWriteFn write_fn,
    void* ctx);

/// Pure-Rust baseline JFIF 4:2:0 JPEG encoder for strided `RGB_565` pixel buffers.
/// Zero heap allocations, zero `libjpeg`.
bool yasvara_encode_jpeg_rgb565(
    const uint16_t* src_rgb565,
    size_t width,
    size_t height,
    size_t stride_pixels,
    int32_t quality,
    YasvaraWriteFn write_fn,
    void* ctx);

#ifdef __cplusplus
}
#endif
