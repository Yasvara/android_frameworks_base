// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

//! Zero-GC 64B-aligned indexed binary min-heap + ARMv8 CRC32C `timer_id -> heap_pos`
//! map + AArch64 NEON `vceqq_u64` service purge + fast `/proc/<pid>/schedstat` parser.

use core::mem::size_of;

pub const STATUS_OK: i32 = 0;
pub const STATUS_ERR_INVALID: i32 = -1;
pub const STATUS_ERR_FULL: i32 = -2;

const MAGIC: u32 = 0x5941_4E52; // "YANR"
const EMPTY_ID: u32 = 0;
const TOMB_ID: u32 = u32::MAX;

#[repr(C)]
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct YasvaraAnrHeapConfig {
    pub max_timers: u32,
    pub table_cap: u32,
}

#[repr(C)]
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct YasvaraAnrEntry {
    pub scheduled_ns: i64,
    pub service_ptr: u64,
    pub timer_id: u32,
    pub _pad: u32,
}

#[repr(C, align(64))]
struct ArenaHeader {
    magic: u32,
    max_timers: u32,
    table_cap: u32,
    heap_len: u32,
    tombstones: u32,
    off_sched: u32,
    off_svc: u32,
    off_ids: u32,
    off_tbl_id: u32,
    off_tbl_pos: u32,
    total_bytes: u32,
    _pad: [u32; 5],
}

#[inline]
const fn align64(x: usize) -> usize {
    (x + 63) & !63
}

#[inline]
fn validate_cfg(cfg: &YasvaraAnrHeapConfig) -> bool {
    cfg.max_timers > 0
        && cfg.max_timers <= 32_768
        && cfg.table_cap.is_power_of_two()
        && cfg.table_cap >= cfg.max_timers.saturating_mul(2)
        && cfg.table_cap <= 131_072
}

#[derive(Clone, Copy)]
struct Layout {
    off_sched: usize,
    off_svc: usize,
    off_ids: usize,
    off_tbl_id: usize,
    off_tbl_pos: usize,
    total_bytes: usize,
}

fn compute_layout(cfg: &YasvaraAnrHeapConfig) -> Option<Layout> {
    if !validate_cfg(cfg) {
        return None;
    }
    let n = cfg.max_timers as usize;
    let t = cfg.table_cap as usize;
    let off_sched = align64(size_of::<ArenaHeader>());
    let off_svc = align64(off_sched.checked_add(n.checked_mul(size_of::<i64>())?)?);
    let off_ids = align64(off_svc.checked_add(n.checked_mul(size_of::<u64>())?)?);
    let off_tbl_id = align64(off_ids.checked_add(n.checked_mul(size_of::<u32>())?)?);
    let off_tbl_pos = align64(off_tbl_id.checked_add(t.checked_mul(size_of::<u32>())?)?);
    let total_bytes = align64(off_tbl_pos.checked_add(t.checked_mul(size_of::<u32>())?)?);
    if total_bytes > u32::MAX as usize {
        return None;
    }
    Some(Layout {
        off_sched,
        off_svc,
        off_ids,
        off_tbl_id,
        off_tbl_pos,
        total_bytes,
    })
}

pub fn heap_bytes(cfg: &YasvaraAnrHeapConfig) -> usize {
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

pub fn heap_init(arena: &mut [u8], cfg: &YasvaraAnrHeapConfig) -> i32 {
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
        hdr.max_timers = cfg.max_timers;
        hdr.table_cap = cfg.table_cap;
        hdr.heap_len = 0;
        hdr.tombstones = 0;
        hdr.off_sched = l.off_sched as u32;
        hdr.off_svc = l.off_svc as u32;
        hdr.off_ids = l.off_ids as u32;
        hdr.off_tbl_id = l.off_tbl_id as u32;
        hdr.off_tbl_pos = l.off_tbl_pos as u32;
        hdr.total_bytes = l.total_bytes as u32;
    }
    STATUS_OK
}

