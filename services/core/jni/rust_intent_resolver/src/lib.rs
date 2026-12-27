// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

//! `libyasvara_intent_resolver` — Off-heap flat-arena, snapshot-swappable `IntentFilter`
//! indexing & matching engine for Android 17 `IntentResolver` / `ComponentResolver`.
//!
//! Hardware targets: Qualcomm SM8735 (Cortex-A720 + Cortex-X4, ARMv9.2, 64-bit only).
//! Uses AArch64 NEON 128-bit (`+neon`) and HW CRC32C (`+crc`), strictly ZERO SVE/SVE2,
//! with bit-exact portable scalar fallbacks for `rust_test_host`.

#![allow(missing_docs)]

pub mod arena;
pub mod ffi;
pub mod matcher;
pub mod pattern;
pub mod simd;

#[cfg(test)]
mod tests {
    use std::sync::atomic::{AtomicU64, Ordering};
    use std::sync::Arc;
    use std::thread;

    use crate::arena::{
        build_snapshot_from_wire, FilterSpec, SnapshotBuilder, REL_GROUP_ACTION_ALLOW,
        REL_GROUP_ACTION_BLOCK, REL_PART_FRAGMENT, REL_PART_PATH, REL_PART_QUERY, WIRE_MAGIC,
        WIRE_VERSION,
    };
    use crate::ffi::{
        yasvara_ir_build_snapshot, yasvara_ir_clone_snapshot, yasvara_ir_query,
        yasvara_ir_release_snapshot, YasvaraByteSlice, YasvaraIntentQuery,
    };
    use crate::matcher::{
        match_filter_exact, query_snapshot, IntentQuery, MATCH_ADJUSTMENT_NORMAL,
        MATCH_CATEGORY_EMPTY, MATCH_CATEGORY_HOST, MATCH_CATEGORY_PATH, MATCH_CATEGORY_PORT,
        MATCH_CATEGORY_SCHEME, MATCH_CATEGORY_SCHEME_SPECIFIC_PART, MATCH_CATEGORY_TYPE,
        NO_MATCH_ACTION, NO_MATCH_CATEGORY, NO_MATCH_DATA, NO_MATCH_EXTRAS, NO_MATCH_TYPE,
    };
    use crate::pattern::{
        match_pattern, parse_advanced_pattern, PATTERN_ADVANCED_GLOB, PATTERN_LITERAL,
        PATTERN_PREFIX, PATTERN_SIMPLE_GLOB, PATTERN_SUFFIX,
    };
    use crate::simd::{
        bytes_eq, bytes_eq_scalar, crc32c_bytes, crc32c_bytes_scalar, eq_ignore_case,
        eq_ignore_case_scalar, find_byte, find_byte_scalar, hash_bytes_64,
    };

    fn empty_query<'a>() -> IntentQuery<'a> {
        IntentQuery {
            action: None,
            resolved_type: None,
            scheme: None,
            host: None,
            port: -1,
            path: None,
            ssp: None,
            query: None,
            fragment: None,
            categories: &[],
            has_data_uri: false,
            default_only: false,
        }
    }

    fn eval_single_filter(spec: &FilterSpec<'_>, q: &IntentQuery<'_>) -> i32 {
        let mut b = SnapshotBuilder::new();
        b.add_filter(spec, true);
        let snap = b.build();
        let mut req_cat_mask = 0u64;
        let mut has_unknown = false;
        let mut has_extra = false;
        for &c in q.categories {
            match snap.lookup_category(c) {
                Some(bit) if bit < 64 => req_cat_mask |= 1u64 << bit,
                Some(_) => has_extra = true,
                None => has_unknown = true,
            }
        }
        let ah = q.action.map_or(0, hash_bytes_64);
        match_filter_exact(&snap, &snap.filters[0], q, ah, req_cat_mask, has_unknown, has_extra)
    }

