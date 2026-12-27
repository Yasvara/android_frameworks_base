// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

//! Off-heap `AttributedOp` timestamp & reject ring/table using cache-line-aligned
//! 64-byte flat slots and AArch64 LSE atomic `fetch_max` / CAS updates.
//!
//! Eliminates Java `LongSparseArray<NoteOpEvent>` and `NoteOpEvent` allocations on
//! `noteOperation` / `startOperation` / `finishOperation` hot paths while flushing
//! bit-exact timestamps and durations back to `AttributedOp.createAttributedOpEntryLocked()`.

use core::sync::atomic::{fence, AtomicI64, AtomicU32, AtomicU64, Ordering};
use std::sync::Mutex;

use crate::hash::hash_event_key_32;
use crate::mode_table::NUM_OPS;

pub const STATUS_OK: i32 = 0;
pub const STATUS_INVALID: i32 = -1;
pub const STATUS_FULL: i32 = -2;

pub const NUM_UID_STATE_BUCKETS: usize = 7; // 100, 200, 300, 400, 500, 600, 700
pub const NUM_OP_FLAG_BUCKETS: usize = 5; // 0x1, 0x2, 0x4, 0x8, 0x10
pub const MAX_BUCKETS_PER_ATTR: usize = NUM_UID_STATE_BUCKETS * NUM_OP_FLAG_BUCKETS; // 35

const EVENT_TABLE_CAP: usize = 16384; // 16384 * 64B = 1 MiB virtual (demand-paged)
const EVENT_MAX_PROBE: usize = 24;

const UID_EMPTY: u32 = u32::MAX;
const UID_TOMBSTONE: u32 = u32::MAX - 1;

const META_HAS_ACCESS: u64 = 1 << 32;
const META_HAS_REJECT: u64 = 1 << 33;

/// Maps Android `UID_STATE_*` (`100..=700` step 100) to dense bucket index `0..=6`.
#[inline(always)]
pub fn uid_state_to_idx(uid_state: i32) -> Option<u8> {
    match uid_state {
        100 => Some(0),
        200 => Some(1),
        300 => Some(2),
        400 => Some(3),
        500 => Some(4),
        600 => Some(5),
        700 => Some(6),
        _ => None,
    }
}

#[inline(always)]
pub fn idx_to_uid_state(idx: u8) -> i32 {
    ((idx as i32) + 1) * 100
}

/// Maps single-bit Android `OP_FLAG_*` (`0x1, 0x2, 0x4, 0x8, 0x10`) to dense index `0..=4`.
#[inline(always)]
pub fn op_flags_to_idx(op_flags: i32) -> Option<u8> {
    match op_flags {
        0x01 => Some(0),
        0x02 => Some(1),
        0x04 => Some(2),
        0x08 => Some(3),
        0x10 => Some(4),
        _ => None,
    }
}

#[inline(always)]
pub fn idx_to_op_flags(idx: u8) -> i32 {
    1 << idx
}

#[inline(always)]
pub fn bucket_bit_index(uid_state_idx: u8, flag_idx: u8) -> u32 {
    (uid_state_idx as u32) * (NUM_OP_FLAG_BUCKETS as u32) + (flag_idx as u32)
}

#[inline(always)]
fn pack_meta_key(op: u16, uid_state_idx: u8, flag_idx: u8) -> u32 {
    (op as u32) | ((uid_state_idx as u32) << 16) | ((flag_idx as u32) << 24)
}

/// Cache-line-aligned (64B) off-heap event slot.
#[repr(C, align(64))]
struct EventSlot {
    uid: AtomicU32,            // UID_EMPTY / UID_TOMBSTONE / active uid
    pkg_id: AtomicU32,         // Interned dense pkg_id >= 1
    tag_hash: AtomicU64,       // 64-bit HW CRC32C of attributionTag (0 = null)
    meta: AtomicU64,           // lo32 = pack_meta_key(op, stateIdx, flagIdx); hi32 = presence bits
    last_access_time: AtomicI64, // Updated via LSE `fetch_max` (`ldmaxal`)
    last_reject_time: AtomicI64, // Updated via LSE `fetch_max` (`ldmaxal`)
    last_duration: AtomicI64,    // -1 for noteOp, >= 0 for finished startOp
    counts: AtomicU64,           // lo32 = access_count, hi32 = reject_count (LSE `fetch_add`)
    seq: AtomicU64,              // Seqlock for slot initialization / multi-field snapshot reads
}

