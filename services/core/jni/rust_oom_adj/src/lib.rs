// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

//! `libyasvara_oom_adj` — SPEC-0063 pure `#![no_std]` AArch64 NEON OOM adjuster
//! priority queue, branchless `adjToSlot`, and flat CSR reachability engine.

#![cfg_attr(not(test), no_std)]
#![allow(missing_docs)]

pub mod arena;
pub mod ffi;
pub mod neon;

#[cfg(test)]
mod tests {
    use super::arena::{
        bfs_reachable_csr, queue_bytes, queue_init, queue_offer, queue_poll, queue_reset,
        queue_unlink, YasvaraOomQueueConfig, STATUS_OK,
    };
    use super::ffi::yasvara_oom_adj_abi_sizes;
    use super::neon::{adj_to_slot, adj_to_slot_batch, bitset_or_neon};

    const REF_SLOTS: [i32; 18] = [
        -1000, -900, -800, -700, 0, 50, 100, 200, 225, 250, 300, 400, 500, 600, 700, 800, 900,
        1001,
    ];

    fn ref_adj_to_slot(adj: i32) -> i32 {
        if adj >= REF_SLOTS[0] && adj <= REF_SLOTS[REF_SLOTS.len() - 1] {
            match REF_SLOTS.binary_search(&adj) {
                Ok(idx) => idx as i32,
                Err(ins) => (ins as i32) - 1,
            }
        } else {
            (REF_SLOTS.len() - 1) as i32
        }
    }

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
        unsafe { yasvara_oom_adj_abi_sizes(out.as_mut_ptr()) };
        assert_eq!(out, [8, 4]);
    }

    #[test]
    fn adj_to_slot_exact_parity_across_full_range() {
        for adj in -1200..=1200 {
            assert_eq!(adj_to_slot(adj), ref_adj_to_slot(adj), "mismatch at adj={adj}");
        }
    }

    #[test]
    fn adj_to_slot_batch_matches_scalar() {
        let adjs = [-1001, -1000, -950, -900, 0, 49, 50, 199, 200, 225, 250, 900, 999, 1001, 1002];
        let mut out = [0i32; 15];
        adj_to_slot_batch(&adjs, &mut out);
        for (i, &a) in adjs.iter().enumerate() {
            assert_eq!(out[i], ref_adj_to_slot(a));
        }
    }

    #[test]
    fn soa_bucket_queue_priority_ordering_and_reoffer() {
        let cfg = YasvaraOomQueueConfig {
            max_nodes: 32,
            num_slots: 18,
        };
        let need = queue_bytes(&cfg);
        assert!(need > 0 && need.is_multiple_of(64));
        let mut backing = vec![0u8; need + 64];
        let arena = aligned_slice(&mut backing, need);
        assert_eq!(queue_init(arena, &cfg), STATUS_OK);

        assert_eq!(queue_offer(arena, 5, 16, 950), STATUS_OK);
        assert_eq!(queue_offer(arena, 2, 16, 910), STATUS_OK);
        assert_eq!(queue_offer(arena, 3, 16, 910), STATUS_OK);
        assert_eq!(queue_offer(arena, 7, 4, 0), STATUS_OK);
        // Re-offer node 5 into higher priority slot 1
        assert_eq!(queue_offer(arena, 5, 1, -900), STATUS_OK);

        assert_eq!(queue_poll(arena), 5);
        assert_eq!(queue_poll(arena), 7);
        assert_eq!(queue_poll(arena), 2);
        assert_eq!(queue_poll(arena), 3);
        assert_eq!(queue_poll(arena), -1);
    }

    #[test]
    fn soa_bucket_queue_unlink_and_reset() {
        let cfg = YasvaraOomQueueConfig {
            max_nodes: 16,
            num_slots: 21,
        };
        let need = queue_bytes(&cfg);
        let mut backing = vec![0u8; need + 64];
        let arena = aligned_slice(&mut backing, need);
        assert_eq!(queue_init(arena, &cfg), STATUS_OK);

        assert_eq!(queue_offer(arena, 1, 2, 10), STATUS_OK);
        assert_eq!(queue_offer(arena, 2, 2, 20), STATUS_OK);
        assert_eq!(queue_unlink(arena, 1), STATUS_OK);
        assert_eq!(queue_poll(arena), 2);
        assert_eq!(queue_poll(arena), -1);

        assert_eq!(queue_offer(arena, 4, 10, 5), STATUS_OK);
        assert_eq!(queue_reset(arena), STATUS_OK);
        assert_eq!(queue_poll(arena), -1);
    }

    #[test]
    fn csr_bfs_reachability_and_neon_bitset_or() {
        // 0 -> {1, 2}, 1 -> {3}, 2 -> {3}, 4 -> {5} (disconnected)
        let row_offsets = [0u32, 2, 3, 4, 4, 5, 5];
        let col_indices = [1u32, 2, 3, 3, 5];
        let mut q = [0u32; 6];
        let mut bits = [0u64; 1];
        let count = bfs_reachable_csr(6, &row_offsets, &col_indices, &[0], &mut q, &mut bits);
        assert_eq!(count, 4);
        assert_eq!(bits[0], 0b00_1111);

        let mut dst = [0x0F0Fu64, 0x1111u64, 0xAAAAu64];
        let src = [0xF0F0u64, 0x2222u64, 0x5555u64];
        bitset_or_neon(&mut dst, &src);
        assert_eq!(dst, [0xFFFF, 0x3333, 0xFFFF]);
    }
}
