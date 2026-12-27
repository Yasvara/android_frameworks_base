// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

//! Bit-exact Android 17 `IntentFilter.match()` & `IntentResolver.queryIntent()` engine.
//!
//! Zero heap allocations on the query hot path: uses HW CRC32C bucket lookup,
//! 2-cycle 64-bit category bitmask pre-filtering, NEON 128-bit string & host matching,
//! and exact AOSP match score calculation.

use crate::arena::{
    FlatFilter, FlatPattern, ResolverSnapshot, FILTER_FLAG_HAS_DEFAULT,
    FILTER_FLAG_HAS_NONEMPTY_EXTRAS, FILTER_FLAG_HAS_PARTIAL_TYPES, FILTER_FLAG_HAS_REL_GROUPS,
    FILTER_FLAG_HAS_STAR_TYPE, REL_GROUP_ACTION_ALLOW, REL_PART_FRAGMENT, REL_PART_PATH,
    REL_PART_QUERY,
};
use crate::pattern::match_pattern;
use crate::simd::{
    bytes_eq, bytes_starts_with, ends_with_ignore_case, eq_ignore_case, find_byte, hash_bytes_64,
};

// Exact Android 17 IntentFilter match score & failure code constants
pub const MATCH_CATEGORY_EMPTY: i32 = 0x0010_0000;
pub const MATCH_CATEGORY_SCHEME: i32 = 0x0020_0000;
pub const MATCH_CATEGORY_HOST: i32 = 0x0030_0000;
pub const MATCH_CATEGORY_PORT: i32 = 0x0040_0000;
pub const MATCH_CATEGORY_PATH: i32 = 0x0050_0000;
pub const MATCH_CATEGORY_SCHEME_SPECIFIC_PART: i32 = 0x0058_0000;
pub const MATCH_CATEGORY_TYPE: i32 = 0x0060_0000;
pub const MATCH_ADJUSTMENT_NORMAL: i32 = 0x0000_8000;

pub const NO_MATCH_TYPE: i32 = -1;
pub const NO_MATCH_DATA: i32 = -2;
pub const NO_MATCH_ACTION: i32 = -3;
pub const NO_MATCH_CATEGORY: i32 = -4;
pub const NO_MATCH_EXTRAS: i32 = -5;

/// Zero-allocation query parameters extracted from Android `Intent`.
pub struct IntentQuery<'a> {
    pub action: Option<&'a [u8]>,
    pub resolved_type: Option<&'a [u8]>,
    pub scheme: Option<&'a [u8]>,
    pub host: Option<&'a [u8]>,
    pub port: i32,
    pub path: Option<&'a [u8]>,
    pub ssp: Option<&'a [u8]>,
    pub query: Option<&'a [u8]>,
    pub fragment: Option<&'a [u8]>,
    pub categories: &'a [&'a [u8]],
    pub has_data_uri: bool,
    pub default_only: bool,
}

#[inline(always)]
fn eval_flat_pattern(snap: &ResolverSnapshot, fp: &FlatPattern, input: Option<&[u8]>) -> bool {
    if !fp.adv_valid {
        return false;
    }
    let pat = snap.str_bytes(fp.str_ref);
    let adv = if fp.adv_len > 0 {
        let start = fp.adv_off as usize;
        &snap.adv_tokens[start..start + fp.adv_len as usize]
    } else {
        &[]
    };
    match_pattern(fp.kind, pat, adv, input)
}

