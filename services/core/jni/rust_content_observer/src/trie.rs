// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

//! Off-heap flat-arena URI observer radix trie for `ContentService.ObserverNode`.
//!
//! Design highlights:
//! - Flat UTF-8 segment byte arena + dense `Node` slab with free-list node recycling.
//! - Small inline child list promoting to open-addressed HW CRC32C hash table on high-fanout
//!   nodes (e.g., `settings/system`, `media/external`, `contacts`).
//! - Reverse index `handle -> [(node_id, slot_idx)]` making `remove_handle` and `binderDied`
//!   O(1) per registration (plus O(depth) empty-node pruning) instead of full-tree DFS.
//! - 100% bit-exact Android `ContentService.ObserverNode` semantics:
//!   - Authority + decoded path segments matching (`%XX` decoding when present).
//!   - `USER_ALL (-1)` wildcard on target user or observer user.
//!   - Ancestors (non-leaf) match ONLY entries with `notify_descendants == true`.
//!   - Target leaf AND all descendant subtree nodes match ALL entries UNLESS
//!     `(notify_flags & NOTIFY_SKIP_NOTIFY_FOR_DESCENDANTS) != 0 && notify_descendants`.
//!   - Self-notification suppression when `handle == sender_handle && !wants_self`.

use crate::simd::{bytes_eq, find_byte, hash_segment};

pub const USER_ALL: i32 = -1;
pub const NOTIFY_SKIP_NOTIFY_FOR_DESCENDANTS: u32 = 1 << 1;

const FLAG_DESCENDANTS: u8 = 1 << 0;
const ROOT_NODE: u32 = 0;
const NO_PARENT: u32 = u32::MAX;
const EMPTY_CHILD: u32 = u32::MAX;
const TOMB_CHILD: u32 = u32::MAX - 1;
const PROMOTE_THRESHOLD: usize = 12;
const MAX_SEG_LEN: usize = u16::MAX as usize;
const MAX_URI_SEGMENTS_STACK: usize = 32;

#[repr(C)]
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
struct ObserverSlot {
    handle: u32,
    user_id: i32,
    flags: u8,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
struct RevLoc {
    node_id: u32,
    slot_idx: u32,
}

/// Compact inline-1 reverse-index entry (99.9% of handles occupy a single node with 0 heap alloc).
enum RevBucket {
    Empty,
    One(RevLoc),
    Many(Vec<RevLoc>),
}

impl RevBucket {
    #[inline]
    fn push(&mut self, loc: RevLoc) {
        match self {
            RevBucket::Empty => *self = RevBucket::One(loc),
            RevBucket::One(prev) => {
                let first = *prev;
                *self = RevBucket::Many(vec![first, loc]);
            }
            RevBucket::Many(v) => v.push(loc),
        }
    }

    #[inline]
    fn update_slot_idx(&mut self, node_id: u32, old_idx: u32, new_idx: u32) {
        match self {
            RevBucket::Empty => {}
            RevBucket::One(loc) => {
                if loc.node_id == node_id && loc.slot_idx == old_idx {
                    loc.slot_idx = new_idx;
                }
            }
            RevBucket::Many(v) => {
                for loc in v.iter_mut() {
                    if loc.node_id == node_id && loc.slot_idx == old_idx {
                        loc.slot_idx = new_idx;
                        return;
                    }
                }
            }
        }
    }
}

/// Open-addressed HW CRC32C hash table for high-fanout trie nodes.
struct ChildHashTable {
    buckets: Vec<u32>, // node_id, EMPTY_CHILD, or TOMB_CHILD
    live: usize,
    occupied: usize, // live + tombstones
}

impl ChildHashTable {
    fn with_capacity(cap: usize) -> Self {
        let pow2 = cap.max(16).next_power_of_two();
        Self {
            buckets: vec![EMPTY_CHILD; pow2],
            live: 0,
            occupied: 0,
        }
    }

    #[inline]
    fn len(&self) -> usize {
        self.live
    }