const _: () = assert!(core::mem::size_of::<EventSlot>() == 64);

impl EventSlot {
    fn new_empty() -> Self {
        Self {
            uid: AtomicU32::new(UID_EMPTY),
            pkg_id: AtomicU32::new(0),
            tag_hash: AtomicU64::new(0),
            meta: AtomicU64::new(0),
            last_access_time: AtomicI64::new(i64::MIN),
            last_reject_time: AtomicI64::new(i64::MIN),
            last_duration: AtomicI64::new(-1),
            counts: AtomicU64::new(0),
            seq: AtomicU64::new(0),
        }
    }
}

/// Flushed snapshot of a single `(uidState, opFlags)` bucket.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct FlushedEvent {
    pub uid_state: i32,
    pub op_flags: i32,
    pub access_time: i64,
    pub access_duration: i64,
    pub reject_time: i64,
    pub has_access: bool,
    pub has_reject: bool,
}

pub struct EventRing {
    slots: Box<[EventSlot]>,
    alloc_lock: Mutex<()>, // Only taken when allocating a brand-new slot or evicting
}

impl EventRing {
    pub fn new() -> Self {
        let mut v = Vec::with_capacity(EVENT_TABLE_CAP);
        for _ in 0..EVENT_TABLE_CAP {
            v.push(EventSlot::new_empty());
        }
        Self {
            slots: v.into_boxed_slice(),
            alloc_lock: Mutex::new(()),
        }
    }

    /// Lock-free lookup of an existing slot index matching `(uid, pkg_id, tag_hash, meta_key)`.
    #[inline]
    fn find_slot_lockfree(
        &self,
        uid: u32,
        pkg_id: u32,
        tag_hash: u64,
        meta_key: u32,
    ) -> Option<usize> {
        let mask = self.slots.len() - 1;
        let mut idx = (hash_event_key_32(uid, pkg_id, tag_hash, meta_key) as usize) & mask;
        for _ in 0..EVENT_MAX_PROBE {
            let slot = &self.slots[idx];
            let seq1 = slot.seq.load(Ordering::Acquire);
            if (seq1 & 1) != 0 {
                idx = (idx + 1) & mask;
                continue;
            }
            let s_uid = slot.uid.load(Ordering::Relaxed);
            if s_uid == UID_EMPTY {
                return None;
            }
            if s_uid == uid
                && slot.pkg_id.load(Ordering::Relaxed) == pkg_id
                && slot.tag_hash.load(Ordering::Relaxed) == tag_hash
                && (slot.meta.load(Ordering::Relaxed) as u32) == meta_key
            {
                fence(Ordering::Acquire);
                if slot.seq.load(Ordering::Relaxed) == seq1 {
                    return Some(idx);
                }
            }
            idx = (idx + 1) & mask;
        }
        None
    }

    /// Finds or allocates a slot under `alloc_lock` (cold first-touch path only).
    fn find_or_insert_slot(
        &self,
        uid: u32,
        pkg_id: u32,
        tag_hash: u64,
        meta_key: u32,
    ) -> Option<usize> {
        let _guard = self.alloc_lock.lock().unwrap_or_else(|e| e.into_inner());
        let mask = self.slots.len() - 1;
        let mut idx = (hash_event_key_32(uid, pkg_id, tag_hash, meta_key) as usize) & mask;
        let mut first_tomb: Option<usize> = None;

        for _ in 0..EVENT_MAX_PROBE {
            let slot = &self.slots[idx];
            let s_uid = slot.uid.load(Ordering::Relaxed);
            if s_uid == uid
                && slot.pkg_id.load(Ordering::Relaxed) == pkg_id
                && slot.tag_hash.load(Ordering::Relaxed) == tag_hash
                && (slot.meta.load(Ordering::Relaxed) as u32) == meta_key
            {
                return Some(idx);
            }
            if s_uid == UID_EMPTY {
                let target = first_tomb.unwrap_or(idx);
                self.init_slot_locked(target, uid, pkg_id, tag_hash, meta_key);
                return Some(target);
            }
            if s_uid == UID_TOMBSTONE && first_tomb.is_none() {
                first_tomb = Some(idx);
            }
            idx = (idx + 1) & mask;
        }

        if let Some(target) = first_tomb {
            self.init_slot_locked(target, uid, pkg_id, tag_hash, meta_key);
            return Some(target);
        }
        None
    }

