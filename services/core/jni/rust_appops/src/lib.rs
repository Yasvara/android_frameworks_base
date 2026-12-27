// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

//! `libyasvara_appops` — Off-heap wait-free LSE atomic AppOps mode table &
//! `AttributedOp` timestamp/reject ring engine for Yasvara OS 17 (`system_server`).
//!
//! Hardware targets: Qualcomm SM8735 (Cortex-A720 + Cortex-X4, ARMv9.2, 64-bit only).
//! Uses AArch64 NEON 128-bit (`+neon`), HW CRC32C (`+crc`), and LSE atomics (`+lse`),
//! strictly ZERO SVE/SVE2, with bit-exact portable scalar fallbacks for `rust_test_host`.

#![allow(missing_docs)]

pub mod event_ring;
pub mod ffi;
pub mod hash;
pub mod mode_table;

#[cfg(test)]
mod tests {
    use std::sync::Arc;
    use std::thread;

    use crate::event_ring::{
        bucket_bit_index, op_flags_to_idx, uid_state_to_idx, EventRing, STATUS_INVALID, STATUS_OK,
    };
    use crate::ffi::AppOpsEngine;
    use crate::hash::{
        are_all_modes_default_96, are_all_modes_default_96_scalar, are_all_unset_96,
        are_all_unset_96_scalar, bytes_eq, bytes_eq_scalar, crc32c_bytes, crc32c_bytes_scalar,
        crc32c_u32, crc32c_u32_scalar, crc32c_u64, crc32c_u64_scalar, fill_96_bytes,
        fill_96_bytes_scalar, hash_tag_64, reset_resettable_96, reset_resettable_96_scalar,
    };
    use crate::mode_table::{
        ModeTable, MODE_ALLOWED, MODE_DEFAULT, MODE_ERRORED, MODE_FOREGROUND, MODE_IGNORED,
        MODE_MISS, NUM_OPS,
    };

    #[test]
    fn crc32c_matches_scalar_oracle_all_lengths() {
        for len in 0..=257usize {
            let data: Vec<u8> = (0..len).map(|i| ((i * 73 + 19) & 0xFF) as u8).collect();
            assert_eq!(crc32c_bytes(0x1234_5678, &data), crc32c_bytes_scalar(0x1234_5678, &data));
        }
        for v in [0u32, 1, 0xFFFF_FFFF, 0xDEAD_BEEF, 1000, 10256] {
            assert_eq!(crc32c_u32(0x9E37_79B9, v), crc32c_u32_scalar(0x9E37_79B9, v));
        }
        for v in [0u64, 1, u64::MAX, 0x0123_4567_89AB_CDEF] {
            assert_eq!(crc32c_u64(0x85EB_CA6B, v), crc32c_u64_scalar(0x85EB_CA6B, v));
        }
    }

    #[test]
    fn neon_bulk_kernels_match_scalar_oracle() {
        // bytes_eq across unaligned & varying lengths 0..512
        for len in 0..=256usize {
            let a: Vec<u8> = (0..len).map(|i| ((i * 31 + 7) & 0xFF) as u8).collect();
            let mut b = a.clone();
            assert_eq!(bytes_eq(&a, &b), bytes_eq_scalar(&a, &b));
            assert!(bytes_eq(&a, &b));
            if len > 0 {
                for pos in [0, len / 2, len - 1] {
                    b[pos] ^= 0x01;
                    assert_eq!(bytes_eq(&a, &b), bytes_eq_scalar(&a, &b));
                    assert!(!bytes_eq(&a, &b));
                    b[pos] ^= 0x01;
                }
            }
        }

        // fill_96_bytes & are_all_unset_96
        let mut a96 = [0u8; 96];
        let mut b96 = [0u8; 96];
        fill_96_bytes(&mut a96, 0xFF);
        fill_96_bytes_scalar(&mut b96, 0xFF);
        assert_eq!(a96, b96);
        assert!(are_all_unset_96(&a96));
        assert_eq!(are_all_unset_96(&a96), are_all_unset_96_scalar(&a96));

        a96[77] = 0xFE;
        assert!(!are_all_unset_96(&a96));
        assert_eq!(are_all_unset_96(&a96), are_all_unset_96_scalar(&a96));

        // are_all_modes_default_96
        let mut defaults = [0u8; 96];
        for (i, d) in defaults.iter_mut().enumerate() {
            let lo = (i % 5) as u8;
            let hi = ((i * 3 + 1) % 5) as u8;
            *d = lo | (hi << 4);
        }
        let mut modes = [0xFFu8; 96];
        assert!(are_all_modes_default_96(&modes, &defaults));
        assert_eq!(
            are_all_modes_default_96(&modes, &defaults),
            are_all_modes_default_96_scalar(&modes, &defaults)
        );
        // Set some nibbles to their exact defaults, leave others 0xF
        for i in (0..96).step_by(3) {
            modes[i] = defaults[i];
        }
        assert!(are_all_modes_default_96(&modes, &defaults));
        assert_eq!(
            are_all_modes_default_96(&modes, &defaults),
            are_all_modes_default_96_scalar(&modes, &defaults)
        );
        // Flip one nibble away from default
        modes[41] = (defaults[41] & 0xF0) | (((defaults[41] & 0x0F) + 1) % 5);
        assert!(!are_all_modes_default_96(&modes, &defaults));
        assert_eq!(
            are_all_modes_default_96(&modes, &defaults),
            are_all_modes_default_96_scalar(&modes, &defaults)
        );

        // reset_resettable_96
        let mut reset_mask = [0u8; 96];
        for (i, r) in reset_mask.iter_mut().enumerate() {
            *r = match i % 4 {
                0 => 0xFF,
                1 => 0x0F,
                2 => 0xF0,
                _ => 0x00,
            };
        }
        let mut m_neon = [0x21u8; 96];
        let mut m_scalar = m_neon;
        reset_resettable_96(&mut m_neon, &reset_mask, &defaults);
        reset_resettable_96_scalar(&mut m_scalar, &reset_mask, &defaults);
        assert_eq!(m_neon, m_scalar);
    }