    #[test]
    fn neon_vs_scalar_equivalence_0_to_512_bytes() {
        for len in 0..=512usize {
            let mut a = vec![0u8; len];
            let mut b_upper = vec![0u8; len];
            for i in 0..len {
                let ch = b'a' + ((i * 17 + 3) % 26) as u8;
                a[i] = ch;
                b_upper[i] = if (i & 1) == 0 { ch.to_ascii_uppercase() } else { ch };
            }
            assert_eq!(crc32c_bytes(0x9E37_79B9, &a), crc32c_bytes_scalar(0x9E37_79B9, &a));
            assert_eq!(bytes_eq(&a, &a), bytes_eq_scalar(&a, &a));
            assert!(bytes_eq(&a, &a));
            assert_eq!(eq_ignore_case(&a, &b_upper), eq_ignore_case_scalar(&a, &b_upper));
            assert!(eq_ignore_case(&a, &b_upper));

            if len > 0 {
                let mut diff = b_upper.clone();
                for pos in [0, len / 3, len - 1] {
                    diff[pos] = b'0';
                    assert_eq!(bytes_eq(&a, &diff), bytes_eq_scalar(&a, &diff));
                    assert!(!bytes_eq(&a, &diff));
                    assert_eq!(eq_ignore_case(&a, &diff), eq_ignore_case_scalar(&a, &diff));
                    assert!(!eq_ignore_case(&a, &diff));
                    diff[pos] = b_upper[pos];
                }
                // Unaligned slice test (offset +1..+15)
                if len >= 33 {
                    for off in 1..16 {
                        assert!(bytes_eq(&a[off..], &a[off..]));
                        assert!(eq_ignore_case(&a[off..], &b_upper[off..]));
                    }
                }
            }
            // find_byte equivalence
            for needle in [b'a', b'z', b'/'] {
                assert_eq!(find_byte(&a, needle), find_byte_scalar(&a, needle));
            }
        }
    }

    #[test]
    fn pattern_matcher_exact_aosp_parity_all_five_types() {
        // LITERAL, PREFIX, SUFFIX
        assert!(match_pattern(PATTERN_LITERAL, b"/foo/bar", &[], Some(b"/foo/bar")));
        assert!(!match_pattern(PATTERN_LITERAL, b"/foo/bar", &[], Some(b"/foo/bar2")));
        assert!(!match_pattern(PATTERN_LITERAL, b"/foo/bar", &[], None));
        assert!(match_pattern(PATTERN_PREFIX, b"/api/v1/", &[], Some(b"/api/v1/users")));
        assert!(match_pattern(PATTERN_PREFIX, b"", &[], Some(b"anything")));
        assert!(match_pattern(PATTERN_SUFFIX, b".pdf", &[], Some(b"/docs/report.pdf")));
        assert!(!match_pattern(PATTERN_SUFFIX, b".pdf", &[], Some(b"/docs/report.PDF")));

        // SIMPLE_GLOB exact AOSP non-backtracking quirks!
        assert!(match_pattern(PATTERN_SIMPLE_GLOB, b"/a/.*", &[], Some(b"/a/anything/here")));
        assert!(match_pattern(PATTERN_SIMPLE_GLOB, b"/a/.*", &[], Some(b"/a/")));
        // Non-backtracking quirk: ".*a" does NOT match "aba" because .* stops at FIRST 'a'!
        assert!(!match_pattern(PATTERN_SIMPLE_GLOB, b".*a", &[], Some(b"aba")));
        assert!(match_pattern(PATTERN_SIMPLE_GLOB, b".*a", &[], Some(b"bba")));
        // Non-backtracking quirk: "a*a" does NOT match "aaa" because a* eats all 'a's!
        assert!(!match_pattern(PATTERN_SIMPLE_GLOB, b"a*a", &[], Some(b"aaa")));
        // Trailing "a*" when input ends returns FALSE (only trailing ".*" succeeds at end)!
        assert!(!match_pattern(PATTERN_SIMPLE_GLOB, b"ba*", &[], Some(b"b")));
        assert!(match_pattern(PATTERN_SIMPLE_GLOB, b"ba*", &[], Some(b"baaa")));
        // Escaped literal dot & star
        assert!(match_pattern(PATTERN_SIMPLE_GLOB, b"a\\.b\\*c", &[], Some(b"a.b*c")));
        assert!(!match_pattern(PATTERN_SIMPLE_GLOB, b"a\\.b\\*c", &[], Some(b"axb*c")));
        // Empty pattern matches only empty string
        assert!(match_pattern(PATTERN_SIMPLE_GLOB, b"", &[], Some(b"")));
        assert!(!match_pattern(PATTERN_SIMPLE_GLOB, b"", &[], Some(b"x")));

        // ADVANCED_GLOB exact AOSP token VM parity
        let adv1 = parse_advanced_pattern(b"/user/[0-9]{2,4}/[a-z]+").unwrap();
        assert!(match_pattern(PATTERN_ADVANCED_GLOB, b"", &adv1, Some(b"/user/42/alice")));
        assert!(match_pattern(PATTERN_ADVANCED_GLOB, b"", &adv1, Some(b"/user/1234/z")));
        assert!(!match_pattern(PATTERN_ADVANCED_GLOB, b"", &adv1, Some(b"/user/1/alice")));
        assert!(!match_pattern(PATTERN_ADVANCED_GLOB, b"", &adv1, Some(b"/user/12345/alice")));

        // Negated set [^...] and exact {n} and {n,}
        let adv2 = parse_advanced_pattern(b"/[^/]+/[a-f]{3}/x{2,}").unwrap();
        assert!(match_pattern(PATTERN_ADVANCED_GLOB, b"", &adv2, Some(b"/hello/abc/xxxx")));
        assert!(!match_pattern(PATTERN_ADVANCED_GLOB, b"", &adv2, Some(b"/hello/abg/xx")));
        assert!(!match_pattern(PATTERN_ADVANCED_GLOB, b"", &adv2, Some(b"/hello/abc/x")));

        // Exact AOSP quirk: unmatched '}' outside range is silently ignored!
        let adv3 = parse_advanced_pattern(b"/foo}/bar").unwrap();
        assert!(match_pattern(PATTERN_ADVANCED_GLOB, b"", &adv3, Some(b"/foo/bar")));
    }

