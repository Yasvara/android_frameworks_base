// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0
#![cfg_attr(not(test), no_std)]
#![allow(missing_docs, clippy::missing_safety_doc)]

pub mod ffi;
pub mod neon;

#[cfg(test)]
mod tests {
    use super::ffi::{
        YasvaraWattsonAttrib, YasvaraWattsonKey, YASVARA_BPF_KEY_INFER, YASVARA_BPF_KEY_INT32,
        YASVARA_BPF_KEY_INT64, YASVARA_BPF_KEY_NO_KEY, YASVARA_BPF_KEY_STRING,
    };
    use super::neon;

    #[test]
    fn wattson_reduce_batch_sums_all_cpus_and_packs_key() {
        let keys = [
            YasvaraWattsonKey {
                tgid: 1234,
                start_time: 5_000_000_000, // 5000 ms
            },
            YasvaraWattsonKey {
                tgid: 5678,
                start_time: 9_123_456_789, // 9123 ms
            },
        ];
        let mut vals = [YasvaraWattsonAttrib {
            duration: 0,
            energy: 0,
        }; 32];
        for c in 0..16 {
            vals[c] = YasvaraWattsonAttrib {
                duration: (c as u64) + 1,
                energy: ((c as u64) + 1) * 10,
            };
            vals[16 + c] = YasvaraWattsonAttrib {
                duration: 100,
                energy: 250,
            };
        }
        let mut out = [0i64; 6];
        let written = neon::wattson_reduce_batch(&keys, &vals, 2, 16, &mut out);
        assert_eq!(written, 6);
        assert_eq!(out[0], ((1234i64) << 32) | 5000);
        assert_eq!(out[1], 1360); // sum(1..=16) * 10
        assert_eq!(out[2], 136);  // sum(1..=16)
        assert_eq!(out[3], ((5678i64) << 32) | 9123);
        assert_eq!(out[4], 4000); // 16 * 250
        assert_eq!(out[5], 1600); // 16 * 100
    }

    #[test]
    fn wattson_compress_topology_sorts_dedups_and_clamps() {
        // SM8735-like 8-CPU policy IDs: 0,0, 2,2,2, 5,5, 7
        let raw = [0i32, 0, 2, 2, 2, 5, 5, 7];
        let mut out = [0u8; 8];
        neon::wattson_compress_topology(&raw, 4, &mut out);
        assert_eq!(out, [0, 0, 1, 1, 1, 2, 2, 3]);

        // Unsorted + overflow > max_policies
        let raw2 = [99, 10, 50, 20, 30, 10];
        let mut out2 = [0u8; 6];
        neon::wattson_compress_topology(&raw2, 4, &mut out2);
        // sorted unique: [10, 20, 30, 50, 99] -> indices [0, 1, 2, 3, 3]
        assert_eq!(out2, [3, 0, 3, 1, 2, 0]);
    }

    #[test]
    fn hwprops_finalize_temps_replaces_nan_only() {
        let inp = [36.5f32, f32::NAN, 42.0, -5.5, f32::NAN, 80.25, 0.0];
        let mut out = [0.0f32; 7];
        let undef = -3.4028235e38f32;
        neon::hwprops_finalize_temps(&inp, undef, &mut out);
        assert_eq!(out, [36.5, undef, 42.0, -5.5, undef, 80.25, 0.0]);
    }

    #[test]
    fn bpf_validate_and_infer_key_rules() {
        let s1 = neon::bpf_validate_and_infer_key(4, 32, 8, YASVARA_BPF_KEY_INFER, 100);
        assert!(s1.valid);
        assert_eq!(s1.resolved_key_type, YASVARA_BPF_KEY_INT32);
        assert_eq!(s1.num_buckets, 4);

        let s2 = neon::bpf_validate_and_infer_key(8, 16, 8, YASVARA_BPF_KEY_INFER, 1);
        assert!(s2.valid);
        assert_eq!(s2.resolved_key_type, YASVARA_BPF_KEY_NO_KEY);

        let s3 = neon::bpf_validate_and_infer_key(8, 16, 8, YASVARA_BPF_KEY_INFER, 10);
        assert!(s3.valid);
        assert_eq!(s3.resolved_key_type, YASVARA_BPF_KEY_INT64);

        let s4 = neon::bpf_validate_and_infer_key(32, 16, 8, YASVARA_BPF_KEY_INFER, 10);
        assert!(s4.valid);
        assert_eq!(s4.resolved_key_type, YASVARA_BPF_KEY_STRING);

        let bad = neon::bpf_validate_and_infer_key(4, 10, 8, YASVARA_BPF_KEY_INFER, 10);
        assert!(!bad.valid);
    }

    #[test]
    fn bpf_strnlen_neon_handles_wide_short_and_unterminated() {
        let mut buf = [b'a'; 40];
        buf[25] = 0;
        assert_eq!(neon::bpf_strnlen(&buf), 25);
        assert_eq!(neon::bpf_strnlen(b"\0abc"), 0);
        assert_eq!(neon::bpf_strnlen(b"no_nul_here_at_all_12345"), 24);
    }

    #[test]
    fn power_stats_find_entity_idx_simd_and_tail() {
        let ids = [10i32, 20, 30, 40, 50, 60, 70, 80, 90];
        assert_eq!(neon::power_stats_find_entity_idx(&ids, 10), 0);
        assert_eq!(neon::power_stats_find_entity_idx(&ids, 60), 5);
        assert_eq!(neon::power_stats_find_entity_idx(&ids, 90), 8);
        assert_eq!(neon::power_stats_find_entity_idx(&ids, 999), -1);
    }

    #[test]
    fn power_stats_copy_u32_ids_copies_and_hashes() {
        let src = [1i32, 2, 3, 4, 5, 6, 7];
        let mut dst = [0u32; 7];
        let h1 = neon::power_stats_copy_u32_ids(&src, &mut dst);
        assert_eq!(dst, [1, 2, 3, 4, 5, 6, 7]);
        let h2 = neon::power_stats_copy_u32_ids(&src, &mut dst);
        assert_eq!(h1, h2);
        let src2 = [7i32, 6, 5, 4, 3, 2, 1];
        assert_ne!(h1, neon::power_stats_copy_u32_ids(&src2, &mut dst));
    }

    #[test]
    fn abi_struct_sizes_match_wattson_bpf() {
        assert_eq!(core::mem::size_of::<YasvaraWattsonKey>(), 16);
        assert_eq!(core::mem::size_of::<YasvaraWattsonAttrib>(), 16);
    }
}
