// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

#ifndef YASVARA_IMAGEDECODER_CORE_H_
#define YASVARA_IMAGEDECODER_CORE_H_

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

/* Returns true iff mime[0..len] is exactly "image/heif" or "image/avif". */
bool yasvara_imgdec_is_heif_or_avif_mime(const uint8_t* mime, size_t len);

/* Returns 0=ok, 1=invalid fd (<0), 2=negative offset (<0). */
int32_t yasvara_imgdec_validate_pfd_params(int32_t fd, int64_t offset, int64_t length);

/* Maps SkCodec::Result to onPartialImageError (0=success, >0=DecodeException, -1=fatal I/O). */
int32_t yasvara_imgdec_map_codec_result(int32_t result, int32_t k_success, int32_t k_incomplete,
                                        int32_t k_error_in_input, int32_t ex_incomplete,
                                        int32_t ex_malformed);

/* Copies 4 contiguous int32_t values (LTRB insets/padding) via AArch64 128-bit NEON. */
void yasvara_imgdec_copy_rect4_neon(const int32_t* src4, int32_t* dst4);

/* Hardware ARMv8 CRC32C over arbitrary byte buffers. */
uint32_t yasvara_imgdec_crc32c(const uint8_t* data, size_t len);

#ifdef __cplusplus
}
#endif

#endif  // YASVARA_IMAGEDECODER_CORE_H_
