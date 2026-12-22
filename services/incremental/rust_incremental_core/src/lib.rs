// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

//! Pure `#![no_std]` Rust core for Android `service.incremental`.
//!
//! Uses hand-written AArch64 NEON + ARMv8 CRC32C intrinsics with strictly
//! zero SVE/SVE2, zero external crates, and zero heap allocations.

#![no_std]

#[cfg(target_arch = "aarch64")]
use core::arch::aarch64::{
    vaddq_s32, vaddvq_s32, vceqq_u8, vdupq_n_s32, vld1q_u8, vld2q_s32, vminvq_u8, vsubq_s32,
};

#[cfg(all(target_arch = "aarch64", target_feature = "crc"))]
use core::arch::aarch64::{__crc32cb, __crc32cd, __crc32ch, __crc32cw};

#[cfg(not(test))]
#[panic_handler]
fn panic(_info: &core::panic::PanicInfo) -> ! {
    loop {}
}

/// C-ABI mirror of `IncFsDataBlock`.
#[repr(C)]
pub struct YasvaraIncFsDataBlock {
    /// Target IncFS special-ops file descriptor.
    pub file_fd: i32,
    /// Zero-based block/page index within the file.
    pub page_index: i32,
    /// Compression kind (`IncFsCompressionKind`).
    pub compression: i32,
    /// Block kind (`IncFsBlockKind`, data or hash).
    pub kind: i32,
    /// Byte length of the block payload.
    pub data_size: u32,
    /// Pointer to the block payload bytes.
    pub data: *const core::ffi::c_char,
}

#[inline]
const fn path_char_rank(b: u8) -> i32 {
    if b == b'/' {
        -1
    } else {
        b as i32
    }
}

/// NEON-accelerated common-prefix skip returning the first differing index in `0..min_len`.
#[inline]
unsafe fn first_diff_index(a: *const u8, b: *const u8, min_len: usize) -> usize {
    let mut i = 0usize;

    #[cfg(target_arch = "aarch64")]
    {
        // SAFETY: NEON is mandatory on AArch64; `i + 16 <= min_len`.
        unsafe {
            while i + 16 <= min_len {
                let va = vld1q_u8(a.add(i));
                let vb = vld1q_u8(b.add(i));
                let eq = vceqq_u8(va, vb);
                if vminvq_u8(eq) != 0xFF {
                    break;
                }
                i += 16;
            }
        }
    }

    while i < min_len {
        // SAFETY: `i < min_len` and caller guarantees `a` and `b` are valid for `min_len` bytes.
        unsafe {
            if *a.add(i) != *b.add(i) {
                return i;
            }
        }
        i += 1;
    }

    min_len
}

/// Lexicographical path comparison where `'/'` sorts before all other characters.
///
/// # Safety
/// `l` (when `l_len > 0`) and `r` (when `r_len > 0`) must be valid byte pointers.
#[no_mangle]
pub unsafe extern "C" fn yasvara_incfs_path_less(
    l: *const u8,
    l_len: usize,
    r: *const u8,
    r_len: usize,
) -> bool {
    let min_len = if l_len < r_len { l_len } else { r_len };
    if min_len == 0 {
        return l_len < r_len;
    }
    if l.is_null() || r.is_null() {
        return l_len < r_len;
    }

    // SAFETY: Non-null pointers valid for at least `min_len` bytes.
    let diff = unsafe { first_diff_index(l, r, min_len) };
    if diff < min_len {
        // SAFETY: `diff < min_len`, so both `l.add(diff)` and `r.add(diff)` are in-bounds.
        let (lb, rb) = unsafe { (*l.add(diff), *r.add(diff)) };
        path_char_rank(lb) < path_char_rank(rb)
    } else {
        l_len < r_len
    }
}

/// Checks if `path` starts with `prefix` on a path-component boundary.
///
/// # Safety
/// `path` (when `path_len > 0`) and `prefix` (when `prefix_len > 0`) must be valid byte pointers.
#[no_mangle]
pub unsafe extern "C" fn yasvara_incfs_path_starts_with(
    path: *const u8,
    path_len: usize,
    prefix: *const u8,
    prefix_len: usize,
) -> bool {
    if prefix_len > path_len {
        return false;
    }
    if prefix_len == 0 {
        if path_len == 0 {
            return true;
        }
        if path.is_null() {
            return false;
        }
        // SAFETY: `path` is non-null and `path_len > 0`.
        return unsafe { *path } == b'/';
    }
    if path.is_null() || prefix.is_null() {
        return false;
    }
    // SAFETY: Non-null pointers valid for `prefix_len` bytes.
    let diff = unsafe { first_diff_index(path, prefix, prefix_len) };
    if diff != prefix_len {
        return false;
    }
    // SAFETY: `prefix_len < path_len` when the second branch executes.
    path_len == prefix_len || unsafe { *path.add(prefix_len) } == b'/'
}

