/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */

#pragma once

#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

// Column-major 4x4 matrix multiply: out = u * v (aliasing-safe: out may equal u or v).
void hwui_rs_mat4_mul(float out[16], const float u[16], const float v[16]);

// General (affine/perspective) 4-corner bounding rect transform matching Matrix4::mapRect.
void hwui_rs_mat4_map_rect_general(const float m[16], float* left, float* top, float* right,
                                   float* bottom);

// Fast dirty-rect union: dst = union(dst, src), skipping empty rects.
void hwui_rs_damage_join_rect(float dst_ltrb[4], const float src_ltrb[4]);

// Separable NEON128 Gaussian blur passes matching android::uirenderer::Blur.
void hwui_rs_blur_horizontal(const float* weights, int32_t radius, const uint8_t* source,
                             uint8_t* dest, int32_t width, int32_t height);
void hwui_rs_blur_vertical(const float* weights, int32_t radius, const uint8_t* source,
                           uint8_t* dest, int32_t width, int32_t height);

#ifdef __cplusplus
}
#endif
