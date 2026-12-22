// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

//! Zero-GC `#![no_std]` flat native SoA per-UID state arena with ARMv8 hardware CRC32
//! (`__crc32cw`) open-addressed UID hash table, linear probing, tombstone recycling, and
//! in-place rehash. Zero heap allocations, zero external crates.

use core::mem::{align_of, size_of};

use crate::neon;

pub const MAGIC: u32 = 0x5943_5055; // "YCPU"
pub const VERSION: u32 = 1;
pub const UID_EMPTY: u32 = u32::MAX;
pub const UID_TOMBSTONE: u32 = u32::MAX - 1;

pub const STATUS_OK: i32 = 0;
pub const STATUS_TRUNCATED: i32 = 1;
pub const STATUS_NULL: i32 = 2;
pub const STATUS_INVALID_ARG: i32 = 3;
pub const STATUS_TABLE_FULL: i32 = 4;
pub const STATUS_CORRUPT_HEADER: i32 = 5;
pub const STATUS_OUT_OF_BOUNDS: i32 = 6;

#[repr(C)]
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct YasvaraCpuStatsConfig {
    pub max_uids: u32,
    pub state_count: u32,
    pub state_stride: u32,
    pub table_cap: u32,
}

#[repr(C)]
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct YasvaraUidBucket {
    pub uid: u32,
    pub row_idx: u32,
}

#[repr(C)]
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct YasvaraCpuStatsHeader {
    pub magic: u32,
    pub version: u32,
    pub max_uids: u32,
    pub state_count: u32,
    pub state_stride: u32,
    pub table_cap: u32,
    pub table_mask: u32,
    pub live_count: u32,
    pub tombstone_count: u32,
    pub free_top: u32,
    pub high_water_row: u32,
    pub _reserved0: u32,
    pub epoch: u64,
    pub _reserved1: u64,
}

#[inline(always)]
const fn align_up_64(v: usize) -> Option<usize> {
    match v.checked_add(63) {
        Some(x) => Some(x & !63),
        None => None,
    }
}

/// Exact Castagnoli CRC32C hash of a 32-bit UID.
/// Uses single-cycle ARMv8 hardware `crc32w` on AArch64 (`+crc`), with a bit-exact
/// software Castagnoli CRC32C fallback for `rust_test_host` on x86_64.
#[inline(always)]
pub fn hash_uid(uid: u32) -> u32 {
    #[cfg(all(target_arch = "aarch64", target_feature = "crc"))]
    {
        // SAFETY: `target_feature = "crc"` guarantees ARMv8 CRC32 instructions.
        unsafe { core::arch::aarch64::__crc32cw(0xFFFF_FFFF, uid) }
    }
    #[cfg(not(all(target_arch = "aarch64", target_feature = "crc")))]
    {
        // Bit-exact IEEE/Castagnoli CRC32C (reversed poly 0x82F63B78) matching `__crc32cw`.
        let mut crc = 0xFFFF_FFFFu32 ^ uid;
        let mut i = 0;
        while i < 32 {
            let mask = (crc & 1).wrapping_neg();
            crc = (crc >> 1) ^ (0x82F6_3B78u32 & mask);
            i += 1;
        }
        crc
    }
}

struct ArenaOffsets {
    buckets_off: usize,
    last_times_off: usize,
    row_uids_off: usize,
    free_stack_off: usize,
    row_state_off: usize,
    total_bytes: usize,
}

fn compute_offsets(
    max_uids: u32,
    state_count: u32,
    state_stride: u32,
    table_cap: u32,
) -> Option<ArenaOffsets> {
    if max_uids == 0
        || state_count == 0
        || state_stride < state_count
        || (state_stride & 7) != 0
        || table_cap < max_uids.checked_mul(2)?
        || !table_cap.is_power_of_two()
    {
        return None;
    }
    let mu = max_uids as usize;
    let ss = state_stride as usize;
    let tc = table_cap as usize;

    let buckets_off = align_up_64(size_of::<YasvaraCpuStatsHeader>())?;
    let buckets_bytes = tc.checked_mul(size_of::<YasvaraUidBucket>())?;
    let last_times_off = align_up_64(buckets_off.checked_add(buckets_bytes)?)?;
    let last_times_bytes = mu.checked_mul(ss)?.checked_mul(size_of::<u64>())?;
    let row_uids_off = align_up_64(last_times_off.checked_add(last_times_bytes)?)?;
    let row_uids_bytes = mu.checked_mul(size_of::<u32>())?;
    let free_stack_off = align_up_64(row_uids_off.checked_add(row_uids_bytes)?)?;
    let free_stack_bytes = mu.checked_mul(size_of::<u32>())?;
    let row_state_off = align_up_64(free_stack_off.checked_add(free_stack_bytes)?)?;
    let total_bytes = align_up_64(row_state_off.checked_add(mu)?)?;

    Some(ArenaOffsets {
        buckets_off,
        last_times_off,
        row_uids_off,
        free_stack_off,
        row_state_off,
        total_bytes,
    })
}