    #[test]
    fn intent_filter_exact_match_scores_and_error_codes() {
        let base_spec = FilterSpec {
            has_nonempty_extras: false,
            actions: &[b"android.intent.action.VIEW"],
            categories: &[b"android.intent.category.DEFAULT", b"android.intent.category.BROWSABLE"],
            schemes: &[],
            data_types: &[],
            ssps: &[],
            authorities: &[],
            paths: &[],
            rel_groups: &[],
        };

        // Empty data match -> MATCH_CATEGORY_EMPTY + NORMAL (0x108000)
        let mut q = empty_query();
        q.action = Some(b"android.intent.action.VIEW");
        q.categories = &[b"android.intent.category.DEFAULT"];
        assert_eq!(eval_single_filter(&base_spec, &q), MATCH_CATEGORY_EMPTY + MATCH_ADJUSTMENT_NORMAL);

        // Wrong action -> NO_MATCH_ACTION (-3)
        q.action = Some(b"android.intent.action.EDIT");
        assert_eq!(eval_single_filter(&base_spec, &q), NO_MATCH_ACTION);

        // Null action bypasses action check (exact AOSP behavior!)
        q.action = None;
        assert_eq!(eval_single_filter(&base_spec, &q), MATCH_CATEGORY_EMPTY + MATCH_ADJUSTMENT_NORMAL);

        // Schemeless non-null URI fails empty data filter -> NO_MATCH_DATA (-2)
        q.has_data_uri = true;
        assert_eq!(eval_single_filter(&base_spec, &q), NO_MATCH_DATA);

        // Missing category -> NO_MATCH_CATEGORY (-4)
        q.has_data_uri = false;
        q.categories = &[b"android.intent.category.LAUNCHER"];
        assert_eq!(eval_single_filter(&base_spec, &q), NO_MATCH_CATEGORY);

        // Non-empty extras -> NO_MATCH_EXTRAS (-5)
        let extras_spec = FilterSpec { has_nonempty_extras: true, ..base_spec };
        q.categories = &[];
        assert_eq!(eval_single_filter(&extras_spec, &q), NO_MATCH_EXTRAS);

        // Scheme + Host (case-insensitive & wildcard) + Port + Path scores
        let web_spec = FilterSpec {
            schemes: &[b"https", b"http"],
            authorities: &[
                (b"*.Example.COM", -1),
                (b"api.example.com", 8443),
            ],
            ..base_spec
        };
        let mut wq = empty_query();
        wq.action = Some(b"android.intent.action.VIEW");
        wq.scheme = Some(b"https");
        wq.host = Some(b"Sub.EXAMPLE.com");
        wq.port = 8443;
        wq.has_data_uri = true;
        // Exact AOSP first-authority-wins: "*.Example.COM" matches first -> MATCH_CATEGORY_HOST (0x308000)
        assert_eq!(eval_single_filter(&web_spec, &wq), MATCH_CATEGORY_HOST + MATCH_ADJUSTMENT_NORMAL);

        // Specific port authority first -> MATCH_CATEGORY_PORT (0x408000)
        let port_spec = FilterSpec {
            schemes: &[b"https"],
            authorities: &[(b"api.example.com", 8443)],
            ..base_spec
        };
        wq.host = Some(b"API.example.COM");
        assert_eq!(eval_single_filter(&port_spec, &wq), MATCH_CATEGORY_PORT + MATCH_ADJUSTMENT_NORMAL);
        wq.port = 443;
        assert_eq!(eval_single_filter(&port_spec, &wq), NO_MATCH_DATA);

        // Path match -> MATCH_CATEGORY_PATH (0x508000)
        let path_spec = FilterSpec {
            schemes: &[b"https"],
            authorities: &[(b"example.com", -1)],
            paths: &[(PATTERN_PREFIX, b"/app/")],
            ..base_spec
        };
        wq.host = Some(b"example.com");
        wq.path = Some(b"/app/profile");
        assert_eq!(eval_single_filter(&path_spec, &wq), MATCH_CATEGORY_PATH + MATCH_ADJUSTMENT_NORMAL);
        wq.path = Some(b"/other");
        assert_eq!(eval_single_filter(&path_spec, &wq), NO_MATCH_DATA);

        // SSP match -> MATCH_CATEGORY_SCHEME_SPECIFIC_PART (0x588000)
        let ssp_spec = FilterSpec {
            schemes: &[b"tel"],
            ssps: &[(PATTERN_PREFIX, b"+62")],
            ..base_spec
        };
        let mut sq = empty_query();
        sq.action = Some(b"android.intent.action.VIEW");
        sq.scheme = Some(b"tel");
        sq.ssp = Some(b"+62812345");
        sq.has_data_uri = true;
        assert_eq!(
            eval_single_filter(&ssp_spec, &sq),
            MATCH_CATEGORY_SCHEME_SPECIFIC_PART + MATCH_ADJUSTMENT_NORMAL
        );

        // Scheme-only match -> MATCH_CATEGORY_SCHEME (0x208000)
        let scheme_only_spec = FilterSpec {
            schemes: &[b"mailto"],
            ..base_spec
        };
        sq.scheme = Some(b"mailto");
        assert_eq!(
            eval_single_filter(&scheme_only_spec, &sq),
            MATCH_CATEGORY_SCHEME + MATCH_ADJUSTMENT_NORMAL
        );

        // MIME type wildcards (*/*, image/*, exact) & implicit content/file schemes
        let mime_spec = FilterSpec {
            data_types: &[b"image", b"text/plain"], // "image" = internal form of "image/*"
            ..base_spec
        };
        let mut mq = empty_query();
        mq.action = Some(b"android.intent.action.VIEW");
        mq.resolved_type = Some(b"image/png");
        mq.scheme = Some(b"content");
        mq.has_data_uri = true;
        assert_eq!(eval_single_filter(&mime_spec, &mq), MATCH_CATEGORY_TYPE + MATCH_ADJUSTMENT_NORMAL);
        // Intent wildcard "text/*" matches filter "text/plain"
        mq.resolved_type = Some(b"text/*");
        assert_eq!(eval_single_filter(&mime_spec, &mq), MATCH_CATEGORY_TYPE + MATCH_ADJUSTMENT_NORMAL);
        // Intent "*/*" matches non-empty filter types
        mq.resolved_type = Some(b"*/*");
        assert_eq!(eval_single_filter(&mime_spec, &mq), MATCH_CATEGORY_TYPE + MATCH_ADJUSTMENT_NORMAL);
        // Unmatched MIME type -> NO_MATCH_TYPE (-1)
        mq.resolved_type = Some(b"audio/mp3");
        assert_eq!(eval_single_filter(&mime_spec, &mq), NO_MATCH_TYPE);
        // Non-content/file scheme without declared schemes -> NO_MATCH_DATA (-2)
        mq.resolved_type = Some(b"image/png");
        mq.scheme = Some(b"https");
        assert_eq!(eval_single_filter(&mime_spec, &mq), NO_MATCH_DATA);
    }