    #[test]
    fn mode_table_all_modes_precedence_and_eviction() {
        let tbl = ModeTable::new();
        let mut defaults = [MODE_ALLOWED as u8; NUM_OPS];
        defaults[1] = MODE_DEFAULT as u8;
        defaults[29] = MODE_IGNORED as u8;
        tbl.set_default_modes(&defaults);

        let uid = 10_234u32;
        let user_id = 0u32;
        let pkg = b"com.example.testapp";

        // All 5 Android 17 modes round-trip on UID & package tables
        for (op, &mode) in [
            MODE_ALLOWED,
            MODE_IGNORED,
            MODE_ERRORED,
            MODE_DEFAULT,
            MODE_FOREGROUND,
        ]
        .iter()
        .enumerate()
        {
            tbl.set_uid_mode(uid, op as i32, mode);
            assert_eq!(tbl.check_uid_mode(uid, op as i32), mode);
            tbl.set_pkg_mode(user_id, pkg, op as i32, mode);
            assert_eq!(tbl.check_pkg_mode(user_id, pkg, op as i32), mode);
        }

        // UID vs (userId, pkg) precedence:
        // Op 1 default is MODE_DEFAULT (3):
        // When UID mode == default (3), package mode wins.
        tbl.set_uid_mode(uid, 1, MODE_DEFAULT);
        tbl.set_pkg_mode(user_id, pkg, 1, MODE_FOREGROUND);
        assert_eq!(tbl.check_op(uid, user_id, pkg, 1), MODE_FOREGROUND);

        // When UID mode != default (e.g. MODE_IGNORED), UID mode takes precedence over pkg mode.
        tbl.set_uid_mode(uid, 1, MODE_IGNORED);
        assert_eq!(tbl.check_op(uid, user_id, pkg, 1), MODE_IGNORED);

        // Multi-user isolation: user 10 does not see user 0's package mode
        assert_eq!(tbl.check_pkg_mode(10, pkg, 1), MODE_MISS);
        tbl.set_pkg_mode(10, pkg, 1, MODE_ERRORED);
        assert_eq!(tbl.check_pkg_mode(10, pkg, 1), MODE_ERRORED);
        assert_eq!(tbl.check_pkg_mode(0, pkg, 1), MODE_FOREGROUND);

        // Package removal & UID removal
        tbl.remove_pkg(0, pkg);
        assert_eq!(tbl.check_pkg_mode(0, pkg, 1), MODE_MISS);
        assert_eq!(tbl.check_pkg_mode(10, pkg, 1), MODE_ERRORED);

        tbl.remove_uid(uid);
        assert_eq!(tbl.check_uid_mode(uid, 1), MODE_MISS);
        assert!(tbl.are_uid_modes_default(uid));

        // Resettable op mask + NEON reset
        let mut resettable = [1u8; NUM_OPS];
        resettable[2] = 0; // non-resettable
        tbl.set_resettable_ops(&resettable);
        tbl.set_uid_mode(uid, 1, MODE_ERRORED);
        tbl.set_uid_mode(uid, 2, MODE_IGNORED);
        assert!(!tbl.are_uid_modes_default(uid));
        assert!(tbl.reset_uid_resettable_modes(uid));
        assert_eq!(tbl.check_uid_mode(uid, 1), MODE_DEFAULT); // reset to default[1]
        assert_eq!(tbl.check_uid_mode(uid, 2), MODE_IGNORED); // preserved!

        // Epoch coherency prevents stale cache insertion
        let old_epoch = tbl.get_epoch();
        let new_epoch = tbl.bump_epoch();
        assert_eq!(new_epoch, old_epoch + 1);
        assert_eq!(tbl.check_uid_mode(uid, 2), MODE_MISS);
        tbl.put_uid_mode_if_epoch(uid, 2, MODE_ALLOWED, old_epoch);
        assert_eq!(tbl.check_uid_mode(uid, 2), MODE_MISS);
        tbl.put_uid_mode_if_epoch(uid, 2, MODE_ALLOWED, new_epoch);
        assert_eq!(tbl.check_uid_mode(uid, 2), MODE_ALLOWED);
    }

