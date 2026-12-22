// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

//! Pure `#![no_std]` Rust core for UsbDeviceManager, UsbAlsaJackDetector, and HintManagerService.

#![cfg_attr(not(test), no_std)]
#![allow(missing_docs, clippy::missing_safety_doc)]

pub mod ffi;
pub mod neon;

pub const YASVARA_USB_STATE_UNKNOWN: u8 = 0;
pub const YASVARA_USB_STATE_DISCONNECTED: u8 = 1;
pub const YASVARA_USB_STATE_CONNECTED: u8 = 2;
pub const YASVARA_USB_STATE_CONFIGURED: u8 = 3;
pub const YASVARA_USB_STATE_SUSPENDED: u8 = 4;

pub const YASVARA_USB_FN_OTHER: u8 = 0;
pub const YASVARA_USB_FN_MTP: u8 = 1;
pub const YASVARA_USB_FN_PTP: u8 = 2;

#[repr(C)]
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct YasvaraWorkDurationPair {
    pub timestamp_nanos: i64,
    pub duration_nanos: i64,
}

/// Parses Linux UDC `/sys/class/udc/<name>/state` text into a compact state enum.
#[inline]
pub fn parse_gadget_state(state: &[u8]) -> u8 {
    match state {
        b"not attached\n" => YASVARA_USB_STATE_DISCONNECTED,
        b"attached\n" | b"powered\n" | b"default\n" | b"addressed\n" => YASVARA_USB_STATE_CONNECTED,
        b"configured\n" => YASVARA_USB_STATE_CONFIGURED,
        b"suspended\n" => YASVARA_USB_STATE_SUSPENDED,
        _ => YASVARA_USB_STATE_UNKNOWN,
    }
}

/// Returns the static NUL-terminated Java state string for `DISCONNECTED`/`CONNECTED`/`CONFIGURED`.
#[inline]
pub fn gadget_state_name_cstr(state_code: u8) -> Option<&'static [u8]> {
    match state_code {
        YASVARA_USB_STATE_DISCONNECTED => Some(b"DISCONNECTED\0"),
        YASVARA_USB_STATE_CONNECTED => Some(b"CONNECTED\0"),
        YASVARA_USB_STATE_CONFIGURED => Some(b"CONFIGURED\0"),
        _ => None,
    }
}

/// Classifies USB control function name (`"mtp"` / `"ptp"`).
#[inline]
pub fn classify_control_fn(fn_name: &[u8]) -> u8 {
    match fn_name {
        b"mtp" => YASVARA_USB_FN_MTP,
        b"ptp" => YASVARA_USB_FN_PTP,
        _ => YASVARA_USB_FN_OTHER,
    }
}

