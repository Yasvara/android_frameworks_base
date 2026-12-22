// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

//! `libyasvara_usb_fuse` — SPEC-0068 pure `#![no_std]` AArch64 NEON & CRC32C USB descriptor
//! and AppFuse hardening engine.

#![cfg_attr(not(test), no_std)]
#![allow(missing_docs)]

pub mod ffi;
pub mod neon;

#[cfg(test)]
mod tests {
    use super::neon::{
        clean_ucs2_len, fuse_mount_hash, validate_fuse_header, validate_usb_descriptors,
    };

    #[test]
    fn usb_descriptors_valid_tlv_chain() {
        let raw = [
            18u8, 1, 0, 2, 0, 0, 0, 64, 0xD1, 0x18, 0xE7, 0x4E, 0, 1, 1, 2, 3, 1, // 18B device
            9, 2, 9, 0, 1, 1, 0, 0x80, 250, // 9B config
        ];
        assert_eq!(validate_usb_descriptors(&raw), 27);
    }

    #[test]
    fn usb_descriptors_stops_on_zero_or_truncated_length() {
        let zero_len = [4u8, 1, 0, 0, 0, 2, 3, 4];
        assert_eq!(validate_usb_descriptors(&zero_len), 4);

        let truncated = [4u8, 1, 0, 0, 10, 2, 3, 4];
        assert_eq!(validate_usb_descriptors(&truncated), 4);
    }

    #[test]
    fn neon_clean_ucs2_len_strips_embedded_nul() {
        let s: [u16; 12] = [
            b'S' as u16,
            b'n' as u16,
            b'a' as u16,
            b'p' as u16,
            b'd' as u16,
            b'r' as u16,
            b'a' as u16,
            b'g' as u16,
            b'o' as u16,
            b'n' as u16,
            0,
            b'X' as u16,
        ];
        assert_eq!(clean_ucs2_len(&s), 10);
    }

    #[test]
    fn neon_clean_ucs2_len_full_without_nul() {
        let s = [b'A' as u16; 19];
        assert_eq!(clean_ucs2_len(&s), 19);
    }

    #[test]
    fn fuse_validate_header_checks_bounds_and_opcodes() {
        assert!(validate_fuse_header(40, 26, 262_144)); // FUSE_INIT
        assert!(validate_fuse_header(80, 15, 262_144)); // FUSE_READ
        assert!(!validate_fuse_header(39, 15, 262_144)); // too short
        assert!(!validate_fuse_header(300_000, 15, 262_144)); // too large
        assert!(!validate_fuse_header(40, 999, 262_144)); // unsupported opcode
    }

    #[test]
    fn fuse_mount_hash_is_deterministic() {
        assert_eq!(fuse_mount_hash(42), fuse_mount_hash(42));
        assert_ne!(fuse_mount_hash(1), fuse_mount_hash(2));
    }
}
