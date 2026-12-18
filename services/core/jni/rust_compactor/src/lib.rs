// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

//! Safe, zero-allocation VMA batching, advice classification, and `/proc` maps/smaps_rollup
//! parsing hot-path for `CachedAppOptimizer`.

#![cfg_attr(not(test), no_std)]

use core::ffi::c_void;
use core::slice;

pub const COMPACT_ACTION_FILE_FLAG: i32 = 1;
pub const COMPACT_ACTION_ANON_FLAG: i32 = 2;

pub const VMA_ADVICE_NONE: i32 = -1;
pub const VMA_ADVICE_COLD: i32 = 20; // MADV_COLD
pub const VMA_ADVICE_PAGEOUT: i32 = 21; // MADV_PAGEOUT

pub const PROT_READ: u16 = 0x1;
pub const PROT_WRITE: u16 = 0x2;
pub const PROT_EXEC: u16 = 0x4;

/// ABI-compatible with POSIX/Linux `struct iovec`.
#[repr(C)]
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct YasvaraIovec {
    pub iov_base: *mut c_void,
    pub iov_len: usize,
}

#[repr(C)]
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct YasvaraVmaRange {
    pub start: u64,
    pub end: u64,
}

#[repr(C)]
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub struct YasvaraVmaBatchCursor {
    pub current_index: usize,
    pub current_offset: u64,
}

#[repr(C)]
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub struct YasvaraVmaBatch {
    pub offset: usize,
    pub count: usize,
    pub total_bytes: u64,
}

#[repr(C)]
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub struct YasvaraMapsClassifyResult {
    pub pageout_count: usize,
    pub cold_count: usize,
    pub ok: bool,
}

#[repr(C)]
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub struct YasvaraSmapsRollup {
    pub rss_kb: u64,
    pub pss_kb: u64,
    pub shared_clean_kb: u64,
    pub shared_dirty_kb: u64,
    pub private_clean_kb: u64,
    pub private_dirty_kb: u64,
    pub swap_kb: u64,
    pub swap_pss_kb: u64,
    pub ok: bool,
}

/// Pure-Rust VMA advice classification matching `CachedAppOptimizer` semantics:
/// - FILE only: `inode > 0 && !is_shared` -> `MADV_COLD`
/// - ANON only: `(PROT_READ | PROT_WRITE) && !PROT_EXEC && !is_shared` -> `MADV_PAGEOUT`
/// - ALL (ANON | FILE): `inode == 0 && !is_shared` -> `MADV_PAGEOUT`, else `MADV_COLD`
#[inline]
pub fn vma_get_advice(compaction_flags: i32, vma_flags: u16, inode: u64, is_shared: bool) -> i32 {
    let compact_file = (compaction_flags & COMPACT_ACTION_FILE_FLAG) != 0;
    let compact_anon = (compaction_flags & COMPACT_ACTION_ANON_FLAG) != 0;

    match (compact_anon, compact_file) {
        (true, true) => {
            if inode == 0 && !is_shared {
                VMA_ADVICE_PAGEOUT
            } else {
                VMA_ADVICE_COLD
            }
        }
        (true, false) => {
            let has_rw = (vma_flags & (PROT_READ | PROT_WRITE)) != 0;
            let has_exec = (vma_flags & PROT_EXEC) != 0;
            if has_rw && !has_exec && !is_shared {
                VMA_ADVICE_PAGEOUT
            } else {
                VMA_ADVICE_NONE
            }
        }
        (false, true) => {
            if inode > 0 && !is_shared {
                VMA_ADVICE_COLD
            } else {
                VMA_ADVICE_NONE
            }
        }
        (false, false) => VMA_ADVICE_NONE,
    }
}

