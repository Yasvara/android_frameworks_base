// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

//! C ABI exports for `libyasvara_oom_adj`.

use core::mem::{align_of, size_of};
use core::slice;

use crate::arena::{
    bfs_reachable_csr, queue_bytes, queue_init, queue_offer, queue_poll, queue_reset,
    queue_unlink, YasvaraOomQueueConfig, STATUS_ERR_INVALID,
};
use crate::neon::{adj_to_slot, adj_to_slot_batch, bitset_or_neon};

/// # Safety
/// `out` must point to a writable array of at least 2 `usize` elements.
#[no_mangle]
pub unsafe extern "C" fn yasvara_oom_adj_abi_sizes(out: *mut usize) {
    if out.is_null() {
        return;
    }
    // SAFETY: Caller guarantees `out` has 2 writable `usize` slots.
    let s = unsafe { slice::from_raw_parts_mut(out, 2) };
    s[0] = size_of::<YasvaraOomQueueConfig>();
    s[1] = align_of::<YasvaraOomQueueConfig>();
}

#[no_mangle]
pub extern "C" fn yasvara_oom_adj_to_slot(adj: i32) -> i32 {
    adj_to_slot(adj)
}

/// # Safety
/// `adjs` and `out_slots` must be valid for `len` elements.
#[no_mangle]
pub unsafe extern "C" fn yasvara_oom_adj_to_slot_batch(
    adjs: *const i32,
    out_slots: *mut i32,
    len: usize,
) {
    if adjs.is_null() || out_slots.is_null() || len == 0 {
        return;
    }
    // SAFETY: Caller guarantees valid slices of length `len`.
    let (a, o) = unsafe {
        (
            slice::from_raw_parts(adjs, len),
            slice::from_raw_parts_mut(out_slots, len),
        )
    };
    adj_to_slot_batch(a, o);
}

/// # Safety
/// `cfg` must be a valid pointer to `YasvaraOomQueueConfig`.
#[no_mangle]
pub unsafe extern "C" fn yasvara_oom_adj_queue_bytes(cfg: *const YasvaraOomQueueConfig) -> usize {
    if cfg.is_null() {
        return 0;
    }
    // SAFETY: Non-null pointer validated above.
    queue_bytes(unsafe { &*cfg })
}

/// # Safety
/// `arena` must be valid for `arena_len` writable bytes; `cfg` must be non-null.
#[no_mangle]
pub unsafe extern "C" fn yasvara_oom_adj_queue_init(
    arena: *mut u8,
    arena_len: usize,
    cfg: *const YasvaraOomQueueConfig,
) -> i32 {
    if arena.is_null() || cfg.is_null() {
        return STATUS_ERR_INVALID;
    }
    // SAFETY: Caller guarantees `arena` spans `arena_len` bytes and `cfg` is valid.
    let (buf, cfg_ref) = unsafe { (slice::from_raw_parts_mut(arena, arena_len), &*cfg) };
    queue_init(buf, cfg_ref)
}

/// # Safety
/// `arena` must be valid for `arena_len` writable bytes.
#[no_mangle]
pub unsafe extern "C" fn yasvara_oom_adj_queue_reset(arena: *mut u8, arena_len: usize) -> i32 {
    if arena.is_null() {
        return STATUS_ERR_INVALID;
    }
    // SAFETY: Caller guarantees `arena` spans `arena_len` bytes.
    queue_reset(unsafe { slice::from_raw_parts_mut(arena, arena_len) })
}

/// # Safety
/// `arena` must be valid for `arena_len` writable bytes.
#[no_mangle]
pub unsafe extern "C" fn yasvara_oom_adj_queue_offer(
    arena: *mut u8,
    arena_len: usize,
    node_id: u32,
    slot: u32,
    value: i32,
) -> i32 {
    if arena.is_null() {
        return STATUS_ERR_INVALID;
    }
    // SAFETY: Caller guarantees `arena` spans `arena_len` bytes.
    queue_offer(unsafe { slice::from_raw_parts_mut(arena, arena_len) }, node_id, slot, value)
}

/// # Safety
/// `arena` must be valid for `arena_len` writable bytes.
#[no_mangle]
pub unsafe extern "C" fn yasvara_oom_adj_queue_unlink(
    arena: *mut u8,
    arena_len: usize,
    node_id: u32,
) -> i32 {
    if arena.is_null() {
        return STATUS_ERR_INVALID;
    }
    // SAFETY: Caller guarantees `arena` spans `arena_len` bytes.
    queue_unlink(unsafe { slice::from_raw_parts_mut(arena, arena_len) }, node_id)
}

