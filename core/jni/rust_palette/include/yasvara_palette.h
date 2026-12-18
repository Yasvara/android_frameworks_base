/*
 * Copyright (C) 2026 The Yasvara Project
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

#pragma once

#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

/**
 * Quantizes an ARGB_8888 pixel array using Celebi's method:
 * 5-bit RGB Wu variance-minimizing box splitting followed by
 * Weighted Square Means (WSMeans) K-Means in CIE L*a*b* (D50).
 *
 * Pixels with alpha < 255 are ignored.
 *
 * @param pixels     Pointer to `len` ARGB_8888 pixels.
 * @param len        Number of pixels in `pixels`.
 * @param max_colors Maximum number of quantized colors to extract.
 * @param out_colors Output buffer for ARGB_8888 colors (opaque, 0xFFRRGGBB).
 * @param out_pops   Output buffer for pixel populations corresponding to `out_colors`.
 * @param out_cap    Capacity (number of entries) of `out_colors` and `out_pops`.
 * @return           Number of quantized colors written (<= min(max_colors, out_cap)).
 */
size_t yasvara_celebi_quantize(const uint32_t* pixels,
                               size_t len,
                               uint32_t max_colors,
                               uint32_t* out_colors,
                               uint32_t* out_pops,
                               size_t out_cap);

#ifdef __cplusplus
}
#endif