    fn find(&self, nodes: &[Node], arena: &[u8], seg: &[u8], seg_hash: u32) -> Option<u32> {
        let mask = self.buckets.len() - 1;
        let mut idx = (seg_hash as usize) & mask;
        for _ in 0..self.buckets.len() {
            let child_id = self.buckets[idx];
            if child_id == EMPTY_CHILD {
                return None;
            }
            if child_id != TOMB_CHILD {
                let child = &nodes[child_id as usize];
                if child.hash == seg_hash && (child.byte_len as usize) == seg.len() {
                    let off = child.byte_off as usize;
                    if bytes_eq(&arena[off..off + seg.len()], seg) {
                        return Some(child_id);
                    }
                }
            }
            idx = (idx + 1) & mask;
        }
        None
    }

    fn insert(&mut self, nodes: &[Node], child_id: u32) {
        // Rehash when occupied (live + tombstones) exceeds 70% of capacity.
        if (self.occupied + 1) * 10 >= self.buckets.len() * 7 {
            let next_cap = if (self.live + 1) * 2 >= self.buckets.len() {
                self.buckets.len() * 2
            } else {
                self.buckets.len()
            };
            self.rehash(nodes, next_cap);
        }
        let h = nodes[child_id as usize].hash;
        let mask = self.buckets.len() - 1;
        let mut idx = (h as usize) & mask;
        let mut first_tomb: Option<usize> = None;
        for _ in 0..self.buckets.len() {
            let cur = self.buckets[idx];
            if cur == child_id {
                return;
            }
            if cur == EMPTY_CHILD {
                if let Some(t) = first_tomb {
                    self.buckets[t] = child_id;
                } else {
                    self.buckets[idx] = child_id;
                    self.occupied += 1;
                }
                self.live += 1;
                return;
            }
            if cur == TOMB_CHILD && first_tomb.is_none() {
                first_tomb = Some(idx);
            }
            idx = (idx + 1) & mask;
        }
        if let Some(t) = first_tomb {
            self.buckets[t] = child_id;
            self.live += 1;
        }
    }

    fn remove(&mut self, nodes: &[Node], child_id: u32) -> bool {
        let h = nodes[child_id as usize].hash;
        let mask = self.buckets.len() - 1;
        let mut idx = (h as usize) & mask;
        for _ in 0..self.buckets.len() {
            let cur = self.buckets[idx];
            if cur == EMPTY_CHILD {
                return false;
            }
            if cur == child_id {
                self.buckets[idx] = TOMB_CHILD;
                self.live -= 1;
                return true;
            }
            idx = (idx + 1) & mask;
        }
        false
    }

    fn rehash(&mut self, nodes: &[Node], new_cap: usize) {
        let mut fresh = Self::with_capacity(new_cap);
        for &cid in &self.buckets {
            if cid != EMPTY_CHILD && cid != TOMB_CHILD {
                fresh.insert(nodes, cid);
            }
        }
        *self = fresh;
    }

    #[inline]
    fn push_all_children(&self, stack: &mut Vec<u32>) {
        for &cid in &self.buckets {
            if cid != EMPTY_CHILD && cid != TOMB_CHILD {
                stack.push(cid);
            }
        }
    }
}

enum ChildMap {
    Inline(Vec<u32>),
    Hashed(ChildHashTable),
}

impl ChildMap {
    fn new() -> Self {
        ChildMap::Inline(Vec::new())
    }

    #[inline]
    fn is_empty(&self) -> bool {
        match self {
            ChildMap::Inline(v) => v.is_empty(),
            ChildMap::Hashed(t) => t.len() == 0,
        }
    }

    #[cfg(test)]
    #[inline]
    fn is_hashed(&self) -> bool {
        matches!(self, ChildMap::Hashed(_))
    }

    fn find(&self, nodes: &[Node], arena: &[u8], seg: &[u8], seg_hash: u32) -> Option<u32> {
        match self {
            ChildMap::Inline(v) => {
                for &cid in v {
                    let child = &nodes[cid as usize];
                    if child.hash == seg_hash && (child.byte_len as usize) == seg.len() {
                        let off = child.byte_off as usize;
                        if bytes_eq(&arena[off..off + seg.len()], seg) {
                            return Some(cid);
                        }
                    }
                }
                None
            }
            ChildMap::Hashed(tbl) => tbl.find(nodes, arena, seg, seg_hash),
        }
    }