#[inline]
fn hash_id(id: u32) -> u32 {
    #[cfg(target_arch = "aarch64")]
    {
        // SAFETY: ARMv8.0+ CRC32C is mandatory on SM8735 (ARMv9.2).
        unsafe { core::arch::aarch64::__crc32cw(0x9E37_79B9, id) }
    }
    #[cfg(not(target_arch = "aarch64"))]
    {
        let mut h = id.wrapping_mul(0x9E37_79B1);
        h ^= h >> 16;
        h = h.wrapping_mul(0x85EB_CA6B);
        h ^ (h >> 13)
    }
}

#[inline]
fn tbl_find(tbl_id: &[u32], id: u32) -> Option<usize> {
    let cap = tbl_id.len();
    let mask = cap - 1;
    let mut idx = (hash_id(id) as usize) & mask;
    for _ in 0..cap {
        let cur = tbl_id[idx];
        if cur == id {
            return Some(idx);
        }
        if cur == EMPTY_ID {
            return None;
        }
        idx = (idx + 1) & mask;
    }
    None
}

#[inline]
fn tbl_set(tbl_id: &mut [u32], tbl_pos: &mut [u32], id: u32, pos: u32) -> bool {
    let cap = tbl_id.len();
    let mask = cap - 1;
    let mut idx = (hash_id(id) as usize) & mask;
    let mut first_tomb: Option<usize> = None;
    for _ in 0..cap {
        let cur = tbl_id[idx];
        if cur == id {
            tbl_pos[idx] = pos;
            return true;
        }
        if cur == EMPTY_ID {
            let dst = first_tomb.unwrap_or(idx);
            tbl_id[dst] = id;
            tbl_pos[dst] = pos;
            return true;
        }
        if cur == TOMB_ID && first_tomb.is_none() {
            first_tomb = Some(idx);
        }
        idx = (idx + 1) & mask;
    }
    if let Some(dst) = first_tomb {
        tbl_id[dst] = id;
        tbl_pos[dst] = pos;
        return true;
    }
    false
}

#[inline]
fn tbl_update_pos(tbl_id: &[u32], tbl_pos: &mut [u32], id: u32, new_pos: u32) {
    if let Some(slot) = tbl_find(tbl_id, id) {
        tbl_pos[slot] = new_pos;
    }
}

fn tbl_rebuild(ids: &[u32], len: usize, tbl_id: &mut [u32], tbl_pos: &mut [u32]) {
    tbl_id.fill(EMPTY_ID);
    let mut i = 0usize;
    while i < len {
        let _ = tbl_set(tbl_id, tbl_pos, ids[i], i as u32);
        i += 1;
    }
}

#[inline]
fn less_at(sched: &[i64], ids: &[u32], a: usize, b: usize) -> bool {
    let sa = sched[a];
    let sb = sched[b];
    sa < sb || (sa == sb && ids[a] < ids[b])
}

#[inline]
fn swap_heap(
    sched: &mut [i64],
    svc: &mut [u64],
    ids: &mut [u32],
    tbl_id: &[u32],
    tbl_pos: &mut [u32],
    a: usize,
    b: usize,
) {
    let id_a = ids[a];
    let id_b = ids[b];
    sched.swap(a, b);
    svc.swap(a, b);
    ids.swap(a, b);
    tbl_update_pos(tbl_id, tbl_pos, id_a, b as u32);
    tbl_update_pos(tbl_id, tbl_pos, id_b, a as u32);
}

#[inline]
fn sift_up(
    sched: &mut [i64],
    svc: &mut [u64],
    ids: &mut [u32],
    tbl_id: &[u32],
    tbl_pos: &mut [u32],
    mut idx: usize,
) {
    while idx > 0 {
        let p = (idx - 1) >> 1;
        if less_at(sched, ids, idx, p) {
            swap_heap(sched, svc, ids, tbl_id, tbl_pos, idx, p);
            idx = p;
        } else {
            break;
        }
    }
}

