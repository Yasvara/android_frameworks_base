// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

//! `libyasvara_content_observer` — Off-heap URI observer radix trie with AArch64 NEON
//! delimiter/equality acceleration, HW CRC32C high-fanout promotion, and O(1) reverse-indexed
//! observer removal for `ContentService`.
//!
//! Hardware target: Qualcomm SM8735 (Cortex-A720 + Cortex-X4, ARMv9.2, 64-bit only).
//! Strictly ZERO SVE / SVE2; bit-exact portable scalar fallbacks for `rust_test_host`.

#![allow(missing_docs)]

pub mod ffi;
pub mod simd;
pub mod trie;

#[cfg(test)]
mod tests {
    use crate::ffi::{
        yasvara_co_collect, yasvara_co_create, yasvara_co_destroy, yasvara_co_insert,
        yasvara_co_node_count, yasvara_co_remove_handle,
    };
    use crate::simd::{
        bytes_eq, bytes_eq_scalar, crc32c_bytes, crc32c_bytes_scalar, find_byte, find_byte_scalar,
    };
    use crate::trie::{ContentObserverTrie, NOTIFY_SKIP_NOTIFY_FOR_DESCENDANTS, USER_ALL};

    fn collect_sorted(
        trie: &ContentObserverTrie,
        uri: &[u8],
        user: i32,
        flags: u32,
        sender: i32,
        wants_self: bool,
    ) -> Vec<i32> {
        let mut buf = vec![0i32; 64];
        let mut n = trie.collect(uri, user, flags, sender, wants_self, &mut buf);
        if n < 0 {
            buf.resize((-n) as usize, 0);
            n = trie.collect(uri, user, flags, sender, wants_self, &mut buf);
        }
        assert!(n >= 0);
        buf.truncate(n as usize);
        buf.sort_unstable();
        buf
    }

    #[test]
    fn simd_kernels_match_scalar_oracle() {
        for len in 0..=128usize {
            let data: Vec<u8> = (0..len).map(|i| ((i * 37 + 11) & 0xFF) as u8).collect();
            assert_eq!(crc32c_bytes(0x9E37_79B9, &data), crc32c_bytes_scalar(0x9E37_79B9, &data));
            assert_eq!(find_byte(&data, b'/'), find_byte_scalar(&data, b'/'));
            let mut copy = data.clone();
            assert_eq!(bytes_eq(&data, &copy), bytes_eq_scalar(&data, &copy));
            if len > 0 {
                copy[len - 1] ^= 0x80;
                assert_eq!(bytes_eq(&data, &copy), bytes_eq_scalar(&data, &copy));
            }
        }
        // Check slash at every single lane 0..32
        for pos in 0..32usize {
            let mut buf = vec![b'x'; 36];
            buf[pos] = b'/';
            assert_eq!(find_byte(&buf, b'/'), Some(pos));
        }
    }