    fn insert(&mut self, nodes: &[Node], child_id: u32) {
        match self {
            ChildMap::Inline(v) => {
                v.push(child_id);
                if v.len() > PROMOTE_THRESHOLD {
                    let mut tbl = ChildHashTable::with_capacity(v.len() * 2);
                    for &cid in v.iter() {
                        tbl.insert(nodes, cid);
                    }
                    *self = ChildMap::Hashed(tbl);
                }
            }
            ChildMap::Hashed(tbl) => tbl.insert(nodes, child_id),
        }
    }

    fn remove(&mut self, nodes: &[Node], child_id: u32) -> bool {
        match self {
            ChildMap::Inline(v) => {
                if let Some(pos) = v.iter().position(|&c| c == child_id) {
                    v.swap_remove(pos);
                    true
                } else {
                    false
                }
            }
            ChildMap::Hashed(tbl) => tbl.remove(nodes, child_id),
        }
    }

    #[inline]
    fn push_all_children(&self, stack: &mut Vec<u32>) {
        match self {
            ChildMap::Inline(v) => stack.extend_from_slice(v),
            ChildMap::Hashed(tbl) => tbl.push_all_children(stack),
        }
    }
}

struct Node {
    parent: u32,
    byte_off: u32,
    byte_len: u16,
    hash: u32,
    alive: bool,
    children: ChildMap,
    observers: Vec<ObserverSlot>,
}

impl Node {
    fn new_root() -> Self {
        Self {
            parent: NO_PARENT,
            byte_off: 0,
            byte_len: 0,
            hash: 0,
            alive: true,
            children: ChildMap::new(),
            observers: Vec::new(),
        }
    }

    fn new_child(parent: u32, byte_off: u32, byte_len: u16, hash: u32) -> Self {
        Self {
            parent,
            byte_off,
            byte_len,
            hash,
            alive: true,
            children: ChildMap::new(),
            observers: Vec::new(),
        }
    }
}

#[inline]
fn hex_nibble(b: u8) -> Option<u8> {
    match b {
        b'0'..=b'9' => Some(b - b'0'),
        b'a'..=b'f' => Some(b - b'a' + 10),
        b'A'..=b'F' => Some(b - b'A' + 10),
        _ => None,
    }
}

/// Decodes `%XX` escapes in a single URI segment into `out`.
fn percent_decode(seg: &[u8], out: &mut Vec<u8>) {
    out.clear();
    out.reserve(seg.len());
    let mut i = 0;
    while i < seg.len() {
        if seg[i] == b'%' && i + 2 < seg.len() {
            if let (Some(hi), Some(lo)) = (hex_nibble(seg[i + 1]), hex_nibble(seg[i + 2])) {
                out.push((hi << 4) | lo);
                i += 3;
                continue;
            }
        }
        out.push(seg[i]);
        i += 1;
    }
}

/// Strips optional `scheme://` prefix and `?query`/`#fragment` suffix from raw URI UTF-8 bytes.
#[inline]
fn normalize_uri_path(raw: &[u8]) -> &[u8] {
    // Strip `?query` or `#fragment` if present.
    let mut end = raw.len();
    if let Some(q) = find_byte(raw, b'?') {
        end = end.min(q);
    }
    if let Some(f) = find_byte(&raw[..end], b'#') {
        end = end.min(f);
    }
    let trimmed = &raw[..end];

    // Fast path for `content://...` (or any RFC-3986 `scheme://...`).
    if trimmed.len() >= 10 && &trimmed[..10] == b"content://" {
        return &trimmed[10..];
    }
    if let Some(colon) = find_byte(trimmed, b':') {
        if colon > 0
            && colon + 2 < trimmed.len()
            && trimmed[colon + 1] == b'/'
            && trimmed[colon + 2] == b'/'
        {
            // Verify scheme bytes precede `://` without any `/`.
            if find_byte(&trimmed[..colon], b'/').is_none() {
                return &trimmed[colon + 3..];
            }
        }
    }
    trimmed
}

/// Iterates non-empty `/`-delimited segments using NEON `find_byte`, invoking `f` on each decoded
/// segment slice (zero heap allocations when no `%` escape is present).
fn for_each_segment<F>(uri_utf8: &[u8], mut f: F) -> bool
where
    F: FnMut(&[u8]) -> bool,
{
    let mut rest = normalize_uri_path(uri_utf8);
    let mut decode_buf: Vec<u8> = Vec::new();
    while !rest.is_empty() {
        let (seg, next) = match find_byte(rest, b'/') {
            Some(pos) => (&rest[..pos], &rest[pos + 1..]),
            None => (rest, &[][..]),
        };
        rest = next;
        if seg.is_empty() {
            continue;
        }
        let ok = if find_byte(seg, b'%').is_some() {
            percent_decode(seg, &mut decode_buf);
            f(&decode_buf)
        } else {
            f(seg)
        };
        if !ok {
            return false;
        }
    }
    true
}

/// Complete off-heap URI observer radix trie with O(1) reverse-indexed handle removal.
pub struct ContentObserverTrie {
    seg_arena: Vec<u8>,
    nodes: Vec<Node>,
    free_nodes: Vec<u32>,
    live_non_root_nodes: u32,
    rev_index: Vec<RevBucket>,
}

impl ContentObserverTrie {
    pub fn new() -> Self {
        let mut nodes = Vec::with_capacity(256);
        nodes.push(Node::new_root());
        Self {
            seg_arena: Vec::with_capacity(4096),
            nodes,
            free_nodes: Vec::new(),
            live_non_root_nodes: 0,
            rev_index: Vec::with_capacity(256),
        }
    }