/// Exact port of `UriRelativeFilter.matchQuery(PatternMatcher, String)` matching Java's
/// `String.split("&")` (which drops trailing empty strings) and re-splitting on `";"` iff
/// `params.length == 1`. Zero heap allocations!
fn match_uri_query(snap: &ResolverSnapshot, fp: &FlatPattern, query: Option<&[u8]>) -> bool {
    let Some(q) = query else {
        return false;
    };
    // Simulate Java `q.split("&")` dropping trailing empty segments:
    let mut trimmed = q;
    while trimmed.last().copied() == Some(b'&') {
        trimmed = &trimmed[..trimmed.len() - 1];
    }
    let has_amp = find_byte(trimmed, b'&').is_some();
    if has_amp {
        // Multiple segments separated by '&'
        let mut start = 0usize;
        while start <= trimmed.len() {
            let rest = &trimmed[start..];
            let seg_len = find_byte(rest, b'&').unwrap_or(rest.len());
            let seg = &rest[..seg_len];
            if eval_flat_pattern(snap, fp, Some(seg)) {
                return true;
            }
            if seg_len == rest.len() {
                break;
            }
            start += seg_len + 1;
        }
        false
    } else {
        // params.length == 1 -> Java re-splits original `query` on ";" (dropping trailing empties)!
        let mut semi_trimmed = q;
        while semi_trimmed.last().copied() == Some(b';') {
            semi_trimmed = &semi_trimmed[..semi_trimmed.len() - 1];
        }
        let mut start = 0usize;
        while start <= semi_trimmed.len() {
            let rest = &semi_trimmed[start..];
            let seg_len = find_byte(rest, b';').unwrap_or(rest.len());
            let seg = &rest[..seg_len];
            if eval_flat_pattern(snap, fp, Some(seg)) {
                return true;
            }
            if seg_len == rest.len() {
                break;
            }
            start += seg_len + 1;
        }
        false
    }
}

/// Exact port of `UriRelativeFilterGroup.matchGroupsToUri(groups, data)`.
fn match_rel_ref_groups(snap: &ResolverSnapshot, f: &FlatFilter, q: &IntentQuery<'_>) -> bool {
    if !q.has_data_uri {
        return false;
    }
    let start = f.rel_groups_off as usize;
    let groups = &snap.rel_groups[start..start + f.rel_groups_len as usize];
    for g in groups {
        if g.filters_len == 0 {
            continue;
        }
        let rf_start = g.filters_off as usize;
        let rfs = &snap.rel_filters[rf_start..rf_start + g.filters_len as usize];
        let mut all_matched = true;
        for rf in rfs {
            let ok = match rf.uri_part {
                REL_PART_PATH => eval_flat_pattern(snap, &rf.pattern, q.path),
                REL_PART_QUERY => match_uri_query(snap, &rf.pattern, q.query),
                REL_PART_FRAGMENT => eval_flat_pattern(snap, &rf.pattern, q.fragment),
                _ => false,
            };
            if !ok {
                all_matched = false;
                break;
            }
        }
        if all_matched {
            return g.action == REL_GROUP_ACTION_ALLOW;
        }
    }
    false
}

/// Exact port of Android 17 `IntentFilter.findMimeType(String type)`.
fn find_mime_type(snap: &ResolverSnapshot, f: &FlatFilter, rtype: Option<&[u8]>) -> bool {
    let Some(t) = rtype else {
        return false;
    };
    let start = f.types_off as usize;
    let types = &snap.data_types[start..start + f.types_len as usize];
    if types.is_empty() {
        return false;
    }

    // 1. Exact match in mDataTypes (note: partial types are stored without "/*", e.g. "image")
    for &tr in types {
        if bytes_eq(snap.str_bytes(tr), t) {
            return true;
        }
    }

    // 2. Intent type "*/*" matches any non-empty filter data types
    if t == b"*/*" {
        return true;
    }

    let has_partial = (f.flags & FILTER_FLAG_HAS_PARTIAL_TYPES) != 0;

    // 3. Filter "*/*" matches any non-null intent type
    if (f.flags & FILTER_FLAG_HAS_STAR_TYPE) != 0 {
        return true;
    }

    // 4. Slash-based wildcard matching
    if let Some(slash) = find_byte(t, b'/') {
        if slash > 0 {
            let base = &t[..slash];
            if has_partial {
                for &tr in types {
                    if bytes_eq(snap.str_bytes(tr), base) {
                        return true;
                    }
                }
            }
            if t.len() == slash + 2 && t[slash + 1] == b'*' {
                // Intent "base/*" matches filter "base/sub"
                let base_slash = &t[..slash + 1];
                for &tr in types {
                    if bytes_starts_with(snap.str_bytes(tr), base_slash) {
                        return true;
                    }
                }
            }
        }
    }
    false
}