    #[test]
    fn exact_ancestor_descendant_and_skip_flags_semantics() {
        let mut trie = ContentObserverTrie::new();
        // h1: exact on settings/system (notify_descendants = false)
        assert!(trie.insert(1, b"content://settings/system", 0, false));
        // h2: descendants on settings/system (notify_descendants = true)
        assert!(trie.insert(2, b"content://settings/system", 0, true));
        // h3: exact on settings/system/brightness (notify_descendants = false)
        assert!(trie.insert(3, b"content://settings/system/brightness", 0, false));
        // h4: descendants on settings/system/brightness (notify_descendants = true)
        assert!(trie.insert(4, b"content://settings/system/brightness", 0, true));
        // h5: exact on settings (notify_descendants = false)
        assert!(trie.insert(5, b"content://settings", 0, false));
        // h6: descendants on settings (notify_descendants = true)
        assert!(trie.insert(6, b"content://settings", 0, true));

        // Notify deep leaf: settings/system/brightness
        // Ancestors (non-leaf): h6 (settings, desc), h2 (settings/system, desc)
        // Leaf: h3 (exact), h4 (desc)
        assert_eq!(
            collect_sorted(&trie, b"content://settings/system/brightness", 0, 0, -1, false),
            vec![2, 3, 4, 6]
        );

        // With NOTIFY_SKIP_NOTIFY_FOR_DESCENDANTS:
        // Ancestors still notify (non-leaf rule: h2, h6), leaf skips h4 (desc), keeps h3 (exact).
        assert_eq!(
            collect_sorted(
                &trie,
                b"content://settings/system/brightness",
                0,
                NOTIFY_SKIP_NOTIFY_FOR_DESCENDANTS,
                -1,
                false
            ),
            vec![2, 3, 6]
        );

        // Notify parent `settings/system`:
        // Ancestor: h6 (desc). Leaf + descendants: h1, h2, h3, h4!
        assert_eq!(
            collect_sorted(&trie, b"content://settings/system", 0, 0, -1, false),
            vec![1, 2, 3, 4, 6]
        );

        // Notify parent `settings/system` with NOTIFY_SKIP_NOTIFY_FOR_DESCENDANTS:
        // Ancestor h6 still matches; leaf & descendants skip h2 and h4, keep h1 and h3!
        assert_eq!(
            collect_sorted(
                &trie,
                b"content://settings/system",
                0,
                NOTIFY_SKIP_NOTIFY_FOR_DESCENDANTS,
                -1,
                false
            ),
            vec![1, 3, 6]
        );

        // Notify unknown deep child `settings/system/unknown`: only ancestor desc observers match.
        assert_eq!(
            collect_sorted(&trie, b"content://settings/system/unknown", 0, 0, -1, false),
            vec![2, 6]
        );
    }

    #[test]
    fn user_all_and_self_notification_filtering() {
        let mut trie = ContentObserverTrie::new();
        assert!(trie.insert(10, b"settings/secure/adb_enabled", 0, false));
        assert!(trie.insert(11, b"settings/secure/adb_enabled", 10, false));
        assert!(trie.insert(12, b"settings/secure/adb_enabled", USER_ALL, false));

        // User 0 sees user 0 + USER_ALL
        assert_eq!(
            collect_sorted(&trie, b"settings/secure/adb_enabled", 0, 0, -1, false),
            vec![10, 12]
        );
        // User 10 sees user 10 + USER_ALL
        assert_eq!(
            collect_sorted(&trie, b"settings/secure/adb_enabled", 10, 0, -1, false),
            vec![11, 12]
        );
        // Target USER_ALL notifies everyone
        assert_eq!(
            collect_sorted(&trie, b"settings/secure/adb_enabled", USER_ALL, 0, -1, false),
            vec![10, 11, 12]
        );

        // Self-notification suppression: sender=10, wants_self=false -> skips 10
        assert_eq!(
            collect_sorted(&trie, b"settings/secure/adb_enabled", 0, 0, 10, false),
            vec![12]
        );
        // Self-notification enabled: sender=10, wants_self=true -> includes 10
        assert_eq!(
            collect_sorted(&trie, b"settings/secure/adb_enabled", 0, 0, 10, true),
            vec![10, 12]
        );
    }

    #[test]
    fn percent_encoding_and_query_fragment_normalization() {
        let mut trie = ContentObserverTrie::new();
        // `%2F` inside a segment stays part of one single segment `a/b`, NOT two segments `a` / `b`.
        assert!(trie.insert(1, b"content://com.test/a%2Fb/leaf", 0, false));
        assert!(trie.insert(2, b"content://com.test/a/b/leaf", 0, false));

        assert_eq!(
            collect_sorted(&trie, b"content://com.test/a%2Fb/leaf?k=v#frag", 0, 0, -1, false),
            vec![1]
        );
        assert_eq!(
            collect_sorted(&trie, b"content://com.test//a//b/leaf/", 0, 0, -1, false),
            vec![2]
        );
    }

