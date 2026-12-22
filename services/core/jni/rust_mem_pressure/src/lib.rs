// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

//! `libyasvara_mem_pressure` — SPEC-0067 pure `#![no_std]` AArch64 NEON memory pressure,
//! freezer bit-packing, and OOM event validation engine.

#![cfg_attr(not(test), no_std)]
#![allow(missing_docs)]

pub mod ffi;
pub mod neon;

#[cfg(test)]
mod tests {
    use super::neon::{
        eval_psi_events, pack_binder_freeze_info, validate_freezer_state_byte,
        validate_oom_event_types,
    };

    const ERR_HUP: u32 = 0x18;

    #[test]
    fn psi_eval_returns_max_level_across_simd_and_tail() {
        let masks = [0x02u32, 0x02, 0x02, 0x02, 0x02, 0x02];
        let levels = [1u32, 2, 1, 3, 2, 1];
        assert_eq!(eval_psi_events(&masks, &levels, ERR_HUP), 3);
    }

    #[test]
    fn psi_eval_detects_err_or_hup() {
        let masks = [0x02u32, 0x02, 0x08, 0x02];
        let levels = [1u32, 2, 3, 1];
        assert_eq!(eval_psi_events(&masks, &levels, ERR_HUP), -1);
    }

    #[test]
    fn psi_eval_empty_is_zero() {
        assert_eq!(eval_psi_events(&[], &[], ERR_HUP), 0);
    }

    #[test]
    fn freezer_pack_binder_info_matches_android_flags() {
        assert_eq!(pack_binder_freeze_info(0, 0), 0);
        assert_eq!(pack_binder_freeze_info(1, 0), 1);
        assert_eq!(pack_binder_freeze_info(0, 1), 2);
        assert_eq!(pack_binder_freeze_info(2, 0), 4);
        assert_eq!(pack_binder_freeze_info(3, 1), 7);
    }

    #[test]
    fn freezer_validate_state_byte_accepts_only_0_and_1() {
        assert!(validate_freezer_state_byte(b'0'));
        assert!(validate_freezer_state_byte(b'1'));
        assert!(!validate_freezer_state_byte(b'2'));
        assert!(!validate_freezer_state_byte(0));
    }

    #[test]
    fn oom_validate_event_types_checks_all_lanes() {
        assert!(validate_oom_event_types(&[1, 1, 1, 1, 1, 1], 1));
        assert!(!validate_oom_event_types(&[1, 1, 1, 2, 1], 1));
        assert!(!validate_oom_event_types(&[1, 1, 1, 1, 9], 1));
    }
}