/// Checks whether `name` ends with `suffix` using AArch64 NEON byte comparison.
#[inline]
pub fn alsa_ends_with(name: &[u8], suffix: &[u8]) -> bool {
    if suffix.len() > name.len() {
        return false;
    }
    let start = name.len() - suffix.len();
    neon::bytes_eq_neon(&name[start..], suffix)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_parse_gadget_state_all_known() {
        assert_eq!(parse_gadget_state(b"not attached\n"), YASVARA_USB_STATE_DISCONNECTED);
        assert_eq!(parse_gadget_state(b"attached\n"), YASVARA_USB_STATE_CONNECTED);
        assert_eq!(parse_gadget_state(b"powered\n"), YASVARA_USB_STATE_CONNECTED);
        assert_eq!(parse_gadget_state(b"default\n"), YASVARA_USB_STATE_CONNECTED);
        assert_eq!(parse_gadget_state(b"addressed\n"), YASVARA_USB_STATE_CONNECTED);
        assert_eq!(parse_gadget_state(b"configured\n"), YASVARA_USB_STATE_CONFIGURED);
        assert_eq!(parse_gadget_state(b"suspended\n"), YASVARA_USB_STATE_SUSPENDED);
        assert_eq!(parse_gadget_state(b"weird\n"), YASVARA_USB_STATE_UNKNOWN);
    }

    #[test]
    fn test_gadget_state_name_cstr() {
        assert_eq!(gadget_state_name_cstr(YASVARA_USB_STATE_DISCONNECTED), Some(&b"DISCONNECTED\0"[..]));
        assert_eq!(gadget_state_name_cstr(YASVARA_USB_STATE_CONNECTED), Some(&b"CONNECTED\0"[..]));
        assert_eq!(gadget_state_name_cstr(YASVARA_USB_STATE_CONFIGURED), Some(&b"CONFIGURED\0"[..]));
        assert_eq!(gadget_state_name_cstr(YASVARA_USB_STATE_SUSPENDED), None);
        assert_eq!(gadget_state_name_cstr(YASVARA_USB_STATE_UNKNOWN), None);
    }

    #[test]
    fn test_classify_control_fn() {
        assert_eq!(classify_control_fn(b"mtp"), YASVARA_USB_FN_MTP);
        assert_eq!(classify_control_fn(b"ptp"), YASVARA_USB_FN_PTP);
        assert_eq!(classify_control_fn(b"adb"), YASVARA_USB_FN_OTHER);
        assert_eq!(classify_control_fn(b""), YASVARA_USB_FN_OTHER);
    }

    #[test]
    fn test_alsa_ends_with_short_and_long() {
        assert!(alsa_ends_with(b"Headset Output Jack", b"Output Jack"));
        assert!(alsa_ends_with(b"USB Audio Capture Input Jack", b"Input Jack"));
        assert!(!alsa_ends_with(b"Master Playback Volume", b"Output Jack"));
        assert!(!alsa_ends_with(b"Jack", b"Output Jack"));
        // >= 16-byte suffix exercises the NEON 16-byte vector loop
        assert!(alsa_ends_with(
            b"Super Long USB-C DAC High-Res Output Jack",
            b"High-Res Output Jack"
        ));
        assert!(!alsa_ends_with(
            b"Super Long USB-C DAC High-Res Output JacX",
            b"High-Res Output Jack"
        ));
    }

    #[test]
    fn test_copy_tids_and_hash() {
        let src = [1001i32, 1002, 1003, 1004, 1005, 1006];
        let mut dst = [0i32; 6];
        let h1 = neon::copy_tids_and_hash_neon(&mut dst, &src);
        assert_eq!(dst, src);
        assert_ne!(h1, 0);

        let mut dst2 = [0i32; 6];
        let h2 = neon::copy_tids_and_hash_neon(&mut dst2, &src);
        assert_eq!(h1, h2);
    }

    #[test]
    fn test_zip_work_durations_even_and_odd() {
        let durs = [10_000i64, 20_000, 30_000, 40_000, 50_000];
        let ts = [100i64, 200, 300, 400, 500];
        let mut out = [YasvaraWorkDurationPair::default(); 5];
        neon::zip_work_durations_neon(&mut out, &durs, &ts);
        for i in 0..5 {
            assert_eq!(out[i].timestamp_nanos, ts[i]);
            assert_eq!(out[i].duration_nanos, durs[i]);
        }
    }

    #[test]
    fn test_ffi_null_safety() {
        // SAFETY: Testing explicit null-pointer guards on all FFI entry points.
        unsafe {
            assert_eq!(ffi::yasvara_usb_parse_gadget_state(core::ptr::null(), 10), YASVARA_USB_STATE_UNKNOWN);
            assert_eq!(ffi::yasvara_usb_classify_control_fn(core::ptr::null(), 10), YASVARA_USB_FN_OTHER);
            assert!(!ffi::yasvara_usb_alsa_ends_with(core::ptr::null(), core::ptr::null()));
            assert_eq!(ffi::yasvara_hint_copy_tids_and_hash(core::ptr::null_mut(), core::ptr::null(), 0), 0);
        }
    }

    #[test]
    fn test_empty_zip_is_noop() {
        let mut out: [YasvaraWorkDurationPair; 0] = [];
        neon::zip_work_durations_neon(&mut out, &[], &[]);
    }
}