/// Pure-Rust bounds-checked VMA batch builder.
pub fn vma_next_batch(
    source_vmas: &[YasvaraVmaRange],
    cursor: &mut YasvaraVmaBatchCursor,
    dest_iovecs: &mut [YasvaraIovec],
    max_vmas_per_batch: usize,
    max_bytes_per_batch: u64,
) -> Option<YasvaraVmaBatch> {
    let vma_limit = max_vmas_per_batch.min(dest_iovecs.len());
    if vma_limit == 0 || max_bytes_per_batch == 0 || cursor.current_index >= source_vmas.len() {
        return None;
    }

    let mut count: usize = 0;
    let mut total_bytes: u64 = 0;

    while count < vma_limit && cursor.current_index < source_vmas.len() {
        let vma = source_vmas[cursor.current_index];
        let vma_start = match vma.start.checked_add(cursor.current_offset) {
            Some(s) if s < vma.end => s,
            _ => {
                // Skip empty, inverted, or already-exhausted VMA safely.
                cursor.current_offset = 0;
                cursor.current_index += 1;
                continue;
            }
        };

        let bytes_available = max_bytes_per_batch.saturating_sub(total_bytes);
        if bytes_available == 0 {
            break;
        }

        let vma_remaining = vma.end - vma_start;
        let max_chunk = bytes_available.min(usize::MAX as u64);
        let (chunk, fully_consumed) = if vma_remaining > max_chunk {
            (max_chunk, false)
        } else {
            (vma_remaining, true)
        };

        dest_iovecs[count] = YasvaraIovec {
            iov_base: (vma_start as usize) as *mut c_void,
            iov_len: chunk as usize,
        };
        total_bytes = total_bytes.saturating_add(chunk);
        count += 1;

        if fully_consumed {
            cursor.current_offset = 0;
            cursor.current_index += 1;
            if total_bytes >= max_bytes_per_batch {
                break;
            }
        } else {
            cursor.current_offset = cursor.current_offset.saturating_add(chunk);
            break;
        }
    }

    if count == 0 || total_bytes == 0 {
        None
    } else {
        Some(YasvaraVmaBatch {
            offset: 0,
            count,
            total_bytes,
        })
    }
}

/// Pure-Rust bounds-checked VMA batch consumer supporting partial VMA advancement.
pub fn vma_consume_batch(
    dest_iovecs: &mut [YasvaraIovec],
    batch: &mut YasvaraVmaBatch,
    bytes_to_consume: u64,
) -> u64 {
    let valid_end = match batch.offset.checked_add(batch.count) {
        Some(end) if end <= dest_iovecs.len() => end,
        _ => {
            batch.count = 0;
            batch.total_bytes = 0;
            return 0;
        }
    };
    let _ = valid_end;

    let target = bytes_to_consume.min(batch.total_bytes);
    let mut consumed: u64 = 0;

    while consumed < target && batch.count > 0 {
        let iov = &mut dest_iovecs[batch.offset];
        let iov_len = iov.iov_len as u64;
        let remaining = target - consumed;

        if iov_len > remaining {
            let advance = remaining as usize;
            iov.iov_base = (iov.iov_base as usize).wrapping_add(advance) as *mut c_void;
            iov.iov_len -= advance;
            consumed += remaining;
            batch.total_bytes = batch.total_bytes.saturating_sub(remaining);
            break;
        }

        consumed += iov_len;
        batch.total_bytes = batch.total_bytes.saturating_sub(iov_len);
        batch.offset += 1;
        batch.count -= 1;
    }

    consumed
}

#[inline]
fn skip_hws(bytes: &[u8], mut pos: usize) -> usize {
    while pos < bytes.len() && (bytes[pos] == b' ' || bytes[pos] == b'\t') {
        pos += 1;
    }
    pos
}

#[inline]
fn skip_non_hws(bytes: &[u8], mut pos: usize) -> usize {
    while pos < bytes.len() && bytes[pos] != b' ' && bytes[pos] != b'\t' {
        pos += 1;
    }
    pos
}

#[inline]
fn parse_hex_u64(bytes: &[u8], start: usize) -> Option<(u64, usize)> {
    let mut pos = start;
    let mut val: u64 = 0;
    while pos < bytes.len() {
        let digit = match bytes[pos] {
            b'0'..=b'9' => (bytes[pos] - b'0') as u64,
            b'a'..=b'f' => (bytes[pos] - b'a' + 10) as u64,
            b'A'..=b'F' => (bytes[pos] - b'A' + 10) as u64,
            _ => break,
        };
        val = val.checked_mul(16)?.checked_add(digit)?;
        pos += 1;
    }
    if pos == start {
        None
    } else {
        Some((val, pos))
    }
}