/// Computes the relative sub-slice of `nested` under `parent`.
///
/// Returns `true` if `nested` is strictly equal to or nested under `parent` (writing the
/// relative slice `[out_offset..out_offset+out_len]`), or `false` if `nested` is unchanged.
///
/// # Safety
/// Pointer arguments must be valid for their respective lengths (or null when len == 0).
#[no_mangle]
pub unsafe extern "C" fn yasvara_incfs_path_relativize(
    parent: *const u8,
    parent_len: usize,
    nested: *const u8,
    nested_len: usize,
    out_offset: *mut usize,
    out_len: *mut usize,
) -> bool {
    if out_offset.is_null() || out_len.is_null() {
        return false;
    }
    // SAFETY: Delegating to `yasvara_incfs_path_starts_with` with caller-validated slices.
    if !unsafe { yasvara_incfs_path_starts_with(nested, nested_len, parent, parent_len) } {
        return false;
    }
    if nested_len == parent_len {
        // SAFETY: Output pointers verified non-null above.
        unsafe {
            *out_offset = 0;
            *out_len = 0;
        }
        return true;
    }
    let mut off = parent_len;
    while off < nested_len {
        // SAFETY: `off < nested_len` and `nested` is non-null since `nested_len > parent_len`.
        if unsafe { *nested.add(off) } != b'/' {
            break;
        }
        off += 1;
    }
    // SAFETY: Output pointers verified non-null above.
    unsafe {
        *out_offset = off;
        *out_len = nested_len - off;
    }
    true
}

/// Trims leading and trailing slashes from a path component according to `trim_all`.
///
/// # Safety
/// `path` must be valid for `len` bytes (when `len > 0`); output pointers must be non-null.
#[no_mangle]
pub unsafe extern "C" fn yasvara_incfs_path_prepare_component(
    path: *const u8,
    len: usize,
    trim_all: bool,
    out_offset: *mut usize,
    out_len: *mut usize,
) {
    if out_offset.is_null() || out_len.is_null() {
        return;
    }
    if path.is_null() || len == 0 {
        // SAFETY: Output pointers verified non-null.
        unsafe {
            *out_offset = 0;
            *out_len = 0;
        }
        return;
    }
    // SAFETY: Caller guarantees `path` is valid for `len` bytes.
    let bytes = unsafe { core::slice::from_raw_parts(path, len) };
    let mut start = 0usize;
    let mut end = len;

    while start < end
        && bytes[start] == b'/'
        && (trim_all || (end - start > 1 && bytes[start + 1] == b'/'))
    {
        start += 1;
    }

    let min_keep = usize::from(!trim_all);
    while (end - start) > min_keep && bytes[end - 1] == b'/' {
        end -= 1;
    }

    // SAFETY: Output pointers verified non-null.
    unsafe {
        *out_offset = start;
        *out_len = end - start;
    }
}

/// Computes `basename(path)`.
///
/// Returns `0` for empty, `1` for `"/"`, or `2` for slice `[out_offset..out_offset+out_len]`.
///
/// # Safety
/// `path` must be valid for `len` bytes (when `len > 0`); output pointers must be non-null.
#[no_mangle]
pub unsafe extern "C" fn yasvara_incfs_path_basename(
    path: *const u8,
    len: usize,
    out_offset: *mut usize,
    out_len: *mut usize,
) -> u8 {
    if path.is_null() || len == 0 || out_offset.is_null() || out_len.is_null() {
        return 0;
    }
    // SAFETY: Caller guarantees `path` is valid for `len` bytes.
    let bytes = unsafe { core::slice::from_raw_parts(path, len) };
    if bytes == b"/" {
        return 1;
    }

    let mut end = len;
    while end > 0 && bytes[end - 1] == b'/' {
        end -= 1;
    }
    if end == 0 {
        return 1;
    }

    let mut pos = end;
    while pos > 0 && bytes[pos - 1] != b'/' {
        pos -= 1;
    }

    // SAFETY: Output pointers verified non-null.
    unsafe {
        *out_offset = pos;
        *out_len = end - pos;
    }
    2
}