#[inline]
fn sift_down(
    sched: &mut [i64],
    svc: &mut [u64],
    ids: &mut [u32],
    tbl_id: &[u32],
    tbl_pos: &mut [u32],
    len: usize,
    mut idx: usize,
) {
    loop {
        let left = (idx << 1) + 1;
        if left >= len {
            break;
        }
        let right = left + 1;
        let mut smallest = idx;
        if less_at(sched, ids, left, smallest) {
            smallest = left;
        }
        if right < len && less_at(sched, ids, right, smallest) {
            smallest = right;
        }
        if smallest != idx {
            swap_heap(sched, svc, ids, tbl_id, tbl_pos, idx, smallest);
            idx = smallest;
        } else {
            break;
        }
    }
}

pub fn heap_insert(arena: &mut [u8], scheduled_ns: i64, timer_id: u32, service_ptr: u64) -> i32 {
    if timer_id == EMPTY_ID || timer_id == TOMB_ID {
        return STATUS_ERR_INVALID;
    }
    if check_arena(arena).is_none() {
        return STATUS_ERR_INVALID;
    }
    // SAFETY: Validated ArenaHeader and disjoint slices within `arena`.
    unsafe {
        let base = arena.as_mut_ptr();
        let hdr = &mut *(base as *mut ArenaHeader);
        let n = hdr.max_timers as usize;
        let cap = hdr.table_cap as usize;
        let sched = core::slice::from_raw_parts_mut(base.add(hdr.off_sched as usize) as *mut i64, n);
        let svc = core::slice::from_raw_parts_mut(base.add(hdr.off_svc as usize) as *mut u64, n);
        let ids = core::slice::from_raw_parts_mut(base.add(hdr.off_ids as usize) as *mut u32, n);
        let tbl_id =
            core::slice::from_raw_parts_mut(base.add(hdr.off_tbl_id as usize) as *mut u32, cap);
        let tbl_pos =
            core::slice::from_raw_parts_mut(base.add(hdr.off_tbl_pos as usize) as *mut u32, cap);

        if (hdr.tombstones as usize) * 4 >= cap {
            tbl_rebuild(ids, hdr.heap_len as usize, tbl_id, tbl_pos);
            hdr.tombstones = 0;
        }

        if let Some(slot) = tbl_find(tbl_id, timer_id) {
            let idx = tbl_pos[slot] as usize;
            let old = sched[idx];
            sched[idx] = scheduled_ns;
            svc[idx] = service_ptr;
            if scheduled_ns < old {
                sift_up(sched, svc, ids, tbl_id, tbl_pos, idx);
            } else if scheduled_ns > old {
                sift_down(sched, svc, ids, tbl_id, tbl_pos, hdr.heap_len as usize, idx);
            }
            return STATUS_OK;
        }

        let idx = hdr.heap_len as usize;
        if idx >= n {
            return STATUS_ERR_FULL;
        }
        hdr.heap_len += 1;
        sched[idx] = scheduled_ns;
        svc[idx] = service_ptr;
        ids[idx] = timer_id;
        if !tbl_set(tbl_id, tbl_pos, timer_id, idx as u32) {
            tbl_rebuild(ids, hdr.heap_len as usize, tbl_id, tbl_pos);
            hdr.tombstones = 0;
        }
        sift_up(sched, svc, ids, tbl_id, tbl_pos, idx);
    }
    STATUS_OK
}

#[inline]
unsafe fn remove_at_index(
    hdr: &mut ArenaHeader,
    sched: &mut [i64],
    svc: &mut [u64],
    ids: &mut [u32],
    tbl_id: &mut [u32],
    tbl_pos: &mut [u32],
    idx: usize,
) {
    let rem_id = ids[idx];
    if let Some(slot) = tbl_find(tbl_id, rem_id) {
        tbl_id[slot] = TOMB_ID;
        hdr.tombstones += 1;
    }
    let last = (hdr.heap_len as usize) - 1;
    hdr.heap_len = last as u32;
    if idx < last {
        let moved_id = ids[last];
        let old_sched = sched[idx];
        let moved_sched = sched[last];
        sched[idx] = moved_sched;
        svc[idx] = svc[last];
        ids[idx] = moved_id;
        tbl_update_pos(tbl_id, tbl_pos, moved_id, idx as u32);
        if moved_sched < old_sched || (moved_sched == old_sched && moved_id < rem_id) {
            sift_up(sched, svc, ids, tbl_id, tbl_pos, idx);
        } else {
            sift_down(sched, svc, ids, tbl_id, tbl_pos, last, idx);
        }
    }
}

