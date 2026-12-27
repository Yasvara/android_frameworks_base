// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

//! Immutable, snapshot-swappable flat arena (`ResolverSnapshot`) for `IntentResolver`.
//!
//! All interned UTF-8 strings live in one contiguous `strings: Vec<u8>` slab; all 6 AOSP
//! bucket tables (`type`, `base_type`, `wild_type`, `scheme`, `action`, `typed_action`)
//! live in cache-friendly flat open-addressed HW CRC32C hash tables; the 64 most common
//! Android categories map to a single `u64` bitmask per filter for 2-cycle pre-filtering.

use std::collections::HashMap;

use crate::pattern::{parse_advanced_pattern, PATTERN_ADVANCED_GLOB};
use crate::simd::{bytes_eq, find_byte, hash_bytes_64};

pub const WIRE_MAGIC: u32 = 0x5949_5231; // "YIR1"
pub const WIRE_VERSION: u16 = 1;

pub const FILTER_FLAG_HAS_DEFAULT: u32 = 1 << 0;
pub const FILTER_FLAG_HAS_PARTIAL_TYPES: u32 = 1 << 1;
pub const FILTER_FLAG_HAS_STAR_TYPE: u32 = 1 << 2;
pub const FILTER_FLAG_HAS_NONEMPTY_EXTRAS: u32 = 1 << 3;
pub const FILTER_FLAG_HAS_REL_GROUPS: u32 = 1 << 4;

pub const REL_GROUP_ACTION_ALLOW: u8 = 0;
pub const REL_GROUP_ACTION_BLOCK: u8 = 1;

pub const REL_PART_PATH: u8 = 0;
pub const REL_PART_QUERY: u8 = 1;
pub const REL_PART_FRAGMENT: u8 = 2;

/// Dense pre-seeded Android categories (bit 0 is guaranteed to be CATEGORY_DEFAULT).
pub const SEED_CATEGORIES: &[&[u8]] = &[
    b"android.intent.category.DEFAULT",
    b"android.intent.category.LAUNCHER",
    b"android.intent.category.BROWSABLE",
    b"android.intent.category.HOME",
    b"android.intent.category.INFO",
    b"android.intent.category.PREFERENCE",
    b"android.intent.category.ALTERNATIVE",
    b"android.intent.category.SELECTED_ALTERNATIVE",
    b"android.intent.category.OPENABLE",
    b"android.intent.category.TYPED_OPENABLE",
    b"android.intent.category.LEANBACK_LAUNCHER",
    b"android.intent.category.APP_BROWSER",
    b"android.intent.category.APP_MESSAGING",
    b"android.intent.category.APP_EMAIL",
    b"android.intent.category.APP_MAPS",
    b"android.intent.category.APP_MARKET",
    b"android.intent.category.APP_MUSIC",
    b"android.intent.category.APP_GALLERY",
    b"android.intent.category.APP_CALENDAR",
    b"android.intent.category.APP_CONTACTS",
    b"android.intent.category.APP_CALCULATOR",
    b"android.intent.category.CAR_MODE",
    b"android.intent.category.DESK_MODE",
    b"android.intent.category.DEVELOPMENT_PREFERENCE",
    b"android.intent.category.EMBED",
    b"android.intent.category.FRAMEWORK_INSTRUMENTATION_TEST",
    b"android.intent.category.MONKEY",
    b"android.intent.category.SAMPLE_CODE",
    b"android.intent.category.TAB",
    b"android.intent.category.TEST",
    b"android.intent.category.UNIT_TEST",
    b"android.intent.category.VOICE",
    b"android.intent.category.VR_HOME",
    b"android.intent.category.SECONDARY_HOME",
    b"android.intent.category.SETUP_WIZARD",
    b"android.intent.category.NOTIFICATION_PREFERENCES",
];

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct StrRef {
    pub off: u32,
    pub len: u32,
}

#[derive(Clone, Copy, Debug)]
pub struct FlatPattern {
    pub str_ref: StrRef,
    pub adv_off: u32,
    pub adv_len: u16,
    pub kind: u8,
    pub adv_valid: bool,
}