    fn init_slot_locked(&self, idx: usize, uid: u32, pkg_id: u32, tag_hash: u64, meta_key: u32) {
        let slot = &self.slots[idx];
        let seq = slot.seq.load(Ordering::Relaxed);
        slot.seq.store(seq.wrapping_add(1), Ordering::Release);
        fence(Ordering::AcqRel);

        slot.uid.store(uid, Ordering::Relaxed);
        slot.pkg_id.store(pkg_id, Ordering::Relaxed);
        slot.tag_hash.store(tag_hash, Ordering::Relaxed);
        slot.meta.store(meta_key as u64, Ordering::Relaxed);
        slot.last_access_time.store(i64::MIN, Ordering::Relaxed);
        slot.last_reject_time.store(i64::MIN, Ordering::Relaxed);
        slot.last_duration.store(-1, Ordering::Relaxed);
        slot.counts.store(0, Ordering::Relaxed);

        slot.seq.store(seq.wrapping_add(2), Ordering::Release);
    }

    #[inline]
    fn update_slot_access(
        slot: &EventSlot,
        note_time_ms: i64,
        duration_ms: i64,
        count: i32,
        force_overwrite: bool,
    ) {
        if force_overwrite {
            slot.last_access_time.store(note_time_ms, Ordering::Release);
            slot.last_duration.store(duration_ms, Ordering::Release);
        } else {
            // LSE atomic `ldmaxal` on ARMv9.2 (`+lse`)
            let prev = slot.last_access_time.fetch_max(note_time_ms, Ordering::AcqRel);
            if note_time_ms >= prev {
                slot.last_duration.store(duration_ms, Ordering::Release);
            }
        }
        slot.meta.fetch_or(META_HAS_ACCESS, Ordering::Release);
        if count > 0 {
            let c = (count as u64) & 0xFFFF_FFFF;
            slot.counts.fetch_add(c, Ordering::Relaxed);
        }
    }

    #[inline]
    fn update_slot_reject(slot: &EventSlot, note_time_ms: i64, count: i32) {
        // LSE atomic `ldmaxal` on ARMv9.2 (`+lse`)
        let _ = slot.last_reject_time.fetch_max(note_time_ms, Ordering::AcqRel);
        slot.meta.fetch_or(META_HAS_REJECT, Ordering::Release);
        if count > 0 {
            let c = ((count as u64) & 0xFFFF_FFFF) << 32;
            slot.counts.fetch_add(c, Ordering::Relaxed);
        }
    }

    /// Records an access event off-heap. Lock-free on existing slots (99.9%+ of calls).
    #[allow(clippy::too_many_arguments)]
    pub fn record_access(
        &self,
        uid: u32,
        pkg_id: u32,
        tag_hash: u64,
        op: i32,
        uid_state: i32,
        op_flags: i32,
        note_time_ms: i64,
        duration_ms: i64,
        count: i32,
        force_overwrite: bool,
    ) -> i32 {
        if uid >= UID_TOMBSTONE || pkg_id == 0 || op < 0 || (op as usize) >= NUM_OPS {
            return STATUS_INVALID;
        }
        let (Some(s_idx), Some(f_idx)) = (uid_state_to_idx(uid_state), op_flags_to_idx(op_flags))
        else {
            return STATUS_INVALID;
        };
        let meta_key = pack_meta_key(op as u16, s_idx, f_idx);

        if let Some(idx) = self.find_slot_lockfree(uid, pkg_id, tag_hash, meta_key) {
            Self::update_slot_access(
                &self.slots[idx],
                note_time_ms,
                duration_ms,
                count,
                force_overwrite,
            );
            return STATUS_OK;
        }

        match self.find_or_insert_slot(uid, pkg_id, tag_hash, meta_key) {
            Some(idx) => {
                Self::update_slot_access(
                    &self.slots[idx],
                    note_time_ms,
                    duration_ms,
                    count,
                    force_overwrite,
                );
                STATUS_OK
            }
            None => STATUS_FULL,
        }
    }