    #[inline]
    pub fn node_count(&self) -> u32 {
        self.live_non_root_nodes
    }

    #[cfg(test)]
    pub fn is_node_hashed(&self, uri_utf8: &[u8]) -> bool {
        let mut cur = ROOT_NODE;
        let mut ok = true;
        for_each_segment(uri_utf8, |seg| {
            let h = hash_segment(seg);
            if let Some(child) = self.nodes[cur as usize]
                .children
                .find(&self.nodes, &self.seg_arena, seg, h)
            {
                cur = child;
                true
            } else {
                ok = false;
                false
            }
        });
        ok && self.nodes[cur as usize].children.is_hashed()
    }

    fn alloc_child_node(&mut self, parent: u32, seg: &[u8], seg_hash: u32) -> Option<u32> {
        if seg.len() > MAX_SEG_LEN {
            return None;
        }
        let off = u32::try_from(self.seg_arena.len()).ok()?;
        self.seg_arena.extend_from_slice(seg);
        let len = seg.len() as u16;

        let child_id = if let Some(recycled) = self.free_nodes.pop() {
            let node = &mut self.nodes[recycled as usize];
            node.parent = parent;
            node.byte_off = off;
            node.byte_len = len;
            node.hash = seg_hash;
            node.alive = true;
            node.children = ChildMap::new();
            node.observers.clear();
            recycled
        } else {
            let id = u32::try_from(self.nodes.len()).ok()?;
            self.nodes.push(Node::new_child(parent, off, len, seg_hash));
            id
        };
        self.live_non_root_nodes += 1;

        // Take ownership temporarily via split/index trick: insert child_id into parent's ChildMap.
        // We need immutable access to `&self.nodes` for hashing/rehash while mutating parent.
        // Safe and clean: temporarily swap parent's ChildMap out, insert, swap back.
        let mut parent_children =
            core::mem::replace(&mut self.nodes[parent as usize].children, ChildMap::new());
        parent_children.insert(&self.nodes, child_id);
        self.nodes[parent as usize].children = parent_children;
        Some(child_id)
    }