pub fn heap_remove(arena: &mut [u8], timer_id: u32) -> bool {
    if timer_id == EMPTY_ID || timer_id == TOMB_ID || check_arena(arena).is_none() {
        return false;
    }
    // SAFETY: Validated ArenaHeader.
    unsafe {
        let base = arena.as_mut_ptr();
        let hdr = &mut *(base as *mut ArenaHeader);
        let n = hdr.max_timers as usize;
        let cap = hdr.table_cap as usize;
        let sched = core::slice::from_raw_parts_mut(base.add(hdr.off_sched as usize) as *mut i64, n);
        let svc = core::slice::from_raw_parts_mut(base.add(hdr.off_svc as usize) as *mut u64, n);
        let ids = core::slice::from_raw_parts_mut(base.add(hdr.off_ids as usize) as *mut u32, n);
        let tbl_id =
            core::slice::from_raw_parts_mut(base.add(hdr.off_tbl_id as usize) as *mut u32, cap);
        let tbl_pos =
            core::slice::from_raw_parts_mut(base.add(hdr.off_tbl_pos as usize) as *mut u32, cap);

        let Some(slot) = tbl_find(tbl_id, timer_id) else {
            return false;
        };
        let idx = tbl_pos[slot] as usize;
        if idx >= hdr.heap_len as usize {
            return false;
        }
        remove_at_index(hdr, sched, svc, ids, tbl_id, tbl_pos, idx);
    }
    true
}

/// Removes all timers belonging to `service_ptr` using AArch64 NEON `vceqq_u64` scan + O(N) Floyd heapify.
pub fn heap_remove_by_service(arena: &mut [u8], service_ptr: u64) -> u32 {
    if check_arena(arena).is_none() {
        return 0;
    }
    // SAFETY: Validated ArenaHeader.
    unsafe {
        let base = arena.as_mut_ptr();
        let hdr = &mut *(base as *mut ArenaHeader);
        let len = hdr.heap_len as usize;
        if len == 0 {
            return 0;
        }
        let n = hdr.max_timers as usize;
        let cap = hdr.table_cap as usize;
        let sched = core::slice::from_raw_parts_mut(base.add(hdr.off_sched as usize) as *mut i64, n);
        let svc = core::slice::from_raw_parts_mut(base.add(hdr.off_svc as usize) as *mut u64, n);
        let ids = core::slice::from_raw_parts_mut(base.add(hdr.off_ids as usize) as *mut u32, n);
        let tbl_id =
            core::slice::from_raw_parts_mut(base.add(hdr.off_tbl_id as usize) as *mut u32, cap);
        let tbl_pos =
            core::slice::from_raw_parts_mut(base.add(hdr.off_tbl_pos as usize) as *mut u32, cap);

        // Fast NEON check if any entry matches `service_ptr` before mutating.
        let mut any_match = false;
        let mut i = 0usize;
        #[cfg(target_arch = "aarch64")]
        {
            use core::arch::aarch64::*;
            let v_target = vdupq_n_u64(service_ptr);
            let s_ptr = svc.as_ptr();
            while i + 2 <= len {
                let v = vld1q_u64(s_ptr.add(i));
                let eq = vceqq_u64(v, v_target);
                if (vgetq_lane_u64(eq, 0) | vgetq_lane_u64(eq, 1)) != 0 {
                    any_match = true;
                    break;
                }
                i += 2;
            }
        }
        while !any_match && i < len {
            if svc[i] == service_ptr {
                any_match = true;
                break;
            }
            i += 1;
        }
        if !any_match {
            return 0;
        }

        // Compact remaining elements in place and re-heapify in O(N).
        let mut dst = 0usize;
        let mut removed = 0u32;
        for src in 0..len {
            if svc[src] == service_ptr {
                removed += 1;
            } else {
                if dst != src {
                    sched[dst] = sched[src];
                    svc[dst] = svc[src];
                    ids[dst] = ids[src];
                }
                dst += 1;
            }
        }
        hdr.heap_len = dst as u32;
        tbl_rebuild(ids, dst, tbl_id, tbl_pos);
        hdr.tombstones = 0;

        if dst > 1 {
            let mut k = dst / 2;
            while k > 0 {
                k -= 1;
                sift_down(sched, svc, ids, tbl_id, tbl_pos, dst, k);
            }
        }
        removed
    }
}