pub fn arena_bytes(cfg: &YasvaraCpuStatsConfig) -> usize {
    compute_offsets(cfg.max_uids, cfg.state_count, cfg.state_stride, cfg.table_cap)
        .map_or(0, |o| o.total_bytes)
}

#[inline(always)]
fn check_arena_align(arena: &[u8]) -> bool {
    (arena.as_ptr() as usize).is_multiple_of(align_of::<YasvaraCpuStatsHeader>())
}

pub fn init_arena(arena: &mut [u8], cfg: &YasvaraCpuStatsConfig) -> i32 {
    if !check_arena_align(arena) {
        return STATUS_INVALID_ARG;
    }
    let Some(off) =
        compute_offsets(cfg.max_uids, cfg.state_count, cfg.state_stride, cfg.table_cap)
    else {
        return STATUS_INVALID_ARG;
    };
    if arena.len() < off.total_bytes {
        return STATUS_INVALID_ARG;
    }

    arena[..off.total_bytes].fill(0);

    let hdr = YasvaraCpuStatsHeader {
        magic: MAGIC,
        version: VERSION,
        max_uids: cfg.max_uids,
        state_count: cfg.state_count,
        state_stride: cfg.state_stride,
        table_cap: cfg.table_cap,
        table_mask: cfg.table_cap - 1,
        live_count: 0,
        tombstone_count: 0,
        free_top: 0,
        high_water_row: 0,
        _reserved0: 0,
        epoch: 0,
        _reserved1: 0,
    };

    // SAFETY: `arena` is aligned to >= 8 bytes and `arena.len() >= off.total_bytes >= 64`.
    unsafe {
        core::ptr::write(arena.as_mut_ptr() as *mut YasvaraCpuStatsHeader, hdr);
    }

    let buckets = buckets_mut(arena, off.buckets_off, cfg.table_cap as usize);
    for b in buckets.iter_mut() {
        b.uid = UID_EMPTY;
        b.row_idx = 0;
    }
    STATUS_OK
}

fn validate_header(arena: &[u8]) -> Result<(YasvaraCpuStatsHeader, ArenaOffsets), i32> {
    if !check_arena_align(arena) || arena.len() < size_of::<YasvaraCpuStatsHeader>() {
        return Err(STATUS_CORRUPT_HEADER);
    }
    // SAFETY: alignment and length verified above.
    let hdr = unsafe { core::ptr::read(arena.as_ptr() as *const YasvaraCpuStatsHeader) };
    if hdr.magic != MAGIC || hdr.version != VERSION {
        return Err(STATUS_CORRUPT_HEADER);
    }
    let Some(off) = compute_offsets(hdr.max_uids, hdr.state_count, hdr.state_stride, hdr.table_cap)
    else {
        return Err(STATUS_CORRUPT_HEADER);
    };
    if arena.len() < off.total_bytes || hdr.table_mask != hdr.table_cap - 1 {
        return Err(STATUS_CORRUPT_HEADER);
    }
    Ok((hdr, off))
}

#[inline(always)]
fn write_header(arena: &mut [u8], hdr: &YasvaraCpuStatsHeader) {
    // SAFETY: caller validated alignment and arena length.
    unsafe {
        core::ptr::write(arena.as_mut_ptr() as *mut YasvaraCpuStatsHeader, *hdr);
    }
}

#[inline(always)]
fn buckets_mut(arena: &mut [u8], off: usize, len: usize) -> &mut [YasvaraUidBucket] {
    // SAFETY: `off` is 64-byte aligned, within validated `arena` bounds.
    unsafe {
        core::slice::from_raw_parts_mut(
            arena.as_mut_ptr().add(off) as *mut YasvaraUidBucket,
            len,
        )
    }
}

#[inline(always)]
fn last_times_mut(arena: &mut [u8], off: usize, len: usize) -> &mut [u64] {
    // SAFETY: `off` is 64-byte aligned, within validated `arena` bounds.
    unsafe { core::slice::from_raw_parts_mut(arena.as_mut_ptr().add(off) as *mut u64, len) }
}

#[inline(always)]
fn u32_slice_mut(arena: &mut [u8], off: usize, len: usize) -> &mut [u32] {
    // SAFETY: `off` is 64-byte aligned, within validated `arena` bounds.
    unsafe { core::slice::from_raw_parts_mut(arena.as_mut_ptr().add(off) as *mut u32, len) }
}