#[inline]
fn parse_dec_u64(bytes: &[u8], start: usize) -> Option<(u64, usize)> {
    let mut pos = start;
    let mut val: u64 = 0;
    while pos < bytes.len() {
        let b = bytes[pos];
        if !b.is_ascii_digit() {
            break;
        }
        val = val.checked_mul(10)?.checked_add((b - b'0') as u64)?;
        pos += 1;
    }
    if pos == start {
        None
    } else {
        Some((val, pos))
    }
}

/// Parses a single `/proc/<pid>/maps` line into `(start, end, vma_flags, inode, is_shared)`.
fn parse_maps_line(line: &[u8]) -> Option<(u64, u64, u16, u64, bool)> {
    let (start, pos) = parse_hex_u64(line, 0)?;
    if pos >= line.len() || line[pos] != b'-' {
        return None;
    }
    let (end, pos) = parse_hex_u64(line, pos + 1)?;
    let pos = skip_hws(line, pos);
    if pos + 4 > line.len() {
        return None;
    }

    let mut flags: u16 = 0;
    if line[pos] == b'r' {
        flags |= PROT_READ;
    } else if line[pos] != b'-' {
        return None;
    }
    if line[pos + 1] == b'w' {
        flags |= PROT_WRITE;
    } else if line[pos + 1] != b'-' {
        return None;
    }
    if line[pos + 2] == b'x' {
        flags |= PROT_EXEC;
    } else if line[pos + 2] != b'-' {
        return None;
    }
    let is_shared = match line[pos + 3] {
        b's' => true,
        b'p' => false,
        _ => return None,
    };

    // Skip offset token
    let pos = skip_hws(line, pos + 4);
    let pos = skip_non_hws(line, pos);
    // Skip dev token (major:minor)
    let pos = skip_hws(line, pos);
    let pos = skip_non_hws(line, pos);
    // Parse inode
    let pos = skip_hws(line, pos);
    let (inode, _) = parse_dec_u64(line, pos)?;

    Some((start, end, flags, inode, is_shared))
}

/// Single-pass zero-alloc `/proc/<pid>/maps` parser & classifier.
pub fn parse_maps_and_classify(
    maps_buf: &[u8],
    compaction_flags: i32,
    pageout_out: &mut [YasvaraVmaRange],
    cold_out: &mut [YasvaraVmaRange],
) -> YasvaraMapsClassifyResult {
    let mut result = YasvaraMapsClassifyResult {
        pageout_count: 0,
        cold_count: 0,
        ok: true,
    };

    for raw_line in maps_buf.split(|&b| b == b'\n') {
        let line = match raw_line.strip_suffix(b"\r") {
            Some(stripped) => stripped,
            None => raw_line,
        };
        if line.is_empty() {
            continue;
        }
        let (start, end, vma_flags, inode, is_shared) = match parse_maps_line(line) {
            Some(parsed) => parsed,
            None => {
                result.ok = false;
                return result;
            }
        };
        match vma_get_advice(compaction_flags, vma_flags, inode, is_shared) {
            VMA_ADVICE_PAGEOUT => {
                if result.pageout_count < pageout_out.len() {
                    pageout_out[result.pageout_count] = YasvaraVmaRange { start, end };
                }
                result.pageout_count += 1;
            }
            VMA_ADVICE_COLD => {
                if result.cold_count < cold_out.len() {
                    cold_out[result.cold_count] = YasvaraVmaRange { start, end };
                }
                result.cold_count += 1;
            }
            _ => {}
        }
    }

    result
}