#[derive(Clone, Copy, Debug)]
pub struct FlatAuthority {
    pub host_ref: StrRef, // If `wild`, already stripped of leading '*'
    pub port: i32,
    pub wild: bool,
}

#[derive(Clone, Copy, Debug)]
pub struct FlatRelFilter {
    pub uri_part: u8,
    pub pattern: FlatPattern,
}

#[derive(Clone, Copy, Debug)]
pub struct FlatRelGroup {
    pub action: u8,
    pub filters_off: u32,
    pub filters_len: u16,
}

#[derive(Clone, Copy, Debug)]
pub struct FlatFilter {
    pub filter_idx: u32,
    pub flags: u32,
    pub cat_mask: u64,
    pub actions_off: u32,
    pub actions_len: u16,
    pub extra_cats_off: u32,
    pub extra_cats_len: u16,
    pub schemes_off: u32,
    pub schemes_len: u16,
    pub types_off: u32,
    pub types_len: u16,
    pub ssps_off: u32,
    pub ssps_len: u16,
    pub auths_off: u32,
    pub auths_len: u16,
    pub paths_off: u32,
    pub paths_len: u16,
    pub rel_groups_off: u32,
    pub rel_groups_len: u16,
}

#[derive(Clone, Copy, Debug)]
pub struct BucketSlot {
    pub key_hash: u64, // 0 = empty
    pub key_ref: StrRef,
    pub list_off: u32,
    pub list_len: u32,
}

impl BucketSlot {
    const EMPTY: Self = Self {
        key_hash: 0,
        key_ref: StrRef { off: 0, len: 0 },
        list_off: 0,
        list_len: 0,
    };
}

/// Flat open-addressed HW CRC32C bucket map pointing into `ResolverSnapshot::bucket_entries`.
pub struct FlatBucketMap {
    slots: Vec<BucketSlot>,
    mask: usize,
}

impl FlatBucketMap {
    fn empty() -> Self {
        Self {
            slots: Vec::new(),
            mask: 0,
        }
    }

    fn build(
        entries: &[(StrRef, u32, u32)],
        strings: &[u8],
    ) -> Self {
        if entries.is_empty() {
            return Self::empty();
        }
        let mut cap = 8usize;
        let need = entries.len().saturating_mul(2);
        while cap < need {
            cap <<= 1;
        }
        let mask = cap - 1;
        let mut slots = vec![BucketSlot::EMPTY; cap];
        for &(key_ref, list_off, list_len) in entries {
            let key_bytes = &strings[key_ref.off as usize..(key_ref.off + key_ref.len) as usize];
            let h = hash_bytes_64(key_bytes);
            let mut idx = (h as usize) & mask;
            loop {
                if slots[idx].key_hash == 0 {
                    slots[idx] = BucketSlot {
                        key_hash: h,
                        key_ref,
                        list_off,
                        list_len,
                    };
                    break;
                }
                idx = (idx + 1) & mask;
            }
        }
        Self { slots, mask }
    }

    #[inline]
    pub fn get(&self, key: &[u8], strings: &[u8]) -> Option<(usize, usize)> {
        if self.slots.is_empty() {
            return None;
        }
        let h = hash_bytes_64(key);
        let mut idx = (h as usize) & self.mask;
        loop {
            let s = &self.slots[idx];
            if s.key_hash == 0 {
                return None;
            }
            if s.key_hash == h && s.key_ref.len as usize == key.len() {
                let off = s.key_ref.off as usize;
                if bytes_eq(&strings[off..off + key.len()], key) {
                    return Some((s.list_off as usize, s.list_len as usize));
                }
            }
            idx = (idx + 1) & self.mask;
        }
    }
}

#[derive(Clone, Copy)]
struct CatBitSlot {
    hash: u64, // 0 = empty
    key_ref: StrRef,
    bit: u8, // 0..63 for bitmask, 255 for overflow extra_cat present in snapshot
}

impl CatBitSlot {
    const EMPTY: Self = Self {
        hash: 0,
        key_ref: StrRef { off: 0, len: 0 },
        bit: 0,
    };
}