fn rehash_in_place(arena: &mut [u8], hdr: &mut YasvaraCpuStatsHeader, off: &ArenaOffsets) {
    let tc = hdr.table_cap as usize;
    let mask = hdr.table_mask as usize;
    let hw = (hdr.high_water_row as usize).min(hdr.max_uids as usize);

    {
        let buckets = buckets_mut(arena, off.buckets_off, tc);
        for b in buckets.iter_mut() {
            b.uid = UID_EMPTY;
            b.row_idx = 0;
        }
    }

    let mut reinserted = 0u32;
    for r in 0..hw {
        let state = arena[off.row_state_off + r];
        if state == 0 {
            continue;
        }
        let uid = {
            let row_uids = u32_slice_mut(arena, off.row_uids_off, hdr.max_uids as usize);
            row_uids[r]
        };
        let mut idx = (hash_uid(uid) as usize) & mask;
        let buckets = buckets_mut(arena, off.buckets_off, tc);
        for _ in 0..tc {
            if buckets[idx].uid == UID_EMPTY {
                buckets[idx] = YasvaraUidBucket {
                    uid,
                    row_idx: r as u32,
                };
                reinserted += 1;
                break;
            }
            idx = (idx + 1) & mask;
        }
    }

    hdr.live_count = reinserted;
    hdr.tombstone_count = 0;
}

/// Finds or inserts `uid`, computes NEON monotonic delta against stored `last_times[uid]`,
/// updates `last_times[uid] = cur_ms`, and writes deltas into `delta_out` (clamped >= 0).
pub fn diff_uid(
    arena: &mut [u8],
    uid: u32,
    cur_ms: &[u64],
    delta_out: &mut [i64],
) -> Result<bool, i32> {
    if uid == UID_EMPTY || uid == UID_TOMBSTONE {
        return Err(STATUS_INVALID_ARG);
    }
    let (mut hdr, off) = validate_header(arena)?;
    let sc = hdr.state_count as usize;
    if cur_ms.len() < sc || delta_out.len() < sc {
        return Err(STATUS_INVALID_ARG);
    }

    // Rehash in-place if load + tombstones >= 75% or tombstones >= 25% of table_cap.
    let used = hdr.live_count.saturating_add(hdr.tombstone_count);
    if used.saturating_mul(4) >= hdr.table_cap.saturating_mul(3)
        || hdr.tombstone_count.saturating_mul(4) >= hdr.table_cap
    {
        rehash_in_place(arena, &mut hdr, &off);
    }

    let tc = hdr.table_cap as usize;
    let mask = hdr.table_mask as usize;
    let mut idx = (hash_uid(uid) as usize) & mask;
    let mut first_tombstone: Option<usize> = None;
    let mut found_row: Option<usize> = None;

    {
        let buckets = buckets_mut(arena, off.buckets_off, tc);
        for _ in 0..tc {
            let b_uid = buckets[idx].uid;
            if b_uid == uid {
                found_row = Some(buckets[idx].row_idx as usize);
                break;
            }
            if b_uid == UID_EMPTY {
                break;
            }
            if b_uid == UID_TOMBSTONE && first_tombstone.is_none() {
                first_tombstone = Some(idx);
            }
            idx = (idx + 1) & mask;
        }
    }

    let row = match found_row {
        Some(r) => r,
        None => {
            if hdr.live_count >= hdr.max_uids {
                write_header(arena, &hdr);
                return Err(STATUS_TABLE_FULL);
            }
            let r = if hdr.free_top > 0 {
                hdr.free_top -= 1;
                let free_stack = u32_slice_mut(arena, off.free_stack_off, hdr.max_uids as usize);
                free_stack[hdr.free_top as usize] as usize
            } else {
                let r = hdr.high_water_row as usize;
                hdr.high_water_row += 1;
                r
            };

            let insert_slot = match first_tombstone {
                Some(ts) => {
                    hdr.tombstone_count = hdr.tombstone_count.saturating_sub(1);
                    ts
                }
                None => idx,
            };

            {
                let buckets = buckets_mut(arena, off.buckets_off, tc);
                buckets[insert_slot] = YasvaraUidBucket {
                    uid,
                    row_idx: r as u32,
                };
            }
            {
                let row_uids = u32_slice_mut(arena, off.row_uids_off, hdr.max_uids as usize);
                row_uids[r] = uid;
            }
            arena[off.row_state_off + r] = 1;
            hdr.live_count += 1;

            // Zero the newly allocated row before diffing so first sighting emits cur_ms as delta
            // (matching `CpuTimeInStateCollector.processUidStats`, where new `UidStats` starts at 0).
            let stride = hdr.state_stride as usize;
            let total_slots = (hdr.max_uids as usize) * stride;
            let lt = last_times_mut(arena, off.last_times_off, total_slots);
            lt[r * stride..r * stride + sc].fill(0);
            r
        }
    };

    let stride = hdr.state_stride as usize;
    let total_slots = (hdr.max_uids as usize) * stride;
    let lt = last_times_mut(arena, off.last_times_off, total_slots);
    let prev_row = &mut lt[row * stride..row * stride + sc];

    // SAFETY: `delta_out` has `sc` valid `i64` elements; `u64` and `i64` share size & alignment.
    let delta_u64 = unsafe { core::slice::from_raw_parts_mut(delta_out.as_mut_ptr() as *mut u64, sc) };
    let (_total, any_nonzero) = neon::monotonic_delta_update_u64(&cur_ms[..sc], prev_row, delta_u64);

    hdr.epoch = hdr.epoch.wrapping_add(1);
    write_header(arena, &hdr);
    Ok(any_nonzero)
}