pub fn heap_len(arena: &[u8]) -> u32 {
    check_arena(arena).map_or(0, |h| h.heap_len)
}

pub fn heap_peek_min(arena: &[u8]) -> Option<YasvaraAnrEntry> {
    let hdr = check_arena(arena)?;
    if hdr.heap_len == 0 {
        return None;
    }
    // SAFETY: Validated ArenaHeader and heap_len > 0.
    unsafe {
        let base = arena.as_ptr();
        Some(YasvaraAnrEntry {
            scheduled_ns: *(base.add(hdr.off_sched as usize) as *const i64),
            service_ptr: *(base.add(hdr.off_svc as usize) as *const u64),
            timer_id: *(base.add(hdr.off_ids as usize) as *const u32),
            _pad: 0,
        })
    }
}

pub fn heap_pop_expired(arena: &mut [u8], now_ns: i64, out: &mut [YasvaraAnrEntry]) -> u32 {
    if check_arena(arena).is_none() || out.is_empty() {
        return 0;
    }
    let mut popped = 0usize;
    // SAFETY: Validated ArenaHeader.
    unsafe {
        let base = arena.as_mut_ptr();
        let hdr = &mut *(base as *mut ArenaHeader);
        let n = hdr.max_timers as usize;
        let cap = hdr.table_cap as usize;
        let sched = core::slice::from_raw_parts_mut(base.add(hdr.off_sched as usize) as *mut i64, n);
        let svc = core::slice::from_raw_parts_mut(base.add(hdr.off_svc as usize) as *mut u64, n);
        let ids = core::slice::from_raw_parts_mut(base.add(hdr.off_ids as usize) as *mut u32, n);
        let tbl_id =
            core::slice::from_raw_parts_mut(base.add(hdr.off_tbl_id as usize) as *mut u32, cap);
        let tbl_pos =
            core::slice::from_raw_parts_mut(base.add(hdr.off_tbl_pos as usize) as *mut u32, cap);

        while hdr.heap_len > 0 && popped < out.len() && sched[0] <= now_ns {
            out[popped] = YasvaraAnrEntry {
                scheduled_ns: sched[0],
                service_ptr: svc[0],
                timer_id: ids[0],
                _pad: 0,
            };
            popped += 1;
            remove_at_index(hdr, sched, svc, ids, tbl_id, tbl_pos, 0);
        }
    }
    popped as u32
}

/// Zero-alloc single-pass parser for `/proc/<pid>/schedstat` (`<cpu_time_ns> <cpu_delay_ns> ...`).
pub fn parse_schedstat_pair(buf: &[u8]) -> Option<(i64, i64)> {
    let mut i = 0usize;
    let n = buf.len();
    while i < n && buf[i].is_ascii_whitespace() {
        i += 1;
    }
    let start1 = i;
    let mut v1 = 0u64;
    while i < n && buf[i].is_ascii_digit() {
        v1 = v1.saturating_mul(10).saturating_add((buf[i] - b'0') as u64);
        i += 1;
    }
    if i == start1 {
        return None;
    }
    while i < n && buf[i].is_ascii_whitespace() {
        i += 1;
    }
    let start2 = i;
    let mut v2 = 0u64;
    while i < n && buf[i].is_ascii_digit() {
        v2 = v2.saturating_mul(10).saturating_add((buf[i] - b'0') as u64);
        i += 1;
    }
    if i == start2 {
        return None;
    }
    Some((v1.min(i64::MAX as u64) as i64, v2.min(i64::MAX as u64) as i64))
}