    #[test]
    fn uri_relative_filter_groups_allow_block_and_query_resplit() {
        let rel_spec = FilterSpec {
            has_nonempty_extras: false,
            actions: &[b"android.intent.action.VIEW"],
            categories: &[b"android.intent.category.DEFAULT"],
            schemes: &[b"https"],
            data_types: &[],
            ssps: &[],
            authorities: &[(b"shop.example.com", -1)],
            paths: &[],
            rel_groups: &[
                // First group: BLOCK /admin/*
                (REL_GROUP_ACTION_BLOCK, &[(REL_PART_PATH, PATTERN_PREFIX, b"/admin")]),
                // Second group: ALLOW path /item/* AND query contains token=ok AND fragment v2
                (
                    REL_GROUP_ACTION_ALLOW,
                    &[
                        (REL_PART_PATH, PATTERN_PREFIX, b"/item/"),
                        (REL_PART_QUERY, PATTERN_LITERAL, b"token=ok"),
                        (REL_PART_FRAGMENT, PATTERN_LITERAL, b"v2"),
                    ],
                ),
            ],
        };

        let mut q = empty_query();
        q.action = Some(b"android.intent.action.VIEW");
        q.scheme = Some(b"https");
        q.host = Some(b"shop.example.com");
        q.has_data_uri = true;

        // Blocked by first group
        q.path = Some(b"/admin/dashboard");
        assert_eq!(eval_single_filter(&rel_spec, &q), NO_MATCH_DATA);

        // Allowed via '&'-separated query
        q.path = Some(b"/item/42");
        q.query = Some(b"foo=1&token=ok&bar=2");
        q.fragment = Some(b"v2");
        assert_eq!(eval_single_filter(&rel_spec, &q), MATCH_CATEGORY_PATH + MATCH_ADJUSTMENT_NORMAL);

        // Allowed via ';'-separated query (including trailing '&' quirk matching Java String.split!)
        q.query = Some(b"foo=1;token=ok;bar=2&");
        assert_eq!(eval_single_filter(&rel_spec, &q), MATCH_CATEGORY_PATH + MATCH_ADJUSTMENT_NORMAL);

        // Wrong fragment -> fails AND group -> NO_MATCH_DATA
        q.fragment = Some(b"v1");
        assert_eq!(eval_single_filter(&rel_spec, &q), NO_MATCH_DATA);
    }

