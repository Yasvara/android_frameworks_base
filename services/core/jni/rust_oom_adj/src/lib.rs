// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

//! `libyasvara_oom_adj` — SPEC-0063 pure `#![no_std]` AArch64 NEON OOM adjuster
//! priority queue, branchless `adjToSlot`, and flat CSR reachability engine.

#![cfg_attr(not(test), no_std)]
#![allow(missing_docs)]

pub mod arena;
pub mod ffi;
pub mod graph {
    // SPDX-FileCopyrightText: The Yasvara Project
    // SPDX-License-Identifier: Apache-2.0

    //! Level 1 Persistent Incremental SoA Adjacency Graph for `libyasvara_oom_adj`.
    //!
    //! Zero heap allocations, `#![no_std]`, fixed static BSS arena (~136 KiB).
    //! Guarded by ActivityManagerService's `mServiceLock` + `mProcLock` on the Java side
    //! (with an internal atomic spin-guard for safety against accidental re-entrancy).

    use core::cell::UnsafeCell;
    use core::sync::atomic::{AtomicBool, Ordering};

    pub const MAX_NODES: usize = 2048;
    pub const MAX_EDGES: usize = 16_384;
    const BITSET_WORDS: usize = MAX_NODES / 64; // 32 words = 2048 bits
    const NONE_U16: u16 = u16::MAX;

    struct PersistentGraph {
        initialized: bool,
        head: [u16; MAX_NODES],
        high_prio: [u64; BITSET_WORDS],
        node_free_stack: [u16; MAX_NODES],
        node_free_top: u16,
        edge_to: [u16; MAX_EDGES],
        edge_next: [u16; MAX_EDGES],
        edge_refcnt: [u16; MAX_EDGES],
        edge_free_head: u16,
    }

    impl PersistentGraph {
        const fn new() -> Self {
            Self {
                initialized: false,
                head: [NONE_U16; MAX_NODES],
                high_prio: [0u64; BITSET_WORDS],
                node_free_stack: [0u16; MAX_NODES],
                node_free_top: 0,
                edge_to: [0u16; MAX_EDGES],
                edge_next: [NONE_U16; MAX_EDGES],
                edge_refcnt: [0u16; MAX_EDGES],
                edge_free_head: NONE_U16,
            }
        }

        fn ensure_init(&mut self) {
            if self.initialized {
                return;
            }
            for i in 0..MAX_NODES {
                self.head[i] = NONE_U16;
                self.node_free_stack[i] = (MAX_NODES - 1 - i) as u16;
            }
            self.node_free_top = MAX_NODES as u16;
            for e in 0..MAX_EDGES {
                self.edge_next[e] = if e + 1 < MAX_EDGES {
                    (e + 1) as u16
                } else {
                    NONE_U16
                };
                self.edge_refcnt[e] = 0;
            }
            self.edge_free_head = 0;
            self.initialized = true;
        }

        fn alloc_node(&mut self) -> i32 {
            self.ensure_init();
            if self.node_free_top == 0 {
                return -1;
            }
            self.node_free_top -= 1;
            let id = self.node_free_stack[self.node_free_top as usize];
            let u = id as usize;
            self.head[u] = NONE_U16;
            self.high_prio[u >> 6] &= !(1u64 << (u & 63));
            id as i32
        }

        fn set_high_prio(&mut self, node_id: u32, high: bool) {
            self.ensure_init();
            let u = node_id as usize;
            if u >= MAX_NODES {
                return;
            }
            let word = u >> 6;
            let bit = 1u64 << (u & 63);
            if high {
                self.high_prio[word] |= bit;
            } else {
                self.high_prio[word] &= !bit;
            }
        }

        fn clear_edges(&mut self, from: u32) {
            self.ensure_init();
            let u = from as usize;
            if u >= MAX_NODES {
                return;
            }
            let mut e = self.head[u];
            self.head[u] = NONE_U16;
            while e != NONE_U16 {
                let idx = e as usize;
                let nxt = self.edge_next[idx];
                self.edge_refcnt[idx] = 0;
                self.edge_next[idx] = self.edge_free_head;
                self.edge_free_head = e;
                e = nxt;
            }
        }

        fn free_node(&mut self, node_id: u32) {
            self.ensure_init();
            let u = node_id as usize;
            if u >= MAX_NODES {
                return;
            }
            self.clear_edges(node_id);
            if (self.node_free_top as usize) < MAX_NODES {
                self.node_free_stack[self.node_free_top as usize] = node_id as u16;
                self.node_free_top += 1;
            }
        }

