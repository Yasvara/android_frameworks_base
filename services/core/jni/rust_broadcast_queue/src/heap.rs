// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

//! Zero-GC 64-byte-aligned indexed binary min-heap, AArch64 NEON 16-wide urgent-flag
//! scanner, and ARMv8 CRC32C `(uid, name_hash) -> queue_id` lookup table.

use core::mem::size_of;

pub const FLAG_URGENT: u8 = 0x01;
pub const FLAG_WARM: u8 = 0x02;

pub const STATUS_OK: i32 = 0;
pub const STATUS_ERR_INVALID: i32 = -1;
pub const STATUS_ERR_BOUNDS: i32 = -2;
pub const STATUS_ERR_FULL: i32 = -3;

const MAGIC: u32 = 0x5942_5148; // "YBQH"
const ABSENT_POS: u32 = u32::MAX;
const EMPTY_KEY: u64 = u64::MAX;
const TOMB_KEY: u64 = u64::MAX - 1;

#[repr(C)]
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct YasvaraBroadcastHeapConfig {
    pub max_queues: u32,
    pub table_cap: u32,
}

#[repr(C, align(64))]
struct ArenaHeader {
    magic: u32,
    max_queues: u32,
    table_cap: u32,
    heap_len: u32,
    table_count: u32,
    off_heap_ids: u32,
    off_heap_keys: u32,
    off_heap_flags: u32,
    off_pos_by_id: u32,
    off_tbl_keys: u32,
    off_tbl_vals: u32,
    total_bytes: u32,
    _pad: [u32; 4],
}

#[inline]
const fn align64(x: usize) -> usize {
    (x + 63) & !63
}

#[inline]
fn validate_cfg(cfg: &YasvaraBroadcastHeapConfig) -> bool {
    cfg.max_queues > 0
        && cfg.max_queues <= 16_384
        && cfg.table_cap.is_power_of_two()
        && cfg.table_cap >= cfg.max_queues.saturating_mul(2)
        && cfg.table_cap <= 65_536
}

#[derive(Clone, Copy)]
struct Layout {
    off_heap_ids: usize,
    off_heap_keys: usize,
    off_heap_flags: usize,
    off_pos_by_id: usize,
    off_tbl_keys: usize,
    off_tbl_vals: usize,
    total_bytes: usize,
}

fn compute_layout(cfg: &YasvaraBroadcastHeapConfig) -> Option<Layout> {
    if !validate_cfg(cfg) {
        return None;
    }
    let n = cfg.max_queues as usize;
    let t = cfg.table_cap as usize;
    let off_heap_ids = align64(size_of::<ArenaHeader>());
    let off_heap_keys = align64(off_heap_ids.checked_add(n.checked_mul(size_of::<u32>())?)?);
    let off_heap_flags = align64(off_heap_keys.checked_add(n.checked_mul(size_of::<i64>())?)?);
    let off_pos_by_id = align64(off_heap_flags.checked_add(n)?);
    let off_tbl_keys = align64(off_pos_by_id.checked_add(n.checked_mul(size_of::<u32>())?)?);
    let off_tbl_vals = align64(off_tbl_keys.checked_add(t.checked_mul(size_of::<u64>())?)?);
    let total_bytes = align64(off_tbl_vals.checked_add(t.checked_mul(size_of::<u32>())?)?);
    if total_bytes > u32::MAX as usize {
        return None;
    }
    Some(Layout {
        off_heap_ids,
        off_heap_keys,
        off_heap_flags,
        off_pos_by_id,
        off_tbl_keys,
        off_tbl_vals,
        total_bytes,
    })
}

