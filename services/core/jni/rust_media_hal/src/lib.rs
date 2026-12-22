// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

//! Pure `#![no_std]` Rust core for BroadcastRadio and TvInputHal.

#![cfg_attr(not(test), no_std)]
#![allow(missing_docs, clippy::missing_safety_doc)]

pub mod ffi;
pub mod neon;

// BroadcastRadio::Region constants (RadioManager.java)
pub const REGION_ITU_1: i32 = 0;
pub const REGION_ITU_2: i32 = 1;
pub const REGION_OIRT: i32 = 2;
pub const REGION_JAPAN: i32 = 3;
pub const REGION_KOREA: i32 = 4;

// broadcastradio@1.0::Band
pub const BAND_AM: u32 = 0;
pub const BAND_FM: u32 = 1;
pub const BAND_FM_HD: u32 = 2;
pub const BAND_AM_HD: u32 = 3;

// broadcastradio@1.0::Rds
pub const RDS_NONE: u32 = 0;
pub const RDS_WORLD: u32 = 1 << 0;
pub const RDS_US: u32 = 1 << 1;

// broadcastradio@1.0::Deemphasis
pub const DEEMPHASIS_NONE: u32 = 0;
pub const DEEMPHASIS_D50: u32 = 1 << 0;
pub const DEEMPHASIS_D75: u32 = 1 << 1;

// HAL 2.0 ProgramInfoFlagsExt
const FLAG_TUNED: i32 = 1 << 4;
const FLAG_STEREO: i32 = 1 << 5;

// AIDL AudioDeviceType
const AIDL_AUDIO_IN_DEVICE: i32 = 4;
const AIDL_AUDIO_IN_LOOPBACK: i32 = 8;
const AIDL_AUDIO_IN_TV_TUNER: i32 = 13;

// Native audio_devices_t
const AUDIO_DEVICE_NONE: u32 = 0x0;
const AUDIO_DEVICE_BIT_IN: u32 = 0x8000_0000;
const AUDIO_DEVICE_IN_HDMI: u32 = AUDIO_DEVICE_BIT_IN | 0x20;
const AUDIO_DEVICE_IN_TV_TUNER: u32 = AUDIO_DEVICE_BIT_IN | 0x4000;
const AUDIO_DEVICE_IN_LINE: u32 = AUDIO_DEVICE_BIT_IN | 0x8000;
const AUDIO_DEVICE_IN_SPDIF: u32 = AUDIO_DEVICE_BIT_IN | 0x1_0000;
const AUDIO_DEVICE_IN_LOOPBACK: u32 = AUDIO_DEVICE_BIT_IN | 0x4_0000;
const AUDIO_DEVICE_IN_IP: u32 = AUDIO_DEVICE_BIT_IN | 0x8_0000;
const AUDIO_DEVICE_IN_HDMI_ARC: u32 = AUDIO_DEVICE_BIT_IN | 0x0800_0000;
const AUDIO_DEVICE_IN_HDMI_EARC: u32 = AUDIO_DEVICE_BIT_IN | 0x0800_0001;

#[repr(C)]
#[derive(Clone, Copy)]
pub struct YasvaraRadioBandInput {
    pub band_type: u32,
    pub lower_limit: u32,
    pub upper_limit: u32,
    pub spacings: *const u32,
    pub spacings_len: usize,
    pub fm_deemphasis: u32,
    pub fm_rds: u32,
}

#[repr(C)]
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct YasvaraRadioMappedBand {
    pub region: i32,
    pub source_band_index: u32,
    pub lower_limit: u32,
    pub upper_limit: u32,
    pub spacing: u32,
    pub fm_deemphasis: u32,
    pub fm_rds: u32,
}

struct RegionalBandDef {
    regions: &'static [i32],
    types: &'static [u32],
    lower_limit: u32,
    upper_limit: u32,
    spacing: u32,
    fm_deemphasis: u32,
    fm_rds: u32,
}