    #[test]
    fn wire_roundtrip_bucket_order_and_concurrent_snapshot_swap_stress() {
        // Build wire stream for 2 filters (launcher + share image)
        let mut wire = Vec::new();
        wire.extend_from_slice(&WIRE_MAGIC.to_le_bytes());
        wire.extend_from_slice(&WIRE_VERSION.to_le_bytes());
        wire.push(0); // auto_register_buckets
        wire.push(0);
        wire.extend_from_slice(&2u32.to_le_bytes());

        let write_str = |buf: &mut Vec<u8>, s: &[u8]| {
            buf.extend_from_slice(&(s.len() as u16).to_le_bytes());
            buf.extend_from_slice(s);
        };

        // Filter 0: MAIN + LAUNCHER + DEFAULT
        wire.push(0); // flags
        wire.extend_from_slice(&1u16.to_le_bytes());
        write_str(&mut wire, b"android.intent.action.MAIN");
        wire.extend_from_slice(&2u16.to_le_bytes());
        write_str(&mut wire, b"android.intent.category.LAUNCHER");
        write_str(&mut wire, b"android.intent.category.DEFAULT");
        for _ in 0..6 {
            wire.extend_from_slice(&0u16.to_le_bytes());
        }

        // Filter 1: SEND + DEFAULT + image/*
        wire.push(0);
        wire.extend_from_slice(&1u16.to_le_bytes());
        write_str(&mut wire, b"android.intent.action.SEND");
        wire.extend_from_slice(&1u16.to_le_bytes());
        write_str(&mut wire, b"android.intent.category.DEFAULT");
        wire.extend_from_slice(&0u16.to_le_bytes()); // schemes
        wire.extend_from_slice(&1u16.to_le_bytes()); // types
        write_str(&mut wire, b"image");
        for _ in 0..4 {
            wire.extend_from_slice(&0u16.to_le_bytes());
        }

        let snap = build_snapshot_from_wire(&wire).expect("wire decode");
        let mut q = empty_query();
        q.action = Some(b"android.intent.action.MAIN");
        q.categories = &[b"android.intent.category.LAUNCHER"];
        q.default_only = true;
        let mut out = [0i32; 16];
        let n = query_snapshot(&snap, &q, &mut out);
        assert_eq!(n, 2);
        assert_eq!(out[0], 0);
        assert_eq!(out[1], MATCH_CATEGORY_EMPTY + MATCH_ADJUSTMENT_NORMAL);

        // FFI concurrent snapshot swap & Arc clone/release stress across 8 threads
        // SAFETY: `wire` is a valid Vec slice.
        let handle = unsafe { yasvara_ir_build_snapshot(wire.as_ptr(), wire.len()) };
        assert_ne!(handle, 0);
        let shared_handle = Arc::new(AtomicU64::new(handle));
        let wire_arc = Arc::new(wire);

        let mut threads = Vec::new();
        for tid in 0..8usize {
            let sh = Arc::clone(&shared_handle);
            let wa = Arc::clone(&wire_arc);
            threads.push(thread::spawn(move || {
                let act = b"android.intent.action.SEND";
                let mime = b"image/jpeg";
                let cat = b"android.intent.category.DEFAULT";
                let cat_slice = YasvaraByteSlice {
                    ptr: cat.as_ptr(),
                    len: cat.len(),
                    present: true,
                };
                let fq = YasvaraIntentQuery {
                    action: YasvaraByteSlice { ptr: act.as_ptr(), len: act.len(), present: true },
                    resolved_type: YasvaraByteSlice {
                        ptr: mime.as_ptr(),
                        len: mime.len(),
                        present: true,
                    },
                    scheme: YasvaraByteSlice { ptr: core::ptr::null(), len: 0, present: false },
                    host: YasvaraByteSlice { ptr: core::ptr::null(), len: 0, present: false },
                    path: YasvaraByteSlice { ptr: core::ptr::null(), len: 0, present: false },
                    ssp: YasvaraByteSlice { ptr: core::ptr::null(), len: 0, present: false },
                    query: YasvaraByteSlice { ptr: core::ptr::null(), len: 0, present: false },
                    fragment: YasvaraByteSlice { ptr: core::ptr::null(), len: 0, present: false },
                    categories: &cat_slice,
                    category_count: 1,
                    port: -1,
                    has_data_uri: false,
                    default_only: true,
                };
                let mut buf = [0i32; 8];
                for i in 0..25_000usize {
                    let h = sh.load(Ordering::Acquire);
                    // SAFETY: `h` stays live until after all threads join.
                    let cloned = unsafe { yasvara_ir_clone_snapshot(h) };
                    // SAFETY: `cloned`, `fq`, and `buf` are valid for this call.
                    let count =
                        unsafe { yasvara_ir_query(cloned, &fq, buf.as_mut_ptr(), buf.len()) };
                    assert_eq!(count, 2);
                    assert_eq!(buf[0], 1);
                    assert_eq!(buf[1], MATCH_CATEGORY_TYPE + MATCH_ADJUSTMENT_NORMAL);
                    // SAFETY: Releases the clone owned by this iteration.
                    unsafe { yasvara_ir_release_snapshot(cloned) };

                    if tid == 0 && i % 2500 == 0 {
                        // SAFETY: `wa` is a valid byte slice.
                        let fresh = unsafe { yasvara_ir_build_snapshot(wa.as_ptr(), wa.len()) };
                        assert_ne!(fresh, 0);
                        // SAFETY: Releases the fresh snapshot owned by this iteration.
                        unsafe { yasvara_ir_release_snapshot(fresh) };
                    }
                }
            }));
        }

        for t in threads {
            t.join().expect("snapshot stress thread panicked");
        }
        // SAFETY: All worker threads joined; release the original handle once.
        unsafe { yasvara_ir_release_snapshot(shared_handle.load(Ordering::Acquire)) };
    }

