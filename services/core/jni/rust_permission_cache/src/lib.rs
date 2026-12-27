// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

//! `libyasvara_permission_cache` — Wait-free LSE atomic permission decision cache for
//! `PermissionService.kt` with O(1) epoch invalidation and 1-cycle HW CRC32C probing.
//!
//! Hardware target: Qualcomm SM8735 (Cortex-A720 + Cortex-X4, ARMv9.2, 64-bit only).
//! Strictly ZERO SVE / SVE2; bit-exact portable scalar fallbacks for `rust_test_host`.

#![allow(missing_docs)]

pub mod ffi;
pub mod hash;
pub mod table;

#[cfg(test)]
mod tests {
    use std::sync::atomic::{AtomicBool, Ordering};
    use std::sync::Arc;
    use std::thread;

    use crate::ffi::{
        yasvara_perm_bump_epoch, yasvara_perm_check, yasvara_perm_get_epoch, yasvara_perm_init,
        yasvara_perm_put_if_epoch,
    };
    use crate::hash::{crc32c_u64_scalar, hash_key_64, CRC_SEED};
    use crate::table::{
        pack_key, PermissionCache, MAX_USER_ID, PERM_ID_OVERFLOW, RESULT_DENIED, RESULT_GRANTED,
        RESULT_MISS,
    };

    #[test]
    fn crc32c_key_hash_matches_scalar_oracle() {
        for &k in &[
            0u64,
            1,
            0x0000_0001_0000_2710,
            0x000A_0123_0000_2800,
            u64::MAX,
            0xDEAD_BEEF_CAFE_BABE,
        ] {
            assert_eq!(hash_key_64(k), crc32c_u64_scalar(CRC_SEED, k));
        }
    }

    #[test]
    fn pack_key_and_perm_id_bounds_validation() {
        assert!(pack_key(0, 10_000, 0).is_some());
        assert!(pack_key(MAX_USER_ID, i32::MAX, PERM_ID_OVERFLOW - 1).is_some());

        // Overflow / negative bounds strictly rejected
        assert!(pack_key(0, 10_000, PERM_ID_OVERFLOW).is_none());
        assert!(pack_key(0, 10_000, -1).is_none());
        assert!(pack_key(-1, 10_000, 1).is_none());
        assert!(pack_key(MAX_USER_ID + 1, 10_000, 1).is_none());
        assert!(pack_key(0, -1, 1).is_none());

        let cache = PermissionCache::new();
        let ep = cache.get_epoch();
        cache.put_if_epoch(0, 10_000, PERM_ID_OVERFLOW, RESULT_GRANTED, ep);
        assert_eq!(cache.check(0, 10_000, PERM_ID_OVERFLOW), RESULT_MISS);
        assert_eq!(cache.check(-1, 10_000, 1), RESULT_MISS);
        assert_eq!(cache.check(0, -1, 1), RESULT_MISS);
    }

    #[test]
    fn epoch_invalidation_and_stale_epoch_rejection() {
        let cache = PermissionCache::new();
        let e1 = cache.get_epoch();
        assert_eq!(e1, 1);

        assert_eq!(cache.check(0, 10_100, 42), RESULT_MISS);
        cache.put_if_epoch(0, 10_100, 42, RESULT_GRANTED, e1);
        cache.put_if_epoch(0, 10_100, 43, RESULT_DENIED, e1);
        cache.put_if_epoch(10, 10_100, 42, RESULT_DENIED, e1);

        assert_eq!(cache.check(0, 10_100, 42), RESULT_GRANTED);
        assert_eq!(cache.check(0, 10_100, 43), RESULT_DENIED);
        assert_eq!(cache.check(10, 10_100, 42), RESULT_DENIED);

        // Invalid result value ignored
        cache.put_if_epoch(0, 10_100, 44, 99, e1);
        assert_eq!(cache.check(0, 10_100, 44), RESULT_MISS);

        // Epoch bump invalidates all entries in O(1)
        let e2 = cache.bump_epoch();
        assert_eq!(e2, e1 + 1);
        assert_eq!(cache.check(0, 10_100, 42), RESULT_MISS);
        assert_eq!(cache.check(0, 10_100, 43), RESULT_MISS);
        assert_eq!(cache.check(10, 10_100, 42), RESULT_MISS);

        // Stale epoch fill must be rejected cleanly
        cache.put_if_epoch(0, 10_100, 42, RESULT_GRANTED, e1);
        assert_eq!(cache.check(0, 10_100, 42), RESULT_MISS);

        // Fresh epoch fill succeeds
        cache.put_if_epoch(0, 10_100, 42, RESULT_DENIED, e2);
        assert_eq!(cache.check(0, 10_100, 42), RESULT_DENIED);
    }