    #[test]
    fn verify_cache_and_restriction_bitmask() {
        let tbl = ModeTable::new();
        let epoch = tbl.get_epoch();
        let uid = 10_111;
        let pkg = b"com.android.chrome";
        let tag = b"location_sync";

        assert_eq!(tbl.verify_cache_check(uid, pkg, tag), -1);
        tbl.verify_cache_put(uid, pkg, tag, 0b10101, epoch);
        assert_eq!(tbl.verify_cache_check(uid, pkg, tag), 0b10101);
        assert_eq!(tbl.verify_cache_check(uid, pkg, b""), -1);

        tbl.verify_cache_invalidate_pkg(uid, pkg);
        assert_eq!(tbl.verify_cache_check(uid, pkg, tag), -1);

        // Per-op 192-bit restriction mask
        assert!(!tbl.is_op_restricted(0));
        assert!(!tbl.is_op_restricted(182));
        tbl.set_restriction_mask(1u64 << 26, 1u64 << 10, 1u64 << (182 - 128));
        assert!(tbl.is_op_restricted(26));
        assert!(tbl.is_op_restricted(74));
        assert!(tbl.is_op_restricted(182));
        assert!(!tbl.is_op_restricted(27));
        assert!(tbl.is_op_restricted(-1));
        assert!(tbl.is_op_restricted(NUM_OPS as i32));
    }

    #[test]
    fn event_ring_fetch_max_flush_merge_and_eviction() {
        let ring = EventRing::new();
        let uid = 10_300;
        let pkg_id = 42;
        let tag_a = hash_tag_64(b"attrA");
        let tag_b = hash_tag_64(b"attrB");

        // Record access with monotonic fetch_max
        assert_eq!(ring.record_access(uid, pkg_id, tag_a, 1, 200, 0x01, 1000, -1, 1, false), STATUS_OK);
        assert_eq!(ring.record_access(uid, pkg_id, tag_a, 1, 200, 0x01, 900, 50, 1, false), STATUS_OK);
        assert_eq!(ring.record_access(uid, pkg_id, tag_a, 1, 200, 0x01, 1500, 75, 1, false), STATUS_OK);
        assert_eq!(ring.record_reject(uid, pkg_id, tag_a, 1, 600, 0x01, 2000, 1), STATUS_OK);
        assert_eq!(ring.record_reject(uid, pkg_id, tag_a, 1, 600, 0x01, 1800, 1), STATUS_OK);

        // Invalid state/flags rejected cleanly
        assert_eq!(ring.record_access(uid, pkg_id, tag_a, 1, 999, 0x01, 1000, -1, 1, false), STATUS_INVALID);
        assert_eq!(ring.record_access(uid, pkg_id, tag_a, 1, 200, 0x03, 1000, -1, 1, false), STATUS_INVALID);

        let b0 = bucket_bit_index(uid_state_to_idx(200).unwrap(), op_flags_to_idx(0x01).unwrap());
        let b1 = bucket_bit_index(uid_state_to_idx(600).unwrap(), op_flags_to_idx(0x01).unwrap());
        let mask_a = (1u64 << b0) | (1u64 << b1);

        let mut packed = [0i64; 20];
        let n = ring.flush_events(uid, pkg_id, tag_a, 1, mask_a, &mut packed);
        assert_eq!(n, 2);
        // First bucket: (200, 0x01) -> access_time=1500, duration=75, has_access=1
        assert_eq!(packed[0] >> 32, 200);
        assert_eq!(packed[0] & 0xFFFF_FFFF, 0x01);
        assert_eq!(packed[1], 1500);
        assert_eq!(packed[2], 75);
        assert_eq!(packed[4], 1);
        // Second bucket: (600, 0x01) -> reject_time=2000, has_reject=2
        assert_eq!(packed[5] >> 32, 600);
        assert_eq!(packed[8], 2000);
        assert_eq!(packed[9], 2);

        // Merge tag_a into tag_b (tag_b has older access at b0, keeps max)
        assert_eq!(ring.record_access(uid, pkg_id, tag_b, 1, 200, 0x01, 1200, -1, 1, false), STATUS_OK);
        let merged_mask = ring.merge_events(uid, pkg_id, tag_b, 1u64 << b0, tag_a, mask_a, 1);
        assert_eq!(merged_mask, mask_a);
        let n2 = ring.flush_events(uid, pkg_id, tag_b, 1, merged_mask, &mut packed);
        assert_eq!(n2, 2);
        assert_eq!(packed[1], 1500); // max(1200, 1500)
        assert_eq!(packed[8], 2000);

        // Eviction
        ring.evict_pkg(uid, pkg_id);
        assert_eq!(ring.flush_events(uid, pkg_id, tag_a, 1, mask_a, &mut packed), 0);
        assert_eq!(ring.flush_events(uid, pkg_id, tag_b, 1, merged_mask, &mut packed), 0);
    }