static KNOWN_REGION_CONFIGS: [RegionalBandDef; 11] = [
    RegionalBandDef {
        regions: &[REGION_ITU_1],
        types: &[BAND_FM],
        lower_limit: 87_500,
        upper_limit: 108_000,
        spacing: 100,
        fm_deemphasis: DEEMPHASIS_D50,
        fm_rds: RDS_WORLD,
    },
    RegionalBandDef {
        regions: &[REGION_ITU_2],
        types: &[BAND_FM, BAND_FM_HD],
        lower_limit: 87_700,
        upper_limit: 107_900,
        spacing: 200,
        fm_deemphasis: DEEMPHASIS_D75,
        fm_rds: RDS_US,
    },
    RegionalBandDef {
        regions: &[REGION_OIRT],
        types: &[BAND_FM],
        lower_limit: 65_800,
        upper_limit: 74_000,
        spacing: 10,
        fm_deemphasis: DEEMPHASIS_D50,
        fm_rds: RDS_WORLD,
    },
    RegionalBandDef {
        regions: &[REGION_JAPAN],
        types: &[BAND_FM],
        lower_limit: 76_000,
        upper_limit: 90_000,
        spacing: 100,
        fm_deemphasis: DEEMPHASIS_D50,
        fm_rds: RDS_WORLD,
    },
    RegionalBandDef {
        regions: &[REGION_KOREA],
        types: &[BAND_FM],
        lower_limit: 87_500,
        upper_limit: 108_000,
        spacing: 100,
        fm_deemphasis: DEEMPHASIS_D75,
        fm_rds: RDS_WORLD,
    },
    // AM LW
    RegionalBandDef {
        regions: &[REGION_ITU_1, REGION_OIRT, REGION_JAPAN, REGION_KOREA],
        types: &[BAND_AM],
        lower_limit: 153,
        upper_limit: 282,
        spacing: 9,
        fm_deemphasis: DEEMPHASIS_NONE,
        fm_rds: RDS_NONE,
    },
    // AM MW
    RegionalBandDef {
        regions: &[REGION_ITU_1, REGION_OIRT, REGION_JAPAN, REGION_KOREA],
        types: &[BAND_AM],
        lower_limit: 531,
        upper_limit: 1620,
        spacing: 9,
        fm_deemphasis: DEEMPHASIS_NONE,
        fm_rds: RDS_NONE,
    },
    // AM SW
    RegionalBandDef {
        regions: &[REGION_ITU_1, REGION_OIRT, REGION_JAPAN, REGION_KOREA],
        types: &[BAND_AM],
        lower_limit: 2300,
        upper_limit: 26_100,
        spacing: 5,
        fm_deemphasis: DEEMPHASIS_NONE,
        fm_rds: RDS_NONE,
    },
    // AM LW ITU2
    RegionalBandDef {
        regions: &[REGION_ITU_2],
        types: &[BAND_AM, BAND_AM_HD],
        lower_limit: 153,
        upper_limit: 279,
        spacing: 9,
        fm_deemphasis: DEEMPHASIS_NONE,
        fm_rds: RDS_NONE,
    },
    // AM MW ITU2
    RegionalBandDef {
        regions: &[REGION_ITU_2],
        types: &[BAND_AM, BAND_AM_HD],
        lower_limit: 530,
        upper_limit: 1700,
        spacing: 10,
        fm_deemphasis: DEEMPHASIS_NONE,
        fm_rds: RDS_NONE,
    },
    // AM SW ITU2
    RegionalBandDef {
        regions: &[REGION_ITU_2],
        types: &[BAND_AM, BAND_AM_HD],
        lower_limit: 2300,
        upper_limit: 26_100,
        spacing: 5,
        fm_deemphasis: DEEMPHASIS_NONE,
        fm_rds: RDS_NONE,
    },
];

#[inline]
const fn is_fm_band(band_type: u32) -> bool {
    band_type == BAND_FM || band_type == BAND_FM_HD
}