        fn add_edge(&mut self, from: u32, to: u32) -> i32 {
            self.ensure_init();
            let u = from as usize;
            let v = to as usize;
            if u >= MAX_NODES || v >= MAX_NODES || u == v {
                return -1;
            }
            let v16 = v as u16;
            let mut e = self.head[u];
            while e != NONE_U16 {
                let idx = e as usize;
                if self.edge_to[idx] == v16 {
                    self.edge_refcnt[idx] = self.edge_refcnt[idx].saturating_add(1);
                    return 0;
                }
                e = self.edge_next[idx];
            }
            let slot = self.edge_free_head;
            if slot == NONE_U16 {
                return -2; // edge pool exhausted
            }
            let sidx = slot as usize;
            self.edge_free_head = self.edge_next[sidx];
            self.edge_to[sidx] = v16;
            self.edge_refcnt[sidx] = 1;
            self.edge_next[sidx] = self.head[u];
            self.head[u] = slot;
            0
        }

        fn remove_edge(&mut self, from: u32, to: u32) -> i32 {
            self.ensure_init();
            let u = from as usize;
            let v = to as usize;
            if u >= MAX_NODES || v >= MAX_NODES {
                return -1;
            }
            let v16 = v as u16;
            let mut prev = NONE_U16;
            let mut e = self.head[u];
            while e != NONE_U16 {
                let idx = e as usize;
                if self.edge_to[idx] == v16 {
                    if self.edge_refcnt[idx] > 1 {
                        self.edge_refcnt[idx] -= 1;
                        return 0;
                    }
                    let nxt = self.edge_next[idx];
                    if prev == NONE_U16 {
                        self.head[u] = nxt;
                    } else {
                        self.edge_next[prev as usize] = nxt;
                    }
                    self.edge_refcnt[idx] = 0;
                    self.edge_next[idx] = self.edge_free_head;
                    self.edge_free_head = e;
                    return 0;
                }
                prev = e;
                e = self.edge_next[idx];
            }
            -1
        }

        fn bfs_reachable(&mut self, roots: &[i32], out_nodes: &mut [i32]) -> i32 {
            self.ensure_init();
            let mut visited = [0u64; BITSET_WORDS];
            let mut queue = [0u16; MAX_NODES];
            let mut q_head: usize = 0;
            let mut q_tail: usize = 0;
            let mut out_count: usize = 0;

            for &r in roots {
                if r < 0 || (r as usize) >= MAX_NODES {
                    continue;
                }
                let u = r as usize;
                let word = u >> 6;
                let bit = 1u64 << (u & 63);
                if (visited[word] & bit) == 0 {
                    visited[word] |= bit;
                    queue[q_tail] = u as u16;
                    q_tail += 1;
                }
            }

            while q_head < q_tail {
                let u = queue[q_head] as usize;
                q_head += 1;
                let mut e = self.head[u];
                while e != NONE_U16 {
                    let idx = e as usize;
                    let v = self.edge_to[idx] as usize;
                    let word = v >> 6;
                    let bit = 1u64 << (v & 63);
                    if (self.high_prio[word] & bit) == 0 && (visited[word] & bit) == 0 {
                        visited[word] |= bit;
                        if q_tail < MAX_NODES {
                            queue[q_tail] = v as u16;
                            q_tail += 1;
                        }
                        if out_count < out_nodes.len() {
                            out_nodes[out_count] = v as i32;
                            out_count += 1;
                        }
                    }
                    e = self.edge_next[idx];
                }
            }
            out_count as i32
        }
    }

    struct GraphCell(UnsafeCell<PersistentGraph>);
    // SAFETY: Protected by `GRAPH_LOCK` atomic spinlock.
    unsafe impl Sync for GraphCell {}

    static GRAPH_LOCK: AtomicBool = AtomicBool::new(false);
    static GRAPH: GraphCell = GraphCell(UnsafeCell::new(PersistentGraph::new()));

    #[inline]
    fn with_graph<R>(f: impl FnOnce(&mut PersistentGraph) -> R) -> R {
        while GRAPH_LOCK
            .compare_exchange_weak(false, true, Ordering::Acquire, Ordering::Relaxed)
            .is_err()
        {
            core::hint::spin_loop();
        }
        // SAFETY: Exclusive access held via `GRAPH_LOCK`.
        let res = f(unsafe { &mut *GRAPH.0.get() });
        GRAPH_LOCK.store(false, Ordering::Release);
        res
    }

    pub fn graph_alloc_node() -> i32 {
        with_graph(|g| g.alloc_node())
    }

    pub fn graph_free_node(node_id: u32) {
        with_graph(|g| g.free_node(node_id))
    }

    pub fn graph_add_edge(from: u32, to: u32) -> i32 {
        with_graph(|g| g.add_edge(from, to))
    }

    pub fn graph_remove_edge(from: u32, to: u32) -> i32 {
        with_graph(|g| g.remove_edge(from, to))
    }

    pub fn graph_clear_edges(from: u32) {
        with_graph(|g| g.clear_edges(from))
    }

    pub fn graph_set_high_prio(node_id: u32, high: bool) {
        with_graph(|g| g.set_high_prio(node_id, high))
    }

    pub fn graph_bfs_reachable(roots: &[i32], out_nodes: &mut [i32]) -> i32 {
        with_graph(|g| g.bfs_reachable(roots, out_nodes))
    }
}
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