    #[test]
    fn overflow_categories_beyond_64_and_unicode_patterns_and_hosts() {
        // Test >64 distinct categories (triggers extra_cats overflow path)
        let mut custom_cats: Vec<Vec<u8>> = Vec::new();
        for i in 0..80 {
            custom_cats.push(format!("com.yasvara.cat.CUSTOM_{i}").into_bytes());
        }
        let mut b = SnapshotBuilder::new();
        for cat in &custom_cats {
            let c_slice = [cat.as_slice(), b"android.intent.category.DEFAULT"];
            let spec = FilterSpec {
                has_nonempty_extras: false,
                actions: &[b"com.yasvara.ACTION_OVERFLOW"],
                categories: &c_slice,
                schemes: &[],
                data_types: &[],
                ssps: &[],
                authorities: &[],
                paths: &[],
                rel_groups: &[],
            };
            b.add_filter(&spec, true);
        }
        let snap = b.build();

        // Query the 75th custom category (guaranteed to be in extra_cats overflow!)
        let mut q = empty_query();
        q.action = Some(b"com.yasvara.ACTION_OVERFLOW");
        let cat75 = [custom_cats[75].as_slice()];
        q.categories = &cat75;
        q.default_only = true;
        let mut out = [0i32; 16];
        let n = query_snapshot(&snap, &q, &mut out);
        assert_eq!(n, 2);
        assert_eq!(out[0], 75);
        assert_eq!(out[1], MATCH_CATEGORY_EMPTY + MATCH_ADJUSTMENT_NORMAL);

        // Non-existent category -> instant O(1) 0 matches
        q.categories = &[b"com.yasvara.cat.DOES_NOT_EXIST"];
        assert_eq!(query_snapshot(&snap, &q, &mut out), 0);

        // Unicode (non-ASCII) host case-insensitive & UTF-16 glob matching
        let uni_spec = FilterSpec {
            has_nonempty_extras: false,
            actions: &[b"android.intent.action.VIEW"],
            categories: &[],
            schemes: &[b"https"],
            data_types: &[],
            ssps: &[],
            authorities: &[(b"*.m\xc3\xbcnchen.de", -1)], // *.münchen.de
            paths: &[(PATTERN_SIMPLE_GLOB, b"/caf\xc3\xa9/.*")], // /café/.*
            rel_groups: &[],
        };
        let mut uq = empty_query();
        uq.action = Some(b"android.intent.action.VIEW");
        uq.scheme = Some(b"https");
        uq.host = Some(b"shop.M\xc3\x9cNCHEN.DE"); // shop.MÜNCHEN.DE
        uq.path = Some(b"/caf\xc3\xa9/menu");
        uq.has_data_uri = true;
        assert_eq!(
            eval_single_filter(&uni_spec, &uq),
            MATCH_CATEGORY_PATH + MATCH_ADJUSTMENT_NORMAL
        );
    }