/// Maps tuner bands to regional band definitions with zero heap allocation.
pub fn map_regions(bands: &[YasvaraRadioBandInput], out: &mut [YasvaraRadioMappedBand]) -> usize {
    let mut total = 0usize;
    for def in &KNOWN_REGION_CONFIGS {
        for (band_idx, tuner) in bands.iter().enumerate() {
            if !def.types.contains(&tuner.band_type) {
                continue;
            }
            if def.lower_limit < tuner.lower_limit || def.upper_limit > tuner.upper_limit {
                continue;
            }
            let spacings = if tuner.spacings.is_null() || tuner.spacings_len == 0 {
                &[][..]
            } else {
                // SAFETY: Caller guarantees `tuner.spacings` points to `tuner.spacings_len` readable u32s.
                unsafe { core::slice::from_raw_parts(tuner.spacings, tuner.spacings_len) }
            };
            if !neon::contains_u32_neon(spacings, def.spacing) {
                continue;
            }
            let fm = is_fm_band(tuner.band_type);
            if fm && (def.fm_deemphasis & tuner.fm_deemphasis) == 0 {
                continue;
            }
            let out_deemph = if fm { def.fm_deemphasis } else { tuner.fm_deemphasis };
            let out_rds = if fm { def.fm_rds & tuner.fm_rds } else { tuner.fm_rds };

            for &region in def.regions {
                if total < out.len() {
                    out[total] = YasvaraRadioMappedBand {
                        region,
                        source_band_index: band_idx as u32,
                        lower_limit: def.lower_limit,
                        upper_limit: def.upper_limit,
                        spacing: def.spacing,
                        fm_deemphasis: out_deemph,
                        fm_rds: out_rds,
                    };
                }
                total += 1;
            }
        }
    }
    total
}

#[inline]
pub const fn rds_for_region(rds: bool, region: i32) -> u32 {
    if !rds {
        return RDS_NONE;
    }
    match region {
        REGION_ITU_1 | REGION_OIRT | REGION_JAPAN | REGION_KOREA => RDS_WORLD,
        REGION_ITU_2 => RDS_US,
        _ => RDS_NONE,
    }
}

#[inline]
pub const fn deemphasis_for_region(region: i32) -> u32 {
    match region {
        REGION_KOREA | REGION_ITU_2 => DEEMPHASIS_D75,
        REGION_ITU_1 | REGION_OIRT | REGION_JAPAN => DEEMPHASIS_D50,
        _ => DEEMPHASIS_D50,
    }
}

#[inline]
pub const fn program_info_flags(base_flags: i32, tuned: bool, stereo: bool) -> i32 {
    let mut f = base_flags;
    if tuned {
        f |= FLAG_TUNED;
    }
    if stereo {
        f |= FLAG_STEREO;
    }
    f
}

#[inline]
pub fn aidl_to_native_audio_type(aidl_type: i32, connection: &[u8]) -> u32 {
    match aidl_type {
        AIDL_AUDIO_IN_DEVICE => match connection {
            b"analog" => AUDIO_DEVICE_IN_LINE,
            b"hdmi" => AUDIO_DEVICE_IN_HDMI,
            b"hdmi-arc" => AUDIO_DEVICE_IN_HDMI_ARC,
            b"hdmi-earc" => AUDIO_DEVICE_IN_HDMI_EARC,
            b"ip-v4" => AUDIO_DEVICE_IN_IP,
            b"spdif" => AUDIO_DEVICE_IN_SPDIF,
            _ => AUDIO_DEVICE_NONE,
        },
        AIDL_AUDIO_IN_LOOPBACK if connection.is_empty() => AUDIO_DEVICE_IN_LOOPBACK,
        AIDL_AUDIO_IN_TV_TUNER if connection.is_empty() => AUDIO_DEVICE_IN_TV_TUNER,
        _ => AUDIO_DEVICE_NONE,
    }
}

const HEX_UPPER: &[u8; 16] = b"0123456789ABCDEF";

struct StackWriter<'a> {
    buf: &'a mut [u8],
    pos: usize,
}

impl<'a> StackWriter<'a> {
    fn new(buf: &'a mut [u8]) -> Self {
        Self { buf, pos: 0 }
    }