    #[test]
    fn high_fanout_crc32c_promotion_and_o1_remove_with_stale_rejection() {
        let mut trie = ContentObserverTrie::new();
        // Insert 200 distinct children under `settings/system` to force Inline -> Hashed promotion
        // and multiple CRC32C table rehashes.
        for i in 1..=200u32 {
            let uri = format!("content://settings/system/key_{i:04}");
            assert!(trie.insert(i, uri.as_bytes(), 0, false));
        }
        assert!(trie.is_node_hashed(b"content://settings/system"));
        assert_eq!(trie.node_count(), 202); // settings + system + 200 keys

        // Verify exact lookups across all 200 keys
        for i in 1..=200u32 {
            let uri = format!("content://settings/system/key_{i:04}");
            assert_eq!(collect_sorted(&trie, uri.as_bytes(), 0, 0, -1, false), vec![i as i32]);
        }

        // Remove all even handles in O(1); verify stale double-remove returns 0
        for i in (2..=200u32).step_by(2) {
            assert_eq!(trie.remove_handle(i), 1);
            assert_eq!(trie.remove_handle(i), 0); // stale rejection
        }
        assert_eq!(trie.remove_handle(999_999), 0); // out-of-range stale rejection
        assert_eq!(trie.node_count(), 102); // 100 pruned!

        // Remove remaining odd handles; entire tree prunes back to 0 non-root nodes!
        for i in (1..=199u32).step_by(2) {
            assert_eq!(trie.remove_handle(i), 1);
        }
        assert_eq!(trie.node_count(), 0);
        assert!(collect_sorted(&trie, b"content://settings", 0, 0, -1, false).is_empty());
    }

    #[test]
    fn scratch_buffer_overflow_negative_return_and_ffi_roundtrip() {
        let eng = yasvara_co_create();
        assert_ne!(eng, 0);

        let uri = b"content://media/external/images/media";
        for h in 1..=20u32 {
            // SAFETY: Valid engine and URI slice.
            let ok = unsafe { yasvara_co_insert(eng, h, uri.as_ptr(), uri.len(), 0, false) };
            assert!(ok);
        }
        // SAFETY: Valid engine.
        assert_eq!(unsafe { yasvara_co_node_count(eng) }, 4);

        // Deliberately tiny buffer of 5 slots -> must return -20
        let mut tiny = [0i32; 5];
        // SAFETY: Valid engine, URI slice, and output buffer.
        let rc = unsafe {
            yasvara_co_collect(
                eng,
                uri.as_ptr(),
                uri.len(),
                0,
                0,
                -1,
                false,
                tiny.as_mut_ptr(),
                tiny.len() as i32,
            )
        };
        assert_eq!(rc, -20);

        // Grow to required capacity (20) and retry
        let mut full = vec![0i32; (-rc) as usize];
        // SAFETY: Valid engine, URI slice, and output buffer.
        let rc2 = unsafe {
            yasvara_co_collect(
                eng,
                uri.as_ptr(),
                uri.len(),
                0,
                0,
                -1,
                false,
                full.as_mut_ptr(),
                full.len() as i32,
            )
        };
        assert_eq!(rc2, 20);
        full.sort_unstable();
        assert_eq!(full, (1..=20i32).collect::<Vec<_>>());

        // Swap-remove middle handle and ensure moved tail handle remains removable in O(1)
        // SAFETY: Valid engine.
        assert_eq!(unsafe { yasvara_co_remove_handle(eng, 1) }, 1);
        // SAFETY: Valid engine.
        assert_eq!(unsafe { yasvara_co_remove_handle(eng, 20) }, 1);
        // SAFETY: Valid engine.
        assert_eq!(unsafe { yasvara_co_remove_handle(eng, 20) }, 0);

        // SAFETY: Valid engine; destroys cleanly.
        unsafe { yasvara_co_destroy(eng) };
    }
}
