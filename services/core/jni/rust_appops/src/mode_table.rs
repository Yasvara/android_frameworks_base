// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

//! Off-heap lock-free / seqlock AppOps mode table & verified-package cache.
//!
//! Hot read paths (`check_uid_mode`, `check_pkg_mode`, `check_op`, `verify_cache_check`,
//! `is_op_restricted`) are 100% wait-free: zero mutexes, zero heap allocations,
//! cache-line-aligned (`#[repr(C, align(64))]`) open-addressed tables, HW CRC32C hashing,
//! and NEON 128-bit collision verification against an immutable append-only UTF-8 arena.

use core::cell::UnsafeCell;
use core::sync::atomic::{fence, AtomicU32, AtomicU64, AtomicU8, Ordering};
use std::sync::Mutex;

use crate::hash::{
    are_all_modes_default_96, bytes_eq, fill_96_bytes, hash_str_64, hash_uid_32,
    hash_uid_bytes_64, hash_uid_pkg_tag_64, reset_resettable_96,
};

pub const NUM_OPS: usize = 183;
pub const MODE_WORDS: usize = 12; // 12 * 16 = 192 4-bit nibbles (96 bytes)

pub const MODE_ALLOWED: i32 = 0;
pub const MODE_IGNORED: i32 = 1;
pub const MODE_ERRORED: i32 = 2;
pub const MODE_DEFAULT: i32 = 3;
pub const MODE_FOREGROUND: i32 = 4;
pub const MODE_MISS: i32 = -1;

const NIBBLE_UNSET: u64 = 0xF;
const WORD_ALL_UNSET: u64 = 0xFFFF_FFFF_FFFF_FFFF;

const UID_TABLE_CAP: usize = 2048; // Power of 2; 2048 * 128B = 256 KiB
const PKG_TABLE_CAP: usize = 2048; // Power of 2; 2048 * 128B = 256 KiB
const VERIFY_TABLE_CAP: usize = 4096; // Power of 2; 4096 * 64B = 256 KiB
const INTERN_TABLE_CAP: usize = 4096; // Power of 2; string interning for pkg + tag arena
const MAX_PROBE: usize = 16;

// Append-only immutable UTF-8 slab: 512 KiB (< 1 MiB so 20-bit offset fits cleanly).
const STR_ARENA_CAP: usize = 512 * 1024;
const MAX_INTERNED_STR_LEN: usize = 4095; // 12-bit length

#[inline(always)]
fn pack_slice(off: u32, len: u16) -> u32 {
    debug_assert!((off as usize) < (1 << 20));
    debug_assert!((len as usize) <= MAX_INTERNED_STR_LEN);
    (off & 0x000F_FFFF) | (((len as u32) & 0x0FFF) << 20)
}

#[inline(always)]
fn unpack_slice(packed: u32) -> (usize, usize) {
    ((packed & 0x000F_FFFF) as usize, ((packed >> 20) & 0x0FFF) as usize)
}

/// Cache-line-aligned (128B = 2 cache lines) UID mode slot.
#[repr(C, align(64))]
struct UidModeSlot {
    seq: AtomicU64,
    epoch: AtomicU64,
    uid: AtomicU32,
    _pad: [u32; 3],
    modes: [AtomicU64; MODE_WORDS],
}

const _: () = assert!(core::mem::size_of::<UidModeSlot>() == 128);

impl UidModeSlot {
    fn new_empty() -> Self {
        Self {
            seq: AtomicU64::new(0),
            epoch: AtomicU64::new(0),
            uid: AtomicU32::new(u32::MAX),
            _pad: [0; 3],
            modes: core::array::from_fn(|_| AtomicU64::new(WORD_ALL_UNSET)),
        }
    }
}

/// Cache-line-aligned (128B = 2 cache lines) `(uid/userId, packageName)` mode slot.
#[repr(C, align(64))]
struct PkgModeSlot {
    seq: AtomicU64,
    epoch: AtomicU64,
    pkg_hash: AtomicU64,
    uid: AtomicU32,
    pkg_slice: AtomicU32, // 20-bit off | 12-bit len into immutable StrArena
    modes: [AtomicU64; MODE_WORDS],
}

const _: () = assert!(core::mem::size_of::<PkgModeSlot>() == 128);

impl PkgModeSlot {
    fn new_empty() -> Self {
        Self {
            seq: AtomicU64::new(0),
            epoch: AtomicU64::new(0),
            pkg_hash: AtomicU64::new(0),
            uid: AtomicU32::new(u32::MAX),
            pkg_slice: AtomicU32::new(0),
            modes: core::array::from_fn(|_| AtomicU64::new(WORD_ALL_UNSET)),
        }
    }
}

/// Cache-line-aligned (64B = 1 cache line) verified `(uid, pkg, attrTag)` cache slot.
#[repr(C, align(64))]
struct VerifySlot {
    seq: AtomicU64,
    epoch: AtomicU64,
    key_hash: AtomicU64,
    uid: AtomicU32,
    pkg_slice: AtomicU32,
    tag_slice: AtomicU32,
    flags: AtomicU32,
    _pad: [u32; 6],
}

const _: () = assert!(core::mem::size_of::<VerifySlot>() == 64);

impl VerifySlot {
    fn new_empty() -> Self {
        Self {
            seq: AtomicU64::new(0),
            epoch: AtomicU64::new(0),
            key_hash: AtomicU64::new(0),
            uid: AtomicU32::new(u32::MAX),
            pkg_slice: AtomicU32::new(0),
            tag_slice: AtomicU32::new(0),
            flags: AtomicU32::new(0),
            _pad: [0; 6],
        }
    }
}