/// Computes `dirname(path)`.
///
/// Returns `0` for empty, `1` for `"/"`, `2` for `"."`, or `3` for slice `[out_offset..out_offset+out_len]`.
///
/// # Safety
/// `path` must be valid for `len` bytes (when `len > 0`); output pointers must be non-null.
#[no_mangle]
pub unsafe extern "C" fn yasvara_incfs_path_dirname(
    path: *const u8,
    len: usize,
    out_offset: *mut usize,
    out_len: *mut usize,
) -> u8 {
    if path.is_null() || len == 0 || out_offset.is_null() || out_len.is_null() {
        return 0;
    }
    // SAFETY: Caller guarantees `path` is valid for `len` bytes.
    let bytes = unsafe { core::slice::from_raw_parts(path, len) };
    if bytes == b"/" {
        return 1;
    }

    let mut i = len;
    while i > 0 {
        i -= 1;
        if bytes[i] == b'/' {
            if i == 0 {
                return 1;
            }
            // SAFETY: Output pointers verified non-null.
            unsafe {
                *out_offset = 0;
                *out_len = i;
            }
            return 3;
        }
    }
    2
}

/// Zero-heap-allocation POSIX path normalizer matching `android::incremental::path::normalize`.
///
/// If `path` is relative, `base[0..base_len]` (typically `getcwd()`) is prepended.
/// Returns normalized byte length, `0` on empty/invalid (`../` escape), or `-1` if `out_cap`
/// is too small.
///
/// # Safety
/// Input and output pointers must be valid for their respective lengths/capacities.
#[no_mangle]
pub unsafe extern "C" fn yasvara_incfs_path_normalize(
    base: *const u8,
    base_len: usize,
    path: *const u8,
    path_len: usize,
    out: *mut u8,
    out_cap: usize,
) -> isize {
    if path.is_null() || path_len == 0 || out.is_null() {
        return 0;
    }
    // SAFETY: Caller guarantees `path` is valid for `path_len` bytes.
    let p = unsafe { core::slice::from_raw_parts(path, path_len) };
    if p.len() >= 3 && &p[..3] == b"../" {
        return 0;
    }

    // SAFETY: Caller guarantees `out` is valid for `out_cap` writable bytes.
    let dst = unsafe { core::slice::from_raw_parts_mut(out, out_cap) };
    let mut out_len = 0usize;
    let mut idx = 0usize;

    if p[0] == b'/' {
        idx = 1;
    } else if !base.is_null() && base_len > 0 {
        if base_len > out_cap {
            return -1;
        }
        // SAFETY: Caller guarantees `base` is valid for `base_len` bytes.
        let b = unsafe { core::slice::from_raw_parts(base, base_len) };
        dst[..base_len].copy_from_slice(b);
        out_len = base_len;
    }

    while idx <= p.len() {
        let mut end = idx;
        while end < p.len() && p[end] != b'/' {
            end += 1;
        }
        let part = &p[idx..end];

        if !part.is_empty() && part != b"." {
            if part == b".." {
                if out_len == 0 {
                    return 0;
                }
                let mut slash = out_len;
                let mut found = false;
                while slash > 0 {
                    slash -= 1;
                    if dst[slash] == b'/' {
                        found = true;
                        break;
                    }
                }
                out_len = if found { slash } else { 0 };
            } else {
                if out_len + 1 + part.len() > out_cap {
                    return -1;
                }
                dst[out_len] = b'/';
                out_len += 1;
                dst[out_len..out_len + part.len()].copy_from_slice(part);
                out_len += part.len();
            }
        }

        if end == p.len() {
            break;
        }
        idx = end + 1;
    }

    out_len as isize
}

/// Checks if `size` is aligned to power-of-two `block_size`.
#[no_mangle]
pub extern "C" fn yasvara_incfs_is_block_aligned(size: usize, block_size: usize) -> bool {
    block_size != 0 && (size & (block_size - 1)) == 0
}

/// Computes ceiling block count for `data_len` bytes at `block_size`.
#[no_mangle]
pub extern "C" fn yasvara_incfs_count_blocks(data_len: usize, block_size: usize) -> usize {
    if block_size == 0 || data_len == 0 {
        return 0;
    }
    data_len.div_ceil(block_size)
}

