// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

//! `libyasvara_broadcast_queue` — SPEC-0064 pure `#![no_std]` AArch64 NEON & CRC32C
//! indexed binary min-heap and `(uid, name_hash)` lookup engine for `BroadcastQueueImpl`.

#![cfg_attr(not(test), no_std)]
#![allow(missing_docs)]

pub mod ffi;
pub mod heap;

#[cfg(test)]
mod tests {
    use super::ffi::yasvara_broadcast_queue_abi_sizes;
    use super::heap::{
        heap_bytes, heap_find_min_urgent, heap_init, heap_len, heap_peek_min, heap_remove,
        heap_upsert, uid_table_get, uid_table_put, uid_table_remove, YasvaraBroadcastHeapConfig,
        FLAG_URGENT, FLAG_WARM, STATUS_ERR_BOUNDS, STATUS_OK,
    };

    fn aligned_slice(buf: &mut [u8], need: usize) -> &mut [u8] {
        let addr = buf.as_ptr() as usize;
        let rem = addr % 64;
        let off = if rem == 0 { 0 } else { 64 - rem };
        &mut buf[off..off + need]
    }

    #[test]
    fn abi_sizes_match_c_header() {
        let mut out = [0usize; 2];
        // SAFETY: `out` has 2 elements.
        unsafe { yasvara_broadcast_queue_abi_sizes(out.as_mut_ptr()) };
        assert_eq!(out, [8, 4]);
    }

    #[test]
    fn heap_upsert_update_remove_ordering() {
        let cfg = YasvaraBroadcastHeapConfig {
            max_queues: 64,
            table_cap: 128,
        };
        let need = heap_bytes(&cfg);
        assert!(need > 0 && need.is_multiple_of(64));
        let mut backing = vec![0u8; need + 64];
        let arena = aligned_slice(&mut backing, need);
        assert_eq!(heap_init(arena, &cfg), STATUS_OK);

        assert_eq!(heap_upsert(arena, 10, 5000, 0), STATUS_OK);
        assert_eq!(heap_upsert(arena, 20, 2000, FLAG_WARM), STATUS_OK);
        assert_eq!(heap_upsert(arena, 30, 8000, FLAG_URGENT), STATUS_OK);
        assert_eq!(heap_len(arena), 3);
        assert_eq!(heap_peek_min(arena), Some((20, 2000, FLAG_WARM)));

        // Decrease key on 30 -> becomes new min
        assert_eq!(heap_upsert(arena, 30, 1000, FLAG_URGENT), STATUS_OK);
        assert_eq!(heap_peek_min(arena), Some((30, 1000, FLAG_URGENT)));

        // Increase key on 30 -> 20 returns to min
        assert_eq!(heap_upsert(arena, 30, 9000, FLAG_URGENT), STATUS_OK);
        assert_eq!(heap_peek_min(arena), Some((20, 2000, FLAG_WARM)));

        assert_eq!(heap_remove(arena, 20), STATUS_OK);
        assert_eq!(heap_peek_min(arena), Some((10, 5000, 0)));
        assert_eq!(heap_remove(arena, 10), STATUS_OK);
        assert_eq!(heap_remove(arena, 30), STATUS_OK);
        assert_eq!(heap_len(arena), 0);
        assert_eq!(heap_peek_min(arena), None);
    }

    #[test]
    fn neon_find_min_urgent_across_multiple_simd_chunks() {
        let cfg = YasvaraBroadcastHeapConfig {
            max_queues: 128,
            table_cap: 256,
        };
        let need = heap_bytes(&cfg);
        let mut backing = vec![0u8; need + 64];
        let arena = aligned_slice(&mut backing, need);
        assert_eq!(heap_init(arena, &cfg), STATUS_OK);

        for id in 0..45u32 {
            let flags = if id == 19 || id == 37 || id == 42 {
                FLAG_URGENT
            } else {
                0
            };
            let ts = match id {
                19 => 4000,
                37 => 1500,
                42 => 2500,
                _ => 100 + (id as i64) * 10,
            };
            assert_eq!(heap_upsert(arena, id, ts, flags), STATUS_OK);
        }
        assert_eq!(heap_find_min_urgent(arena), Some((37, 1500)));
        assert_eq!(heap_remove(arena, 37), STATUS_OK);
        assert_eq!(heap_find_min_urgent(arena), Some((42, 2500)));
    }

    #[test]
    fn crc32c_uid_table_put_get_remove_tombstones() {
        let cfg = YasvaraBroadcastHeapConfig {
            max_queues: 64,
            table_cap: 128,
        };
        let need = heap_bytes(&cfg);
        let mut backing = vec![0u8; need + 64];
        let arena = aligned_slice(&mut backing, need);
        assert_eq!(heap_init(arena, &cfg), STATUS_OK);

        for i in 0..40u32 {
            assert_eq!(uid_table_put(arena, 10000 + i, i * 31 + 7, i), STATUS_OK);
        }
        for i in 0..40u32 {
            assert_eq!(uid_table_get(arena, 10000 + i, i * 31 + 7), Some(i));
        }
        for i in (0..40u32).step_by(2) {
            assert_eq!(uid_table_remove(arena, 10000 + i, i * 31 + 7), STATUS_OK);
            assert_eq!(uid_table_get(arena, 10000 + i, i * 31 + 7), None);
        }
        for i in (1..40u32).step_by(2) {
            assert_eq!(uid_table_get(arena, 10000 + i, i * 31 + 7), Some(i));
        }
    }

    #[test]
    fn rejects_out_of_bounds_queue_id() {
        let cfg = YasvaraBroadcastHeapConfig {
            max_queues: 16,
            table_cap: 32,
        };
        let need = heap_bytes(&cfg);
        let mut backing = vec![0u8; need + 64];
        let arena = aligned_slice(&mut backing, need);
        assert_eq!(heap_init(arena, &cfg), STATUS_OK);
        assert_eq!(heap_upsert(arena, 16, 100, 0), STATUS_ERR_BOUNDS);
        assert_eq!(heap_remove(arena, 99), STATUS_ERR_BOUNDS);
    }

    #[test]
    fn stress_drain_in_monotonic_order() {
        let cfg = YasvaraBroadcastHeapConfig {
            max_queues: 128,
            table_cap: 256,
        };
        let need = heap_bytes(&cfg);
        let mut backing = vec![0u8; need + 64];
        let arena = aligned_slice(&mut backing, need);
        assert_eq!(heap_init(arena, &cfg), STATUS_OK);

        let mut x = 0x1234_5678u32;
        for id in 0..100u32 {
            x = x.wrapping_mul(1664525).wrapping_add(1013904223);
            let ts = (x % 50_000) as i64;
            assert_eq!(heap_upsert(arena, id, ts, 0), STATUS_OK);
        }
        let mut prev = i64::MIN;
        for _ in 0..100 {
            let (id, ts, _) = heap_peek_min(arena).expect("non-empty");
            assert!(ts >= prev);
            prev = ts;
            assert_eq!(heap_remove(arena, id), STATUS_OK);
        }
        assert_eq!(heap_len(arena), 0);
    }
}