    #[inline]
    fn push_byte(&mut self, b: u8) {
        if self.pos + 1 < self.buf.len() {
            self.buf[self.pos] = b;
            self.pos += 1;
        }
    }

    #[inline]
    fn push_bytes(&mut self, bytes: &[u8]) {
        for &b in bytes {
            self.push_byte(b);
        }
    }

    #[inline]
    fn push_hex_u8(&mut self, v: u8) {
        self.push_byte(HEX_UPPER[(v >> 4) as usize]);
        self.push_byte(HEX_UPPER[(v & 0x0F) as usize]);
    }

    #[inline]
    fn push_hex_u16(&mut self, v: u16) {
        self.push_byte(HEX_UPPER[((v >> 12) & 0xF) as usize]);
        self.push_byte(HEX_UPPER[((v >> 8) & 0xF) as usize]);
        self.push_byte(HEX_UPPER[((v >> 4) & 0xF) as usize]);
        self.push_byte(HEX_UPPER[(v & 0xF) as usize]);
    }

    fn push_i32_dec(&mut self, v: i32) {
        let mut mag: u32 = if v < 0 {
            self.push_byte(b'-');
            v.wrapping_neg() as u32
        } else {
            v as u32
        };
        let mut digits = [0u8; 10];
        let mut n = 0usize;
        if mag == 0 {
            self.push_byte(b'0');
            return;
        }
        while mag > 0 {
            digits[n] = b'0' + (mag % 10) as u8;
            mag /= 10;
            n += 1;
        }
        while n > 0 {
            n -= 1;
            self.push_byte(digits[n]);
        }
    }

    fn finish(self) -> usize {
        if !self.buf.is_empty() {
            self.buf[self.pos] = 0;
        }
        self.pos
    }
}

pub fn format_mac(addr: &[u8], out: &mut [u8]) -> usize {
    let mut w = StackWriter::new(out);
    for (i, &b) in addr.iter().enumerate() {
        if i != 0 {
            w.push_byte(b':');
        }
        w.push_hex_u8(b);
    }
    w.finish()
}

pub fn format_ipv4(addr: &[u8], out: &mut [u8]) -> usize {
    let mut w = StackWriter::new(out);
    for (i, &b) in addr.iter().enumerate() {
        if i != 0 {
            w.push_byte(b'.');
        }
        w.push_i32_dec(i32::from(b));
    }
    w.finish()
}

pub fn format_ipv6(addr: &[i32], out: &mut [u8]) -> usize {
    let mut w = StackWriter::new(out);
    for (i, &v) in addr.iter().enumerate() {
        if i != 0 {
            w.push_byte(b':');
        }
        w.push_hex_u16((v as u32 & 0xFFFF) as u16);
    }
    w.finish()
}