/// Exact port of Android 17 `IntentFilter.matchData(type, scheme, data, false)`.
fn match_data(snap: &ResolverSnapshot, f: &FlatFilter, q: &IntentQuery<'_>) -> i32 {
    let has_types = f.types_len > 0;
    let has_schemes = f.schemes_len > 0;

    // Case A: Empty data filter
    if !has_types && !has_schemes {
        return if q.resolved_type.is_none() && !q.has_data_uri {
            MATCH_CATEGORY_EMPTY + MATCH_ADJUSTMENT_NORMAL
        } else {
            NO_MATCH_DATA
        };
    }

    let mut score = MATCH_CATEGORY_EMPTY;

    if has_schemes {
        // Case B: Filter declares data schemes
        let q_scheme = q.scheme.unwrap_or(b"");
        let s_start = f.schemes_off as usize;
        let schemes = &snap.schemes[s_start..s_start + f.schemes_len as usize];
        let mut scheme_found = false;
        for &sr in schemes {
            if bytes_eq(snap.str_bytes(sr), q_scheme) {
                scheme_found = true;
                break;
            }
        }
        if !scheme_found {
            return NO_MATCH_DATA;
        }
        score = MATCH_CATEGORY_SCHEME;

        // SSP check (if declared and data URI present)
        if f.ssps_len > 0 && q.has_data_uri {
            let p_start = f.ssps_off as usize;
            let ssps = &snap.ssps[p_start..p_start + f.ssps_len as usize];
            let mut ssp_ok = false;
            for sp in ssps {
                if eval_flat_pattern(snap, sp, q.ssp) {
                    ssp_ok = true;
                    break;
                }
            }
            score = if ssp_ok {
                MATCH_CATEGORY_SCHEME_SPECIFIC_PART
            } else {
                NO_MATCH_DATA
            };
        }

        // Authority + Path / UriRelativeFilterGroup check (runs unless SSP already matched)
        if score != MATCH_CATEGORY_SCHEME_SPECIFIC_PART && f.auths_len > 0 {
            let mut auth_match = NO_MATCH_DATA;
            if q.has_data_uri {
                if let Some(q_host) = q.host {
                    let a_start = f.auths_off as usize;
                    let auths = &snap.auths[a_start..a_start + f.auths_len as usize];
                    // Exact AOSP rule: FIRST matching AuthorityEntry wins!
                    for ae in auths {
                        let ae_host = snap.str_bytes(ae.host_ref);
                        let host_ok = if ae.wild {
                            ends_with_ignore_case(q_host, ae_host)
                        } else {
                            eq_ignore_case(q_host, ae_host)
                        };
                        if !host_ok {
                            continue;
                        }
                        if ae.port >= 0 {
                            if ae.port != q.port {
                                continue;
                            }
                            auth_match = MATCH_CATEGORY_PORT;
                        } else {
                            auth_match = MATCH_CATEGORY_HOST;
                        }
                        break;
                    }
                }
            }
            if auth_match < 0 {
                return NO_MATCH_DATA;
            }
            let has_paths = f.paths_len > 0;
            let has_rel = (f.flags & FILTER_FLAG_HAS_REL_GROUPS) != 0;
            if !has_paths && !has_rel {
                score = auth_match;
            } else {
                let mut path_ok = false;
                if has_paths {
                    let p_start = f.paths_off as usize;
                    let paths = &snap.paths[p_start..p_start + f.paths_len as usize];
                    for pp in paths {
                        if eval_flat_pattern(snap, pp, q.path) {
                            path_ok = true;
                            break;
                        }
                    }
                }
                if !path_ok && has_rel {
                    path_ok = match_rel_ref_groups(snap, f, q);
                }
                if path_ok {
                    score = MATCH_CATEGORY_PATH;
                } else {
                    return NO_MATCH_DATA;
                }
            }
        }

        if score == NO_MATCH_DATA {
            return NO_MATCH_DATA;
        }
    } else {
        // Case C: Filter has data types, no explicit schemes -> implicit "", "content", "file"
        if let Some(s) = q.scheme {
            if !s.is_empty() && s != b"content" && s != b"file" {
                return NO_MATCH_DATA;
            }
        }
    }

    // MIME type matching (overwrites score to MATCH_CATEGORY_TYPE on hit)
    if has_types {
        if find_mime_type(snap, f, q.resolved_type) {
            score = MATCH_CATEGORY_TYPE;
        } else {
            return NO_MATCH_TYPE;
        }
    } else if q.resolved_type.is_some() {
        return NO_MATCH_TYPE;
    }

    score + MATCH_ADJUSTMENT_NORMAL
}