    #[test]
    fn concurrent_16_threads_100k_lse_atomic_stress() {
        let eng = Arc::new(AppOpsEngine::new());
        let mut defaults = [MODE_DEFAULT as u8; NUM_OPS];
        defaults[0] = MODE_ALLOWED as u8;
        eng.modes.set_default_modes(&defaults);

        let pkg_names: [&[u8]; 8] = [
            b"com.yasvara.app0",
            b"com.yasvara.app1",
            b"com.yasvara.app2",
            b"com.yasvara.app3",
            b"com.yasvara.app4",
            b"com.yasvara.app5",
            b"com.yasvara.app6",
            b"com.yasvara.app7",
        ];

        // Pre-intern & seed initial values
        for (i, p) in pkg_names.iter().enumerate() {
            let uid = 10_000 + i as u32;
            eng.modes.set_uid_mode(uid, 1, MODE_DEFAULT);
            eng.modes.set_pkg_mode(0, p, 1, MODE_ALLOWED);
        }

        let mut handles = Vec::new();
        for tid in 0..16usize {
            let e = Arc::clone(&eng);
            handles.push(thread::spawn(move || {
                let mut valid_reads = 0usize;
                for iter in 0..100_000usize {
                    let slot = (tid + iter) & 7;
                    let uid = 10_000 + slot as u32;
                    let pkg = pkg_names[slot];
                    let op = ((iter % 32) + 1) as i32;

                    if tid < 2 && (iter % 256) == 0 {
                        // Writer threads mutate modes and occasionally bump epoch
                        let new_mode = ((iter / 256) % 5) as i32;
                        e.modes.set_uid_mode(uid, op, new_mode);
                        e.modes.set_pkg_mode(0, pkg, op, MODE_ALLOWED);
                        if iter % 8192 == 0 {
                            let _ = e.modes.bump_epoch();
                        }
                    } else if tid < 4 && (iter % 64) == 0 {
                        // Event ring concurrent LSE fetch_max writers
                        let _ = e.note_op_fast(
                            uid,
                            0,
                            pkg,
                            b"stress_tag",
                            op,
                            op,
                            200,
                            0x01,
                            (iter as i64) + 1000,
                            -1,
                            1,
                        );
                    } else {
                        // Pure wait-free readers
                        let m = e.modes.check_op(uid, 0, pkg, op);
                        assert!(
                            m == MODE_MISS || (0..=MODE_FOREGROUND).contains(&m),
                            "corrupted mode read: {m}"
                        );
                        valid_reads += 1;
                    }
                }
                valid_reads
            }));
        }

        let mut total_reads = 0usize;
        for h in handles {
            total_reads += h.join().expect("stress thread panicked");
        }
        assert!(total_reads > 1_000_000);
    }

