// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

//! Wave 2 Full Rust library backing both `idmap2` (CLI) and `idmap2d` (Binder daemon)
//! for SM8735 (ARMv9.2 Cortex-A720, hand-written NEON + ARMv8.1 HW CRC32/CRC32C,
//! strictly 0 SVE/SVE2, leak-free RAII-FD I/O).

pub mod cli;
pub mod daemon;
pub mod ffi;
pub mod fs_util;
pub mod idmap_format;
pub mod simd;

pub use cli::run_cli;
pub use daemon::run_daemon;

#[cfg(test)]
mod tests {
    use crate::fs_util::canonical_idmap_path_for;
    use crate::idmap_format::{
        calculate_padding, policy, IdmapConstraint, IdmapHeader, ParsedIdmapMeta,
        IDMAP_CURRENT_VERSION, IDMAP_MAGIC,
    };
    use crate::simd::{
        hw_crc32, hw_crc32c, neon_batch_find_u32, neon_find_u32, neon_is_all_zero,
        neon_is_safe_filename_component, neon_is_valid_ascii_path, neon_memeq,
        neon_read_u32_le_batch, neon_zeroize,
    };

    #[test]
    fn test_canonical_idmap_path_neon() {
        assert_eq!(
            canonical_idmap_path_for(
                "/data/resource-cache",
                "/product/overlay/NavigationBarModeGestural/NavigationBarModeGesturalOverlay.apk"
            ),
            "/data/resource-cache/product@overlay@NavigationBarModeGestural@NavigationBarModeGesturalOverlay.apk@idmap"
        );
        assert_eq!(
            canonical_idmap_path_for("/tmp", "/a/b.apk"),
            "/tmp/a@b.apk@idmap"
        );
    }

    #[test]
    fn test_hw_crc32_and_crc32c_vectors() {
        let data = b"123456789";
        assert_eq!(hw_crc32(0, data), 0xCBF4_3926);
        assert_eq!(hw_crc32c(0, data), 0xE306_9283);
    }

    #[test]
    fn test_neon_helpers() {
        assert!(neon_is_all_zero(&[0u8; 35]));
        let mut non_zero = [0u8; 35];
        non_zero[33] = 1;
        assert!(!neon_is_all_zero(&non_zero));

        let a = b"com.android.systemui.overlay.test.12345";
        let b = b"com.android.systemui.overlay.test.12345";
        let c = b"com.android.systemui.overlay.test.12346";
        assert!(neon_memeq(a, b));
        assert!(!neon_memeq(a, c));

        let ids = [0x7f01_0001u32, 0x7f02_0002, 0x7f03_0003, 0x7f04_0004, 0x7f05_0005];
        assert_eq!(neon_find_u32(&ids, 0x7f04_0004), Some(3));
        assert_eq!(neon_find_u32(&ids, 0x7f05_0005), Some(4));
        assert_eq!(neon_find_u32(&ids, 0xDEAD_BEEF), None);

        let mut wipe = [0xAAu8; 37];
        neon_zeroize(&mut wipe);
        assert!(neon_is_all_zero(&wipe));

        let batch = neon_batch_find_u32(&ids, &[0x7f01_0001, 0xDEAD_BEEF, 0x7f05_0005]);
        assert_eq!(batch, vec![Some(0), None, Some(4)]);

        let mut le_bytes = Vec::new();
        for &id in &ids {
            le_bytes.extend_from_slice(&id.to_le_bytes());
        }
        let mut decoded = Vec::new();
        neon_read_u32_le_batch(&le_bytes, &mut decoded);
        assert_eq!(decoded, ids);

        assert!(neon_is_valid_ascii_path(b"/system/framework/framework-res.apk"));
        assert!(!neon_is_valid_ascii_path(b""));
        assert!(!neon_is_valid_ascii_path(b"/bad\0path/framework-res.apk"));
        assert!(neon_is_safe_filename_component(b"com.android.systemui.overlay"));
        assert!(!neon_is_safe_filename_component(b"../escape"));
        assert!(!neon_is_safe_filename_component(b"a/b"));
        assert!(!neon_is_safe_filename_component(b".."));
    }