/// Atomic wait-free interner slot mapping string bytes to immutable arena slice + dense `id`.
///
/// Append-only: once `id` is published via `Release` store (`id >= 1`), `hash`, `slice`, `id`,
/// and the referenced bytes in `AppendOnlyArena` are immutable forever, enabling wait-free
/// readers with `Acquire` loads and zero mutex acquisitions.
#[repr(C, align(16))]
struct InternSlot {
    hash: AtomicU64,
    slice: AtomicU32,
    id: AtomicU32, // 0 = empty, >= 1 = published dense id
}

impl InternSlot {
    fn new_empty() -> Self {
        Self {
            hash: AtomicU64::new(0),
            slice: AtomicU32::new(0),
            id: AtomicU32::new(0),
        }
    }
}

/// Immutable-once-published append-only UTF-8 byte slab.
///
/// Writers hold `ModeTable::write_lock` before advancing `len` and copying bytes into
/// `buf[old_len..new_len]`. Published slices `[0..committed]` are NEVER modified or freed,
/// allowing wait-free readers to run NEON `vld1q_u8` directly with zero data races.
struct AppendOnlyArena {
    buf: Box<[UnsafeCell<u8>]>,
    committed: AtomicU32,
}

// SAFETY: Writers are strictly serialized by `ModeTable::write_lock` and only write to indices
// `>= committed` before publishing via `Release` store. Wait-free readers only access ranges
// `< committed` that were obtained via `Acquire` synchronization and are immutable forever.
unsafe impl Sync for AppendOnlyArena {}

// SAFETY: `AppendOnlyArena` owns an exclusive boxed byte buffer and atomic length cursor.
unsafe impl Send for AppendOnlyArena {}

impl AppendOnlyArena {
    fn new(cap: usize) -> Self {
        let mut v = Vec::with_capacity(cap);
        for _ in 0..cap {
            v.push(UnsafeCell::new(0u8));
        }
        Self {
            buf: v.into_boxed_slice(),
            committed: AtomicU32::new(0),
        }
    }

    /// Appends `bytes` into the immutable arena. Caller MUST hold `write_lock`.
    unsafe fn append_locked(&self, bytes: &[u8]) -> Option<(u32, u16)> {
        let len = bytes.len();
        if len > MAX_INTERNED_STR_LEN {
            return None;
        }
        let cur = self.committed.load(Ordering::Relaxed) as usize;
        let end = cur.checked_add(len)?;
        if end > self.buf.len() {
            return None;
        }
        let dst = self.buf[cur].get();
        // SAFETY: Caller holds `write_lock`; indices `cur..end` have never been published.
        unsafe {
            core::ptr::copy_nonoverlapping(bytes.as_ptr(), dst, len);
        }
        self.committed.store(end as u32, Ordering::Release);
        Some((cur as u32, len as u16))
    }

    /// Reads an already-published immutable slice `[off..off+len]`.
    #[inline(always)]
    unsafe fn slice_published(&self, off: usize, len: usize) -> &[u8] {
        let limit = self.committed.load(Ordering::Acquire) as usize;
        if off.saturating_add(len) > limit {
            return &[];
        }
        let ptr = self.buf[off].get() as *const u8;
        // SAFETY: `off + len <= limit <= self.buf.len()` and bytes `< limit` are immutable.
        unsafe { core::slice::from_raw_parts(ptr, len) }
    }
}

struct InternWriterState {
    next_id: u32,
}

impl InternWriterState {
    const fn new() -> Self {
        Self { next_id: 1 }
    }
}

/// Complete wait-free off-heap AppOps mode & package verification engine.
pub struct ModeTable {
    global_epoch: AtomicU64,
    restriction_mask: [AtomicU64; 3], // 192-bit global+user restriction bitmask
    default_modes: [AtomicU8; 192],   // Per-op default mode (0..4); 3 = MODE_DEFAULT
    default_nibbles: [AtomicU8; 96],  // Packed 4-bit nibbles matching `modes` layout
    resettable_mask: [AtomicU8; 96],  // Packed nibble bitmask (0x0F/0xF0) where opAllowsReset
    uid_slots: Box<[UidModeSlot]>,
    pkg_slots: Box<[PkgModeSlot]>,
    verify_slots: Box<[VerifySlot]>,
    intern_slots: Box<[InternSlot]>,
    str_arena: AppendOnlyArena,
    write_lock: Mutex<InternWriterState>,
}

impl ModeTable {
    pub fn new() -> Self {
        let mut uid_vec = Vec::with_capacity(UID_TABLE_CAP);
        for _ in 0..UID_TABLE_CAP {
            uid_vec.push(UidModeSlot::new_empty());
        }
        let mut pkg_vec = Vec::with_capacity(PKG_TABLE_CAP);
        for _ in 0..PKG_TABLE_CAP {
            pkg_vec.push(PkgModeSlot::new_empty());
        }
        let mut ver_vec = Vec::with_capacity(VERIFY_TABLE_CAP);
        for _ in 0..VERIFY_TABLE_CAP {
            ver_vec.push(VerifySlot::new_empty());
        }
        let mut intern_vec = Vec::with_capacity(INTERN_TABLE_CAP);
        for _ in 0..INTERN_TABLE_CAP {
            intern_vec.push(InternSlot::new_empty());
        }

        // Default fallback: MODE_ALLOWED (0) until Java populates exact AppOpsManager.opToDefaultMode.
        let default_modes = core::array::from_fn(|_| AtomicU8::new(MODE_DEFAULT as u8));
        let default_nibbles = core::array::from_fn(|_| AtomicU8::new(0x33));
        let resettable_mask = core::array::from_fn(|_| AtomicU8::new(0xFF));

        Self {
            global_epoch: AtomicU64::new(1),
            restriction_mask: [AtomicU64::new(0), AtomicU64::new(0), AtomicU64::new(0)],
            default_modes,
            default_nibbles,
            resettable_mask,
            uid_slots: uid_vec.into_boxed_slice(),
            pkg_slots: pkg_vec.into_boxed_slice(),
            verify_slots: ver_vec.into_boxed_slice(),
            intern_slots: intern_vec.into_boxed_slice(),
            str_arena: AppendOnlyArena::new(STR_ARENA_CAP),
            write_lock: Mutex::new(InternWriterState::new()),
        }
    }

