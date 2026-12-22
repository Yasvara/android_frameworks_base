// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

//! Zero-GC 64-byte-aligned SoA bitmask bucketed priority queue & flat CSR BFS reachability.

use core::mem::size_of;

pub const STATUS_OK: i32 = 0;
pub const STATUS_ERR_INVALID: i32 = -1;
pub const STATUS_ERR_BOUNDS: i32 = -2;

const MAGIC: u32 = 0x594F_4F4D; // "YOOM"
const MAX_SLOTS: usize = 32;
const NONE_IDX: u32 = u32::MAX;
const UNLINKED_SLOT: u8 = u8::MAX;

#[repr(C)]
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct YasvaraOomQueueConfig {
    pub max_nodes: u32,
    pub num_slots: u32,
}

#[repr(C, align(64))]
struct ArenaHeader {
    magic: u32,
    max_nodes: u32,
    num_slots: u32,
    occupied_mask: u32,
    off_prev: u32,
    off_next: u32,
    off_val: u32,
    off_slot: u32,
    total_bytes: u32,
    _pad: [u32; 7],
    heads: [u32; MAX_SLOTS],
    tails: [u32; MAX_SLOTS],
}

#[inline]
const fn align64(x: usize) -> usize {
    (x + 63) & !63
}

#[inline]
fn validate_cfg(cfg: &YasvaraOomQueueConfig) -> bool {
    cfg.max_nodes > 0
        && cfg.max_nodes <= 16_384
        && cfg.num_slots > 0
        && (cfg.num_slots as usize) <= MAX_SLOTS
}

#[derive(Clone, Copy)]
struct Layout {
    off_prev: usize,
    off_next: usize,
    off_val: usize,
    off_slot: usize,
    total_bytes: usize,
}

fn compute_layout(cfg: &YasvaraOomQueueConfig) -> Option<Layout> {
    if !validate_cfg(cfg) {
        return None;
    }
    let n = cfg.max_nodes as usize;
    let off_prev = align64(size_of::<ArenaHeader>());
    let off_next = align64(off_prev.checked_add(n.checked_mul(size_of::<u32>())?)?);
    let off_val = align64(off_next.checked_add(n.checked_mul(size_of::<u32>())?)?);
    let off_slot = align64(off_val.checked_add(n.checked_mul(size_of::<i32>())?)?);
    let total_bytes = align64(off_slot.checked_add(n)?);
    if total_bytes > u32::MAX as usize {
        return None;
    }
    Some(Layout {
        off_prev,
        off_next,
        off_val,
        off_slot,
        total_bytes,
    })
}

pub fn queue_bytes(cfg: &YasvaraOomQueueConfig) -> usize {
    compute_layout(cfg).map_or(0, |l| l.total_bytes)
}

#[inline]
fn check_arena(arena: &[u8]) -> Option<&ArenaHeader> {
    if arena.len() < size_of::<ArenaHeader>() || !(arena.as_ptr() as usize).is_multiple_of(64) {
        return None;
    }
    // SAFETY: 64B-aligned and >= size_of::<ArenaHeader>().
    let hdr = unsafe { &*(arena.as_ptr() as *const ArenaHeader) };
    if hdr.magic != MAGIC || (hdr.total_bytes as usize) > arena.len() {
        return None;
    }
    Some(hdr)
}

pub fn queue_init(arena: &mut [u8], cfg: &YasvaraOomQueueConfig) -> i32 {
    let Some(l) = compute_layout(cfg) else {
        return STATUS_ERR_INVALID;
    };
    if arena.len() < l.total_bytes || !(arena.as_ptr() as usize).is_multiple_of(64) {
        return STATUS_ERR_INVALID;
    }
    arena[..l.total_bytes].fill(0);
    // SAFETY: 64B-aligned and zeroed; writing POD ArenaHeader.
    unsafe {
        let hdr = &mut *(arena.as_mut_ptr() as *mut ArenaHeader);
        hdr.magic = MAGIC;
        hdr.max_nodes = cfg.max_nodes;
        hdr.num_slots = cfg.num_slots;
        hdr.occupied_mask = 0;
        hdr.off_prev = l.off_prev as u32;
        hdr.off_next = l.off_next as u32;
        hdr.off_val = l.off_val as u32;
        hdr.off_slot = l.off_slot as u32;
        hdr.total_bytes = l.total_bytes as u32;
        hdr.heads = [NONE_IDX; MAX_SLOTS];
        hdr.tails = [NONE_IDX; MAX_SLOTS];

        let n = cfg.max_nodes as usize;
        let prev = core::slice::from_raw_parts_mut(arena.as_mut_ptr().add(l.off_prev) as *mut u32, n);
        let next = core::slice::from_raw_parts_mut(arena.as_mut_ptr().add(l.off_next) as *mut u32, n);
        let slot = core::slice::from_raw_parts_mut(arena.as_mut_ptr().add(l.off_slot), n);
        prev.fill(NONE_IDX);
        next.fill(NONE_IDX);
        slot.fill(UNLINKED_SLOT);
    }
    STATUS_OK
}