pub fn heap_bytes(cfg: &YasvaraBroadcastHeapConfig) -> usize {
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

pub fn heap_init(arena: &mut [u8], cfg: &YasvaraBroadcastHeapConfig) -> i32 {
    let Some(l) = compute_layout(cfg) else {
        return STATUS_ERR_INVALID;
    };
    if arena.len() < l.total_bytes || !(arena.as_ptr() as usize).is_multiple_of(64) {
        return STATUS_ERR_INVALID;
    }
    arena[..l.total_bytes].fill(0);
    // SAFETY: 64B-aligned and zeroed; writing POD ArenaHeader and arrays.
    unsafe {
        let base = arena.as_mut_ptr();
        let hdr = &mut *(base as *mut ArenaHeader);
        hdr.magic = MAGIC;
        hdr.max_queues = cfg.max_queues;
        hdr.table_cap = cfg.table_cap;
        hdr.heap_len = 0;
        hdr.table_count = 0;
        hdr.off_heap_ids = l.off_heap_ids as u32;
        hdr.off_heap_keys = l.off_heap_keys as u32;
        hdr.off_heap_flags = l.off_heap_flags as u32;
        hdr.off_pos_by_id = l.off_pos_by_id as u32;
        hdr.off_tbl_keys = l.off_tbl_keys as u32;
        hdr.off_tbl_vals = l.off_tbl_vals as u32;
        hdr.total_bytes = l.total_bytes as u32;

        let n = cfg.max_queues as usize;
        let t = cfg.table_cap as usize;
        core::slice::from_raw_parts_mut(base.add(l.off_pos_by_id) as *mut u32, n).fill(ABSENT_POS);
        core::slice::from_raw_parts_mut(base.add(l.off_tbl_keys) as *mut u64, t).fill(EMPTY_KEY);
    }
    STATUS_OK
}

#[inline]
fn swap_nodes(
    ids: &mut [u32],
    keys: &mut [i64],
    flags: &mut [u8],
    pos_by_id: &mut [u32],
    a: usize,
    b: usize,
) {
    let id_a = ids[a];
    let id_b = ids[b];
    ids.swap(a, b);
    keys.swap(a, b);
    flags.swap(a, b);
    pos_by_id[id_a as usize] = b as u32;
    pos_by_id[id_b as usize] = a as u32;
}

#[inline]
fn sift_up(
    ids: &mut [u32],
    keys: &mut [i64],
    flags: &mut [u8],
    pos_by_id: &mut [u32],
    mut idx: usize,
) {
    while idx > 0 {
        let parent = (idx - 1) >> 1;
        if keys[idx] < keys[parent] {
            swap_nodes(ids, keys, flags, pos_by_id, idx, parent);
            idx = parent;
        } else {
            break;
        }
    }
}

#[inline]
fn sift_down(
    ids: &mut [u32],
    keys: &mut [i64],
    flags: &mut [u8],
    pos_by_id: &mut [u32],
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
        if keys[left] < keys[smallest] {
            smallest = left;
        }
        if right < len && keys[right] < keys[smallest] {
            smallest = right;
        }
        if smallest != idx {
            swap_nodes(ids, keys, flags, pos_by_id, idx, smallest);
            idx = smallest;
        } else {
            break;
        }
    }
}

pub fn heap_upsert(arena: &mut [u8], queue_id: u32, runnable_at: i64, flags: u8) -> i32 {
    let Some(hdr_ro) = check_arena(arena) else {
        return STATUS_ERR_INVALID;
    };
    if queue_id >= hdr_ro.max_queues {
        return STATUS_ERR_BOUNDS;
    }
    // SAFETY: Validated ArenaHeader and queue_id < max_queues.
    unsafe {
        let base = arena.as_mut_ptr();
        let hdr = &mut *(base as *mut ArenaHeader);
        let n = hdr.max_queues as usize;
        let ids = core::slice::from_raw_parts_mut(base.add(hdr.off_heap_ids as usize) as *mut u32, n);
        let keys = core::slice::from_raw_parts_mut(base.add(hdr.off_heap_keys as usize) as *mut i64, n);
        let flg = core::slice::from_raw_parts_mut(base.add(hdr.off_heap_flags as usize), n);
        let pos = core::slice::from_raw_parts_mut(base.add(hdr.off_pos_by_id as usize) as *mut u32, n);

        let cur_pos = pos[queue_id as usize];
        if cur_pos == ABSENT_POS {
            let idx = hdr.heap_len as usize;
            if idx >= n {
                return STATUS_ERR_FULL;
            }
            hdr.heap_len += 1;
            ids[idx] = queue_id;
            keys[idx] = runnable_at;
            flg[idx] = flags;
            pos[queue_id as usize] = idx as u32;
            sift_up(ids, keys, flg, pos, idx);
        } else {
            let idx = cur_pos as usize;
            let old_key = keys[idx];
            keys[idx] = runnable_at;
            flg[idx] = flags;
            if runnable_at < old_key {
                sift_up(ids, keys, flg, pos, idx);
            } else if runnable_at > old_key {
                sift_down(ids, keys, flg, pos, hdr.heap_len as usize, idx);
            }
        }
    }
    STATUS_OK
}