    /// Records a reject event off-heap. Lock-free on existing slots (99.9%+ of calls).
    #[allow(clippy::too_many_arguments)]
    pub fn record_reject(
        &self,
        uid: u32,
        pkg_id: u32,
        tag_hash: u64,
        op: i32,
        uid_state: i32,
        op_flags: i32,
        note_time_ms: i64,
        count: i32,
    ) -> i32 {
        if uid >= UID_TOMBSTONE || pkg_id == 0 || op < 0 || (op as usize) >= NUM_OPS {
            return STATUS_INVALID;
        }
        let (Some(s_idx), Some(f_idx)) = (uid_state_to_idx(uid_state), op_flags_to_idx(op_flags))
        else {
            return STATUS_INVALID;
        };
        let meta_key = pack_meta_key(op as u16, s_idx, f_idx);

        if let Some(idx) = self.find_slot_lockfree(uid, pkg_id, tag_hash, meta_key) {
            Self::update_slot_reject(&self.slots[idx], note_time_ms, count);
            return STATUS_OK;
        }

        match self.find_or_insert_slot(uid, pkg_id, tag_hash, meta_key) {
            Some(idx) => {
                Self::update_slot_reject(&self.slots[idx], note_time_ms, count);
                STATUS_OK
            }
            None => STATUS_FULL,
        }
    }

    fn read_slot_consistent(&self, idx: usize, s_idx: u8, f_idx: u8) -> Option<FlushedEvent> {
        let slot = &self.slots[idx];
        for _ in 0..4 {
            let seq1 = slot.seq.load(Ordering::Acquire);
            if (seq1 & 1) != 0 {
                continue;
            }
            let meta = slot.meta.load(Ordering::Acquire);
            let has_access = (meta & META_HAS_ACCESS) != 0;
            let has_reject = (meta & META_HAS_REJECT) != 0;
            let access_time = slot.last_access_time.load(Ordering::Relaxed);
            let access_duration = slot.last_duration.load(Ordering::Relaxed);
            let reject_time = slot.last_reject_time.load(Ordering::Relaxed);
            fence(Ordering::Acquire);
            if slot.seq.load(Ordering::Relaxed) == seq1 {
                if !has_access && !has_reject {
                    return None;
                }
                return Some(FlushedEvent {
                    uid_state: idx_to_uid_state(s_idx),
                    op_flags: idx_to_op_flags(f_idx),
                    access_time,
                    access_duration,
                    reject_time,
                    has_access,
                    has_reject,
                });
            }
        }
        None
    }

    /// Flushes all buckets set in `bucket_mask` for `(uid, pkg_id, tag_hash, op)`.
    /// Writes 5 `i64`s per entry into `out_packed`:
    /// `[((uid_state as i64) << 32) | (op_flags as i64), access_time, access_duration, reject_time, presence_bits]`
    /// where `presence_bits`: bit 0 = has_access, bit 1 = has_reject.
    /// Returns the number of flushed entries.
    #[allow(clippy::too_many_arguments)]
    pub fn flush_events(
        &self,
        uid: u32,
        pkg_id: u32,
        tag_hash: u64,
        op: i32,
        bucket_mask: u64,
        out_packed: &mut [i64],
    ) -> usize {
        if uid >= UID_TOMBSTONE || pkg_id == 0 || op < 0 || (op as usize) >= NUM_OPS {
            return 0;
        }
        let max_entries = out_packed.len() / 5;
        let mut mask = bucket_mask & ((1u64 << MAX_BUCKETS_PER_ATTR) - 1);
        let mut written = 0usize;

        while mask != 0 && written < max_entries {
            let bit = mask.trailing_zeros();
            mask &= mask - 1;
            let s_idx = (bit / (NUM_OP_FLAG_BUCKETS as u32)) as u8;
            let f_idx = (bit % (NUM_OP_FLAG_BUCKETS as u32)) as u8;
            let meta_key = pack_meta_key(op as u16, s_idx, f_idx);

            if let Some(idx) = self.find_slot_lockfree(uid, pkg_id, tag_hash, meta_key) {
                if let Some(ev) = self.read_slot_consistent(idx, s_idx, f_idx) {
                    let base = written * 5;
                    out_packed[base] =
                        ((ev.uid_state as i64) << 32) | ((ev.op_flags as u32) as i64);
                    out_packed[base + 1] = ev.access_time;
                    out_packed[base + 2] = ev.access_duration;
                    out_packed[base + 3] = ev.reject_time;
                    out_packed[base + 4] =
                        (if ev.has_access { 1 } else { 0 }) | (if ev.has_reject { 2 } else { 0 });
                    written += 1;
                }
            }
        }
        written
    }