    #[test]
    fn crc32c_collision_probing_in_tiny_table() {
        // 16-slot table forces heavy linear probing across collisions.
        let cache = PermissionCache::with_capacity(16);
        let ep = cache.get_epoch();

        // Insert 12 distinct keys; verify every stored key returns exact expected result
        // (some keys may drop if probe > MAX_PROBE=8, which must return RESULT_MISS, never wrong!).
        let mut hits = 0usize;
        for i in 0..12i32 {
            let expected = if (i & 1) == 0 {
                RESULT_GRANTED
            } else {
                RESULT_DENIED
            };
            cache.put_if_epoch(0, 10_000 + i, i, expected, ep);
        }
        for i in 0..12i32 {
            let expected = if (i & 1) == 0 {
                RESULT_GRANTED
            } else {
                RESULT_DENIED
            };
            let got = cache.check(0, 10_000 + i, i);
            assert!(
                got == expected || got == RESULT_MISS,
                "key {i} returned corrupted value {got} (expected {expected} or MISS)"
            );
            if got == expected {
                hits += 1;
            }
        }
        assert!(hits >= 8, "expected majority of keys cached, got {hits}/12");
    }

    #[test]
    fn wait_free_concurrent_reads_writes_and_epoch_bumps() {
        let cache = Arc::new(PermissionCache::new());
        let stop = Arc::new(AtomicBool::new(false));
        let mut handles = Vec::new();

        // 8 reader/writer worker threads exercising concurrent fills + reads.
        // Invariant: for any `(app_id, perm_id)`, the canonical result is deterministic for
        // a given epoch parity (`(app_id + perm_id) % 2 == 0 => GRANTED`), or after a bump
        // never returns a corrupted value outside `{GRANTED, DENIED, MISS}`.
        for tid in 0..8i32 {
            let c = Arc::clone(&cache);
            handles.push(thread::spawn(move || {
                for iter in 0..25_000i32 {
                    let app_id = 10_000 + ((tid * 13 + iter) & 63);
                    let perm_id = (iter * 7 + tid) & 31;
                    let expected = if ((app_id + perm_id) & 1) == 0 {
                        RESULT_GRANTED
                    } else {
                        RESULT_DENIED
                    };
                    let got = c.check(0, app_id, perm_id);
                    if got == RESULT_MISS {
                        let ep = c.get_epoch();
                        c.put_if_epoch(0, app_id, perm_id, expected, ep);
                    } else {
                        assert_eq!(
                            got, expected,
                            "torn/corrupted read for app={app_id} perm={perm_id}"
                        );
                    }
                }
            }));
        }

        // 1 invalidator thread bumping epochs concurrently while workers read/write.
        let c_inv = Arc::clone(&cache);
        let stop_inv = Arc::clone(&stop);
        let inv = thread::spawn(move || {
            while !stop_inv.load(Ordering::Relaxed) {
                let _ = c_inv.bump_epoch();
                thread::yield_now();
            }
        });

        for h in handles {
            h.join().expect("worker panicked");
        }
        stop.store(true, Ordering::Relaxed);
        inv.join().expect("invalidator panicked");
    }

    #[test]
    fn ffi_singleton_roundtrip() {
        assert!(yasvara_perm_init());
        let e0 = yasvara_perm_get_epoch();
        assert!(e0 >= 1);
        yasvara_perm_put_if_epoch(0, 10_777, 15, RESULT_GRANTED, e0);
        assert_eq!(yasvara_perm_check(0, 10_777, 15), RESULT_GRANTED);

        let e1 = yasvara_perm_bump_epoch();
        assert!(e1 > e0);
        assert_eq!(yasvara_perm_check(0, 10_777, 15), RESULT_MISS);
        yasvara_perm_put_if_epoch(0, 10_777, 15, RESULT_DENIED, e0); // stale!
        assert_eq!(yasvara_perm_check(0, 10_777, 15), RESULT_MISS);
        yasvara_perm_put_if_epoch(0, 10_777, 15, RESULT_DENIED, e1);
        assert_eq!(yasvara_perm_check(0, 10_777, 15), RESULT_DENIED);
    }
}