/// Zero-alloc parser for `/proc/<pid>/smaps_rollup`.
pub fn parse_smaps_rollup(buf: &[u8]) -> YasvaraSmapsRollup {
    let mut out = YasvaraSmapsRollup::default();
    let mut parsed_any = false;

    for raw_line in buf.split(|&b| b == b'\n') {
        let line = match raw_line.strip_suffix(b"\r") {
            Some(stripped) => stripped,
            None => raw_line,
        };
        if let Some(rest) = line.strip_prefix(b"Rss:") {
            if let Some((v, _)) = parse_dec_u64(rest, skip_hws(rest, 0)) {
                out.rss_kb = v;
                parsed_any = true;
            }
        } else if let Some(rest) = line.strip_prefix(b"Pss:") {
            if let Some((v, _)) = parse_dec_u64(rest, skip_hws(rest, 0)) {
                out.pss_kb = v;
                parsed_any = true;
            }
        } else if let Some(rest) = line.strip_prefix(b"Shared_Clean:") {
            if let Some((v, _)) = parse_dec_u64(rest, skip_hws(rest, 0)) {
                out.shared_clean_kb = v;
                parsed_any = true;
            }
        } else if let Some(rest) = line.strip_prefix(b"Shared_Dirty:") {
            if let Some((v, _)) = parse_dec_u64(rest, skip_hws(rest, 0)) {
                out.shared_dirty_kb = v;
                parsed_any = true;
            }
        } else if let Some(rest) = line.strip_prefix(b"Private_Clean:") {
            if let Some((v, _)) = parse_dec_u64(rest, skip_hws(rest, 0)) {
                out.private_clean_kb = v;
                parsed_any = true;
            }
        } else if let Some(rest) = line.strip_prefix(b"Private_Dirty:") {
            if let Some((v, _)) = parse_dec_u64(rest, skip_hws(rest, 0)) {
                out.private_dirty_kb = v;
                parsed_any = true;
            }
        } else if let Some(rest) = line.strip_prefix(b"Swap:") {
            if let Some((v, _)) = parse_dec_u64(rest, skip_hws(rest, 0)) {
                out.swap_kb = v;
                parsed_any = true;
            }
        } else if let Some(rest) = line.strip_prefix(b"SwapPss:") {
            if let Some((v, _)) = parse_dec_u64(rest, skip_hws(rest, 0)) {
                out.swap_pss_kb = v;
                parsed_any = true;
            }
        }
    }

    out.ok = parsed_any;
    out
}

// ── C FFI Entrypoints ───────────────────────────────────────────────────────

#[no_mangle]
pub extern "C" fn yasvara_vma_get_advice(
    compaction_flags: i32,
    vma_flags: u16,
    inode: u64,
    is_shared: bool,
) -> i32 {
    vma_get_advice(compaction_flags, vma_flags, inode, is_shared)
}

#[no_mangle]
pub unsafe extern "C" fn yasvara_vma_next_batch(
    source_vmas: *const YasvaraVmaRange,
    source_len: usize,
    cursor: *mut YasvaraVmaBatchCursor,
    dest_iovecs: *mut YasvaraIovec,
    dest_cap: usize,
    max_vmas_per_batch: usize,
    max_bytes_per_batch: u64,
    out_batch: *mut YasvaraVmaBatch,
) -> bool {
    if out_batch.is_null() {
        return false;
    }
    *out_batch = YasvaraVmaBatch::default();

    if source_vmas.is_null() || cursor.is_null() || dest_iovecs.is_null() {
        return false;
    }

    let source_slice = slice::from_raw_parts(source_vmas, source_len);
    let dest_slice = slice::from_raw_parts_mut(dest_iovecs, dest_cap);
    let cursor_ref = &mut *cursor;

    match vma_next_batch(
        source_slice,
        cursor_ref,
        dest_slice,
        max_vmas_per_batch,
        max_bytes_per_batch,
    ) {
        Some(batch) => {
            *out_batch = batch;
            true
        }
        None => false,
    }
}

#[no_mangle]
pub unsafe extern "C" fn yasvara_vma_consume_batch(
    dest_iovecs: *mut YasvaraIovec,
    dest_cap: usize,
    batch: *mut YasvaraVmaBatch,
    bytes_to_consume: u64,
) -> u64 {
    if dest_iovecs.is_null() || batch.is_null() {
        return 0;
    }
    let dest_slice = slice::from_raw_parts_mut(dest_iovecs, dest_cap);
    let batch_ref = &mut *batch;
    vma_consume_batch(dest_slice, batch_ref, bytes_to_consume)
}