    /// 100% wait-free probe of the append-only string interning table.
    #[inline]
    fn lookup_interned(&self, bytes: &[u8]) -> Option<(u32, u16, u32)> {
        let h = hash_str_64(bytes);
        let mask = self.intern_slots.len() - 1;
        let mut idx = (h as usize) & mask;
        for _ in 0..self.intern_slots.len() {
            let slot = &self.intern_slots[idx];
            let id = slot.id.load(Ordering::Acquire);
            if id == 0 {
                return None;
            }
            if slot.hash.load(Ordering::Relaxed) == h {
                let (off, len) = unpack_slice(slot.slice.load(Ordering::Relaxed));
                if len == bytes.len() {
                    // SAFETY: Published via Release store on `slot.id` after arena append.
                    let existing = unsafe { self.str_arena.slice_published(off, len) };
                    if bytes_eq(existing, bytes) {
                        return Some((off as u32, len as u16, id));
                    }
                }
            }
            idx = (idx + 1) & mask;
        }
        None
    }

    /// Cold-path intern insert; caller MUST hold `self.write_lock`.
    fn intern_locked(
        &self,
        writer: &mut InternWriterState,
        bytes: &[u8],
    ) -> Option<(u32, u16, u32)> {
        if bytes.len() > MAX_INTERNED_STR_LEN {
            return None;
        }
        let h = hash_str_64(bytes);
        let mask = self.intern_slots.len() - 1;
        let mut idx = (h as usize) & mask;
        for _ in 0..self.intern_slots.len() {
            let slot = &self.intern_slots[idx];
            let id = slot.id.load(Ordering::Relaxed);
            if id == 0 {
                // SAFETY: Caller holds `write_lock`.
                let (off, len) = unsafe { self.str_arena.append_locked(bytes)? };
                let assigned = writer.next_id;
                writer.next_id = writer.next_id.saturating_add(1);
                slot.hash.store(h, Ordering::Relaxed);
                slot.slice.store(pack_slice(off, len), Ordering::Relaxed);
                slot.id.store(assigned, Ordering::Release);
                return Some((off, len, assigned));
            }
            if slot.hash.load(Ordering::Relaxed) == h {
                let (off, len) = unpack_slice(slot.slice.load(Ordering::Relaxed));
                if len == bytes.len() {
                    // SAFETY: Published immutable slice in `str_arena`.
                    let existing = unsafe { self.str_arena.slice_published(off, len) };
                    if bytes_eq(existing, bytes) {
                        return Some((off as u32, len as u16, id));
                    }
                }
            }
            idx = (idx + 1) & mask;
        }
        None
    }

    #[inline(always)]
    pub fn get_epoch(&self) -> u64 {
        self.global_epoch.load(Ordering::Acquire)
    }

    /// Atomically advances `global_epoch`, logically invalidating all cached mode & verify slots
    /// in O(1) without scanning tables. Serialized with writers so no stale fill can race.
    pub fn bump_epoch(&self) -> u64 {
        let _guard = self.write_lock.lock().unwrap_or_else(|e| e.into_inner());
        let prev = self.global_epoch.fetch_add(1, Ordering::AcqRel);
        prev + 1
    }

    pub fn set_default_modes(&self, defaults: &[u8]) {
        let _guard = self.write_lock.lock().unwrap_or_else(|e| e.into_inner());
        let count = defaults.len().min(NUM_OPS);
        for (i, &m) in defaults.iter().take(count).enumerate() {
            let clamped = if m <= 4 { m } else { MODE_DEFAULT as u8 };
            self.default_modes[i].store(clamped, Ordering::Release);
        }
        for byte_idx in 0..96 {
            let lo = self.default_modes[byte_idx * 2].load(Ordering::Relaxed) & 0x0F;
            let hi = self.default_modes[byte_idx * 2 + 1].load(Ordering::Relaxed) & 0x0F;
            self.default_nibbles[byte_idx].store(lo | (hi << 4), Ordering::Release);
        }
    }

    pub fn set_resettable_ops(&self, resettable: &[u8]) {
        let _guard = self.write_lock.lock().unwrap_or_else(|e| e.into_inner());
        let mut packed = [0u8; 96];
        let count = resettable.len().min(NUM_OPS);
        for (op, &flag) in resettable.iter().take(count).enumerate() {
            if flag != 0 {
                let byte_idx = op >> 1;
                if (op & 1) == 0 {
                    packed[byte_idx] |= 0x0F;
                } else {
                    packed[byte_idx] |= 0xF0;
                }
            }
        }
        for (i, &b) in packed.iter().enumerate() {
            self.resettable_mask[i].store(b, Ordering::Release);
        }
    }