/// Fills an array of `YasvaraIncFsDataBlock` descriptors for `data[0..data_len]`.
///
/// # Safety
/// `out_blocks` must be valid for `max_blocks` writes; `data` must be valid for `data_len` bytes.
#[no_mangle]
pub unsafe extern "C" fn yasvara_incfs_fill_data_blocks(
    out_blocks: *mut YasvaraIncFsDataBlock,
    max_blocks: usize,
    file_fd: i32,
    data: *const core::ffi::c_char,
    data_len: usize,
    block_size: u32,
    compression: i32,
    kind: i32,
) -> usize {
    if out_blocks.is_null() || data.is_null() || block_size == 0 || data_len == 0 {
        return 0;
    }
    let bs = block_size as usize;
    let num_blocks = data_len.div_ceil(bs);
    let count = if num_blocks < max_blocks { num_blocks } else { max_blocks };

    let mut remaining = data_len;
    let mut offset = 0usize;
    let mut i = 0usize;
    while i < count {
        let chunk = if remaining < bs { remaining } else { bs };
        // SAFETY: Caller guarantees `out_blocks` has space for `count` items and `data` has `data_len` bytes.
        unsafe {
            out_blocks.add(i).write(YasvaraIncFsDataBlock {
                file_fd,
                page_index: i as i32,
                compression,
                kind,
                data_size: chunk as u32,
                data: data.add(offset),
            });
        }
        offset += chunk;
        remaining -= chunk;
        i += 1;
    }
    count
}

/// Sums `(end - begin)` across `num_ranges` packed `IncFsBlockRange` pairs using AArch64 NEON.
///
/// # Safety
/// `begin_end_pairs` must be valid for reads of `num_ranges * 2` `i32` elements (or null).
#[no_mangle]
pub unsafe extern "C" fn yasvara_incfs_sum_block_ranges_neon(
    begin_end_pairs: *const i32,
    num_ranges: usize,
) -> i64 {
    if begin_end_pairs.is_null() || num_ranges == 0 {
        return 0;
    }

    let mut total: i64 = 0;
    let mut i = 0usize;

    #[cfg(target_arch = "aarch64")]
    {
        // SAFETY: NEON is mandatory on AArch64; `vld2q_s32` deinterleaves 4 `(begin, end)` pairs.
        unsafe {
            let mut acc = vdupq_n_s32(0);
            let mut chunk_iters = 0usize;
            while i + 4 <= num_ranges {
                let pairs = vld2q_s32(begin_end_pairs.add(i * 2));
                let diff = vsubq_s32(pairs.1, pairs.0);
                acc = vaddq_s32(acc, diff);
                i += 4;
                chunk_iters += 1;
                // Drain periodically to avoid 32-bit accumulator overflow on huge range lists.
                if chunk_iters == 1024 {
                    total += vaddvq_s32(acc) as i64;
                    acc = vdupq_n_s32(0);
                    chunk_iters = 0;
                }
            }
            total += vaddvq_s32(acc) as i64;
        }
    }

    while i < num_ranges {
        // SAFETY: Caller guarantees `num_ranges * 2` readable `i32` elements.
        unsafe {
            let begin = core::ptr::read_unaligned(begin_end_pairs.add(i * 2));
            let end = core::ptr::read_unaligned(begin_end_pairs.add(i * 2 + 1));
            total += (end as i64) - (begin as i64);
        }
        i += 1;
    }

    total
}

/// Branchlessly converts an Android Binder status into a negative errno value.
#[no_mangle]
pub extern "C" fn yasvara_incfs_from_binder_status(
    exception_code: i32,
    ex_service_specific: i32,
    service_specific_err: i32,
    efault: i32,
    eio: i32,
) -> i32 {
    if exception_code != ex_service_specific {
        return -eio;
    }
    if service_specific_err > 0 {
        -service_specific_err
    } else if service_specific_err == 0 {
        -efault
    } else {
        service_specific_err
    }
}