pub fn heap_remove(arena: &mut [u8], queue_id: u32) -> i32 {
    let Some(hdr_ro) = check_arena(arena) else {
        return STATUS_ERR_INVALID;
    };
    if queue_id >= hdr_ro.max_queues {
        return STATUS_ERR_BOUNDS;
    }
    // SAFETY: Validated ArenaHeader and queue_id < max_queues.
    unsafe {
        let base = arena.as_mut_ptr();
        let hdr = &mut *(base as *mut ArenaHeader);
        let n = hdr.max_queues as usize;
        let ids = core::slice::from_raw_parts_mut(base.add(hdr.off_heap_ids as usize) as *mut u32, n);
        let keys = core::slice::from_raw_parts_mut(base.add(hdr.off_heap_keys as usize) as *mut i64, n);
        let flg = core::slice::from_raw_parts_mut(base.add(hdr.off_heap_flags as usize), n);
        let pos = core::slice::from_raw_parts_mut(base.add(hdr.off_pos_by_id as usize) as *mut u32, n);

        let cur_pos = pos[queue_id as usize];
        if cur_pos == ABSENT_POS {
            return STATUS_OK;
        }
        let idx = cur_pos as usize;
        let last = (hdr.heap_len as usize) - 1;
        hdr.heap_len = last as u32;
        pos[queue_id as usize] = ABSENT_POS;
        if idx < last {
            let moved_id = ids[last];
            let moved_key = keys[last];
            let old_key = keys[idx];
            ids[idx] = moved_id;
            keys[idx] = moved_key;
            flg[idx] = flg[last];
            pos[moved_id as usize] = idx as u32;
            if moved_key < old_key {
                sift_up(ids, keys, flg, pos, idx);
            } else if moved_key > old_key {
                sift_down(ids, keys, flg, pos, last, idx);
            }
        }
    }
    STATUS_OK
}

pub fn heap_len(arena: &[u8]) -> u32 {
    check_arena(arena).map_or(0, |h| h.heap_len)
}

pub fn heap_peek_min(arena: &[u8]) -> Option<(u32, i64, u8)> {
    let hdr = check_arena(arena)?;
    if hdr.heap_len == 0 {
        return None;
    }
    // SAFETY: Validated ArenaHeader and heap_len > 0.
    unsafe {
        let base = arena.as_ptr();
        let id = *(base.add(hdr.off_heap_ids as usize) as *const u32);
        let key = *(base.add(hdr.off_heap_keys as usize) as *const i64);
        let flg = *base.add(hdr.off_heap_flags as usize);
        Some((id, key, flg))
    }
}

/// Hand-written AArch64 NEON 16-byte-wide urgent-flag scanner.
/// Scans `heap_flags[0..heap_len]` 16 queues per iteration, skipping non-urgent chunks in 1 cycle.
pub fn heap_find_min_urgent(arena: &[u8]) -> Option<(u32, i64)> {
    let hdr = check_arena(arena)?;
    let len = hdr.heap_len as usize;
    if len == 0 {
        return None;
    }
    // SAFETY: Validated ArenaHeader and len <= max_queues.
    let (ids, keys, flg) = unsafe {
        let base = arena.as_ptr();
        (
            core::slice::from_raw_parts(base.add(hdr.off_heap_ids as usize) as *const u32, len),
            core::slice::from_raw_parts(base.add(hdr.off_heap_keys as usize) as *const i64, len),
            core::slice::from_raw_parts(base.add(hdr.off_heap_flags as usize), len),
        )
    };

    let mut best_id = u32::MAX;
    let mut best_key = i64::MAX;
    let mut i = 0usize;

    #[cfg(target_arch = "aarch64")]
    {
        use core::arch::aarch64::*;
        // SAFETY: NEON is mandatory on AArch64; `i + 16 <= len` guarantees 16B load bounds.
        unsafe {
            let v_mask = vdupq_n_u8(FLAG_URGENT);
            let f_ptr = flg.as_ptr();
            while i + 16 <= len {
                let vf = vld1q_u8(f_ptr.add(i));
                let hit = vtstq_u8(vf, v_mask);
                if vmaxvq_u8(hit) != 0 {
                    let mut lane = 0usize;
                    while lane < 16 {
                        let idx = i + lane;
                        if (flg[idx] & FLAG_URGENT) != 0 && keys[idx] < best_key {
                            best_key = keys[idx];
                            best_id = ids[idx];
                        }
                        lane += 1;
                    }
                }
                i += 16;
            }
        }
    }

    while i < len {
        if (flg[i] & FLAG_URGENT) != 0 && keys[i] < best_key {
            best_key = keys[i];
            best_id = ids[i];
        }
        i += 1;
    }

    if best_id == u32::MAX {
        None
    } else {
        Some((best_id, best_key))
    }
}

#[inline]
fn pack_uid_key(uid: u32, name_hash: u32) -> u64 {
    let raw = ((uid as u64) << 32) | (name_hash as u64);
    if raw >= TOMB_KEY {
        raw ^ 0xA5A5_5A5A
    } else {
        raw
    }
}

