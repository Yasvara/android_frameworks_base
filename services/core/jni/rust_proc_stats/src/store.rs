// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

//! Zero-GC 64-byte-aligned flat SoA PID delta arena with ARMv8 hardware CRC32C hashing.

use core::mem::{align_of, size_of};

use crate::neon::{monotonic_delta_4x_u64, YasvaraPidStat, YasvaraProcDelta};

pub const MAGIC: u32 = 0x5950_5243; // 'YPRC'
pub const VERSION: u32 = 1;
pub const EMPTY_PID: u32 = 0xFFFF_FFFF;
pub const TOMBSTONE_PID: u32 = 0xFFFF_FFFE;

pub const STATUS_OK: i32 = 0;
pub const STATUS_INVALID_ARG: i32 = 1;
pub const STATUS_TABLE_FULL: i32 = 2;
pub const STATUS_CORRUPT: i32 = 3;

#[repr(C)]
#[derive(Copy, Clone, Debug)]
pub struct YasvaraProcArenaConfig {
    pub max_pids: u32,
    pub table_cap: u32,
}

#[repr(C)]
#[derive(Copy, Clone)]
struct PidBucket {
    pid: u32,
    row_idx: u32,
}

#[repr(C, align(64))]
struct ArenaHeader {
    magic: u32,
    version: u32,
    max_pids: u32,
    table_cap: u32,
    table_mask: u32,
    live_count: u32,
    tombstone_count: u32,
    free_top: u32,
    high_water_row: u32,
    _pad: [u32; 7],
}

#[inline(always)]
fn align_up_64(x: usize) -> Option<usize> {
    x.checked_add(63).map(|v| v & !63)
}

#[inline(always)]
fn hash_pid(pid: u32) -> u32 {
    #[cfg(target_arch = "aarch64")]
    // SAFETY: ARMv8 CRC32 is mandatory on ARMv9.2 (cortex-a720).
    unsafe {
        core::arch::aarch64::__crc32cw(0x9E37_79B9, pid)
    }
    #[cfg(not(target_arch = "aarch64"))]
    {
        let mut x = pid ^ 0x9E37_79B9;
        x = x.wrapping_mul(0x85EB_CA6B);
        x ^= x >> 13;
        x = x.wrapping_mul(0xC2B2_AE35);
        x ^ (x >> 16)
    }
}

struct Offsets {
    buckets_off: usize,
    free_off: usize,
    rows_off: usize,
    total_bytes: usize,
}

fn compute_offsets(max_pids: u32, table_cap: u32) -> Option<Offsets> {
    if max_pids == 0 || table_cap < 2 || !table_cap.is_power_of_two() {
        return None;
    }
    if (table_cap as u64) < (max_pids as u64).saturating_mul(2) {
        return None;
    }
    let buckets_off = align_up_64(size_of::<ArenaHeader>())?;
    let buckets_bytes = (table_cap as usize).checked_mul(size_of::<PidBucket>())?;
    let free_off = align_up_64(buckets_off.checked_add(buckets_bytes)?)?;
    let free_bytes = (max_pids as usize).checked_mul(size_of::<u32>())?;
    let rows_off = align_up_64(free_off.checked_add(free_bytes)?)?;
    let rows_bytes = (max_pids as usize).checked_mul(size_of::<[u64; 4]>())?;
    let total_bytes = align_up_64(rows_off.checked_add(rows_bytes)?)?;
    Some(Offsets {
        buckets_off,
        free_off,
        rows_off,
        total_bytes,
    })
}

pub fn arena_bytes(cfg: &YasvaraProcArenaConfig) -> usize {
    compute_offsets(cfg.max_pids, cfg.table_cap).map_or(0, |o| o.total_bytes)
}

#[inline(always)]
fn check_align(arena: &[u8]) -> bool {
    (arena.as_ptr() as usize).is_multiple_of(align_of::<ArenaHeader>())
}