#[no_mangle]
pub unsafe extern "C" fn yasvara_parse_maps_and_classify(
    maps_buf: *const u8,
    maps_len: usize,
    compaction_flags: i32,
    pageout_out: *mut YasvaraVmaRange,
    pageout_cap: usize,
    cold_out: *mut YasvaraVmaRange,
    cold_cap: usize,
) -> YasvaraMapsClassifyResult {
    if maps_buf.is_null() {
        return YasvaraMapsClassifyResult {
            pageout_count: 0,
            cold_count: 0,
            ok: maps_len == 0,
        };
    }

    let buf = slice::from_raw_parts(maps_buf, maps_len);
    let pageout_slice = if pageout_out.is_null() || pageout_cap == 0 {
        &mut []
    } else {
        slice::from_raw_parts_mut(pageout_out, pageout_cap)
    };
    let cold_slice = if cold_out.is_null() || cold_cap == 0 {
        &mut []
    } else {
        slice::from_raw_parts_mut(cold_out, cold_cap)
    };

    parse_maps_and_classify(buf, compaction_flags, pageout_slice, cold_slice)
}

#[no_mangle]
pub unsafe extern "C" fn yasvara_parse_smaps_rollup(
    buf: *const u8,
    len: usize,
) -> YasvaraSmapsRollup {
    if buf.is_null() || len == 0 {
        return YasvaraSmapsRollup::default();
    }
    let slice = slice::from_raw_parts(buf, len);
    parse_smaps_rollup(slice)
}

// ── Unit Tests ──────────────────────────────────────────────────────────────

#[cfg(test)]
mod tests {
    use super::*;

    fn empty_iovecs(n: usize) -> Vec<YasvaraIovec> {
        vec![
            YasvaraIovec {
                iov_base: core::ptr::null_mut(),
                iov_len: 0,
            };
            n
        ]
    }

    #[test]
    fn test_advice_classification_file_anon_all() {
        let all = COMPACT_ACTION_FILE_FLAG | COMPACT_ACTION_ANON_FLAG;

        // None
        assert_eq!(vma_get_advice(0, PROT_READ | PROT_WRITE, 0, false), VMA_ADVICE_NONE);

        // FILE only
        assert_eq!(
            vma_get_advice(COMPACT_ACTION_FILE_FLAG, PROT_READ, 1234, false),
            VMA_ADVICE_COLD
        );
        assert_eq!(
            vma_get_advice(COMPACT_ACTION_FILE_FLAG, PROT_READ, 1234, true),
            VMA_ADVICE_NONE
        );
        assert_eq!(
            vma_get_advice(COMPACT_ACTION_FILE_FLAG, PROT_READ, 0, false),
            VMA_ADVICE_NONE
        );

        // ANON only
        assert_eq!(
            vma_get_advice(COMPACT_ACTION_ANON_FLAG, PROT_READ | PROT_WRITE, 0, false),
            VMA_ADVICE_PAGEOUT
        );
        assert_eq!(
            vma_get_advice(COMPACT_ACTION_ANON_FLAG, PROT_READ, 99, false),
            VMA_ADVICE_PAGEOUT
        );
        assert_eq!(
            vma_get_advice(COMPACT_ACTION_ANON_FLAG, PROT_READ | PROT_EXEC, 0, false),
            VMA_ADVICE_NONE
        );
        assert_eq!(
            vma_get_advice(COMPACT_ACTION_ANON_FLAG, PROT_READ | PROT_WRITE, 0, true),
            VMA_ADVICE_NONE
        );
        assert_eq!(
            vma_get_advice(COMPACT_ACTION_ANON_FLAG, 0, 0, false),
            VMA_ADVICE_NONE
        );

        // ALL (ANON | FILE)
        assert_eq!(vma_get_advice(all, PROT_READ | PROT_WRITE, 0, false), VMA_ADVICE_PAGEOUT);
        assert_eq!(vma_get_advice(all, PROT_READ | PROT_WRITE, 0, true), VMA_ADVICE_COLD);
        assert_eq!(vma_get_advice(all, PROT_READ | PROT_EXEC, 42, false), VMA_ADVICE_COLD);
        assert_eq!(vma_get_advice(all, PROT_READ, 42, true), VMA_ADVICE_COLD);
    }

