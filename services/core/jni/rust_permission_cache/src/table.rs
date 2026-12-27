// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

//! Cache-line-aligned (`#[repr(C, align(64))]`) wait-free open-addressed permission cache
//! with per-slot `AtomicU64` seqlock, 1-instruction LSE `AtomicU64` epoch invalidation,
//! and 1-cycle HW CRC32C probing.

use core::sync::atomic::{fence, AtomicU64, AtomicU8, Ordering};

use crate::hash::hash_key_64;

pub const RESULT_GRANTED: i32 = 0;
pub const RESULT_DENIED: i32 = -1;
pub const RESULT_MISS: i32 = -2;

pub const PERM_ID_OVERFLOW: i32 = 0xFFFF;
pub const MAX_USER_ID: i32 = 0xFFFF;

const VAL_GRANTED: u8 = 0;
const VAL_DENIED: u8 = 1;
const VAL_MISS: u8 = 0xFF;

const TABLE_CAP: usize = 8192; // Power of 2; 8192 * 64B = 512 KiB virtual (demand-paged)
const MAX_PROBE: usize = 8;

/// Packs `(user_id, perm_id, app_id)` into a lossless 64-bit lookup key.
/// Returns `None` if any field is out of representable bounds (`perm_id >= 0xFFFF`, etc.).
#[inline(always)]
pub fn pack_key(user_id: i32, app_id: i32, perm_id: i32) -> Option<u64> {
    if !(0..=MAX_USER_ID).contains(&user_id)
        || app_id < 0
        || !(0..PERM_ID_OVERFLOW).contains(&perm_id)
    {
        return None;
    }
    let key = (((user_id as u64) & 0xFFFF) << 48)
        | (((perm_id as u64) & 0xFFFF) << 32)
        | ((app_id as u64) & 0xFFFF_FFFF);
    Some(key)
}

/// Cache-line-aligned (64B) seqlocked cache slot (zero false sharing across cores).
#[repr(C, align(64))]
struct CacheSlot {
    seq: AtomicU64,   // Even = stable, odd = writer holds slot
    epoch: AtomicU64, // Global epoch when slot was populated
    key: AtomicU64,   // Packed 64-bit (user_id:16 | perm_id:16 | app_id:32)
    val: AtomicU8,    // 0 = GRANTED, 1 = DENIED, 0xFF = MISS
    _pad: [u8; 39],
}

const _: () = assert!(core::mem::size_of::<CacheSlot>() == 64);

impl CacheSlot {
    fn new_empty() -> Self {
        Self {
            seq: AtomicU64::new(0),
            epoch: AtomicU64::new(0),
            key: AtomicU64::new(0),
            val: AtomicU8::new(VAL_MISS),
            _pad: [0; 39],
        }
    }
}

/// 100% wait-free read, lock-free CAS write, O(1) LSE epoch-invalidated permission cache.
pub struct PermissionCache {
    global_epoch: AtomicU64,
    slots: Box<[CacheSlot]>,
}

impl PermissionCache {
    pub fn new() -> Self {
        Self::with_capacity(TABLE_CAP)
    }

    pub fn with_capacity(cap: usize) -> Self {
        let pow2 = cap.max(16).next_power_of_two();
        let mut slots = Vec::with_capacity(pow2);
        for _ in 0..pow2 {
            slots.push(CacheSlot::new_empty());
        }
        Self {
            global_epoch: AtomicU64::new(1),
            slots: slots.into_boxed_slice(),
        }
    }

    #[inline(always)]
    pub fn get_epoch(&self) -> u64 {
        self.global_epoch.load(Ordering::Acquire)
    }

    /// O(1) LSE `ldaddal` epoch increment: logically invalidates all cached entries instantly.
    #[inline(always)]
    pub fn bump_epoch(&self) -> u64 {
        self.global_epoch.fetch_add(1, Ordering::AcqRel).wrapping_add(1)
    }