    #[test]
    fn explicit_bucket_cut_ordering_preserved_bit_for_bit() {
        // Filter 0 has image/jpeg (firstTypeCut), Filter 1 has image/* (secondTypeCut),
        // Filter 2 has */* (thirdTypeCut), Filter 3 has scheme content + image/jpeg (first + schemeCut)
        let mut b = SnapshotBuilder::new();
        let f0 = FilterSpec {
            has_nonempty_extras: false,
            actions: &[b"android.intent.action.VIEW"],
            categories: &[b"android.intent.category.DEFAULT"],
            schemes: &[],
            data_types: &[b"image/jpeg"],
            ssps: &[],
            authorities: &[],
            paths: &[],
            rel_groups: &[],
        };
        let f1 = FilterSpec { data_types: &[b"image"], ..f0 };
        let f2 = FilterSpec { data_types: &[b"*"], ..f0 };
        let f3 = FilterSpec { schemes: &[b"content"], data_types: &[b"image/jpeg"], ..f0 };
        b.add_filter(&f0, true);
        b.add_filter(&f1, true);
        b.add_filter(&f2, true);
        b.add_filter(&f3, true);
        let snap = b.build();

        let mut q = empty_query();
        q.action = Some(b"android.intent.action.VIEW");
        q.resolved_type = Some(b"image/jpeg");
        q.scheme = Some(b"content");
        q.has_data_uri = true;
        q.default_only = true;
        let mut out = [0i32; 32];
        let n = query_snapshot(&snap, &q, &mut out);
        // Exact cut order:
        // firstTypeCut ("image/jpeg"): [0, 3]
        // secondTypeCut ("image"): [1]
        // thirdTypeCut ("*"): [2]
        // schemeCut ("content"): [3]
        assert_eq!(n, 10);
        assert_eq!(out[0], 0);
        assert_eq!(out[2], 3);
        assert_eq!(out[4], 1);
        assert_eq!(out[6], 2);
        assert_eq!(out[8], 3);
        for i in (1..10).step_by(2) {
            assert_eq!(out[i], MATCH_CATEGORY_TYPE + MATCH_ADJUSTMENT_NORMAL);
        }
    }
}
