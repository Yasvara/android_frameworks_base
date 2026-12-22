// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

//! SPEC-0061: Zero-GC Native CPU Stats Engine (`libyasvara_cpu_stats`).
//! Hand-written AArch64 NEON SIMD kernels + ARMv8 CRC32 open-addressed SoA UID state store.

#![cfg_attr(not(test), no_std)]

pub mod ffi;
pub mod neon;
pub mod store;

#[cfg(test)]
mod tests {
    use super::neon;
    use super::store::{
        self, YasvaraCpuStatsConfig, STATUS_INVALID_ARG, STATUS_OK, STATUS_TABLE_FULL,
    };

    fn alloc_aligned_arena(bytes: usize) -> Vec<u8> {
        // Vec<u64> guarantees >= 8-byte alignment matching YasvaraCpuStatsHeader.
        let words = bytes.div_ceil(8);
        let v = vec![0u64; words];
        let mut out = Vec::with_capacity(words * 8);
        for w in v {
            out.extend_from_slice(&w.to_ne_bytes());
        }
        out
    }

    #[test]
    fn div_1_000_000_exact_across_boundaries() {
        let cases: &[u64] = &[
            0,
            1,
            999_999,
            1_000_000,
            1_000_001,
            1_999_999,
            2_000_000,
            123_456_789_012_345,
            4_999_999_999_999_999_999,
            5_000_000_000_000_000_000,
            u64::MAX - 1,
            u64::MAX,
        ];
        for &x in cases {
            assert_eq!(neon::div_1_000_000_u64(x), x / 1_000_000, "x={x}");
        }
    }

    #[test]
    fn monotonic_delta_odd_lengths_and_regressions() {
        for len in [0usize, 1, 2, 3, 4, 5, 7, 15, 16, 17, 31, 64, 79] {
            let mut cur = vec![0u64; len];
            let mut prev = vec![0u64; len];
            let mut delta = vec![0u64; len];
            let mut expected_total = 0u64;
            let mut expected_nz = false;
            for i in 0..len {
                match i % 3 {
                    0 => {
                        prev[i] = (i as u64) * 100;
                        cur[i] = prev[i] + 37 + (i as u64);
                        expected_total += cur[i] - prev[i];
                        expected_nz = true;
                    }
                    1 => {
                        // Regression (counter reset): must clamp to 0 and update prev.
                        prev[i] = 500 + (i as u64);
                        cur[i] = 10;
                    }
                    _ => {
                        prev[i] = 999;
                        cur[i] = 999;
                    }
                }
            }
            let (total, any_nz) = neon::monotonic_delta_update_u64(&cur, &mut prev, &mut delta);
            assert_eq!(total, expected_total, "len={len}");
            assert_eq!(any_nz, expected_nz, "len={len}");
            assert_eq!(prev, cur, "prev must update to cur for len={len}");
        }
        // High 32-bit lane non-zero check (`1 << 40`)
        let cur = [1u64 << 40, 0, 0, 0];
        let mut prev = [0u64; 4];
        let mut delta = [0u64; 4];
        let (tot, nz) = neon::monotonic_delta_update_u64(&cur, &mut prev, &mut delta);
        assert_eq!(tot, 1u64 << 40);
        assert!(nz);
    }

    #[test]
    fn proc_time_in_state_parser_multi_cluster() {
        let sample = b"cpu0\n300000 12\n691200 123456789\ncpu2\n1804800 0\n2956800 42\n";
        let mut freqs = [0u64; 8];
        let mut times = [0u64; 8];
        let n = neon::parse_proc_time_in_state(sample, &mut freqs, &mut times);
        assert_eq!(n, 4);
        assert_eq!(&freqs[..4], &[300_000, 691_200, 1_804_800, 2_956_800]);
        assert_eq!(&times[..4], &[120, 1_234_567_890, 0, 420]);
    }