/// Bit-exact port of Android 17 `IntentFilter.match(action, resolvedType, scheme, data, categories)`
/// (with `extras = null`, matching `IntentResolver.buildResolveList`).
#[inline]
pub fn match_filter_exact(
    snap: &ResolverSnapshot,
    f: &FlatFilter,
    q: &IntentQuery<'_>,
    action_hash: u64,
    req_cat_mask: u64,
    has_unknown_cat: bool,
    has_extra_cats: bool,
) -> i32 {
    // 1. Action check (exact AOSP quirk: action == None skips action check!)
    if let Some(act) = q.action {
        let a_start = f.actions_off as usize;
        let a_end = a_start + f.actions_len as usize;
        let mut found = false;
        for idx in a_start..a_end {
            if snap.action_hashes[idx] == action_hash
                && bytes_eq(snap.str_bytes(snap.actions[idx]), act)
            {
                found = true;
                break;
            }
        }
        if !found {
            return NO_MATCH_ACTION;
        }
    }

    // 2. Data + MIME type check
    let data_match = match_data(snap, f, q);
    if data_match < 0 {
        return data_match;
    }

    // 3. Categories check (2-cycle bitmask check + rare >64th category check)
    if !q.categories.is_empty() {
        if has_unknown_cat || (req_cat_mask & !f.cat_mask) != 0 {
            return NO_MATCH_CATEGORY;
        }
        if has_extra_cats {
            let ec_start = f.extra_cats_off as usize;
            let extra_cats = &snap.extra_cats[ec_start..ec_start + f.extra_cats_len as usize];
            for &rc in q.categories {
                if snap.lookup_category(rc) == Some(255) {
                    let mut ok = false;
                    for &ec in extra_cats {
                        if bytes_eq(snap.str_bytes(ec), rc) {
                            ok = true;
                            break;
                        }
                    }
                    if !ok {
                        return NO_MATCH_CATEGORY;
                    }
                }
            }
        }
    }

    // 4. Extras check (IntentResolver always passes extras == null)
    if (f.flags & FILTER_FLAG_HAS_NONEMPTY_EXTRAS) != 0 {
        return NO_MATCH_EXTRAS;
    }

    data_match
}

#[allow(clippy::too_many_arguments)]
#[inline]
fn eval_bucket(
    snap: &ResolverSnapshot,
    bucket_off: usize,
    bucket_len: usize,
    q: &IntentQuery<'_>,
    action_hash: u64,
    req_cat_mask: u64,
    has_extra_cats: bool,
    out_pairs: &mut [i32],
    out_total: &mut usize,
) {
    let entries = snap.bucket_slice(bucket_off, bucket_len);
    for &fidx in entries {
        let f = &snap.filters[fidx as usize];

        // 1-cycle defaultOnly pre-filter
        if q.default_only && (f.flags & FILTER_FLAG_HAS_DEFAULT) == 0 {
            continue;
        }
        // 2-cycle category bitmask pre-filter (single ARM64 `bic` + `cbnz`)
        if (req_cat_mask & !f.cat_mask) != 0 {
            continue;
        }
        // 1-cycle extras pre-filter
        if (f.flags & FILTER_FLAG_HAS_NONEMPTY_EXTRAS) != 0 {
            continue;
        }

        let score = match_filter_exact(
            snap,
            f,
            q,
            action_hash,
            req_cat_mask,
            false,
            has_extra_cats,
        );
        if score >= 0 {
            let pos = *out_total;
            if pos + 2 <= out_pairs.len() {
                out_pairs[pos] = f.filter_idx as i32;
                out_pairs[pos + 1] = score;
            }
            *out_total = pos + 2;
        }
    }
}

