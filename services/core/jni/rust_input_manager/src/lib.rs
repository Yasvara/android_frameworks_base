// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0
#![cfg_attr(not(test), no_std)]
#![allow(missing_docs, clippy::missing_safety_doc)]

pub mod ffi;
pub mod neon;

#[cfg(test)]
mod tests {
    use super::ffi::{
        YasvaraInputConfigState, YasvaraInputIdSet, YASVARA_INPUT_FLAG_MOUSE_SCROLL_ACCEL,
        YASVARA_INPUT_FLAG_POINTER_GESTURES, YASVARA_INPUT_FLAG_TOUCHPADS_ENABLED,
        YASVARA_INPUT_IDSET_CAP, YASVARA_INPUT_MAX_VIBRATE_MS,
    };
    use super::neon;

    #[test]
    fn idset_neon_insert_contains_remove() {
        let mut set = YasvaraInputIdSet::empty();
        assert!(!neon::idset_contains(&set, 42));
        for id in [0, 1, 7, 13, 42, 99, 1001, -5, 2048] {
            assert!(neon::idset_insert(&mut set, id));
            assert!(!neon::idset_insert(&mut set, id)); // duplicate no-op
        }
        assert_eq!(set.len, 9);
        assert!(neon::idset_contains(&set, 42));
        assert!(neon::idset_contains(&set, 2048));
        assert!(!neon::idset_contains(&set, 777));

        assert!(neon::idset_remove(&mut set, 42));
        assert!(!neon::idset_contains(&set, 42));
        assert!(!neon::idset_remove(&mut set, 42));
        assert_eq!(set.len, 8);
    }

    #[test]
    fn config_flags_default_and_toggle() {
        let mut cfg = YasvaraInputConfigState::default_state();
        assert!(cfg.get_flag(YASVARA_INPUT_FLAG_POINTER_GESTURES));
        assert!(cfg.get_flag(YASVARA_INPUT_FLAG_MOUSE_SCROLL_ACCEL));
        assert!(cfg.get_flag(YASVARA_INPUT_FLAG_TOUCHPADS_ENABLED));

        assert!(!cfg.set_flag(YASVARA_INPUT_FLAG_POINTER_GESTURES, true));
        assert!(cfg.set_flag(YASVARA_INPUT_FLAG_POINTER_GESTURES, false));
        assert!(!cfg.get_flag(YASVARA_INPUT_FLAG_POINTER_GESTURES));
        assert!(cfg.set_flag(YASVARA_INPUT_FLAG_POINTER_GESTURES, true));
    }

    #[test]
    fn wheel_scale_matches_exp2f_curve() {
        assert_eq!(neon::wheel_scale(5, true), 1.0f32);
        for speed in -7..=7 {
            let got = neon::wheel_scale(speed, false);
            let expected = (speed as f32 * 0.25f32).exp2();
            assert!(
                (got - expected).abs() < 1e-6,
                "speed={speed}: got={got}, expected={expected}"
            );
        }
    }

    #[test]
    fn clamp_vibrate_pattern_simd_and_tail() {
        let dur_in = [-5i64, 0, 50, 100_000, 999_999, 250, 150_000];
        let amp_in = [0i32, 128, 255, 300, -1, 64, 200];
        let mut dur_out = [0i64; 7];
        let mut amp_out = [0u8; 7];
        neon::clamp_vibrate_pattern(&dur_in, &amp_in, &mut dur_out, &mut amp_out);
        assert_eq!(
            dur_out,
            [
                0,
                0,
                50,
                YASVARA_INPUT_MAX_VIBRATE_MS,
                YASVARA_INPUT_MAX_VIBRATE_MS,
                250,
                YASVARA_INPUT_MAX_VIBRATE_MS
            ]
        );
        assert_eq!(amp_out, [0, 128, 255, 44, 255, 64, 200]);
    }

    #[test]
    fn parse_u8_port_strict_bounds() {
        assert_eq!(neon::parse_u8_port(b"0"), Some(0));
        assert_eq!(neon::parse_u8_port(b"1"), Some(1));
        assert_eq!(neon::parse_u8_port(b"255"), Some(255));
        assert_eq!(neon::parse_u8_port(b"256"), None);
        assert_eq!(neon::parse_u8_port(b""), None);
        assert_eq!(neon::parse_u8_port(b"12a"), None);
    }

    #[test]
    fn find_comma_neon_wide_and_short() {
        let s1 = b"en-US-Latn-extended-tag,qwerty";
        assert_eq!(neon::find_comma(s1), 23);
        let s2 = b"id,dvorak";
        assert_eq!(neon::find_comma(s2), 2);
        let s3 = b"no-comma-anywhere-in-this-string";
        assert_eq!(neon::find_comma(s3), s3.len());
    }

    #[test]
    fn validate_affine_6_sanitizes_nan_inf() {
        let good = [1.0f32, 0.0, 10.5, 0.0, -1.0, 20.0];
        let mut out = [0.0f32; 6];
        neon::validate_affine_6(&good, &mut out);
        assert_eq!(out, good);

        let bad = [1.0f32, f32::NAN, 0.0, 0.0, 1.0, 0.0];
        neon::validate_affine_6(&bad, &mut out);
        assert_eq!(out, [1.0, 0.0, 0.0, 0.0, 1.0, 0.0]);
    }

    #[test]
    fn remap_hash_and_intercept_actions() {
        let from = [24i32, 25, 26, 82];
        let to = [25i32, 24, 3, 4];
        let h1 = neon::remap_hash(&from, &to);
        let h2 = neon::remap_hash(&from, &to);
        let h3 = neon::remap_hash(&to, &from);
        assert_eq!(h1, h2);
        assert_ne!(h1, h3);

        assert_eq!(
            neon::apply_intercept_actions(0x1, 0x10, 0x1, 0x4000_0000),
            0x4000_0010
        );
        assert_eq!(
            neon::apply_intercept_actions(0x0, 0x10, 0x1, 0x4000_0000),
            0x10
        );
        assert_eq!(YASVARA_INPUT_IDSET_CAP, 64);
    }
}