pub fn init_arena(arena: &mut [u8], cfg: &YasvaraProcArenaConfig) -> i32 {
    if !check_align(arena) {
        return STATUS_INVALID_ARG;
    }
    let Some(off) = compute_offsets(cfg.max_pids, cfg.table_cap) else {
        return STATUS_INVALID_ARG;
    };
    if arena.len() < off.total_bytes {
        return STATUS_INVALID_ARG;
    }
    arena[..off.total_bytes].fill(0);

    // SAFETY: `arena` is 64-byte aligned and sized >= `off.total_bytes`.
    unsafe {
        let hdr = &mut *(arena.as_mut_ptr() as *mut ArenaHeader);
        hdr.magic = MAGIC;
        hdr.version = VERSION;
        hdr.max_pids = cfg.max_pids;
        hdr.table_cap = cfg.table_cap;
        hdr.table_mask = cfg.table_cap - 1;
        hdr.live_count = 0;
        hdr.tombstone_count = 0;
        hdr.free_top = 0;
        hdr.high_water_row = 0;

        let buckets = core::slice::from_raw_parts_mut(
            arena.as_mut_ptr().add(off.buckets_off) as *mut PidBucket,
            cfg.table_cap as usize,
        );
        for b in buckets.iter_mut() {
            b.pid = EMPTY_PID;
            b.row_idx = 0;
        }
    }
    STATUS_OK
}

fn validate(arena: &[u8]) -> Result<(u32, u32, Offsets), i32> {
    if !check_align(arena) || arena.len() < size_of::<ArenaHeader>() {
        return Err(STATUS_CORRUPT);
    }
    // SAFETY: alignment and length verified above.
    let (magic, version, max_pids, table_cap) = unsafe {
        let hdr = &*(arena.as_ptr() as *const ArenaHeader);
        (hdr.magic, hdr.version, hdr.max_pids, hdr.table_cap)
    };
    if magic != MAGIC || version != VERSION {
        return Err(STATUS_CORRUPT);
    }
    let Some(off) = compute_offsets(max_pids, table_cap) else {
        return Err(STATUS_CORRUPT);
    };
    if arena.len() < off.total_bytes {
        return Err(STATUS_CORRUPT);
    }
    Ok((max_pids, table_cap, off))
}

fn rehash_in_place(buckets: &mut [PidBucket], mask: u32) {
    let cap = buckets.len();
    for b in buckets.iter_mut() {
        if b.pid == TOMBSTONE_PID {
            b.pid = EMPTY_PID;
            b.row_idx = 0;
        }
    }
    for i in 0..cap {
        let pid = buckets[i].pid;
        if pid == EMPTY_PID {
            continue;
        }
        let ideal = (hash_pid(pid) & mask) as usize;
        if ideal == i {
            continue;
        }
        let row = buckets[i].row_idx;
        buckets[i].pid = EMPTY_PID;
        buckets[i].row_idx = 0;
        let mut slot = ideal;
        loop {
            if buckets[slot].pid == EMPTY_PID {
                buckets[slot] = PidBucket { pid, row_idx: row };
                break;
            }
            slot = (slot + 1) & (mask as usize);
        }
    }
}