pub fn format_alsa(card: i32, device: i32, out: &mut [u8]) -> usize {
    let mut w = StackWriter::new(out);
    w.push_bytes(b"card=");
    w.push_i32_dec(card);
    w.push_bytes(b";device=");
    w.push_i32_dec(device);
    w.finish()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_map_regions_fm_worldwide() {
        let spacings = [10u32, 50, 100, 200];
        let bands = [YasvaraRadioBandInput {
            band_type: BAND_FM,
            lower_limit: 65_800,
            upper_limit: 108_000,
            spacings: spacings.as_ptr(),
            spacings_len: spacings.len(),
            fm_deemphasis: DEEMPHASIS_D50 | DEEMPHASIS_D75,
            fm_rds: RDS_WORLD | RDS_US,
        }];
        let mut out = [YasvaraRadioMappedBand::default(); 16];
        let count = map_regions(&bands, &mut out);
        assert_eq!(count, 5);
        assert_eq!(out[0].region, REGION_ITU_1);
        assert_eq!(out[1].region, REGION_ITU_2);
        assert_eq!(out[2].region, REGION_OIRT);
        assert_eq!(out[3].region, REGION_JAPAN);
        assert_eq!(out[4].region, REGION_KOREA);
    }

    #[test]
    fn test_map_regions_am_lw_mw() {
        let spacings = [9u32, 10];
        let bands = [YasvaraRadioBandInput {
            band_type: BAND_AM,
            lower_limit: 153,
            upper_limit: 1700,
            spacings: spacings.as_ptr(),
            spacings_len: spacings.len(),
            fm_deemphasis: 0,
            fm_rds: 0,
        }];
        let mut out = [YasvaraRadioMappedBand::default(); 16];
        let count = map_regions(&bands, &mut out);
        // AM LW (4) + AM MW (4) + AM LW ITU2 (1) + AM MW ITU2 (1) = 10
        assert_eq!(count, 10);
    }

    #[test]
    fn test_rds_and_deemphasis_tables() {
        assert_eq!(rds_for_region(false, REGION_ITU_1), RDS_NONE);
        assert_eq!(rds_for_region(true, REGION_ITU_1), RDS_WORLD);
        assert_eq!(rds_for_region(true, REGION_ITU_2), RDS_US);
        assert_eq!(deemphasis_for_region(REGION_KOREA), DEEMPHASIS_D75);
        assert_eq!(deemphasis_for_region(REGION_JAPAN), DEEMPHASIS_D50);
    }

    #[test]
    fn test_program_info_flags() {
        assert_eq!(program_info_flags(0x1, true, false), 0x1 | FLAG_TUNED);
        assert_eq!(program_info_flags(0x0, true, true), FLAG_TUNED | FLAG_STEREO);
    }

    #[test]
    fn test_neon_copies() {
        let s32 = [1u32, 2, 3, 4, 5, 6];
        let mut d32 = [0i32; 6];
        neon::copy_u32_to_i32_neon(&mut d32, &s32);
        assert_eq!(d32, [1, 2, 3, 4, 5, 6]);

        let s64 = [10u64, 20, 30];
        let mut d64 = [0i64; 3];
        neon::copy_u64_to_i64_neon(&mut d64, &s64);
        assert_eq!(d64, [10, 20, 30]);
    }

    #[test]
    fn test_aidl_audio_type_lookup() {
        assert_eq!(aidl_to_native_audio_type(AIDL_AUDIO_IN_DEVICE, b"hdmi"), AUDIO_DEVICE_IN_HDMI);
        assert_eq!(
            aidl_to_native_audio_type(AIDL_AUDIO_IN_DEVICE, b"hdmi-earc"),
            AUDIO_DEVICE_IN_HDMI_EARC
        );
        assert_eq!(aidl_to_native_audio_type(AIDL_AUDIO_IN_LOOPBACK, b""), AUDIO_DEVICE_IN_LOOPBACK);
        assert_eq!(aidl_to_native_audio_type(AIDL_AUDIO_IN_TV_TUNER, b""), AUDIO_DEVICE_IN_TV_TUNER);
        assert_eq!(aidl_to_native_audio_type(99, b""), AUDIO_DEVICE_NONE);
    }

    #[test]
    fn test_tv_address_formatters() {
        let mut buf = [0u8; 64];
        let n = format_mac(&[0x0A, 0x1B, 0xFF, 0x00], &mut buf);
        assert_eq!(&buf[..n], b"0A:1B:FF:00");

        let n = format_ipv4(&[192, 168, 1, 42], &mut buf);
        assert_eq!(&buf[..n], b"192.168.1.42");

        let n = format_ipv6(&[0xFE80, 0x0001, 0xABCD], &mut buf);
        assert_eq!(&buf[..n], b"FE80:0001:ABCD");

        let n = format_alsa(2, 5, &mut buf);
        assert_eq!(&buf[..n], b"card=2;device=5");
    }

    #[test]
    fn test_tv_find_stream_id() {
        let ids = [10, 20, 30, 40, 50, 60];
        assert_eq!(neon::find_i32_neon(&ids, 50), Some(4));
        assert_eq!(neon::find_i32_neon(&ids, 99), None);
    }
}