    #[test]
    fn test_policy_codec() {
        let mask = policy::policies_to_bitmask(&["public".into(), "system".into()]).unwrap();
        assert_eq!(mask, policy::PUBLIC | policy::SYSTEM_PARTITION);
        assert_eq!(policy::bitmask_to_debug_string(mask), "public|system");
        assert!(policy::policies_to_bitmask(&["invalid_pol".into()]).is_err());
    }

    #[test]
    fn test_idmap_v0b_header_parse_and_verify() {
        fn push_str(buf: &mut Vec<u8>, s: &str) {
            buf.extend_from_slice(&(s.len() as u32).to_le_bytes());
            buf.extend_from_slice(s.as_bytes());
            for _ in 0..calculate_padding(s.len()) {
                buf.push(0);
            }
        }

        let mut raw = Vec::new();
        raw.extend_from_slice(&IDMAP_MAGIC.to_le_bytes());
        raw.extend_from_slice(&IDMAP_CURRENT_VERSION.to_le_bytes());
        raw.extend_from_slice(&0x1122_3344u32.to_le_bytes());
        raw.extend_from_slice(&0x5566_7788u32.to_le_bytes());
        raw.extend_from_slice(&policy::PUBLIC.to_le_bytes());
        raw.extend_from_slice(&1u32.to_le_bytes());
        push_str(&mut raw, "/system/framework/framework-res.apk");
        push_str(&mut raw, "/product/overlay/test.apk");
        push_str(&mut raw, "test_overlay");
        push_str(&mut raw, "");
        // 1 constraint
        raw.extend_from_slice(&1u32.to_le_bytes());
        raw.extend_from_slice(&1u32.to_le_bytes());
        raw.extend_from_slice(&42u32.to_le_bytes());

        let (hdr, constraints, consumed) =
            IdmapHeader::parse_header_and_constraints(&raw).expect("valid v0x0B header");
        assert_eq!(consumed, raw.len());
        assert_eq!(hdr.magic, IDMAP_MAGIC);
        assert_eq!(hdr.version, IDMAP_CURRENT_VERSION);
        assert!(constraints.constraints.contains(&IdmapConstraint {
            constraint_type: 1,
            constraint_value: 42,
        }));
        assert!(hdr
            .is_up_to_date(
                "/system/framework/framework-res.apk",
                "/product/overlay/test.apk",
                "test_overlay",
                0x1122_3344,
                0x5566_7788,
                policy::PUBLIC,
                true,
            )
            .is_ok());

        // Append a valid v0x0B data block with 2 target->overlay mappings.
        let mut with_data = raw.clone();
        with_data.extend_from_slice(&2u32.to_le_bytes()); // target_entry_count
        with_data.extend_from_slice(&0u32.to_le_bytes()); // target_inline_entry_count
        with_data.extend_from_slice(&0u32.to_le_bytes()); // target_inline_entry_value_count
        with_data.extend_from_slice(&0u32.to_le_bytes()); // config_count
        with_data.extend_from_slice(&0u32.to_le_bytes()); // overlay_entry_count
        with_data.extend_from_slice(&0u32.to_le_bytes()); // string_pool_index_offset
        with_data.extend_from_slice(&0x0104_0001u32.to_le_bytes());
        with_data.extend_from_slice(&0x0104_0002u32.to_le_bytes());
        with_data.extend_from_slice(&0x7f01_0010u32.to_le_bytes());
        with_data.extend_from_slice(&0x7f01_0020u32.to_le_bytes());

        let parsed = ParsedIdmapMeta::parse(&with_data).expect("valid v0x0B data block");
        assert_eq!(parsed.find_overlay_for_target(0x0104_0002), Some(0x7f01_0020));
        assert_eq!(parsed.find_target_for_overlay(0x7f01_0010), Some(0x0104_0001));
        assert_eq!(parsed.find_overlay_for_target(0xDEAD_BEEF), None);

        // Truncated data section must be rejected in O(1) bounds check.
        let mut bad_data = raw;
        bad_data.extend_from_slice(&9999u32.to_le_bytes()); // target_entry_count
        for _ in 0..5 {
            bad_data.extend_from_slice(&0u32.to_le_bytes());
        }
        assert!(ParsedIdmapMeta::parse(&bad_data).is_err());
    }
}