/// Immutable flat snapshot shared lock-free across `ComponentResolverSnapshot` via `Arc`.
pub struct ResolverSnapshot {
    pub strings: Vec<u8>,
    pub filters: Vec<FlatFilter>,
    pub actions: Vec<StrRef>,
    pub action_hashes: Vec<u64>,
    pub extra_cats: Vec<StrRef>,
    pub schemes: Vec<StrRef>,
    pub data_types: Vec<StrRef>,
    pub ssps: Vec<FlatPattern>,
    pub auths: Vec<FlatAuthority>,
    pub paths: Vec<FlatPattern>,
    pub adv_tokens: Vec<i32>,
    pub rel_groups: Vec<FlatRelGroup>,
    pub rel_filters: Vec<FlatRelFilter>,

    // All 6 AOSP bucket tables referencing a single contiguous filter-index slab
    pub bucket_entries: Vec<u32>,
    pub type_buckets: FlatBucketMap,
    pub base_type_buckets: FlatBucketMap,
    pub wild_type_buckets: FlatBucketMap,
    pub scheme_buckets: FlatBucketMap,
    pub action_buckets: FlatBucketMap,
    pub typed_action_buckets: FlatBucketMap,

    // Fast category string -> bit index (0..63 or 255 for extra)
    cat_slots: Vec<CatBitSlot>,
    cat_mask_len: usize,
}

impl ResolverSnapshot {
    #[inline(always)]
    pub fn str_bytes(&self, r: StrRef) -> &[u8] {
        let start = r.off as usize;
        &self.strings[start..start + r.len as usize]
    }

    #[inline(always)]
    pub fn bucket_slice(&self, off: usize, len: usize) -> &[u32] {
        &self.bucket_entries[off..off + len]
    }

    /// Looks up a category string in the snapshot's category table.
    /// Returns `Some(0..63)` for fast bitmask categories, `Some(255)` for overflow categories
    /// that exist in at least one filter, or `None` if NO filter in the snapshot has this category!
    #[inline]
    pub fn lookup_category(&self, cat: &[u8]) -> Option<u8> {
        if self.cat_slots.is_empty() {
            return None;
        }
        let h = hash_bytes_64(cat);
        let mut idx = (h as usize) & self.cat_mask_len;
        loop {
            let s = &self.cat_slots[idx];
            if s.hash == 0 {
                return None;
            }
            if s.hash == h && s.key_ref.len as usize == cat.len() {
                if bytes_eq(self.str_bytes(s.key_ref), cat) {
                    return Some(s.bit);
                }
            }
            idx = (idx + 1) & self.cat_mask_len;
        }
    }
}

/// String interner used only while constructing an immutable `ResolverSnapshot`.
struct StringPool {
    slab: Vec<u8>,
    map: HashMap<Vec<u8>, StrRef>,
}

impl StringPool {
    fn new() -> Self {
        Self {
            slab: Vec::with_capacity(16 * 1024),
            map: HashMap::with_capacity(512),
        }
    }

    fn intern(&mut self, bytes: &[u8]) -> StrRef {
        if let Some(&r) = self.map.get(bytes) {
            return r;
        }
        let off = self.slab.len() as u32;
        self.slab.extend_from_slice(bytes);
        let r = StrRef {
            off,
            len: bytes.len() as u32,
        };
        self.map.insert(bytes.to_vec(), r);
        r
    }
}

struct WireReader<'a> {
    buf: &'a [u8],
    pos: usize,
}

impl<'a> WireReader<'a> {
    fn new(buf: &'a [u8]) -> Self {
        Self { buf, pos: 0 }
    }

    fn read_u8(&mut self) -> Option<u8> {
        if self.pos >= self.buf.len() {
            return None;
        }
        let v = self.buf[self.pos];
        self.pos += 1;
        Some(v)
    }

    fn read_u16(&mut self) -> Option<u16> {
        if self.pos + 2 > self.buf.len() {
            return None;
        }
        let v = u16::from_le_bytes([self.buf[self.pos], self.buf[self.pos + 1]]);
        self.pos += 2;
        Some(v)
    }