    #[inline(always)]
    pub fn default_mode(&self, op: usize) -> i32 {
        if op < NUM_OPS {
            self.default_modes[op].load(Ordering::Acquire) as i32
        } else {
            MODE_DEFAULT
        }
    }

    #[inline]
    pub fn set_restriction_mask(&self, m0: u64, m1: u64, m2: u64) {
        self.restriction_mask[0].store(m0, Ordering::Release);
        self.restriction_mask[1].store(m1, Ordering::Release);
        self.restriction_mask[2].store(m2, Ordering::Release);
    }

    /// 100% wait-free per-op global+user restriction check.
    #[inline(always)]
    pub fn is_op_restricted(&self, op: i32) -> bool {
        if op < 0 || (op as usize) >= NUM_OPS {
            return true;
        }
        let u = op as usize;
        let word = self.restriction_mask[u >> 6].load(Ordering::Acquire);
        ((word >> (u & 63)) & 1) != 0
    }

    /// Interns a package string into the immutable append-only arena and returns its dense
    /// `pkg_id >= 1` (0 on failure).
    ///
    /// Wait-free fast path: already-interned strings return immediately via atomic `Acquire`
    /// probe + HW CRC32C + NEON equality without touching `write_lock`.
    pub fn intern_pkg(&self, pkg: &[u8]) -> u32 {
        if pkg.is_empty() || pkg.len() > MAX_INTERNED_STR_LEN {
            return 0;
        }
        if let Some((_, _, id)) = self.lookup_interned(pkg) {
            return id;
        }
        let mut guard = self.write_lock.lock().unwrap_or_else(|e| e.into_inner());
        self.intern_locked(&mut guard, pkg).map_or(0, |(_, _, id)| id)
    }

    /// 100% wait-free UID mode lookup. Returns `0..=4` on hit, `MODE_MISS (-1)` on miss.
    #[inline]
    pub fn check_uid_mode(&self, uid: u32, op: i32) -> i32 {
        if op < 0 || (op as usize) >= NUM_OPS {
            return MODE_MISS;
        }
        let op_u = op as usize;
        let word_idx = op_u >> 4;
        let shift = (op_u & 15) << 2;

        let g0 = self.global_epoch.load(Ordering::Acquire);
        let mask = self.uid_slots.len() - 1;
        let mut idx = (hash_uid_32(uid) as usize) & mask;

        for _ in 0..MAX_PROBE {
            let slot = &self.uid_slots[idx];
            let seq1 = slot.seq.load(Ordering::Acquire);
            if (seq1 & 1) != 0 {
                return MODE_MISS;
            }
            let s_epoch = slot.epoch.load(Ordering::Relaxed);
            if s_epoch != g0 {
                return MODE_MISS;
            }
            if slot.uid.load(Ordering::Relaxed) == uid {
                let word = slot.modes[word_idx].load(Ordering::Acquire);
                let nibble = ((word >> shift) & 0xF) as i32;
                fence(Ordering::Acquire);
                let seq2 = slot.seq.load(Ordering::Relaxed);
                let g1 = self.global_epoch.load(Ordering::Relaxed);
                if seq1 == seq2 && g0 == g1 && nibble <= MODE_FOREGROUND {
                    return nibble;
                }
                return MODE_MISS;
            }
            idx = (idx + 1) & mask;
        }
        MODE_MISS
    }

    /// 100% wait-free `(uid/userId, pkg)` mode lookup with HW CRC32C hash + NEON 128-bit
    /// secondary collision check against the immutable UTF-8 package arena.
    #[inline]
    pub fn check_pkg_mode(&self, user_or_uid: u32, pkg: &[u8], op: i32) -> i32 {
        if op < 0 || (op as usize) >= NUM_OPS || pkg.is_empty() || pkg.len() > MAX_INTERNED_STR_LEN
        {
            return MODE_MISS;
        }
        let op_u = op as usize;
        let word_idx = op_u >> 4;
        let shift = (op_u & 15) << 2;

        let g0 = self.global_epoch.load(Ordering::Acquire);
        let pkg_hash = hash_uid_bytes_64(user_or_uid, pkg);
        let mask = self.pkg_slots.len() - 1;
        let mut idx = (pkg_hash as usize) & mask;

        for _ in 0..MAX_PROBE {
            let slot = &self.pkg_slots[idx];
            let seq1 = slot.seq.load(Ordering::Acquire);
            if (seq1 & 1) != 0 {
                return MODE_MISS;
            }
            let s_epoch = slot.epoch.load(Ordering::Relaxed);
            if s_epoch != g0 {
                return MODE_MISS;
            }
            if slot.uid.load(Ordering::Relaxed) == user_or_uid
                && slot.pkg_hash.load(Ordering::Relaxed) == pkg_hash
            {
                let (off, len) = unpack_slice(slot.pkg_slice.load(Ordering::Relaxed));
                if len == pkg.len() {
                    // SAFETY: `off..off+len` in `str_arena` is immutable once published.
                    let stored = unsafe { self.str_arena.slice_published(off, len) };
                    if bytes_eq(stored, pkg) {
                        let word = slot.modes[word_idx].load(Ordering::Acquire);
                        let nibble = ((word >> shift) & 0xF) as i32;
                        fence(Ordering::Acquire);
                        let seq2 = slot.seq.load(Ordering::Relaxed);
                        let g1 = self.global_epoch.load(Ordering::Relaxed);
                        if seq1 == seq2 && g0 == g1 && nibble <= MODE_FOREGROUND {
                            return nibble;
                        }
                        return MODE_MISS;
                    }
                }
            }
            idx = (idx + 1) & mask;
        }
        MODE_MISS
    }