    /// Inserts an observer registration at `uri_utf8`. Returns `false` if invalid/overflow.
    pub fn insert(
        &mut self,
        handle: u32,
        uri_utf8: &[u8],
        user_id: i32,
        notify_descendants: bool,
    ) -> bool {
        let mut cur = ROOT_NODE;
        let mut seg_count = 0usize;
        let mut alloc_failed = false;

        // Collect segment bounds first? Even cleaner: walk/create inline without extra allocs.
        let mut rest = normalize_uri_path(uri_utf8);
        let mut decode_buf: Vec<u8> = Vec::new();

        while !rest.is_empty() {
            let (raw_seg, next) = match find_byte(rest, b'/') {
                Some(pos) => (&rest[..pos], &rest[pos + 1..]),
                None => (rest, &[][..]),
            };
            rest = next;
            if raw_seg.is_empty() {
                continue;
            }
            let seg: &[u8] = if find_byte(raw_seg, b'%').is_some() {
                percent_decode(raw_seg, &mut decode_buf);
                &decode_buf
            } else {
                raw_seg
            };
            if seg.len() > MAX_SEG_LEN {
                alloc_failed = true;
                break;
            }
            seg_count += 1;
            let h = hash_segment(seg);
            let existing =
                self.nodes[cur as usize]
                    .children
                    .find(&self.nodes, &self.seg_arena, seg, h);
            cur = match existing {
                Some(cid) => cid,
                None => match self.alloc_child_node(cur, seg, h) {
                    Some(cid) => cid,
                    None => {
                        alloc_failed = true;
                        break;
                    }
                },
            };
        }

        if alloc_failed || seg_count == 0 {
            if cur != ROOT_NODE {
                self.prune_if_empty(cur);
            }
            return false;
        }

        let flags = if notify_descendants {
            FLAG_DESCENDANTS
        } else {
            0
        };
        let slot_idx = self.nodes[cur as usize].observers.len() as u32;
        self.nodes[cur as usize].observers.push(ObserverSlot {
            handle,
            user_id,
            flags,
        });

        let h_idx = handle as usize;
        if h_idx >= self.rev_index.len() {
            self.rev_index.resize_with(h_idx + 1, || RevBucket::Empty);
        }
        self.rev_index[h_idx].push(RevLoc {
            node_id: cur,
            slot_idx,
        });
        true
    }

    fn prune_if_empty(&mut self, mut node_id: u32) {
        while node_id != ROOT_NODE {
            let node = &self.nodes[node_id as usize];
            if !node.alive || !node.observers.is_empty() || !node.children.is_empty() {
                break;
            }
            let parent_id = node.parent;
            let mut parent_children =
                core::mem::replace(&mut self.nodes[parent_id as usize].children, ChildMap::new());
            parent_children.remove(&self.nodes, node_id);
            self.nodes[parent_id as usize].children = parent_children;

            self.nodes[node_id as usize].alive = false;
            self.nodes[node_id as usize].parent = NO_PARENT;
            self.free_nodes.push(node_id);
            self.live_non_root_nodes = self.live_non_root_nodes.saturating_sub(1);
            node_id = parent_id;
        }
    }

    fn remove_single_loc(&mut self, expected_handle: u32, loc: RevLoc) -> bool {
        let nid = loc.node_id as usize;
        if nid >= self.nodes.len() || !self.nodes[nid].alive {
            return false;
        }
        let obs = &mut self.nodes[nid].observers;
        let idx = loc.slot_idx as usize;
        if idx >= obs.len() || obs[idx].handle != expected_handle {
            return false;
        }
        let last_idx = obs.len() - 1;
        obs.swap_remove(idx);
        if idx < last_idx {
            let moved_handle = obs[idx].handle as usize;
            if moved_handle < self.rev_index.len() {
                self.rev_index[moved_handle].update_slot_idx(
                    loc.node_id,
                    last_idx as u32,
                    idx as u32,
                );
            }
        }
        self.prune_if_empty(loc.node_id);
        true
    }

    /// Removes all slots associated with `handle` in O(1) via `rev_index`.
    /// Returns number of removed slots (0 if handle was unknown or already removed).
    pub fn remove_handle(&mut self, handle: u32) -> u32 {
        let h_idx = handle as usize;
        if h_idx >= self.rev_index.len() {
            return 0;
        }
        let bucket = core::mem::replace(&mut self.rev_index[h_idx], RevBucket::Empty);
        match bucket {
            RevBucket::Empty => 0,
            RevBucket::One(loc) => u32::from(self.remove_single_loc(handle, loc)),
            RevBucket::Many(locs) => {
                // Sort descending by slot_idx within the same node so earlier removals don't
                // invalidate later indices if the same handle appeared twice on one node.
                let mut locs = locs;
                if locs.len() > 1 {
                    locs.sort_unstable_by(|a, b| {
                        a.node_id.cmp(&b.node_id).then(b.slot_idx.cmp(&a.slot_idx))
                    });
                }
                let mut removed = 0u32;
                for loc in locs {
                    if self.remove_single_loc(handle, loc) {
                        removed += 1;
                    }
                }
                removed
            }
        }
    }