pub fn remove_uid(arena: &mut [u8], uid: u32) -> i32 {
    if uid == UID_EMPTY || uid == UID_TOMBSTONE {
        return STATUS_INVALID_ARG;
    }
    let (mut hdr, off) = match validate_header(arena) {
        Ok(v) => v,
        Err(e) => return e,
    };

    let tc = hdr.table_cap as usize;
    let mask = hdr.table_mask as usize;
    let mut idx = (hash_uid(uid) as usize) & mask;
    let mut removed_row: Option<u32> = None;

    {
        let buckets = buckets_mut(arena, off.buckets_off, tc);
        for _ in 0..tc {
            let b_uid = buckets[idx].uid;
            if b_uid == uid {
                removed_row = Some(buckets[idx].row_idx);
                buckets[idx].uid = UID_TOMBSTONE;
                buckets[idx].row_idx = 0;
                break;
            }
            if b_uid == UID_EMPTY {
                break;
            }
            idx = (idx + 1) & mask;
        }
    }

    if let Some(r) = removed_row {
        arena[off.row_state_off + r as usize] = 0;
        let free_stack = u32_slice_mut(arena, off.free_stack_off, hdr.max_uids as usize);
        free_stack[hdr.free_top as usize] = r;
        hdr.free_top += 1;
        hdr.live_count = hdr.live_count.saturating_sub(1);
        hdr.tombstone_count += 1;
        hdr.epoch = hdr.epoch.wrapping_add(1);
        write_header(arena, &hdr);
    }
    STATUS_OK
}

pub fn remove_uids_in_range(arena: &mut [u8], start_uid: u32, end_uid: u32) -> i32 {
    if end_uid < start_uid {
        return STATUS_INVALID_ARG;
    }
    let (mut hdr, off) = match validate_header(arena) {
        Ok(v) => v,
        Err(e) => return e,
    };

    if end_uid.saturating_sub(start_uid) <= 16 {
        let mut u = start_uid;
        loop {
            let _ = remove_uid(arena, u);
            if u == end_uid {
                break;
            }
            u += 1;
        }
        return STATUS_OK;
    }

    let tc = hdr.table_cap as usize;
    let mut any_removed = false;

    for idx in 0..tc {
        let (b_uid, b_row) = {
            let buckets = buckets_mut(arena, off.buckets_off, tc);
            (buckets[idx].uid, buckets[idx].row_idx)
        };
        if b_uid != UID_EMPTY && b_uid != UID_TOMBSTONE && b_uid >= start_uid && b_uid <= end_uid {
            {
                let buckets = buckets_mut(arena, off.buckets_off, tc);
                buckets[idx].uid = UID_TOMBSTONE;
                buckets[idx].row_idx = 0;
            }
            arena[off.row_state_off + b_row as usize] = 0;
            {
                let free_stack = u32_slice_mut(arena, off.free_stack_off, hdr.max_uids as usize);
                free_stack[hdr.free_top as usize] = b_row;
            }
            hdr.free_top += 1;
            hdr.live_count = hdr.live_count.saturating_sub(1);
            hdr.tombstone_count += 1;
            any_removed = true;
        }
    }

    if any_removed {
        if hdr.tombstone_count.saturating_mul(4) >= hdr.table_cap {
            rehash_in_place(arena, &mut hdr, &off);
        }
        hdr.epoch = hdr.epoch.wrapping_add(1);
        write_header(arena, &hdr);
    }
    STATUS_OK
}

pub fn clear_arena(arena: &mut [u8]) -> i32 {
    let (hdr, _) = match validate_header(arena) {
        Ok(v) => v,
        Err(e) => return e,
    };
    let cfg = YasvaraCpuStatsConfig {
        max_uids: hdr.max_uids,
        state_count: hdr.state_count,
        state_stride: hdr.state_stride,
        table_cap: hdr.table_cap,
    };
    init_arena(arena, &cfg)
}

pub fn arena_stats(arena: &[u8]) -> Result<(u32, u32), i32> {
    let (hdr, _) = validate_header(arena)?;
    Ok((hdr.live_count, hdr.tombstone_count))
}