    /// 100% wait-free combined `checkOp`: checks UID mode first; if non-default, returns UID mode;
    /// otherwise checks package mode keyed by `(user_id, pkg)`.
    #[inline]
    pub fn check_op(&self, uid: u32, user_id: u32, pkg: &[u8], switch_op: i32) -> i32 {
        let uid_mode = self.check_uid_mode(uid, switch_op);
        if uid_mode < 0 {
            return MODE_MISS;
        }
        if uid_mode != self.default_mode(switch_op as usize) {
            return uid_mode;
        }
        self.check_pkg_mode(user_id, pkg, switch_op)
    }

    #[inline]
    fn write_nibble_atomic(modes: &[AtomicU64; MODE_WORDS], op: usize, nibble: u64) {
        let word_idx = op >> 4;
        let shift = (op & 15) << 2;
        let mask = !(0xFu64 << shift);
        let val = (nibble & 0xF) << shift;
        let cur = modes[word_idx].load(Ordering::Relaxed);
        modes[word_idx].store((cur & mask) | val, Ordering::Release);
    }

    #[inline]
    fn read_modes_96(modes: &[AtomicU64; MODE_WORDS]) -> [u8; 96] {
        let mut out = [0u8; 96];
        for (i, w) in modes.iter().enumerate() {
            let bytes = w.load(Ordering::Relaxed).to_le_bytes();
            out[i * 8..(i + 1) * 8].copy_from_slice(&bytes);
        }
        out
    }

    #[inline]
    fn write_modes_96(modes: &[AtomicU64; MODE_WORDS], src: &[u8; 96]) {
        for (i, w) in modes.iter().enumerate() {
            let mut bytes = [0u8; 8];
            bytes.copy_from_slice(&src[i * 8..(i + 1) * 8]);
            w.store(u64::from_le_bytes(bytes), Ordering::Release);
        }
    }

    fn read_defaults_96(&self) -> [u8; 96] {
        let mut out = [0u8; 96];
        for (i, b) in self.default_nibbles.iter().enumerate() {
            out[i] = b.load(Ordering::Relaxed);
        }
        out
    }

    fn read_reset_mask_96(&self) -> [u8; 96] {
        let mut out = [0u8; 96];
        for (i, b) in self.resettable_mask.iter().enumerate() {
            out[i] = b.load(Ordering::Relaxed);
        }
        out
    }

    fn put_uid_mode_locked(&self, uid: u32, op: usize, mode: u64, epoch: u64) {
        let mask = self.uid_slots.len() - 1;
        let mut idx = (hash_uid_32(uid) as usize) & mask;
        for _ in 0..MAX_PROBE {
            let slot = &self.uid_slots[idx];
            let s_epoch = slot.epoch.load(Ordering::Relaxed);
            if s_epoch == epoch && slot.uid.load(Ordering::Relaxed) == uid {
                Self::write_nibble_atomic(&slot.modes, op, mode);
                return;
            }
            if s_epoch != epoch {
                // Reclaim stale/empty slot under seqlock.
                let seq = slot.seq.load(Ordering::Relaxed);
                slot.seq.store(seq.wrapping_add(1), Ordering::Release);
                fence(Ordering::AcqRel);

                let mut buf = [0u8; 96];
                fill_96_bytes(&mut buf, 0xFF);
                Self::write_modes_96(&slot.modes, &buf);
                Self::write_nibble_atomic(&slot.modes, op, mode);
                slot.uid.store(uid, Ordering::Relaxed);
                slot.epoch.store(epoch, Ordering::Relaxed);

                slot.seq.store(seq.wrapping_add(2), Ordering::Release);
                return;
            }
            idx = (idx + 1) & mask;
        }
    }

    /// Epoch-guarded UID cache insert (silently drops if epoch changed during Java compute).
    pub fn put_uid_mode_if_epoch(&self, uid: u32, op: i32, mode: i32, expected_epoch: u64) {
        if op < 0 || (op as usize) >= NUM_OPS || !(0..=MODE_FOREGROUND).contains(&mode) {
            return;
        }
        let _guard = self.write_lock.lock().unwrap_or_else(|e| e.into_inner());
        let cur_epoch = self.global_epoch.load(Ordering::Acquire);
        if cur_epoch != expected_epoch {
            return;
        }
        self.put_uid_mode_locked(uid, op as usize, mode as u64, cur_epoch);
    }

    /// Direct UID mode set in the current epoch.
    pub fn set_uid_mode(&self, uid: u32, op: i32, mode: i32) {
        if op < 0 || (op as usize) >= NUM_OPS || !(0..=MODE_FOREGROUND).contains(&mode) {
            return;
        }
        let _guard = self.write_lock.lock().unwrap_or_else(|e| e.into_inner());
        let cur_epoch = self.global_epoch.load(Ordering::Acquire);
        self.put_uid_mode_locked(uid, op as usize, mode as u64, cur_epoch);
    }