pub fn queue_reset(arena: &mut [u8]) -> i32 {
    if check_arena(arena).is_none() {
        return STATUS_ERR_INVALID;
    }
    // SAFETY: Validated ArenaHeader and disjoint slices within `arena`.
    unsafe {
        let base = arena.as_mut_ptr();
        let hdr = &mut *(base as *mut ArenaHeader);
        let n = hdr.max_nodes as usize;
        let off_prev = hdr.off_prev as usize;
        let off_next = hdr.off_next as usize;
        let off_slot = hdr.off_slot as usize;

        let mut mask = hdr.occupied_mask;
        let prev = core::slice::from_raw_parts_mut(base.add(off_prev) as *mut u32, n);
        let next = core::slice::from_raw_parts_mut(base.add(off_next) as *mut u32, n);
        let slot = core::slice::from_raw_parts_mut(base.add(off_slot), n);

        while mask != 0 {
            let s = mask.trailing_zeros() as usize;
            mask &= mask - 1;
            let mut cur = hdr.heads[s];
            while cur != NONE_IDX {
                let ci = cur as usize;
                let nx = next[ci];
                prev[ci] = NONE_IDX;
                next[ci] = NONE_IDX;
                slot[ci] = UNLINKED_SLOT;
                cur = nx;
            }
            hdr.heads[s] = NONE_IDX;
            hdr.tails[s] = NONE_IDX;
        }
        hdr.occupied_mask = 0;
    }
    STATUS_OK
}

#[inline]
unsafe fn unlink_unchecked(
    hdr: &mut ArenaHeader,
    prev: &mut [u32],
    next: &mut [u32],
    slot_arr: &mut [u8],
    node_id: usize,
) {
    let cur_slot = slot_arr[node_id];
    if cur_slot == UNLINKED_SLOT {
        return;
    }
    let s = cur_slot as usize;
    let p = prev[node_id];
    let nx = next[node_id];
    if p != NONE_IDX {
        next[p as usize] = nx;
    } else {
        hdr.heads[s] = nx;
    }
    if nx != NONE_IDX {
        prev[nx as usize] = p;
    } else {
        hdr.tails[s] = p;
    }
    if hdr.heads[s] == NONE_IDX {
        hdr.occupied_mask &= !(1u32 << s);
    }
    prev[node_id] = NONE_IDX;
    next[node_id] = NONE_IDX;
    slot_arr[node_id] = UNLINKED_SLOT;
}

pub fn queue_unlink(arena: &mut [u8], node_id: u32) -> i32 {
    let Some(hdr_ro) = check_arena(arena) else {
        return STATUS_ERR_INVALID;
    };
    if node_id >= hdr_ro.max_nodes {
        return STATUS_ERR_BOUNDS;
    }
    // SAFETY: Validated ArenaHeader and node_id < max_nodes.
    unsafe {
        let base = arena.as_mut_ptr();
        let hdr = &mut *(base as *mut ArenaHeader);
        let n = hdr.max_nodes as usize;
        let prev = core::slice::from_raw_parts_mut(base.add(hdr.off_prev as usize) as *mut u32, n);
        let next = core::slice::from_raw_parts_mut(base.add(hdr.off_next as usize) as *mut u32, n);
        let slot_arr = core::slice::from_raw_parts_mut(base.add(hdr.off_slot as usize), n);
        unlink_unchecked(hdr, prev, next, slot_arr, node_id as usize);
    }
    STATUS_OK
}