    #[inline]
    #[allow(clippy::too_many_arguments)]
    fn emit_node_observers(
        node: &Node,
        is_leaf: bool,
        target_user_id: i32,
        notify_flags: u32,
        sender_handle: i32,
        wants_self: bool,
        out_handles: &mut [i32],
        total_matched: &mut i32,
    ) {
        let skip_desc_at_leaf = (notify_flags & NOTIFY_SKIP_NOTIFY_FOR_DESCENDANTS) != 0;
        for slot in &node.observers {
            if sender_handle >= 0 && slot.handle == (sender_handle as u32) && !wants_self {
                continue;
            }
            if target_user_id != USER_ALL
                && slot.user_id != USER_ALL
                && target_user_id != slot.user_id
            {
                continue;
            }
            let wants_desc = (slot.flags & FLAG_DESCENDANTS) != 0;
            if is_leaf {
                if skip_desc_at_leaf && wants_desc {
                    continue;
                }
            } else if !wants_desc {
                continue;
            }

            let idx = *total_matched as usize;
            if idx < out_handles.len() {
                out_handles[idx] = slot.handle as i32;
            }
            *total_matched = total_matched.saturating_add(1);
        }
    }

    /// Collects matching observer handles for `uri_utf8`.
    ///
    /// Returns:
    /// - `>= 0`: exact number of handles written into `out_handles[0..count]`
    /// - `< 0`: `-(required_capacity)` when `out_handles` was too small
    #[allow(clippy::too_many_arguments)]
    pub fn collect(
        &self,
        uri_utf8: &[u8],
        target_user_id: i32,
        notify_flags: u32,
        sender_handle: i32,
        wants_self: bool,
        out_handles: &mut [i32],
    ) -> i32 {
        let mut total_matched = 0i32;
        let mut cur = ROOT_NODE;
        let mut reached_leaf = true;
        let mut seg_seen = 0usize;

        for_each_segment(uri_utf8, |seg| {
            seg_seen += 1;
            // Current node is a strict ancestor (non-leaf): emit only notifyForDescendants entries.
            Self::emit_node_observers(
                &self.nodes[cur as usize],
                false,
                target_user_id,
                notify_flags,
                sender_handle,
                wants_self,
                out_handles,
                &mut total_matched,
            );

            let h = hash_segment(seg);
            if let Some(child) =
                self.nodes[cur as usize]
                    .children
                    .find(&self.nodes, &self.seg_arena, seg, h)
            {
                cur = child;
                true
            } else {
                reached_leaf = false;
                false
            }
        });

        // If the URI had no segments, root itself is leaf; if all segments matched, `cur` is leaf.
        if reached_leaf && (seg_seen > 0 || !self.nodes[ROOT_NODE as usize].children.is_empty()) {
            // Emit leaf node AND all descendant nodes under `cur` (exact ContentService semantics:
            // notifying `content://a/b` notifies observers registered on `content://a/b/c` too).
            let mut dfs_stack: Vec<u32> = Vec::with_capacity(MAX_URI_SEGMENTS_STACK);
            dfs_stack.push(cur);
            while let Some(nid) = dfs_stack.pop() {
                let node = &self.nodes[nid as usize];
                Self::emit_node_observers(
                    node,
                    true,
                    target_user_id,
                    notify_flags,
                    sender_handle,
                    wants_self,
                    out_handles,
                    &mut total_matched,
                );
                node.children.push_all_children(&mut dfs_stack);
            }
        }

        if (total_matched as usize) > out_handles.len() {
            -total_matched
        } else {
            total_matched
        }
    }
}

impl Default for ContentObserverTrie {
    fn default() -> Self {
        Self::new()
    }
}