/// Computes CRC32C (Castagnoli) using ARMv8 hardware instructions on AArch64 (`+crc`).
///
/// # Safety
/// `data` must be valid for reads of `len` bytes (`len <= isize::MAX`) within a single
/// allocation, or null.
#[no_mangle]
pub unsafe extern "C" fn yasvara_incfs_crc32c(data: *const u8, len: usize) -> u32 {
    if data.is_null() || len == 0 {
        return 0;
    }
    // SAFETY: Caller guarantees `data` is valid for `len` bytes.
    let bytes = unsafe { core::slice::from_raw_parts(data, len) };
    let mut crc = !0u32;
    let mut i = 0usize;

    #[cfg(all(target_arch = "aarch64", target_feature = "crc"))]
    {
        let ptr = bytes.as_ptr();
        // SAFETY: Guarded by `target_feature = "crc"`, bounds checked per chunk, unaligned reads.
        unsafe {
            while i + 8 <= len {
                let chunk = u64::from_le(core::ptr::read_unaligned(ptr.add(i).cast::<u64>()));
                crc = __crc32cd(crc, chunk);
                i += 8;
            }
            if i + 4 <= len {
                let chunk = u32::from_le(core::ptr::read_unaligned(ptr.add(i).cast::<u32>()));
                crc = __crc32cw(crc, chunk);
                i += 4;
            }
            if i + 2 <= len {
                let chunk = u16::from_le(core::ptr::read_unaligned(ptr.add(i).cast::<u16>()));
                crc = __crc32ch(crc, chunk);
                i += 2;
            }
            if i < len {
                crc = __crc32cb(crc, *ptr.add(i));
            }
        }
        !crc
    }

    #[cfg(not(all(target_arch = "aarch64", target_feature = "crc")))]
    {
        while i < len {
            crc ^= bytes[i] as u32;
            for _ in 0..8 {
                let mask = (crc & 1).wrapping_neg();
                crc = (crc >> 1) ^ (0x82F6_3B78 & mask);
            }
            i += 1;
        }
        !crc
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_path_less_slash_priority() {
        // SAFETY: Static byte slices are valid for their lengths.
        unsafe {
            // '/' sorts before '-' (ASCII 45) and '0' (ASCII 48)
            assert!(yasvara_incfs_path_less(b"/a/b".as_ptr(), 4, b"/a-b".as_ptr(), 4));
            assert!(!yasvara_incfs_path_less(b"/a-b".as_ptr(), 4, b"/a/b".as_ptr(), 4));
            // Long common prefix (>16B NEON path)
            let p1 = b"/data/incremental/MT_data_app_vmdl123456789/mount/a";
            let p2 = b"/data/incremental/MT_data_app_vmdl123456789/mount-b";
            assert!(yasvara_incfs_path_less(p1.as_ptr(), p1.len(), p2.as_ptr(), p2.len()));
            assert!(!yasvara_incfs_path_less(p1.as_ptr(), p1.len(), p1.as_ptr(), p1.len()));
        }
    }

    #[test]
    fn test_starts_with_and_relativize() {
        let mut off = 0usize;
        let mut len = 0usize;
        // SAFETY: Valid slices and mutable output pointers.
        unsafe {
            assert!(yasvara_incfs_path_starts_with(b"/a/b/c".as_ptr(), 6, b"/a/b".as_ptr(), 4));
            assert!(!yasvara_incfs_path_starts_with(b"/a/bc".as_ptr(), 5, b"/a/b".as_ptr(), 4));
            assert!(yasvara_incfs_path_relativize(
                b"/a/b".as_ptr(),
                4,
                b"/a/b///c/d".as_ptr(),
                10,
                &mut off,
                &mut len
            ));
            assert_eq!(&b"/a/b///c/d"[off..off + len], b"c/d");
            assert!(yasvara_incfs_path_relativize(
                b"/a/b".as_ptr(),
                4,
                b"/a/b".as_ptr(),
                4,
                &mut off,
                &mut len
            ));
            assert_eq!(len, 0);
        }
    }

    #[test]
    fn test_prepare_basename_dirname() {
        let mut off = 0usize;
        let mut len = 0usize;
        // SAFETY: Valid slices and mutable output pointers.
        unsafe {
            yasvara_incfs_path_prepare_component(b"///foo/bar///".as_ptr(), 13, false, &mut off, &mut len);
            assert_eq!(&b"///foo/bar///"[off..off + len], b"/foo/bar");
            yasvara_incfs_path_prepare_component(b"///foo/bar///".as_ptr(), 13, true, &mut off, &mut len);
            assert_eq!(&b"///foo/bar///"[off..off + len], b"foo/bar");

            assert_eq!(yasvara_incfs_path_basename(b"/a/b/c///".as_ptr(), 9, &mut off, &mut len), 2);
            assert_eq!(&b"/a/b/c///"[off..off + len], b"c");
            assert_eq!(yasvara_incfs_path_basename(b"///".as_ptr(), 3, &mut off, &mut len), 1);

            assert_eq!(yasvara_incfs_path_dirname(b"/a/b/c".as_ptr(), 6, &mut off, &mut len), 3);
            assert_eq!(&b"/a/b/c"[off..off + len], b"/a/b");
            assert_eq!(yasvara_incfs_path_dirname(b"/a".as_ptr(), 2, &mut off, &mut len), 1);
            assert_eq!(yasvara_incfs_path_dirname(b"abc".as_ptr(), 3, &mut off, &mut len), 2);
        }
    }

    #[test]
    fn test_normalize() {
        let mut buf = [0u8; 256];
        // SAFETY: Valid input slices and writable output buffer.
        unsafe {
            let n = yasvara_incfs_path_normalize(
                core::ptr::null(),
                0,
                b"/a/./b/../c//d/".as_ptr(),
                15,
                buf.as_mut_ptr(),
                buf.len(),
            );
            assert_eq!(n, 6);
            assert_eq!(&buf[..6], b"/a/c/d");

            let n2 = yasvara_incfs_path_normalize(
                b"/base/dir".as_ptr(),
                9,
                b"sub/../file".as_ptr(),
                11,
                buf.as_mut_ptr(),
                buf.len(),
            );
            assert_eq!(n2, 14);
            assert_eq!(&buf[..14], b"/base/dir/file");

            // Escape root returns 0
            assert_eq!(
                yasvara_incfs_path_normalize(
                    core::ptr::null(),
                    0,
                    b"../escape".as_ptr(),
                    9,
                    buf.as_mut_ptr(),
                    buf.len(),
                ),
                0
            );
        }
    }

    #[test]
    fn test_blocks_and_ranges_neon() {
        assert!(yasvara_incfs_is_block_aligned(8192, 4096));
        assert!(!yasvara_incfs_is_block_aligned(4097, 4096));
        assert_eq!(yasvara_incfs_count_blocks(4097, 4096), 2);

        let payload = [0u8; 5000];
        let mut blocks = [
            YasvaraIncFsDataBlock {
                file_fd: 0,
                page_index: 0,
                compression: 0,
                kind: 0,
                data_size: 0,
                data: core::ptr::null(),
            },
            YasvaraIncFsDataBlock {
                file_fd: 0,
                page_index: 0,
                compression: 0,
                kind: 0,
                data_size: 0,
                data: core::ptr::null(),
            },
        ];
        // SAFETY: Valid buffers and lengths.
        let filled = unsafe {
            yasvara_incfs_fill_data_blocks(
                blocks.as_mut_ptr(),
                blocks.len(),
                7,
                payload.as_ptr().cast(),
                payload.len(),
                4096,
                0,
                0,
            )
        };
        assert_eq!(filled, 2);
        assert_eq!(blocks[0].data_size, 4096);
        assert_eq!(blocks[1].data_size, 904);
        assert_eq!(blocks[1].page_index, 1);

        // 5 ranges = 4 NEON + 1 scalar tail
        let pairs: [i32; 10] = [0, 10, 20, 25, 100, 150, 200, 201, 300, 310];
        // SAFETY: Valid slice of 5 packed pairs.
        let sum = unsafe { yasvara_incfs_sum_block_ranges_neon(pairs.as_ptr(), 5) };
        assert_eq!(sum, 10 + 5 + 50 + 1 + 10);
    }

    #[test]
    fn test_binder_status_and_crc32c() {
        assert_eq!(yasvara_incfs_from_binder_status(-8, -8, 22, 14, 5), -22);
        assert_eq!(yasvara_incfs_from_binder_status(-8, -8, 0, 14, 5), -14);
        assert_eq!(yasvara_incfs_from_binder_status(-8, -8, -13, 14, 5), -13);
        assert_eq!(yasvara_incfs_from_binder_status(-1, -8, 22, 14, 5), -5);

        let sample = b"123456789";
        // SAFETY: Valid byte slice.
        assert_eq!(unsafe { yasvara_incfs_crc32c(sample.as_ptr(), sample.len()) }, 0xE306_9283);
    }
}