    /// 100% wait-free lookup. Returns `RESULT_GRANTED (0)`, `RESULT_DENIED (-1)`,
    /// or `RESULT_MISS (-2)`.
    #[inline]
    pub fn check(&self, user_id: i32, app_id: i32, perm_id: i32) -> i32 {
        let Some(key) = pack_key(user_id, app_id, perm_id) else {
            return RESULT_MISS;
        };
        let g0 = self.global_epoch.load(Ordering::Acquire);
        let mask = self.slots.len() - 1;
        let mut idx = (hash_key_64(key) as usize) & mask;

        for _ in 0..MAX_PROBE {
            let slot = &self.slots[idx];
            let seq1 = slot.seq.load(Ordering::Acquire);
            if (seq1 & 1) != 0 {
                return RESULT_MISS;
            }
            let s_epoch = slot.epoch.load(Ordering::Relaxed);
            if s_epoch != g0 {
                return RESULT_MISS;
            }
            if slot.key.load(Ordering::Relaxed) == key {
                let v = slot.val.load(Ordering::Relaxed);
                fence(Ordering::Acquire);
                let seq2 = slot.seq.load(Ordering::Relaxed);
                let g1 = self.global_epoch.load(Ordering::Relaxed);
                if seq1 == seq2 && g0 == g1 {
                    return match v {
                        VAL_GRANTED => RESULT_GRANTED,
                        VAL_DENIED => RESULT_DENIED,
                        _ => RESULT_MISS,
                    };
                }
                return RESULT_MISS;
            }
            idx = (idx + 1) & mask;
        }
        RESULT_MISS
    }

    /// Epoch-guarded lock-free insert using per-slot LSE `casal` seqlock.
    /// Silently drops stale fills (`expected_epoch != current_epoch`) or contended slots
    /// without ever blocking or poisoning newer epochs.
    #[inline]
    pub fn put_if_epoch(
        &self,
        user_id: i32,
        app_id: i32,
        perm_id: i32,
        result: i32,
        expected_epoch: u64,
    ) {
        if expected_epoch == 0 {
            return;
        }
        let val = match result {
            RESULT_GRANTED => VAL_GRANTED,
            RESULT_DENIED => VAL_DENIED,
            _ => return,
        };
        let Some(key) = pack_key(user_id, app_id, perm_id) else {
            return;
        };
        if self.global_epoch.load(Ordering::Acquire) != expected_epoch {
            return;
        }

        let mask = self.slots.len() - 1;
        let mut idx = (hash_key_64(key) as usize) & mask;

        for _ in 0..MAX_PROBE {
            let slot = &self.slots[idx];
            let seq = slot.seq.load(Ordering::Acquire);
            if (seq & 1) != 0 {
                // Slot is currently being written; abort fill immediately to prevent
                // duplicate key placement in later probe positions.
                return;
            }
            let s_epoch = slot.epoch.load(Ordering::Relaxed);
            let s_key = slot.key.load(Ordering::Relaxed);
            let is_match = s_epoch == expected_epoch && s_key == key;
            let is_reclaimable = s_epoch != expected_epoch;

            if is_match || is_reclaimable {
                // Claim slot exclusively via LSE CAS (even -> odd).
                if slot
                    .seq
                    .compare_exchange(seq, seq.wrapping_add(1), Ordering::AcqRel, Ordering::Relaxed)
                    .is_err()
                {
                    return;
                }
                fence(Ordering::AcqRel);

                // Re-verify epoch and slot ownership after acquiring exclusive write turn
                // so a concurrent `bump_epoch` or fresher fill can never be overwritten.
                let cur_epoch = self.global_epoch.load(Ordering::Acquire);
                let locked_epoch = slot.epoch.load(Ordering::Relaxed);
                let locked_key = slot.key.load(Ordering::Relaxed);
                if cur_epoch == expected_epoch
                    && (locked_epoch != expected_epoch || locked_key == key)
                {
                    slot.key.store(key, Ordering::Relaxed);
                    slot.val.store(val, Ordering::Relaxed);
                    slot.epoch.store(expected_epoch, Ordering::Relaxed);
                }

                // Publish (odd -> next even).
                slot.seq.store(seq.wrapping_add(2), Ordering::Release);
                return;
            }
            idx = (idx + 1) & mask;
        }
    }
}

impl Default for PermissionCache {
    fn default() -> Self {
        Self::new()
    }
}