/// # Safety
/// `arena` must be valid for `arena_len` writable bytes.
#[no_mangle]
pub unsafe extern "C" fn yasvara_oom_adj_queue_poll(arena: *mut u8, arena_len: usize) -> i32 {
    if arena.is_null() {
        return -1;
    }
    // SAFETY: Caller guarantees `arena` spans `arena_len` bytes.
    queue_poll(unsafe { slice::from_raw_parts_mut(arena, arena_len) })
}

/// # Safety
/// All non-null slices must have valid lengths matching `num_nodes`, `num_edges`, `roots_len`, `words`.
#[no_mangle]
pub unsafe extern "C" fn yasvara_oom_adj_bfs_reachability(
    num_nodes: u32,
    row_offsets: *const u32,
    col_indices: *const u32,
    num_edges: usize,
    roots: *const u32,
    roots_len: usize,
    scratch_queue: *mut u32,
    out_bits: *mut u64,
    words: usize,
) -> u32 {
    if num_nodes == 0
        || row_offsets.is_null()
        || roots.is_null()
        || scratch_queue.is_null()
        || out_bits.is_null()
        || (num_edges > 0 && col_indices.is_null())
    {
        return 0;
    }
    // SAFETY: Caller guarantees valid slice bounds.
    unsafe {
        let rows = slice::from_raw_parts(row_offsets, num_nodes as usize + 1);
        let cols = if num_edges == 0 {
            &[]
        } else {
            slice::from_raw_parts(col_indices, num_edges)
        };
        let rts = slice::from_raw_parts(roots, roots_len);
        let q = slice::from_raw_parts_mut(scratch_queue, num_nodes as usize);
        let bits = slice::from_raw_parts_mut(out_bits, words);
        bfs_reachable_csr(num_nodes, rows, cols, rts, q, bits)
    }
}

/// # Safety
/// `dst` and `src` must be valid for `words` `u64` elements.
#[no_mangle]
pub unsafe extern "C" fn yasvara_oom_adj_bitset_or(dst: *mut u64, src: *const u64, words: usize) {
    if dst.is_null() || src.is_null() || words == 0 {
        return;
    }
    // SAFETY: Caller guarantees valid slices of length `words`.
    unsafe {
        bitset_or_neon(slice::from_raw_parts_mut(dst, words), slice::from_raw_parts(src, words));
    }
}

#[no_mangle]
pub extern "C" fn yasvara_oom_graph_alloc_node() -> i32 {
    crate::graph::graph_alloc_node()
}

#[no_mangle]
pub extern "C" fn yasvara_oom_graph_free_node(node_id: u32) {
    crate::graph::graph_free_node(node_id);
}

#[no_mangle]
pub extern "C" fn yasvara_oom_graph_add_edge(from: u32, to: u32) -> i32 {
    crate::graph::graph_add_edge(from, to)
}

#[no_mangle]
pub extern "C" fn yasvara_oom_graph_remove_edge(from: u32, to: u32) -> i32 {
    crate::graph::graph_remove_edge(from, to)
}

#[no_mangle]
pub extern "C" fn yasvara_oom_graph_clear_edges(from: u32) {
    crate::graph::graph_clear_edges(from);
}

#[no_mangle]
pub extern "C" fn yasvara_oom_graph_set_high_prio(node_id: u32, is_high_prio: u32) {
    crate::graph::graph_set_high_prio(node_id, is_high_prio != 0);
}

/// # Safety
/// `roots` must be valid for `roots_len` elements; `out_nodes` for `max_out` elements.
#[no_mangle]
pub unsafe extern "C" fn yasvara_oom_graph_bfs_reachable(
    roots: *const i32,
    roots_len: usize,
    out_nodes: *mut i32,
    max_out: usize,
) -> i32 {
    if roots.is_null() || roots_len == 0 || out_nodes.is_null() || max_out == 0 {
        return 0;
    }
    // SAFETY: Caller guarantees valid slice bounds.
    let (r, o) = unsafe {
        (
            slice::from_raw_parts(roots, roots_len),
            slice::from_raw_parts_mut(out_nodes, max_out),
        )
    };
    crate::graph::graph_bfs_reachable(r, o)
}