/// Executes the exact 4-cut AOSP `IntentResolver.queryIntent()` algorithm off-heap with
/// zero heap allocations.
///
/// Writes packed `[filterIdx0, matchScore0, ...]` into `out_pairs` and returns the total
/// number of `i32`s required (`2 * num_matches`). Preserves exact bucket visit order
/// (`firstTypeCut -> secondTypeCut -> thirdTypeCut -> schemeCut`) and insertion order
/// within each bucket.
pub fn query_snapshot(
    snap: &ResolverSnapshot,
    q: &IntentQuery<'_>,
    out_pairs: &mut [i32],
) -> usize {
    // Pre-compute category bitmask once for the entire query.
    let mut req_cat_mask = 0u64;
    let mut has_extra_cats = false;
    for &c in q.categories {
        match snap.lookup_category(c) {
            Some(bit) if bit < 64 => {
                req_cat_mask |= 1u64 << bit;
            }
            Some(_) => {
                has_extra_cats = true;
            }
            None => {
                // No filter in the entire snapshot declares this category -> instant O(1) miss!
                return 0;
            }
        }
    }

    let action_hash = q.action.map_or(0, hash_bytes_64);

    let mut first_cut: Option<(usize, usize)> = None;
    let mut second_cut: Option<(usize, usize)> = None;
    let mut third_cut: Option<(usize, usize)> = None;
    let mut scheme_cut: Option<(usize, usize)> = None;

    // 1. MIME type cuts (exact AOSP IntentResolver.java:454-490)
    if let Some(rt) = q.resolved_type {
        if let Some(slash) = find_byte(rt, b'/') {
            if slash > 0 {
                let base = &rt[..slash];
                if base != b"*" {
                    if rt.len() != slash + 2 || rt[slash + 1] != b'*' {
                        first_cut = snap.type_buckets.get(rt, &snap.strings);
                        second_cut = snap.wild_type_buckets.get(base, &snap.strings);
                    } else {
                        first_cut = snap.base_type_buckets.get(base, &snap.strings);
                        second_cut = snap.wild_type_buckets.get(base, &snap.strings);
                    }
                    third_cut = snap.wild_type_buckets.get(b"*", &snap.strings);
                } else if let Some(act) = q.action {
                    first_cut = snap.typed_action_buckets.get(act, &snap.strings);
                }
            }
        }
    }

    // 2. Scheme cut (independent of resolvedType!)
    if let Some(sc) = q.scheme {
        scheme_cut = snap.scheme_buckets.get(sc, &snap.strings);
    }

    // 3. Action-only cut (when neither resolvedType nor scheme is set)
    if q.resolved_type.is_none() && q.scheme.is_none() {
        if let Some(act) = q.action {
            first_cut = snap.action_buckets.get(act, &snap.strings);
        }
    }

    // 4. Evaluate cuts in exact AOSP order: first -> second -> third -> scheme
    let mut out_total = 0usize;
    if let Some((off, len)) = first_cut {
        eval_bucket(
            snap,
            off,
            len,
            q,
            action_hash,
            req_cat_mask,
            has_extra_cats,
            out_pairs,
            &mut out_total,
        );
    }
    if let Some((off, len)) = second_cut {
        eval_bucket(
            snap,
            off,
            len,
            q,
            action_hash,
            req_cat_mask,
            has_extra_cats,
            out_pairs,
            &mut out_total,
        );
    }
    if let Some((off, len)) = third_cut {
        eval_bucket(
            snap,
            off,
            len,
            q,
            action_hash,
            req_cat_mask,
            has_extra_cats,
            out_pairs,
            &mut out_total,
        );
    }
    if let Some((off, len)) = scheme_cut {
        eval_bucket(
            snap,
            off,
            len,
            q,
            action_hash,
            req_cat_mask,
            has_extra_cats,
            out_pairs,
            &mut out_total,
        );
    }

    out_total
}