    fn read_u32(&mut self) -> Option<u32> {
        if self.pos + 4 > self.buf.len() {
            return None;
        }
        let v = u32::from_le_bytes([
            self.buf[self.pos],
            self.buf[self.pos + 1],
            self.buf[self.pos + 2],
            self.buf[self.pos + 3],
        ]);
        self.pos += 4;
        Some(v)
    }

    fn read_i32(&mut self) -> Option<i32> {
        self.read_u32().map(|v| v as i32)
    }

    fn read_bytes(&mut self) -> Option<&'a [u8]> {
        let len = self.read_u16()? as usize;
        if self.pos + len > self.buf.len() {
            return None;
        }
        let s = &self.buf[self.pos..self.pos + len];
        self.pos += len;
        Some(s)
    }
}

/// Builder for tests and wire deserialization.
pub struct SnapshotBuilder {
    pool: StringPool,
    filters: Vec<FlatFilter>,
    actions: Vec<StrRef>,
    action_hashes: Vec<u64>,
    extra_cats: Vec<StrRef>,
    schemes: Vec<StrRef>,
    data_types: Vec<StrRef>,
    ssps: Vec<FlatPattern>,
    auths: Vec<FlatAuthority>,
    paths: Vec<FlatPattern>,
    adv_tokens: Vec<i32>,
    rel_groups: Vec<FlatRelGroup>,
    rel_filters: Vec<FlatRelFilter>,

    cat_assign: HashMap<Vec<u8>, (StrRef, u8)>,
    next_cat_bit: u8,

    // Insertion-ordered bucket lists
    type_map: Vec<(StrRef, Vec<u32>)>,
    type_idx: HashMap<Vec<u8>, usize>,
    base_type_map: Vec<(StrRef, Vec<u32>)>,
    base_type_idx: HashMap<Vec<u8>, usize>,
    wild_type_map: Vec<(StrRef, Vec<u32>)>,
    wild_type_idx: HashMap<Vec<u8>, usize>,
    scheme_map: Vec<(StrRef, Vec<u32>)>,
    scheme_idx: HashMap<Vec<u8>, usize>,
    action_map: Vec<(StrRef, Vec<u32>)>,
    action_idx: HashMap<Vec<u8>, usize>,
    typed_action_map: Vec<(StrRef, Vec<u32>)>,
    typed_action_idx: HashMap<Vec<u8>, usize>,
}

