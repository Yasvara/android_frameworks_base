// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

#pragma once

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

/// Walks untrusted raw USB descriptors `[bLength, bDescriptorType, ...]` and returns
/// the validated byte prefix length (guaranteed <= `len`, zero overread, all `bLength >= 2`).
size_t yasvara_usb_validate_descriptors(const uint8_t* raw, size_t len);

/// AArch64 NEON 8-lane UTF-16LE scanner: returns the clean `jchar` count (up to the first
/// embedded NUL or `num_chars`) for untrusted USB string descriptors.
size_t yasvara_usb_clean_ucs2_len(const uint16_t* ucs2, size_t num_chars);

/// Validates a FUSE request header (`len`, `opcode`) against AppFuse bounds (`40 <= len <= max_packet`).
bool yasvara_fuse_validate_header(uint32_t packet_len, uint32_t opcode, uint32_t max_packet);

/// ARMv8 CRC32C mount-ID hash for AppFuse bridge tracking.
uint32_t yasvara_fuse_mount_hash(int32_t mount_id);

#ifdef __cplusplus
}
#endif