    #[test]
    fn parse_dec_u64_boundaries_and_overflow() {
        assert_eq!(neon::parse_dec_u64(b"0 ", 0), Some((0, 1)));
        assert_eq!(neon::parse_dec_u64(b"12345678 ", 0), Some((12_345_678, 8)));
        assert_eq!(
            neon::parse_dec_u64(b"1234567890123456 ", 0),
            Some((1_234_567_890_123_456, 16))
        );
        assert_eq!(
            neon::parse_dec_u64(b"18446744073709551615\n", 0),
            Some((u64::MAX, 20))
        );
        assert_eq!(neon::parse_dec_u64(b"18446744073709551616\n", 0), None);
        assert_eq!(neon::parse_dec_u64(b"cpu0", 0), None);
    }

    #[test]
    fn soa_store_diff_tombstones_isolated_uids_and_rehash() {
        let cfg = YasvaraCpuStatsConfig {
            max_uids: 16,
            state_count: 5,
            state_stride: 8,
            table_cap: 32,
        };
        let bytes = store::arena_bytes(&cfg);
        assert!(bytes > 0);
        let mut arena = alloc_aligned_arena(bytes);
        assert_eq!(store::init_arena(&mut arena, &cfg), STATUS_OK);

        // Insert 12 UIDs including isolated UIDs 90000..99999
        let uids = [0u32, 1000, 10041, 10042, 90000, 90001, 99000, 99001, 99999, 10100, 10101, 10102];
        let mut delta = [0i64; 5];
        for &u in &uids {
            let cur = [10, 20, 30, 40, 50];
            let nz = store::diff_uid(&mut arena, u, &cur, &mut delta).expect("insert ok");
            assert!(nz);
            assert_eq!(delta, [10, 20, 30, 40, 50]);
            // Second identical read -> zero delta
            let nz2 = store::diff_uid(&mut arena, u, &cur, &mut delta).expect("repeat ok");
            assert!(!nz2);
            assert_eq!(delta, [0, 0, 0, 0, 0]);
        }

        // Remove isolated range 90000..=99999
        assert_eq!(store::remove_uids_in_range(&mut arena, 90000, 99999), STATUS_OK);
        let (live, _tombs) = store::arena_stats(&arena).expect("stats ok");
        assert_eq!(live, 7);

        // Remaining UIDs still have intact baselines
        let cur2 = [15, 20, 35, 40, 55];
        let nz = store::diff_uid(&mut arena, 1000, &cur2, &mut delta).expect("uid 1000 ok");
        assert!(nz);
        assert_eq!(delta, [5, 0, 5, 0, 5]);

        // Re-inserting recycled isolated UID 99000 starts fresh from 0
        let nz_recycled = store::diff_uid(&mut arena, 99000, &[7, 0, 0, 0, 0], &mut delta).expect("recycled ok");
        assert!(nz_recycled);
        assert_eq!(delta, [7, 0, 0, 0, 0]);

        // Invalid range rejected
        assert_eq!(store::remove_uids_in_range(&mut arena, 200, 100), STATUS_INVALID_ARG);

        // Fill table to capacity and verify clean TABLE_FULL
        for u in 20000u32..20008u32 {
            let _ = store::diff_uid(&mut arena, u, &[1, 0, 0, 0, 0], &mut delta).expect("fill ok");
        }
        assert_eq!(
            store::diff_uid(&mut arena, 30000, &[1, 0, 0, 0, 0], &mut delta),
            Err(STATUS_TABLE_FULL)
        );
    }

    #[test]
    fn abi_sizes_match_c_header() {
        let mut sizes = [0usize; 6];
        // SAFETY: `sizes` has 6 valid writable `usize` elements.
        unsafe { super::ffi::yasvara_cpu_stats_abi_sizes(sizes.as_mut_ptr()) };
        assert_eq!(sizes, [16, 4, 8, 4, 64, 8]);
    }
}