    #[test]
    fn test_batch_max_vma_count_boundary() {
        let vmas = [
            YasvaraVmaRange { start: 0x1000, end: 0x2000 },
            YasvaraVmaRange { start: 0x3000, end: 0x4000 },
            YasvaraVmaRange { start: 0x5000, end: 0x6000 },
        ];
        let mut cursor = YasvaraVmaBatchCursor::default();
        let mut iovs = empty_iovecs(4);

        let b1 = vma_next_batch(&vmas, &mut cursor, &mut iovs, 2, 1 << 20).unwrap();
        assert_eq!(b1, YasvaraVmaBatch { offset: 0, count: 2, total_bytes: 0x2000 });
        assert_eq!(iovs[0].iov_base as usize, 0x1000);
        assert_eq!(iovs[0].iov_len, 0x1000);
        assert_eq!(iovs[1].iov_base as usize, 0x3000);
        assert_eq!(iovs[1].iov_len, 0x1000);
        assert_eq!(cursor, YasvaraVmaBatchCursor { current_index: 2, current_offset: 0 });

        let b2 = vma_next_batch(&vmas, &mut cursor, &mut iovs, 2, 1 << 20).unwrap();
        assert_eq!(b2, YasvaraVmaBatch { offset: 0, count: 1, total_bytes: 0x1000 });
        assert_eq!(iovs[0].iov_base as usize, 0x5000);
        assert_eq!(iovs[0].iov_len, 0x1000);
        assert_eq!(cursor, YasvaraVmaBatchCursor { current_index: 3, current_offset: 0 });

        assert!(vma_next_batch(&vmas, &mut cursor, &mut iovs, 2, 1 << 20).is_none());
    }

    #[test]
    fn test_batch_max_bytes_splitting_and_exact_boundary() {
        // VMA 0: 4 KiB, VMA 1: 12 KiB (split across 8 KiB max_bytes_per_batch)
        // VMA 2: 8 KiB (hits exact 8 KiB boundary)
        let vmas = [
            YasvaraVmaRange { start: 0x10000, end: 0x11000 },
            YasvaraVmaRange { start: 0x20000, end: 0x23000 },
            YasvaraVmaRange { start: 0x30000, end: 0x32000 },
        ];
        let mut cursor = YasvaraVmaBatchCursor::default();
        let mut iovs = empty_iovecs(8);

        // Batch 1: 4 KiB from VMA 0 + 4 KiB from VMA 1 = 8 KiB
        let b1 = vma_next_batch(&vmas, &mut cursor, &mut iovs, 8, 0x2000).unwrap();
        assert_eq!(b1, YasvaraVmaBatch { offset: 0, count: 2, total_bytes: 0x2000 });
        assert_eq!(iovs[0].iov_base as usize, 0x10000);
        assert_eq!(iovs[0].iov_len, 0x1000);
        assert_eq!(iovs[1].iov_base as usize, 0x20000);
        assert_eq!(iovs[1].iov_len, 0x1000);
        assert_eq!(cursor, YasvaraVmaBatchCursor { current_index: 1, current_offset: 0x1000 });

        // Batch 2: remaining 8 KiB from VMA 1 (exact boundary -> must advance to index 2!)
        let b2 = vma_next_batch(&vmas, &mut cursor, &mut iovs, 8, 0x2000).unwrap();
        assert_eq!(b2, YasvaraVmaBatch { offset: 0, count: 1, total_bytes: 0x2000 });
        assert_eq!(iovs[0].iov_base as usize, 0x21000);
        assert_eq!(iovs[0].iov_len, 0x2000);
        assert_eq!(cursor, YasvaraVmaBatchCursor { current_index: 2, current_offset: 0 });

        // Batch 3: full 8 KiB from VMA 2
        let b3 = vma_next_batch(&vmas, &mut cursor, &mut iovs, 8, 0x2000).unwrap();
        assert_eq!(b3, YasvaraVmaBatch { offset: 0, count: 1, total_bytes: 0x2000 });
        assert_eq!(iovs[0].iov_base as usize, 0x30000);
        assert_eq!(iovs[0].iov_len, 0x2000);
        assert_eq!(cursor, YasvaraVmaBatchCursor { current_index: 3, current_offset: 0 });

        assert!(vma_next_batch(&vmas, &mut cursor, &mut iovs, 8, 0x2000).is_none());
    }