    /// Merges all events from `src_tag_hash` (`src_bucket_mask`) into `dst_tag_hash`,
    /// retaining the newer timestamp for each bucket (matches `AttributedOp.add()`).
    #[allow(clippy::too_many_arguments)]
    pub fn merge_events(
        &self,
        uid: u32,
        pkg_id: u32,
        dst_tag_hash: u64,
        mut dst_bucket_mask: u64,
        src_tag_hash: u64,
        src_bucket_mask: u64,
        op: i32,
    ) -> u64 {
        if uid >= UID_TOMBSTONE || pkg_id == 0 || op < 0 || (op as usize) >= NUM_OPS {
            return dst_bucket_mask;
        }
        let mut mask = src_bucket_mask & ((1u64 << MAX_BUCKETS_PER_ATTR) - 1);
        while mask != 0 {
            let bit = mask.trailing_zeros();
            mask &= mask - 1;
            let s_idx = (bit / (NUM_OP_FLAG_BUCKETS as u32)) as u8;
            let f_idx = (bit % (NUM_OP_FLAG_BUCKETS as u32)) as u8;
            let meta_key = pack_meta_key(op as u16, s_idx, f_idx);

            if let Some(src_idx) = self.find_slot_lockfree(uid, pkg_id, src_tag_hash, meta_key) {
                if let Some(ev) = self.read_slot_consistent(src_idx, s_idx, f_idx) {
                    let mut ok = true;
                    if ev.has_access {
                        if self.record_access(
                            uid,
                            pkg_id,
                            dst_tag_hash,
                            op,
                            ev.uid_state,
                            ev.op_flags,
                            ev.access_time,
                            ev.access_duration,
                            0,
                            false,
                        ) != STATUS_OK
                        {
                            ok = false;
                        }
                    }
                    if ev.has_reject {
                        if self.record_reject(
                            uid,
                            pkg_id,
                            dst_tag_hash,
                            op,
                            ev.uid_state,
                            ev.op_flags,
                            ev.reject_time,
                            0,
                        ) != STATUS_OK
                        {
                            ok = false;
                        }
                    }
                    if ok {
                        dst_bucket_mask |= 1u64 << bit;
                    }
                }
            }
        }
        dst_bucket_mask
    }

    /// Evicts all event slots belonging to `(uid, pkg_id)` (called on package removal).
    pub fn evict_pkg(&self, uid: u32, pkg_id: u32) {
        if uid >= UID_TOMBSTONE || pkg_id == 0 {
            return;
        }
        let _guard = self.alloc_lock.lock().unwrap_or_else(|e| e.into_inner());
        for slot in self.slots.iter() {
            if slot.uid.load(Ordering::Relaxed) == uid
                && slot.pkg_id.load(Ordering::Relaxed) == pkg_id
            {
                let seq = slot.seq.load(Ordering::Relaxed);
                slot.seq.store(seq.wrapping_add(1), Ordering::Release);
                fence(Ordering::AcqRel);
                slot.uid.store(UID_TOMBSTONE, Ordering::Relaxed);
                slot.meta.store(0, Ordering::Relaxed);
                slot.seq.store(seq.wrapping_add(2), Ordering::Release);
            }
        }
    }

    /// Evicts all event slots belonging to `uid` (called on UID / user removal).
    pub fn evict_uid(&self, uid: u32) {
        if uid >= UID_TOMBSTONE {
            return;
        }
        let _guard = self.alloc_lock.lock().unwrap_or_else(|e| e.into_inner());
        for slot in self.slots.iter() {
            if slot.uid.load(Ordering::Relaxed) == uid {
                let seq = slot.seq.load(Ordering::Relaxed);
                slot.seq.store(seq.wrapping_add(1), Ordering::Release);
                fence(Ordering::AcqRel);
                slot.uid.store(UID_TOMBSTONE, Ordering::Relaxed);
                slot.meta.store(0, Ordering::Relaxed);
                slot.seq.store(seq.wrapping_add(2), Ordering::Release);
            }
        }
    }
}

impl Default for EventRing {
    fn default() -> Self {
        Self::new()
    }
}