    fn put_pkg_mode_locked(
        &self,
        intern: &mut InternWriterState,
        user_or_uid: u32,
        pkg: &[u8],
        op: usize,
        mode: u64,
        epoch: u64,
    ) {
        let pkg_hash = hash_uid_bytes_64(user_or_uid, pkg);
        let mask = self.pkg_slots.len() - 1;
        let mut idx = (pkg_hash as usize) & mask;
        for _ in 0..MAX_PROBE {
            let slot = &self.pkg_slots[idx];
            let s_epoch = slot.epoch.load(Ordering::Relaxed);
            if s_epoch == epoch
                && slot.uid.load(Ordering::Relaxed) == user_or_uid
                && slot.pkg_hash.load(Ordering::Relaxed) == pkg_hash
            {
                let (off, len) = unpack_slice(slot.pkg_slice.load(Ordering::Relaxed));
                // SAFETY: Published immutable slice.
                let existing = unsafe { self.str_arena.slice_published(off, len) };
                if bytes_eq(existing, pkg) {
                    Self::write_nibble_atomic(&slot.modes, op, mode);
                    return;
                }
            }
            if s_epoch != epoch {
                let Some((off, len, _id)) = self.intern_locked(intern, pkg) else {
                    return;
                };
                let seq = slot.seq.load(Ordering::Relaxed);
                slot.seq.store(seq.wrapping_add(1), Ordering::Release);
                fence(Ordering::AcqRel);

                let mut buf = [0u8; 96];
                fill_96_bytes(&mut buf, 0xFF);
                Self::write_modes_96(&slot.modes, &buf);
                Self::write_nibble_atomic(&slot.modes, op, mode);
                slot.uid.store(user_or_uid, Ordering::Relaxed);
                slot.pkg_hash.store(pkg_hash, Ordering::Relaxed);
                slot.pkg_slice.store(pack_slice(off, len), Ordering::Relaxed);
                slot.epoch.store(epoch, Ordering::Relaxed);

                slot.seq.store(seq.wrapping_add(2), Ordering::Release);
                return;
            }
            idx = (idx + 1) & mask;
        }
    }

    /// Epoch-guarded package mode cache insert.
    pub fn put_pkg_mode_if_epoch(
        &self,
        user_or_uid: u32,
        pkg: &[u8],
        op: i32,
        mode: i32,
        expected_epoch: u64,
    ) {
        if op < 0
            || (op as usize) >= NUM_OPS
            || !(0..=MODE_FOREGROUND).contains(&mode)
            || pkg.is_empty()
            || pkg.len() > MAX_INTERNED_STR_LEN
        {
            return;
        }
        let mut guard = self.write_lock.lock().unwrap_or_else(|e| e.into_inner());
        let cur_epoch = self.global_epoch.load(Ordering::Acquire);
        if cur_epoch != expected_epoch {
            return;
        }
        self.put_pkg_mode_locked(&mut guard, user_or_uid, pkg, op as usize, mode as u64, cur_epoch);
    }

    /// Direct package mode set in the current epoch.
    pub fn set_pkg_mode(&self, user_or_uid: u32, pkg: &[u8], op: i32, mode: i32) {
        if op < 0
            || (op as usize) >= NUM_OPS
            || !(0..=MODE_FOREGROUND).contains(&mode)
            || pkg.is_empty()
            || pkg.len() > MAX_INTERNED_STR_LEN
        {
            return;
        }
        let mut guard = self.write_lock.lock().unwrap_or_else(|e| e.into_inner());
        let cur_epoch = self.global_epoch.load(Ordering::Acquire);
        self.put_pkg_mode_locked(&mut guard, user_or_uid, pkg, op as usize, mode as u64, cur_epoch);
    }

    /// NEON-accelerated bulk clear of all cached modes for `uid` (preserves open-addressing chains).
    pub fn remove_uid(&self, uid: u32) {
        let _guard = self.write_lock.lock().unwrap_or_else(|e| e.into_inner());
        let cur_epoch = self.global_epoch.load(Ordering::Acquire);
        let mask = self.uid_slots.len() - 1;
        let mut idx = (hash_uid_32(uid) as usize) & mask;
        for _ in 0..MAX_PROBE {
            let slot = &self.uid_slots[idx];
            if slot.epoch.load(Ordering::Relaxed) != cur_epoch {
                break;
            }
            if slot.uid.load(Ordering::Relaxed) == uid {
                let mut buf = [0u8; 96];
                fill_96_bytes(&mut buf, 0xFF);
                let seq = slot.seq.load(Ordering::Relaxed);
                slot.seq.store(seq.wrapping_add(1), Ordering::Release);
                fence(Ordering::AcqRel);
                Self::write_modes_96(&slot.modes, &buf);
                slot.seq.store(seq.wrapping_add(2), Ordering::Release);
                break;
            }
            idx = (idx + 1) & mask;
        }
        // Also clear any verify-cache entries for `uid`.
        self.invalidate_verify_uid_locked(uid, cur_epoch);
    }

    /// NEON-accelerated bulk clear of all cached modes for `(user_or_uid, pkg)`.
    pub fn remove_pkg(&self, user_or_uid: u32, pkg: &[u8]) {
        if pkg.is_empty() || pkg.len() > MAX_INTERNED_STR_LEN {
            return;
        }
        let _guard = self.write_lock.lock().unwrap_or_else(|e| e.into_inner());
        let cur_epoch = self.global_epoch.load(Ordering::Acquire);
        let pkg_hash = hash_uid_bytes_64(user_or_uid, pkg);
        let mask = self.pkg_slots.len() - 1;
        let mut idx = (pkg_hash as usize) & mask;
        for _ in 0..MAX_PROBE {
            let slot = &self.pkg_slots[idx];
            if slot.epoch.load(Ordering::Relaxed) != cur_epoch {
                break;
            }
            if slot.uid.load(Ordering::Relaxed) == user_or_uid
                && slot.pkg_hash.load(Ordering::Relaxed) == pkg_hash
            {
                let (off, len) = unpack_slice(slot.pkg_slice.load(Ordering::Relaxed));
                // SAFETY: Published immutable slice.
                let existing = unsafe { self.str_arena.slice_published(off, len) };
                if bytes_eq(existing, pkg) {
                    let mut buf = [0u8; 96];
                    fill_96_bytes(&mut buf, 0xFF);
                    let seq = slot.seq.load(Ordering::Relaxed);
                    slot.seq.store(seq.wrapping_add(1), Ordering::Release);
                    fence(Ordering::AcqRel);
                    Self::write_modes_96(&slot.modes, &buf);
                    slot.seq.store(seq.wrapping_add(2), Ordering::Release);
                    break;
                }
            }
            idx = (idx + 1) & mask;
        }
    }