#[inline]
fn hash_uid_key(uid: u32, name_hash: u32) -> u32 {
    #[cfg(target_arch = "aarch64")]
    {
        // SAFETY: ARMv8.0+ CRC32C is mandatory on SM8735 (ARMv9.2).
        unsafe {
            let h1 = core::arch::aarch64::__crc32cw(0x9E37_79B9, uid);
            core::arch::aarch64::__crc32cw(h1, name_hash)
        }
    }
    #[cfg(not(target_arch = "aarch64"))]
    {
        let mut h = uid.wrapping_mul(0x9E37_79B1) ^ name_hash.wrapping_mul(0x85EB_CA77);
        h ^= h >> 16;
        h = h.wrapping_mul(0xC2B2_AE3D);
        h ^ (h >> 16)
    }
}

pub fn uid_table_put(arena: &mut [u8], uid: u32, name_hash: u32, queue_id: u32) -> i32 {
    let Some(hdr_ro) = check_arena(arena) else {
        return STATUS_ERR_INVALID;
    };
    if queue_id >= hdr_ro.max_queues {
        return STATUS_ERR_BOUNDS;
    }
    // SAFETY: Validated ArenaHeader.
    unsafe {
        let base = arena.as_mut_ptr();
        let hdr = &mut *(base as *mut ArenaHeader);
        let cap = hdr.table_cap as usize;
        let mask = cap - 1;
        let keys = core::slice::from_raw_parts_mut(base.add(hdr.off_tbl_keys as usize) as *mut u64, cap);
        let vals = core::slice::from_raw_parts_mut(base.add(hdr.off_tbl_vals as usize) as *mut u32, cap);

        let k = pack_uid_key(uid, name_hash);
        let mut idx = (hash_uid_key(uid, name_hash) as usize) & mask;
        let mut first_tomb: Option<usize> = None;

        for _ in 0..cap {
            let cur = keys[idx];
            if cur == k {
                vals[idx] = queue_id;
                return STATUS_OK;
            }
            if cur == EMPTY_KEY {
                let dst = first_tomb.unwrap_or(idx);
                keys[dst] = k;
                vals[dst] = queue_id;
                hdr.table_count += 1;
                return STATUS_OK;
            }
            if cur == TOMB_KEY && first_tomb.is_none() {
                first_tomb = Some(idx);
            }
            idx = (idx + 1) & mask;
        }
        if let Some(dst) = first_tomb {
            keys[dst] = k;
            vals[dst] = queue_id;
            hdr.table_count += 1;
            return STATUS_OK;
        }
    }
    STATUS_ERR_FULL
}

pub fn uid_table_get(arena: &[u8], uid: u32, name_hash: u32) -> Option<u32> {
    let hdr = check_arena(arena)?;
    let cap = hdr.table_cap as usize;
    let mask = cap - 1;
    // SAFETY: Validated ArenaHeader.
    let (keys, vals) = unsafe {
        let base = arena.as_ptr();
        (
            core::slice::from_raw_parts(base.add(hdr.off_tbl_keys as usize) as *const u64, cap),
            core::slice::from_raw_parts(base.add(hdr.off_tbl_vals as usize) as *const u32, cap),
        )
    };
    let k = pack_uid_key(uid, name_hash);
    let mut idx = (hash_uid_key(uid, name_hash) as usize) & mask;
    for _ in 0..cap {
        let cur = keys[idx];
        if cur == k {
            return Some(vals[idx]);
        }
        if cur == EMPTY_KEY {
            return None;
        }
        idx = (idx + 1) & mask;
    }
    None
}

pub fn uid_table_remove(arena: &mut [u8], uid: u32, name_hash: u32) -> i32 {
    if check_arena(arena).is_none() {
        return STATUS_ERR_INVALID;
    }
    // SAFETY: Validated ArenaHeader.
    unsafe {
        let base = arena.as_mut_ptr();
        let hdr = &mut *(base as *mut ArenaHeader);
        let cap = hdr.table_cap as usize;
        let mask = cap - 1;
        let keys = core::slice::from_raw_parts_mut(base.add(hdr.off_tbl_keys as usize) as *mut u64, cap);
        let k = pack_uid_key(uid, name_hash);
        let mut idx = (hash_uid_key(uid, name_hash) as usize) & mask;
        for _ in 0..cap {
            let cur = keys[idx];
            if cur == k {
                keys[idx] = TOMB_KEY;
                hdr.table_count = hdr.table_count.saturating_sub(1);
                return STATUS_OK;
            }
            if cur == EMPTY_KEY {
                return STATUS_OK;
            }
            idx = (idx + 1) & mask;
        }
    }
    STATUS_OK
}