pub fn diff_pid(
    arena: &mut [u8],
    pid: u32,
    cur: &YasvaraPidStat,
    out_delta: &mut YasvaraProcDelta,
    out_nonzero: &mut bool,
) -> i32 {
    if pid == EMPTY_PID || pid == TOMBSTONE_PID {
        return STATUS_INVALID_ARG;
    }
    let (max_pids, table_cap, off) = match validate(arena) {
        Ok(v) => v,
        Err(e) => return e,
    };

    let cur_vec = [cur.utime, cur.stime, cur.minflt, cur.majflt];

    // SAFETY: validated header & offsets guarantee non-overlapping slices within `arena`.
    unsafe {
        let base = arena.as_mut_ptr();
        let hdr = &mut *(base as *mut ArenaHeader);
        let mask = hdr.table_mask;
        let buckets = core::slice::from_raw_parts_mut(
            base.add(off.buckets_off) as *mut PidBucket,
            table_cap as usize,
        );
        let free_stack = core::slice::from_raw_parts_mut(
            base.add(off.free_off) as *mut u32,
            max_pids as usize,
        );
        let rows = core::slice::from_raw_parts_mut(
            base.add(off.rows_off) as *mut [u64; 4],
            max_pids as usize,
        );

        let mut slot = (hash_pid(pid) & mask) as usize;
        let mut first_tomb: Option<usize> = None;
        let mut found_row: Option<usize> = None;

        for _ in 0..(table_cap as usize) {
            let b_pid = buckets[slot].pid;
            if b_pid == pid {
                found_row = Some(buckets[slot].row_idx as usize);
                break;
            }
            if b_pid == EMPTY_PID {
                break;
            }
            if b_pid == TOMBSTONE_PID && first_tomb.is_none() {
                first_tomb = Some(slot);
            }
            slot = (slot + 1) & (mask as usize);
        }

        let row_idx = if let Some(r) = found_row {
            r
        } else {
            if hdr.live_count >= max_pids {
                return STATUS_TABLE_FULL;
            }
            let r = if hdr.free_top > 0 {
                hdr.free_top -= 1;
                free_stack[hdr.free_top as usize] as usize
            } else {
                let r = hdr.high_water_row as usize;
                hdr.high_water_row += 1;
                r
            };
            rows[r] = [0u64; 4];

            let insert_slot = if let Some(ts) = first_tomb {
                hdr.tombstone_count = hdr.tombstone_count.saturating_sub(1);
                ts
            } else {
                slot
            };
            buckets[insert_slot] = PidBucket {
                pid,
                row_idx: r as u32,
            };
            hdr.live_count += 1;
            r
        };

        let (d, nz) = monotonic_delta_4x_u64(&cur_vec, &mut rows[row_idx]);
        out_delta.d_utime = d[0];
        out_delta.d_stime = d[1];
        out_delta.d_minflt = d[2];
        out_delta.d_majflt = d[3];
        *out_nonzero = nz;
    }

    STATUS_OK
}

pub fn remove_pid(arena: &mut [u8], pid: u32) -> i32 {
    if pid == EMPTY_PID || pid == TOMBSTONE_PID {
        return STATUS_INVALID_ARG;
    }
    let (max_pids, table_cap, off) = match validate(arena) {
        Ok(v) => v,
        Err(e) => return e,
    };

    // SAFETY: validated header & offsets guarantee non-overlapping slices within `arena`.
    unsafe {
        let base = arena.as_mut_ptr();
        let hdr = &mut *(base as *mut ArenaHeader);
        let mask = hdr.table_mask;
        let buckets = core::slice::from_raw_parts_mut(
            base.add(off.buckets_off) as *mut PidBucket,
            table_cap as usize,
        );
        let free_stack = core::slice::from_raw_parts_mut(
            base.add(off.free_off) as *mut u32,
            max_pids as usize,
        );

        let mut slot = (hash_pid(pid) & mask) as usize;
        for _ in 0..(table_cap as usize) {
            let b_pid = buckets[slot].pid;
            if b_pid == pid {
                let row = buckets[slot].row_idx;
                buckets[slot].pid = TOMBSTONE_PID;
                buckets[slot].row_idx = 0;
                if (hdr.free_top as usize) < (max_pids as usize) {
                    free_stack[hdr.free_top as usize] = row;
                    hdr.free_top += 1;
                }
                hdr.live_count = hdr.live_count.saturating_sub(1);
                hdr.tombstone_count += 1;
                if hdr.tombstone_count > (table_cap >> 2) {
                    rehash_in_place(buckets, mask);
                    hdr.tombstone_count = 0;
                }
                return STATUS_OK;
            }
            if b_pid == EMPTY_PID {
                break;
            }
            slot = (slot + 1) & (mask as usize);
        }
    }
    STATUS_OK
}