    /// NEON-accelerated reset of all resettable ops for a single `uid` to their default modes.
    pub fn reset_uid_resettable_modes(&self, uid: u32) -> bool {
        let _guard = self.write_lock.lock().unwrap_or_else(|e| e.into_inner());
        let cur_epoch = self.global_epoch.load(Ordering::Acquire);
        let mask = self.uid_slots.len() - 1;
        let mut idx = (hash_uid_32(uid) as usize) & mask;
        for _ in 0..MAX_PROBE {
            let slot = &self.uid_slots[idx];
            if slot.epoch.load(Ordering::Relaxed) != cur_epoch {
                return false;
            }
            if slot.uid.load(Ordering::Relaxed) == uid {
                let mut buf = Self::read_modes_96(&slot.modes);
                let defaults = self.read_defaults_96();
                let reset_mask = self.read_reset_mask_96();
                reset_resettable_96(&mut buf, &reset_mask, &defaults);
                let seq = slot.seq.load(Ordering::Relaxed);
                slot.seq.store(seq.wrapping_add(1), Ordering::Release);
                fence(Ordering::AcqRel);
                Self::write_modes_96(&slot.modes, &buf);
                slot.seq.store(seq.wrapping_add(2), Ordering::Release);
                return true;
            }
            idx = (idx + 1) & mask;
        }
        false
    }

    /// NEON-accelerated `areAllModesDefault` check for a UID slot.
    pub fn are_uid_modes_default(&self, uid: u32) -> bool {
        let g0 = self.global_epoch.load(Ordering::Acquire);
        let mask = self.uid_slots.len() - 1;
        let mut idx = (hash_uid_32(uid) as usize) & mask;
        for _ in 0..MAX_PROBE {
            let slot = &self.uid_slots[idx];
            let seq1 = slot.seq.load(Ordering::Acquire);
            if (seq1 & 1) != 0 {
                return false;
            }
            if slot.epoch.load(Ordering::Relaxed) != g0 {
                return true; // Absent UID has all default modes
            }
            if slot.uid.load(Ordering::Relaxed) == uid {
                let buf = Self::read_modes_96(&slot.modes);
                let defaults = self.read_defaults_96();
                let res = are_all_modes_default_96(&buf, &defaults);
                fence(Ordering::Acquire);
                let seq2 = slot.seq.load(Ordering::Relaxed);
                let g1 = self.global_epoch.load(Ordering::Relaxed);
                return seq1 == seq2 && g0 == g1 && res;
            }
            idx = (idx + 1) & mask;
        }
        true
    }

    /// Resets all cached mode entries across the table via O(1) epoch advance.
    pub fn reset_all_modes(&self) {
        self.bump_epoch();
    }

    /// 100% wait-free verified `(uid, pkg, attrTag)` lookup.
    /// Returns packed non-negative flags on hit, `-1` on miss.
    #[inline]
    pub fn verify_cache_check(&self, uid: u32, pkg: &[u8], tag: &[u8]) -> i32 {
        if pkg.is_empty() || pkg.len() > MAX_INTERNED_STR_LEN || tag.len() > MAX_INTERNED_STR_LEN {
            return -1;
        }
        let g0 = self.global_epoch.load(Ordering::Acquire);
        let key_hash = hash_uid_pkg_tag_64(uid, pkg, tag);
        let mask = self.verify_slots.len() - 1;
        let mut idx = (key_hash as usize) & mask;

        for _ in 0..MAX_PROBE {
            let slot = &self.verify_slots[idx];
            let seq1 = slot.seq.load(Ordering::Acquire);
            if (seq1 & 1) != 0 {
                return -1;
            }
            if slot.epoch.load(Ordering::Relaxed) != g0 {
                return -1;
            }
            if slot.uid.load(Ordering::Relaxed) == uid
                && slot.key_hash.load(Ordering::Relaxed) == key_hash
            {
                let flags = slot.flags.load(Ordering::Relaxed);
                if (flags & 0x8000_0000) == 0 {
                    // Explicitly invalidated tombstone in this epoch
                    return -1;
                }
                let (poff, plen) = unpack_slice(slot.pkg_slice.load(Ordering::Relaxed));
                let (toff, tlen) = unpack_slice(slot.tag_slice.load(Ordering::Relaxed));
                if plen == pkg.len() && tlen == tag.len() {
                    // SAFETY: Published immutable slice for package name.
                    let stored_pkg = unsafe { self.str_arena.slice_published(poff, plen) };
                    let stored_tag = if tlen == 0 {
                        &[]
                    } else {
                        // SAFETY: Published immutable slice for attribution tag.
                        unsafe { self.str_arena.slice_published(toff, tlen) }
                    };
                    if bytes_eq(stored_pkg, pkg) && bytes_eq(stored_tag, tag) {
                        fence(Ordering::Acquire);
                        let seq2 = slot.seq.load(Ordering::Relaxed);
                        let g1 = self.global_epoch.load(Ordering::Relaxed);
                        if seq1 == seq2 && g0 == g1 {
                            return (flags & 0x7FFF_FFFF) as i32;
                        }
                        return -1;
                    }
                }
            }
            idx = (idx + 1) & mask;
        }
        -1
    }