pub fn queue_offer(arena: &mut [u8], node_id: u32, slot: u32, value: i32) -> i32 {
    let Some(hdr_ro) = check_arena(arena) else {
        return STATUS_ERR_INVALID;
    };
    if node_id >= hdr_ro.max_nodes || slot >= hdr_ro.num_slots {
        return STATUS_ERR_BOUNDS;
    }
    // SAFETY: Validated ArenaHeader, node_id < max_nodes, slot < num_slots.
    unsafe {
        let base = arena.as_mut_ptr();
        let hdr = &mut *(base as *mut ArenaHeader);
        let n = hdr.max_nodes as usize;
        let prev = core::slice::from_raw_parts_mut(base.add(hdr.off_prev as usize) as *mut u32, n);
        let next = core::slice::from_raw_parts_mut(base.add(hdr.off_next as usize) as *mut u32, n);
        let val = core::slice::from_raw_parts_mut(base.add(hdr.off_val as usize) as *mut i32, n);
        let slot_arr = core::slice::from_raw_parts_mut(base.add(hdr.off_slot as usize), n);

        let ni = node_id as usize;
        unlink_unchecked(hdr, prev, next, slot_arr, ni);

        val[ni] = value;
        slot_arr[ni] = slot as u8;
        let s = slot as usize;

        // Walk backward from tail to preserve FIFO order for equal values (matching LinkedProcessRecordList).
        let mut cur = hdr.tails[s];
        while cur != NONE_IDX && val[cur as usize] > value {
            cur = prev[cur as usize];
        }
        if cur == NONE_IDX {
            // Insert at head.
            let old_head = hdr.heads[s];
            prev[ni] = NONE_IDX;
            next[ni] = old_head;
            if old_head != NONE_IDX {
                prev[old_head as usize] = node_id;
            } else {
                hdr.tails[s] = node_id;
            }
            hdr.heads[s] = node_id;
        } else {
            // Insert after `cur`.
            let after = next[cur as usize];
            prev[ni] = cur;
            next[ni] = after;
            next[cur as usize] = node_id;
            if after != NONE_IDX {
                prev[after as usize] = node_id;
            } else {
                hdr.tails[s] = node_id;
            }
        }
        hdr.occupied_mask |= 1u32 << s;
    }
    STATUS_OK
}

pub fn queue_poll(arena: &mut [u8]) -> i32 {
    if check_arena(arena).is_none() {
        return -1;
    }
    // SAFETY: Validated ArenaHeader.
    unsafe {
        let base = arena.as_mut_ptr();
        let hdr = &mut *(base as *mut ArenaHeader);
        if hdr.occupied_mask == 0 {
            return -1;
        }
        let s = hdr.occupied_mask.trailing_zeros() as usize;
        let head = hdr.heads[s];
        if head == NONE_IDX {
            hdr.occupied_mask &= !(1u32 << s);
            return -1;
        }
        let n = hdr.max_nodes as usize;
        let prev = core::slice::from_raw_parts_mut(base.add(hdr.off_prev as usize) as *mut u32, n);
        let next = core::slice::from_raw_parts_mut(base.add(hdr.off_next as usize) as *mut u32, n);
        let slot_arr = core::slice::from_raw_parts_mut(base.add(hdr.off_slot as usize), n);
        unlink_unchecked(hdr, prev, next, slot_arr, head as usize);
        head as i32
    }
}

/// Zero-GC flat CSR BFS reachability.
pub fn bfs_reachable_csr(
    num_nodes: u32,
    row_offsets: &[u32],
    col_indices: &[u32],
    roots: &[u32],
    scratch_queue: &mut [u32],
    out_bits: &mut [u64],
) -> u32 {
    let n = num_nodes as usize;
    if n == 0 || row_offsets.len() <= n || scratch_queue.len() < n {
        return 0;
    }
    let need_words = n.div_ceil(64);
    if out_bits.len() < need_words {
        return 0;
    }
    out_bits[..need_words].fill(0);

    let mut q_head = 0usize;
    let mut q_tail = 0usize;
    for &r in roots {
        let ri = r as usize;
        if ri < n {
            let w = ri >> 6;
            let bit = 1u64 << (ri & 63);
            if (out_bits[w] & bit) == 0 {
                out_bits[w] |= bit;
                scratch_queue[q_tail] = r;
                q_tail += 1;
            }
        }
    }

    while q_head < q_tail {
        let u = scratch_queue[q_head] as usize;
        q_head += 1;
        let start = row_offsets[u] as usize;
        let end = (row_offsets[u + 1] as usize).min(col_indices.len());
        let mut e = start;
        while e < end {
            let v = col_indices[e] as usize;
            if v < n {
                let w = v >> 6;
                let bit = 1u64 << (v & 63);
                if (out_bits[w] & bit) == 0 {
                    out_bits[w] |= bit;
                    if q_tail < n {
                        scratch_queue[q_tail] = v as u32;
                        q_tail += 1;
                    }
                }
            }
            e += 1;
        }
    }

    q_tail as u32
}