    #[test]
    fn ffi_global_engine_roundtrip_and_note_op_packing() {
        use crate::ffi::*;

        assert!(yasvara_appops_init());
        let mut defaults = [MODE_DEFAULT as u8; NUM_OPS];
        defaults[10] = MODE_ALLOWED as u8;
        // SAFETY: `defaults` is a valid stack slice of `NUM_OPS` bytes.
        unsafe { yasvara_appops_set_default_modes(defaults.as_ptr(), defaults.len()) };

        let pkg = b"com.example.ffi_pkg";
        let tag = b"ffi_tag";
        yasvara_appops_set_uid_mode(10_555, 10, MODE_ALLOWED);
        // SAFETY: `pkg` is a valid static byte slice.
        unsafe { yasvara_appops_set_pkg_mode(0, pkg.as_ptr(), pkg.len(), 10, MODE_IGNORED) };

        // UID mode == default (MODE_ALLOWED) -> falls through to pkg mode (MODE_IGNORED)!
        // SAFETY: `pkg` is a valid static byte slice.
        let resolved = unsafe { yasvara_appops_check_op(10_555, 0, pkg.as_ptr(), pkg.len(), 10) };
        assert_eq!(resolved, MODE_IGNORED);

        // SAFETY: `pkg` and `tag` are valid static byte slices.
        let packed = unsafe {
            yasvara_appops_note_op(
                10_555,
                0,
                pkg.as_ptr(),
                pkg.len(),
                tag.as_ptr(),
                tag.len(),
                10,
                10,
                200,
                0x01,
                55_555,
                -1,
                1,
            )
        };
        assert_eq!(packed & 0xFF, MODE_IGNORED as i64);
        assert_ne!(packed & (1i64 << 8), 0); // rejected timestamp recorded off-heap

        // Switch UID mode to MODE_FOREGROUND -> bit 9 flagged so Java runs fg eval
        yasvara_appops_set_uid_mode(10_555, 10, MODE_FOREGROUND);
        // SAFETY: `pkg` and `tag` are valid static byte slices.
        let packed_fg = unsafe {
            yasvara_appops_note_op(
                10_555,
                0,
                pkg.as_ptr(),
                pkg.len(),
                tag.as_ptr(),
                tag.len(),
                10,
                10,
                200,
                0x01,
                60_000,
                -1,
                1,
            )
        };
        assert_eq!(packed_fg & 0xFF, MODE_FOREGROUND as i64);
        assert_ne!(packed_fg & (1i64 << 9), 0);
    }

    #[test]
    fn intern_pkg_wait_free_read_probe_and_concurrent_insert_safety() {
        let tbl = Arc::new(ModeTable::new());

        // Invalid inputs return 0
        assert_eq!(tbl.intern_pkg(b""), 0);
        let too_long = vec![b'a'; 5000];
        assert_eq!(tbl.intern_pkg(&too_long), 0);

        // First insert assigns dense id >= 1; repeated reads hit wait-free probe identically.
        let id_a = tbl.intern_pkg(b"com.yasvara.launcher");
        let id_b = tbl.intern_pkg(b"com.android.systemui");
        assert!(id_a >= 1 && id_b >= 1 && id_a != id_b);
        for _ in 0..1000 {
            assert_eq!(tbl.intern_pkg(b"com.yasvara.launcher"), id_a);
            assert_eq!(tbl.intern_pkg(b"com.android.systemui"), id_b);
        }

        // 16 concurrent threads racing on both brand-new and already-interned package names.
        let pkgs: Arc<Vec<Vec<u8>>> = Arc::new(
            (0..64)
                .map(|i| format!("com.yasvara.concurrent.pkg{i:03}").into_bytes())
                .collect(),
        );
        let mut handles = Vec::new();
        for tid in 0..16usize {
            let t = Arc::clone(&tbl);
            let ps = Arc::clone(&pkgs);
            handles.push(thread::spawn(move || {
                let mut seen = [0u32; 64];
                for round in 0..200usize {
                    let idx = (tid * 7 + round) & 63;
                    let id = t.intern_pkg(&ps[idx]);
                    assert!(id >= 1);
                    if seen[idx] == 0 {
                        seen[idx] = id;
                    } else {
                        assert_eq!(seen[idx], id, "intern_pkg returned inconsistent id");
                    }
                }
                seen
            }));
        }

        let mut canonical = [0u32; 64];
        for h in handles {
            let seen = h.join().expect("thread panicked");
            for i in 0..64 {
                if seen[i] != 0 {
                    if canonical[i] == 0 {
                        canonical[i] = seen[i];
                    } else {
                        assert_eq!(canonical[i], seen[i]);
                    }
                }
            }
        }
        // All 64 packages must have distinct non-zero IDs.
        let mut unique = std::collections::HashSet::new();
        for (i, &id) in canonical.iter().enumerate() {
            let expected = tbl.intern_pkg(&pkgs[i]);
            assert_eq!(id, expected);
            assert!(unique.insert(id), "duplicate pkg_id {id}");
        }
    }
}
