// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

//! `libyasvara_battery_stats` — SPEC-0066 pure `#![no_std]` AArch64 NEON & CRC32C BatteryStats engine.

#![cfg_attr(not(test), no_std)]
#![allow(missing_docs)]

pub mod ffi;
pub mod neon;

#[cfg(test)]
mod tests {
    use super::ffi::yasvara_battery_stats_abi_sizes;
    use super::neon::{join_wakeup_reasons, rail_hash, rail_sample_valid};

    #[test]
    fn abi_sizes_match_c_header() {
        let mut out = [0usize; 2];
        // SAFETY: `out` has 2 elements.
        unsafe { yasvara_battery_stats_abi_sizes(out.as_mut_ptr()) };
        assert_eq!(out, [16, 8]);
    }

    #[test]
    fn join_wakeup_reasons_neon_wide_copy() {
        let parts: [&[u8]; 3] = [
            b"123:qcom,glink-smem-native-xprt-rpm",
            b"456:alarmtimer.0.auto",
            b"789:wlan_rx_wake",
        ];
        let mut buf = [0u8; 128];
        let n = join_wakeup_reasons(&parts, &mut buf);
        assert_eq!(
            &buf[..n],
            b"123:qcom,glink-smem-native-xprt-rpm:456:alarmtimer.0.auto:789:wlan_rx_wake"
        );
        assert_eq!(buf[n], 0);
    }

    #[test]
    fn join_wakeup_reasons_truncates_and_nul_terminates() {
        let parts: [&[u8]; 2] = [b"abcdef", b"123456"];
        let mut buf = [0xFFu8; 10];
        let n = join_wakeup_reasons(&parts, &mut buf);
        assert_eq!(n, 9);
        assert_eq!(&buf[..9], b"abcdef:12");
        assert_eq!(buf[9], 0);
    }

    #[test]
    fn join_wakeup_reasons_handles_empty() {
        let mut buf = [0xAAu8; 8];
        let n = join_wakeup_reasons(&[], &mut buf);
        assert_eq!(n, 0);
        assert_eq!(buf[0], 0);
    }

    #[test]
    fn rail_sample_valid_detects_i64_overflow() {
        assert!(rail_sample_valid(0, 0));
        assert!(rail_sample_valid(i64::MAX as u64, i64::MAX as u64));
        assert!(!rail_sample_valid((i64::MAX as u64) + 1, 100));
        assert!(!rail_sample_valid(100, u64::MAX));
    }

    #[test]
    fn rail_hash_is_deterministic_and_spreads() {
        assert_eq!(rail_hash(7), rail_hash(7));
        assert_ne!(rail_hash(0), rail_hash(1));
    }
}
