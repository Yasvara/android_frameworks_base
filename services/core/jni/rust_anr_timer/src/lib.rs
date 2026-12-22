// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

//! `libyasvara_anr_timer` — SPEC-0065 pure `#![no_std]` AArch64 NEON & CRC32C ANR timer engine.

#![cfg_attr(not(test), no_std)]
#![allow(missing_docs)]

pub mod ffi;
pub mod heap;

#[cfg(test)]
mod tests {
    use super::ffi::yasvara_anr_timer_abi_sizes;
    use super::heap::{
        heap_bytes, heap_init, heap_insert, heap_len, heap_peek_min, heap_pop_expired, heap_remove,
        heap_remove_by_service, parse_schedstat_pair, YasvaraAnrEntry, YasvaraAnrHeapConfig,
        STATUS_OK,
    };

    fn aligned_slice(buf: &mut [u8], need: usize) -> &mut [u8] {
        let addr = buf.as_ptr() as usize;
        let rem = addr % 64;
        let off = if rem == 0 { 0 } else { 64 - rem };
        &mut buf[off..off + need]
    }

    #[test]
    fn abi_sizes_match_c_header() {
        let mut out = [0usize; 4];
        // SAFETY: `out` has 4 elements.
        unsafe { yasvara_anr_timer_abi_sizes(out.as_mut_ptr()) };
        assert_eq!(out, [8, 4, 24, 8]);
    }

    #[test]
    fn heap_orders_by_time_then_id() {
        let cfg = YasvaraAnrHeapConfig {
            max_timers: 64,
            table_cap: 128,
        };
        let need = heap_bytes(&cfg);
        assert!(need > 0 && need.is_multiple_of(64));
        let mut backing = vec![0u8; need + 64];
        let arena = aligned_slice(&mut backing, need);
        assert_eq!(heap_init(arena, &cfg), STATUS_OK);

        assert_eq!(heap_insert(arena, 5000, 10, 0xAA), STATUS_OK);
        assert_eq!(heap_insert(arena, 2000, 9, 0xBB), STATUS_OK);
        assert_eq!(heap_insert(arena, 2000, 3, 0xCC), STATUS_OK);
        assert_eq!(heap_len(arena), 3);

        let top = heap_peek_min(arena).expect("top");
        assert_eq!(top.timer_id, 3);
        assert_eq!(top.scheduled_ns, 2000);
        assert_eq!(top.service_ptr, 0xCC);
    }

    #[test]
    fn heap_pop_expired_drains_ready_only() {
        let cfg = YasvaraAnrHeapConfig {
            max_timers: 64,
            table_cap: 128,
        };
        let need = heap_bytes(&cfg);
        let mut backing = vec![0u8; need + 64];
        let arena = aligned_slice(&mut backing, need);
        assert_eq!(heap_init(arena, &cfg), STATUS_OK);

        assert_eq!(heap_insert(arena, 100, 1, 0x1), STATUS_OK);
        assert_eq!(heap_insert(arena, 300, 2, 0x2), STATUS_OK);
        assert_eq!(heap_insert(arena, 200, 3, 0x3), STATUS_OK);
        assert_eq!(heap_insert(arena, 500, 4, 0x4), STATUS_OK);

        let mut out = [YasvaraAnrEntry::default(); 8];
        let n = heap_pop_expired(arena, 250, &mut out);
        assert_eq!(n, 2);
        assert_eq!(out[0].timer_id, 1);
        assert_eq!(out[1].timer_id, 3);
        assert_eq!(heap_len(arena), 2);
        assert_eq!(heap_peek_min(arena).unwrap().timer_id, 2);
    }

    #[test]
    fn heap_remove_and_tombstone_rehash() {
        let cfg = YasvaraAnrHeapConfig {
            max_timers: 32,
            table_cap: 64,
        };
        let need = heap_bytes(&cfg);
        let mut backing = vec![0u8; need + 64];
        let arena = aligned_slice(&mut backing, need);
        assert_eq!(heap_init(arena, &cfg), STATUS_OK);

        for id in 1..=200u32 {
            assert_eq!(heap_insert(arena, (id as i64) * 10, id, 0x100), STATUS_OK);
            assert!(heap_remove(arena, id));
            assert!(!heap_remove(arena, id));
        }
        assert_eq!(heap_len(arena), 0);
    }

    #[test]
    fn neon_remove_by_service_purges_matching_only() {
        let cfg = YasvaraAnrHeapConfig {
            max_timers: 64,
            table_cap: 128,
        };
        let need = heap_bytes(&cfg);
        let mut backing = vec![0u8; need + 64];
        let arena = aligned_slice(&mut backing, need);
        assert_eq!(heap_init(arena, &cfg), STATUS_OK);

        for id in 1..=20u32 {
            let svc = if id % 2 == 0 { 0xDEAD } else { 0xBEEF };
            assert_eq!(heap_insert(arena, (25 - id) as i64 * 100, id, svc), STATUS_OK);
        }
        let purged = heap_remove_by_service(arena, 0xDEAD);
        assert_eq!(purged, 10);
        assert_eq!(heap_len(arena), 10);

        let mut prev = i64::MIN;
        let mut out = [YasvaraAnrEntry::default(); 16];
        let n = heap_pop_expired(arena, i64::MAX, &mut out);
        assert_eq!(n, 10);
        for e in &out[..10] {
            assert_eq!(e.service_ptr, 0xBEEF);
            assert!(e.scheduled_ns >= prev);
            prev = e.scheduled_ns;
        }
    }

    #[test]
    fn parse_schedstat_pair_extracts_both_values() {
        assert_eq!(parse_schedstat_pair(b"123456789 987654321 42\n"), Some((123456789, 987654321)));
        assert_eq!(parse_schedstat_pair(b"invalid"), None);
    }
}