    #[test]
    fn test_batch_skips_empty_and_inverted_vmas() {
        let vmas = [
            YasvaraVmaRange { start: 0x2000, end: 0x2000 }, // empty
            YasvaraVmaRange { start: 0x5000, end: 0x4000 }, // inverted
            YasvaraVmaRange { start: 0x6000, end: 0x7000 }, // valid
        ];
        let mut cursor = YasvaraVmaBatchCursor::default();
        let mut iovs = empty_iovecs(4);

        let b = vma_next_batch(&vmas, &mut cursor, &mut iovs, 4, 0x10000).unwrap();
        assert_eq!(b, YasvaraVmaBatch { offset: 0, count: 1, total_bytes: 0x1000 });
        assert_eq!(iovs[0].iov_base as usize, 0x6000);
        assert_eq!(iovs[0].iov_len, 0x1000);
    }

    #[test]
    fn test_partial_and_multi_vma_consumption() {
        let vmas = [
            YasvaraVmaRange { start: 0x10000, end: 0x13000 }, // 12 KiB
            YasvaraVmaRange { start: 0x20000, end: 0x22000 }, // 8 KiB
            YasvaraVmaRange { start: 0x30000, end: 0x31000 }, // 4 KiB
        ];
        let mut cursor = YasvaraVmaBatchCursor::default();
        let mut iovs = empty_iovecs(4);
        let mut batch = vma_next_batch(&vmas, &mut cursor, &mut iovs, 4, 1 << 20).unwrap();
        assert_eq!(batch.total_bytes, 0x6000);

        // Consume 4 KiB partially from VMA 0
        assert_eq!(vma_consume_batch(&mut iovs, &mut batch, 0x1000), 0x1000);
        assert_eq!(batch, YasvaraVmaBatch { offset: 0, count: 3, total_bytes: 0x5000 });
        assert_eq!(iovs[0].iov_base as usize, 0x11000);
        assert_eq!(iovs[0].iov_len, 0x2000);

        // Consume 12 KiB spanning rest of VMA 0 (8 KiB) + half of VMA 1 (4 KiB)
        assert_eq!(vma_consume_batch(&mut iovs, &mut batch, 0x3000), 0x3000);
        assert_eq!(batch, YasvaraVmaBatch { offset: 1, count: 2, total_bytes: 0x2000 });
        assert_eq!(iovs[1].iov_base as usize, 0x21000);
        assert_eq!(iovs[1].iov_len, 0x1000);

        // Request more than remaining (clamped to remaining 8 KiB)
        assert_eq!(vma_consume_batch(&mut iovs, &mut batch, 0x99999), 0x2000);
        assert_eq!(batch, YasvaraVmaBatch { offset: 3, count: 0, total_bytes: 0 });

        // Consuming from empty batch returns 0
        assert_eq!(vma_consume_batch(&mut iovs, &mut batch, 0x1000), 0);
    }