    pub fn verify_cache_put(
        &self,
        uid: u32,
        pkg: &[u8],
        tag: &[u8],
        flags: u32,
        expected_epoch: u64,
    ) {
        if pkg.is_empty() || pkg.len() > MAX_INTERNED_STR_LEN || tag.len() > MAX_INTERNED_STR_LEN {
            return;
        }
        let mut guard = self.write_lock.lock().unwrap_or_else(|e| e.into_inner());
        let cur_epoch = self.global_epoch.load(Ordering::Acquire);
        if cur_epoch != expected_epoch {
            return;
        }
        let key_hash = hash_uid_pkg_tag_64(uid, pkg, tag);
        let mask = self.verify_slots.len() - 1;
        let mut idx = (key_hash as usize) & mask;
        let stored_flags = (flags & 0x7FFF_FFFF) | 0x8000_0000;

        for _ in 0..MAX_PROBE {
            let slot = &self.verify_slots[idx];
            let s_epoch = slot.epoch.load(Ordering::Relaxed);
            if s_epoch == cur_epoch
                && slot.uid.load(Ordering::Relaxed) == uid
                && slot.key_hash.load(Ordering::Relaxed) == key_hash
            {
                let (poff, plen) = unpack_slice(slot.pkg_slice.load(Ordering::Relaxed));
                let (toff, tlen) = unpack_slice(slot.tag_slice.load(Ordering::Relaxed));
                if plen == pkg.len() && tlen == tag.len() {
                    // SAFETY: Published immutable slice for package name.
                    let sp = unsafe { self.str_arena.slice_published(poff, plen) };
                    let st = if tlen == 0 {
                        &[]
                    } else {
                        // SAFETY: Published immutable slice for attribution tag.
                        unsafe { self.str_arena.slice_published(toff, tlen) }
                    };
                    if bytes_eq(sp, pkg) && bytes_eq(st, tag) {
                        slot.flags.store(stored_flags, Ordering::Release);
                        return;
                    }
                }
            }
            if s_epoch != cur_epoch {
                let Some((poff, plen, _)) = self.intern_locked(&mut guard, pkg) else {
                    return;
                };
                let tag_packed = if tag.is_empty() {
                    0
                } else {
                    let Some((toff, tlen, _)) = self.intern_locked(&mut guard, tag) else {
                        return;
                    };
                    pack_slice(toff, tlen)
                };
                let seq = slot.seq.load(Ordering::Relaxed);
                slot.seq.store(seq.wrapping_add(1), Ordering::Release);
                fence(Ordering::AcqRel);

                slot.uid.store(uid, Ordering::Relaxed);
                slot.key_hash.store(key_hash, Ordering::Relaxed);
                slot.pkg_slice.store(pack_slice(poff, plen), Ordering::Relaxed);
                slot.tag_slice.store(tag_packed, Ordering::Relaxed);
                slot.flags.store(stored_flags, Ordering::Relaxed);
                slot.epoch.store(cur_epoch, Ordering::Relaxed);

                slot.seq.store(seq.wrapping_add(2), Ordering::Release);
                return;
            }
            idx = (idx + 1) & mask;
        }
    }

    fn invalidate_verify_uid_locked(&self, uid: u32, cur_epoch: u64) {
        for slot in self.verify_slots.iter() {
            if slot.epoch.load(Ordering::Relaxed) == cur_epoch
                && slot.uid.load(Ordering::Relaxed) == uid
            {
                slot.flags.store(0, Ordering::Release);
            }
        }
    }

    pub fn verify_cache_invalidate_uid(&self, uid: u32) {
        let _guard = self.write_lock.lock().unwrap_or_else(|e| e.into_inner());
        let cur_epoch = self.global_epoch.load(Ordering::Acquire);
        self.invalidate_verify_uid_locked(uid, cur_epoch);
    }

    pub fn verify_cache_invalidate_pkg(&self, uid: u32, pkg: &[u8]) {
        if pkg.is_empty() || pkg.len() > MAX_INTERNED_STR_LEN {
            return;
        }
        let _guard = self.write_lock.lock().unwrap_or_else(|e| e.into_inner());
        let cur_epoch = self.global_epoch.load(Ordering::Acquire);
        for slot in self.verify_slots.iter() {
            if slot.epoch.load(Ordering::Relaxed) == cur_epoch
                && slot.uid.load(Ordering::Relaxed) == uid
            {
                let (poff, plen) = unpack_slice(slot.pkg_slice.load(Ordering::Relaxed));
                if plen == pkg.len() {
                    // SAFETY: Published immutable slice.
                    let sp = unsafe { self.str_arena.slice_published(poff, plen) };
                    if bytes_eq(sp, pkg) {
                        slot.flags.store(0, Ordering::Release);
                    }
                }
            }
        }
    }

    /// Unused helper guard so `NIBBLE_UNSET` stays documented and verified.
    #[allow(dead_code)]
    pub const fn unset_nibble() -> u64 {
        NIBBLE_UNSET
    }
}

impl Default for ModeTable {
    fn default() -> Self {
        Self::new()
    }
}