pub struct FilterSpec<'a> {
    pub has_nonempty_extras: bool,
    pub actions: &'a [&'a [u8]],
    pub categories: &'a [&'a [u8]],
    pub schemes: &'a [&'a [u8]],
    pub data_types: &'a [&'a [u8]], // Internal Android format: "image/jpeg", "image", "*"
    pub ssps: &'a [(u8, &'a [u8])],
    pub authorities: &'a [(&'a [u8], i32)], // Original host (with leading '*' if wild) + port
    pub paths: &'a [(u8, &'a [u8])],
    pub rel_groups: &'a [(u8, &'a [(u8, u8, &'a [u8])])], // (action, [(uri_part, pattern_kind, str)])
}

impl SnapshotBuilder {
    pub fn new() -> Self {
        let mut b = Self {
            pool: StringPool::new(),
            filters: Vec::new(),
            actions: Vec::new(),
            action_hashes: Vec::new(),
            extra_cats: Vec::new(),
            schemes: Vec::new(),
            data_types: Vec::new(),
            ssps: Vec::new(),
            auths: Vec::new(),
            paths: Vec::new(),
            adv_tokens: Vec::new(),
            rel_groups: Vec::new(),
            rel_filters: Vec::new(),
            cat_assign: HashMap::with_capacity(64),
            next_cat_bit: 0,
            type_map: Vec::new(),
            type_idx: HashMap::new(),
            base_type_map: Vec::new(),
            base_type_idx: HashMap::new(),
            wild_type_map: Vec::new(),
            wild_type_idx: HashMap::new(),
            scheme_map: Vec::new(),
            scheme_idx: HashMap::new(),
            action_map: Vec::new(),
            action_idx: HashMap::new(),
            typed_action_map: Vec::new(),
            typed_action_idx: HashMap::new(),
        };
        for &cat in SEED_CATEGORIES {
            let sr = b.pool.intern(cat);
            let bit = b.next_cat_bit;
            b.next_cat_bit += 1;
            b.cat_assign.insert(cat.to_vec(), (sr, bit));
        }
        b
    }

    fn assign_cat(&mut self, cat: &[u8]) -> (StrRef, u8) {
        if let Some(&entry) = self.cat_assign.get(cat) {
            return entry;
        }
        let sr = self.pool.intern(cat);
        let bit = if self.next_cat_bit < 64 {
            let b = self.next_cat_bit;
            self.next_cat_bit += 1;
            b
        } else {
            255
        };
        self.cat_assign.insert(cat.to_vec(), (sr, bit));
        (sr, bit)
    }

    fn make_pattern(&mut self, kind: u8, pat: &[u8]) -> FlatPattern {
        let str_ref = self.pool.intern(pat);
        if kind == PATTERN_ADVANCED_GLOB {
            if let Some(tokens) = parse_advanced_pattern(pat) {
                let adv_off = self.adv_tokens.len() as u32;
                let adv_len = tokens.len() as u16;
                self.adv_tokens.extend_from_slice(&tokens);
                return FlatPattern {
                    str_ref,
                    adv_off,
                    adv_len,
                    kind,
                    adv_valid: true,
                };
            }
            return FlatPattern {
                str_ref,
                adv_off: 0,
                adv_len: 0,
                kind,
                adv_valid: false,
            };
        }
        FlatPattern {
            str_ref,
            adv_off: 0,
            adv_len: 0,
            kind,
            adv_valid: true,
        }
    }

    fn push_bucket(
        pool: &mut StringPool,
        map: &mut Vec<(StrRef, Vec<u32>)>,
        idx_map: &mut HashMap<Vec<u8>, usize>,
        key: &[u8],
        filter_idx: u32,
    ) {
        if let Some(&pos) = idx_map.get(key) {
            map[pos].1.push(filter_idx);
        } else {
            let sr = pool.intern(key);
            let pos = map.len();
            map.push((sr, vec![filter_idx]));
            idx_map.insert(key.to_vec(), pos);
        }
    }

    /// Adds a filter and automatically populates all 6 AOSP bucket maps in exact insertion order.
    pub fn add_filter(&mut self, spec: &FilterSpec<'_>, auto_register_buckets: bool) -> u32 {
        let filter_idx = self.filters.len() as u32;
        let mut flags = 0u32;
        if spec.has_nonempty_extras {
            flags |= FILTER_FLAG_HAS_NONEMPTY_EXTRAS;
        }

        let actions_off = self.actions.len() as u32;
        for &a in spec.actions {
            let sr = self.pool.intern(a);
            self.actions.push(sr);
            self.action_hashes.push(hash_bytes_64(a));
        }
        let actions_len = spec.actions.len() as u16;

        let mut cat_mask = 0u64;
        let extra_cats_off = self.extra_cats.len() as u32;
        let mut extra_cats_len = 0u16;
        for &c in spec.categories {
            let (sr, bit) = self.assign_cat(c);
            if bit < 64 {
                cat_mask |= 1u64 << bit;
                if bit == 0 {
                    flags |= FILTER_FLAG_HAS_DEFAULT;
                }
            } else {
                self.extra_cats.push(sr);
                extra_cats_len = extra_cats_len.saturating_add(1);
            }
        }

        let schemes_off = self.schemes.len() as u32;
        for &s in spec.schemes {
            let sr = self.pool.intern(s);
            self.schemes.push(sr);
        }
        let schemes_len = spec.schemes.len() as u16;

        let types_off = self.data_types.len() as u32;
        for &t in spec.data_types {
            let sr = self.pool.intern(t);
            self.data_types.push(sr);
            if find_byte(t, b'/').is_none() {
                flags |= FILTER_FLAG_HAS_PARTIAL_TYPES;
                if t == b"*" {
                    flags |= FILTER_FLAG_HAS_STAR_TYPE;
                }
            }
        }
        let types_len = spec.data_types.len() as u16;

        let ssps_off = self.ssps.len() as u32;
        for &(kind, pat) in spec.ssps {
            let fp = self.make_pattern(kind, pat);
            self.ssps.push(fp);
        }
        let ssps_len = spec.ssps.len() as u16;

        let auths_off = self.auths.len() as u32;
        for &(orig_host, port) in spec.authorities {
            let wild = orig_host.first().copied() == Some(b'*');
            let host_slice = if wild { &orig_host[1..] } else { orig_host };
            let host_ref = self.pool.intern(host_slice);
            self.auths.push(FlatAuthority {
                host_ref,
                port,
                wild,
            });
        }
        let auths_len = spec.authorities.len() as u16;

        let paths_off = self.paths.len() as u32;
        for &(kind, pat) in spec.paths {
            let fp = self.make_pattern(kind, pat);
            self.paths.push(fp);
        }
        let paths_len = spec.paths.len() as u16;

        let rel_groups_off = self.rel_groups.len() as u32;
        for &(action, filters) in spec.rel_groups {
            let rf_off = self.rel_filters.len() as u32;
            for &(uri_part, pat_kind, pat) in filters {
                let fp = self.make_pattern(pat_kind, pat);
                self.rel_filters.push(FlatRelFilter {
                    uri_part,
                    pattern: fp,
                });
            }
            self.rel_groups.push(FlatRelGroup {
                action,
                filters_off: rf_off,
                filters_len: filters.len() as u16,
            });
        }
        let rel_groups_len = spec.rel_groups.len() as u16;
        if rel_groups_len > 0 {
            flags |= FILTER_FLAG_HAS_REL_GROUPS;
        }

        self.filters.push(FlatFilter {
            filter_idx,
            flags,
            cat_mask,
            actions_off,
            actions_len,
            extra_cats_off,
            extra_cats_len,
            schemes_off,
            schemes_len,
            types_off,
            types_len,
            ssps_off,
            ssps_len,
            auths_off,
            auths_len,
            paths_off,
            paths_len,
            rel_groups_off,
            rel_groups_len,
        });

        if auto_register_buckets {
            for &s in spec.schemes {
                Self::push_bucket(
                    &mut self.pool,
                    &mut self.scheme_map,
                    &mut self.scheme_idx,
                    s,
                    filter_idx,
                );
            }
            for &t in spec.data_types {
                if let Some(slash) = find_byte(t, b'/') {
                    if slash > 0 {
                        let base = &t[..slash];
                        Self::push_bucket(
                            &mut self.pool,
                            &mut self.type_map,
                            &mut self.type_idx,
                            t,
                            filter_idx,
                        );
                        Self::push_bucket(
                            &mut self.pool,
                            &mut self.base_type_map,
                            &mut self.base_type_idx,
                            base,
                            filter_idx,
                        );
                        continue;
                    }
                }
                // Partial type (no slash): e.g. "image" or "*" -> type_map gets "image/*", wild gets "image"
                let mut full = Vec::with_capacity(t.len() + 2);
                full.extend_from_slice(t);
                full.extend_from_slice(b"/*");
                Self::push_bucket(
                    &mut self.pool,
                    &mut self.type_map,
                    &mut self.type_idx,
                    &full,
                    filter_idx,
                );
                Self::push_bucket(
                    &mut self.pool,
                    &mut self.wild_type_map,
                    &mut self.wild_type_idx,
                    t,
                    filter_idx,
                );
            }
            let num_s = spec.schemes.len();
            let num_t = spec.data_types.len();
            if num_s == 0 && num_t == 0 {
                for &a in spec.actions {
                    Self::push_bucket(
                        &mut self.pool,
                        &mut self.action_map,
                        &mut self.action_idx,
                        a,
                        filter_idx,
                    );
                }
            }
            if num_t != 0 {
                for &a in spec.actions {
                    Self::push_bucket(
                        &mut self.pool,
                        &mut self.typed_action_map,
                        &mut self.typed_action_idx,
                        a,
                        filter_idx,
                    );
                }
            }
        }

        filter_idx
    }

    fn flatten_map(
        src: &[(StrRef, Vec<u32>)],
        bucket_entries: &mut Vec<u32>,
        strings: &[u8],
    ) -> FlatBucketMap {
        let mut meta = Vec::with_capacity(src.len());
        for (kref, list) in src {
            let off = bucket_entries.len() as u32;
            bucket_entries.extend_from_slice(list);
            meta.push((*kref, off, list.len() as u32));
        }
        FlatBucketMap::build(&meta, strings)
    }

    pub fn build(self) -> ResolverSnapshot {
        let mut bucket_entries = Vec::new();
        let type_buckets = Self::flatten_map(&self.type_map, &mut bucket_entries, &self.pool.slab);
        let base_type_buckets =
            Self::flatten_map(&self.base_type_map, &mut bucket_entries, &self.pool.slab);
        let wild_type_buckets =
            Self::flatten_map(&self.wild_type_map, &mut bucket_entries, &self.pool.slab);
        let scheme_buckets =
            Self::flatten_map(&self.scheme_map, &mut bucket_entries, &self.pool.slab);
        let action_buckets =
            Self::flatten_map(&self.action_map, &mut bucket_entries, &self.pool.slab);
        let typed_action_buckets =
            Self::flatten_map(&self.typed_action_map, &mut bucket_entries, &self.pool.slab);

        // Build category lookup hash table
        let mut cap = 64usize;
        while cap < self.cat_assign.len().saturating_mul(2) {
            cap <<= 1;
        }
        let cat_mask_len = cap - 1;
        let mut cat_slots = vec![CatBitSlot::EMPTY; cap];
        for (bytes, &(key_ref, bit)) in &self.cat_assign {
            let h = hash_bytes_64(bytes);
            let mut idx = (h as usize) & cat_mask_len;
            loop {
                if cat_slots[idx].hash == 0 {
                    cat_slots[idx] = CatBitSlot {
                        hash: h,
                        key_ref,
                        bit,
                    };
                    break;
                }
                idx = (idx + 1) & cat_mask_len;
            }
        }

        ResolverSnapshot {
            strings: self.pool.slab,
            filters: self.filters,
            actions: self.actions,
            action_hashes: self.action_hashes,
            extra_cats: self.extra_cats,
            schemes: self.schemes,
            data_types: self.data_types,
            ssps: self.ssps,
            auths: self.auths,
            paths: self.paths,
            adv_tokens: self.adv_tokens,
            rel_groups: self.rel_groups,
            rel_filters: self.rel_filters,
            bucket_entries,
            type_buckets,
            base_type_buckets,
            wild_type_buckets,
            scheme_buckets,
            action_buckets,
            typed_action_buckets,
            cat_slots,
            cat_mask_len,
        }
    }
}

impl Default for SnapshotBuilder {
    fn default() -> Self {
        Self::new()
    }
}

fn read_explicit_bucket_map(
    r: &mut WireReader<'_>,
    pool: &mut StringPool,
    filter_count: u32,
) -> Option<Vec<(StrRef, Vec<u32>)>> {
    let key_count = r.read_u32()? as usize;
    let mut out = Vec::with_capacity(key_count);
    for _ in 0..key_count {
        let key_bytes = r.read_bytes()?;
        let sr = pool.intern(key_bytes);
        let entry_count = r.read_u32()? as usize;
        let mut list = Vec::with_capacity(entry_count);
        for _ in 0..entry_count {
            let fidx = r.read_u32()?;
            if fidx >= filter_count {
                return None;
            }
            list.push(fidx);
        }
        out.push((sr, list));
    }
    Some(out)
}

/// Parses a binary wire snapshot serialized in a single JNI call from Java `IntentResolver`.
pub fn build_snapshot_from_wire(wire: &[u8]) -> Option<ResolverSnapshot> {
    let mut r = WireReader::new(wire);
    if r.read_u32()? != WIRE_MAGIC {
        return None;
    }
    if r.read_u16()? != WIRE_VERSION {
        return None;
    }
    let has_explicit_buckets = r.read_u8()? != 0;
    let _reserved = r.read_u8()?;
    let filter_count = r.read_u32()? as usize;

    let mut builder = SnapshotBuilder::new();
    builder.filters.reserve(filter_count);

    let mut tmp_actions: Vec<&[u8]> = Vec::new();
    let mut tmp_cats: Vec<&[u8]> = Vec::new();
    let mut tmp_schemes: Vec<&[u8]> = Vec::new();
    let mut tmp_types: Vec<&[u8]> = Vec::new();
    let mut tmp_ssps: Vec<(u8, &[u8])> = Vec::new();
    let mut tmp_auths: Vec<(&[u8], i32)> = Vec::new();
    let mut tmp_paths: Vec<(u8, &[u8])> = Vec::new();
    let mut tmp_rel_filters: Vec<Vec<(u8, u8, &[u8])>> = Vec::new();
    let mut tmp_rel_actions: Vec<u8> = Vec::new();

    for _ in 0..filter_count {
        let flags = r.read_u8()?;
        let has_nonempty_extras = (flags & 1) != 0;

        let n_actions = r.read_u16()? as usize;
        tmp_actions.clear();
        for _ in 0..n_actions {
            tmp_actions.push(r.read_bytes()?);
        }

        let n_cats = r.read_u16()? as usize;
        tmp_cats.clear();
        for _ in 0..n_cats {
            tmp_cats.push(r.read_bytes()?);
        }

        let n_schemes = r.read_u16()? as usize;
        tmp_schemes.clear();
        for _ in 0..n_schemes {
            tmp_schemes.push(r.read_bytes()?);
        }

        let n_types = r.read_u16()? as usize;
        tmp_types.clear();
        for _ in 0..n_types {
            tmp_types.push(r.read_bytes()?);
        }

        let n_ssps = r.read_u16()? as usize;
        tmp_ssps.clear();
        for _ in 0..n_ssps {
            let kind = r.read_u8()?;
            let pat = r.read_bytes()?;
            tmp_ssps.push((kind, pat));
        }

        let n_auths = r.read_u16()? as usize;
        tmp_auths.clear();
        for _ in 0..n_auths {
            let port = r.read_i32()?;
            let host = r.read_bytes()?;
            tmp_auths.push((host, port));
        }

        let n_paths = r.read_u16()? as usize;
        tmp_paths.clear();
        for _ in 0..n_paths {
            let kind = r.read_u8()?;
            let pat = r.read_bytes()?;
            tmp_paths.push((kind, pat));
        }

        let n_groups = r.read_u16()? as usize;
        tmp_rel_filters.clear();
        tmp_rel_actions.clear();
        for _ in 0..n_groups {
            let act = r.read_u8()?;
            let n_rf = r.read_u16()? as usize;
            let mut rf_vec = Vec::with_capacity(n_rf);
            for _ in 0..n_rf {
                let part = r.read_u8()?;
                let pkind = r.read_u8()?;
                let pat = r.read_bytes()?;
                rf_vec.push((part, pkind, pat));
            }
            tmp_rel_actions.push(act);
            tmp_rel_filters.push(rf_vec);
        }

        let rel_slices: Vec<(u8, &[(u8, u8, &[u8])])> = tmp_rel_actions
            .iter()
            .zip(tmp_rel_filters.iter())
            .map(|(&act, v)| (act, v.as_slice()))
            .collect();

        let spec = FilterSpec {
            has_nonempty_extras,
            actions: &tmp_actions,
            categories: &tmp_cats,
            schemes: &tmp_schemes,
            data_types: &tmp_types,
            ssps: &tmp_ssps,
            authorities: &tmp_auths,
            paths: &tmp_paths,
            rel_groups: &rel_slices,
        };
        builder.add_filter(&spec, !has_explicit_buckets);
    }

    if has_explicit_buckets {
        let fc = filter_count as u32;
        builder.type_map = read_explicit_bucket_map(&mut r, &mut builder.pool, fc)?;
        builder.base_type_map = read_explicit_bucket_map(&mut r, &mut builder.pool, fc)?;
        builder.wild_type_map = read_explicit_bucket_map(&mut r, &mut builder.pool, fc)?;
        builder.scheme_map = read_explicit_bucket_map(&mut r, &mut builder.pool, fc)?;
        builder.action_map = read_explicit_bucket_map(&mut r, &mut builder.pool, fc)?;
        builder.typed_action_map = read_explicit_bucket_map(&mut r, &mut builder.pool, fc)?;
    }

    Some(builder.build())
}