    #[test]
    fn test_parse_maps_and_classify() {
        let sample = concat!(
            "7f8a123000-7f8a125000 r-xp 00000000 fc:02 12345 /system/lib64/libc.so\n",
            "7f8a125000-7f8a129000 rw-p 00000000 00:00 0\n",
            "7f8a129000-7f8a12b000 rw-s 00000000 00:04 6789 /dev/ashmem/foo\n",
            "7f8a12b000-7f8a12f000 r--p 00001000 fc:02 54321 /data/app/base.apk\n",
        );

        let mut pageout = [YasvaraVmaRange { start: 0, end: 0 }; 8];
        let mut cold = [YasvaraVmaRange { start: 0, end: 0 }; 8];

        // FULL compaction (ANON | FILE):
        // line 1: inode=12345, private -> COLD
        // line 2: inode=0, private -> PAGEOUT
        // line 3: inode=6789, shared -> COLD
        // line 4: inode=54321, private -> COLD
        let res = parse_maps_and_classify(
            sample.as_bytes(),
            COMPACT_ACTION_ANON_FLAG | COMPACT_ACTION_FILE_FLAG,
            &mut pageout,
            &mut cold,
        );
        assert!(res.ok);
        assert_eq!(res.pageout_count, 1);
        assert_eq!(res.cold_count, 3);
        assert_eq!(pageout[0], YasvaraVmaRange { start: 0x7f8a125000, end: 0x7f8a129000 });
        assert_eq!(cold[0], YasvaraVmaRange { start: 0x7f8a123000, end: 0x7f8a125000 });
        assert_eq!(cold[1], YasvaraVmaRange { start: 0x7f8a129000, end: 0x7f8a12b000 });
        assert_eq!(cold[2], YasvaraVmaRange { start: 0x7f8a12b000, end: 0x7f8a12f000 });

        // ANON only:
        // line 1: r-x -> NONE
        // line 2: rw- private -> PAGEOUT
        // line 3: rw- shared -> NONE
        // line 4: r-- private -> PAGEOUT
        let res_anon = parse_maps_and_classify(
            sample.as_bytes(),
            COMPACT_ACTION_ANON_FLAG,
            &mut pageout,
            &mut cold,
        );
        assert!(res_anon.ok);
        assert_eq!(res_anon.pageout_count, 2);
        assert_eq!(res_anon.cold_count, 0);

        // Overflow count reporting when output slice is too small
        let mut tiny_cold = [YasvaraVmaRange { start: 0, end: 0 }; 1];
        let res_small = parse_maps_and_classify(
            sample.as_bytes(),
            COMPACT_ACTION_FILE_FLAG,
            &mut [],
            &mut tiny_cold,
        );
        assert!(res_small.ok);
        assert_eq!(res_small.cold_count, 2);
        assert_eq!(tiny_cold[0], YasvaraVmaRange { start: 0x7f8a123000, end: 0x7f8a125000 });
    }

    #[test]
    fn test_parse_smaps_rollup() {
        let sample = concat!(
            "12c00000-7fffa1b2c000 ---p 00000000 00:00 0                              [rollup]\n",
            "Rss:               12340 kB\n",
            "Pss:                8120 kB\n",
            "Shared_Clean:       5120 kB\n",
            "Shared_Dirty:        100 kB\n",
            "Private_Clean:      3120 kB\n",
            "Private_Dirty:      4000 kB\n",
            "Swap:               2048 kB\n",
            "SwapPss:            1024 kB\n",
        );
        let r = parse_smaps_rollup(sample.as_bytes());
        assert!(r.ok);
        assert_eq!(r.rss_kb, 12340);
        assert_eq!(r.pss_kb, 8120);
        assert_eq!(r.shared_clean_kb, 5120);
        assert_eq!(r.shared_dirty_kb, 100);
        assert_eq!(r.private_clean_kb, 3120);
        assert_eq!(r.private_dirty_kb, 4000);
        assert_eq!(r.swap_kb, 2048);
        assert_eq!(r.swap_pss_kb, 1024);
    }

    #[test]
    fn test_ffi_null_safety() {
        unsafe {
            assert!(!yasvara_vma_next_batch(
                core::ptr::null(),
                0,
                core::ptr::null_mut(),
                core::ptr::null_mut(),
                0,
                16,
                4096,
                core::ptr::null_mut(),
            ));
            assert_eq!(
                yasvara_vma_consume_batch(core::ptr::null_mut(), 0, core::ptr::null_mut(), 4096),
                0
            );
            let r = yasvara_parse_smaps_rollup(core::ptr::null(), 0);
            assert!(!r.ok);
        }
    }
}
