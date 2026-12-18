// Copyright (C) 2026 The Yasvara Project
//
// Licensed under the Apache License, Version 2.0 (the "License");
// you may not use this file except in compliance with the License.
// You may obtain a copy of the License at
//
//      http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing, software
// distributed under the License is distributed on an "AS IS" BASIS,
// WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
// See the License for the specific language governing permissions and
// limitations under the License.

//! Zero-allocation parsers and aggregators for Android's
//! `KernelSingleProcessCpuThreadReader` JNI hot-path.

use core::ptr;
use core::slice;

const NSEC_PER_MSEC: u64 = 1_000_000;

/// Fast inline ASCII unsigned 64-bit integer parser.
///
/// Parses leading ASCII decimal digits from `bytes`, returning `Some((value, rest))`
/// if at least one digit was consumed without overflowing `u64`.
#[inline(always)]
fn parse_u64_prefix(bytes: &[u8]) -> Option<(u64, &[u8])> {
    let mut acc: u64 = 0;
    let mut i = 0usize;
    let len = bytes.len();

    while i < len {
        let d = bytes[i].wrapping_sub(b'0');
        if d > 9 {
            break;
        }
        acc = acc.checked_mul(10)?.checked_add(d as u64)?;
        i += 1;
    }

    if i == 0 {
        None
    } else {
        Some((acc, &bytes[i..]))
    }
}

/// Skips ASCII spaces and horizontal tabs.
#[inline(always)]
fn skip_hws(mut bytes: &[u8]) -> &[u8] {
    while let Some(&b) = bytes.first() {
        if b == b' ' || b == b'\t' {
            bytes = &bytes[1..];
        } else {
            break;
        }
    }
    bytes
}

/// Extracts the thread `comm` slice enclosed between the first `(` and last `)`
/// of a Linux `/proc/<pid>/task/<tid>/stat` line.
#[inline]
fn extract_stat_comm_slice(stat: &[u8]) -> Option<&[u8]> {
    let open = stat.iter().position(|&b| b == b'(')?;
    let close = stat.iter().rposition(|&b| b == b')')?;
    if close <= open {
        return None;
    }
    Some(&stat[open + 1..close])
}

/// Computes the length of a NUL-terminated C byte string.
///
/// # Safety
/// `ptr` must point to a valid NUL-terminated byte sequence.
#[inline]
unsafe fn c_strlen(mut ptr: *const u8) -> usize {
    let mut len = 0usize;
    // SAFETY: Caller guarantees `ptr` is valid up to and including the NUL byte.
    unsafe {
        while *ptr != 0 {
            ptr = ptr.add(1);
            len += 1;
        }
    }
    len
}

/// Core zero-alloc `/proc/<pid>/task/<tid>/time_in_state` parser.
fn parse_time_in_state_inner(
    buf: &[u8],
    jiffy_millis: u64,
    is_selected: bool,
    out_thread_cpu_times: &mut [u64],
    mut out_selected_thread_cpu_times: Option<&mut [u64]>,
) -> Result<usize, ()> {
    let mut idx = 0usize;
    let freq_count = out_thread_cpu_times.len();

    for raw_line in buf.split(|&b| b == b'\n') {
        // Strip optional trailing '\r' and leading/trailing horizontal whitespace.
        let line = match raw_line.last() {
            Some(&b'\r') => &raw_line[..raw_line.len() - 1],
            _ => raw_line,
        };
        let line = skip_hws(line);
        if line.is_empty() {
            continue;
        }

        // Skip non-numeric cluster header lines such as "cpu0" or "policy4".
        if !line[0].is_ascii_digit() {
            continue;
        }

        // Parse `<frequency_khz> <time_ticks>`.
        let (_freq, rest) = parse_u64_prefix(line).ok_or(())?;
        let rest_after_ws = skip_hws(rest);
        // Require at least one separator space/tab between frequency and time.
        if rest_after_ws.len() == rest.len() {
            return Err(());
        }
        let (ticks, trailing) = parse_u64_prefix(rest_after_ws).ok_or(())?;
        let trailing = skip_hws(trailing);
        if !trailing.is_empty() {
            return Err(());
        }

        if idx < freq_count {
            let delta = ticks.saturating_mul(jiffy_millis);
            out_thread_cpu_times[idx] = out_thread_cpu_times[idx].saturating_add(delta);
            if is_selected {
                if let Some(ref mut selected) = out_selected_thread_cpu_times {
                    if idx < selected.len() {
                        selected[idx] = selected[idx].saturating_add(delta);
                    }
                }
            }
        }
        idx += 1;
    }

    Ok(idx)
}

/// Parses a `/proc/<pid>/task/<tid>/time_in_state` buffer without allocations,
/// accumulating `time_ticks * jiffy_millis` directly into the caller's output buffers.
///
/// # Safety
/// - When `len > 0`, `buf` must be valid for reads of `len` bytes.
/// - When `freq_count > 0`, `out_thread_cpu_times` must be valid for reads/writes
///   of `freq_count` `u64` elements.
/// - When `is_selected` is `true` and `out_selected_thread_cpu_times` is non-null,
///   it must be valid for reads/writes of `freq_count` `u64` elements and must not
///   alias `out_thread_cpu_times`.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn yasvara_kcpu_parse_time_in_state(
    buf: *const u8,
    len: usize,
    jiffy_millis: u64,
    is_selected: bool,
    out_thread_cpu_times: *mut u64,
    out_selected_thread_cpu_times: *mut u64,
    freq_count: usize,
) -> isize {
    if len > 0 && buf.is_null() {
        return -1;
    }
    if freq_count > 0 && out_thread_cpu_times.is_null() {
        return -1;
    }

    let input = if len == 0 {
        &[]
    } else {
        // SAFETY: Validated non-null and caller guarantees `len` readable bytes.
        unsafe { slice::from_raw_parts(buf, len) }
    };

    let out_all = if freq_count == 0 {
        &mut []
    } else {
        // SAFETY: Validated non-null and caller guarantees `freq_count` writable u64s.
        unsafe { slice::from_raw_parts_mut(out_thread_cpu_times, freq_count) }
    };

    let out_sel = if is_selected && freq_count > 0 && !out_selected_thread_cpu_times.is_null() {
        // SAFETY: Caller guarantees non-aliasing `freq_count` writable u64s.
        Some(unsafe { slice::from_raw_parts_mut(out_selected_thread_cpu_times, freq_count) })
    } else {
        None
    };

    match parse_time_in_state_inner(input, jiffy_millis, is_selected, out_all, out_sel) {
        Ok(count) => isize::try_from(count).unwrap_or(-1),
        Err(()) => -1,
    }
}

/// Extracts the `(comm)` thread name from a Linux `/proc/<pid>/task/<tid>/stat` buffer.
///
/// # Safety
/// - When `stat_len > 0`, `stat_buf` must be valid for reads of `stat_len` bytes.
/// - When `out_comm` is non-null and `out_cap > 0`, `out_comm` must be valid for
///   writes of `out_cap` bytes.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn yasvara_kcpu_extract_stat_comm(
    stat_buf: *const u8,
    stat_len: usize,
    out_comm: *mut u8,
    out_cap: usize,
) -> isize {
    if stat_len == 0 || stat_buf.is_null() {
        return -1;
    }

    // SAFETY: Validated non-null and caller guarantees `stat_len` readable bytes.
    let stat = unsafe { slice::from_raw_parts(stat_buf, stat_len) };
    let Some(comm) = extract_stat_comm_slice(stat) else {
        return -1;
    };

    if !out_comm.is_null() && out_cap > 0 {
        let copy_len = comm.len().min(out_cap - 1);
        // SAFETY: `out_comm` has at least `out_cap` writable bytes and `copy_len < out_cap`.
        unsafe {
            ptr::copy_nonoverlapping(comm.as_ptr(), out_comm, copy_len);
            *out_comm.add(copy_len) = 0;
        }
    }

    isize::try_from(comm.len()).unwrap_or(-1)
}

/// Returns `true` if the `(comm)` thread name in `stat_buf` starts with any prefix
/// in `prefixes[0..prefix_count]`.
///
/// # Safety
/// - When `stat_len > 0`, `stat_buf` must be valid for reads of `stat_len` bytes.
/// - When `prefix_count > 0`, `prefixes` must be valid for reads of `prefix_count`
///   pointers, and each non-null `prefixes[i]` must be valid for `prefix_lens[i]`
///   bytes (if `prefix_lens` is non-null) or NUL-terminated (if `prefix_lens` is null).
#[unsafe(no_mangle)]
pub unsafe extern "C" fn yasvara_kcpu_stat_matches_prefix(
    stat_buf: *const u8,
    stat_len: usize,
    prefixes: *const *const u8,
    prefix_lens: *const usize,
    prefix_count: usize,
) -> bool {
    if stat_len == 0 || stat_buf.is_null() || prefix_count == 0 || prefixes.is_null() {
        return false;
    }

    // SAFETY: Validated non-null and caller guarantees `stat_len` readable bytes.
    let stat = unsafe { slice::from_raw_parts(stat_buf, stat_len) };
    let Some(comm) = extract_stat_comm_slice(stat) else {
        return false;
    };

    // SAFETY: Validated non-null and caller guarantees `prefix_count` entries.
    let prefix_ptrs = unsafe { slice::from_raw_parts(prefixes, prefix_count) };
    let lens_opt = if prefix_lens.is_null() {
        None
    } else {
        // SAFETY: Caller guarantees `prefix_count` lengths when non-null.
        Some(unsafe { slice::from_raw_parts(prefix_lens, prefix_count) })
    };

    for (i, &p) in prefix_ptrs.iter().enumerate() {
        if p.is_null() {
            continue;
        }
        let plen = match lens_opt {
            Some(lens) => lens[i],
            // SAFETY: Caller guarantees NUL-terminated C string when `prefix_lens` is null.
            None => unsafe { c_strlen(p) },
        };
        let prefix = if plen == 0 {
            &[]
        } else {
            // SAFETY: Validated non-null and valid for `plen` bytes.
            unsafe { slice::from_raw_parts(p, plen) }
        };
        if comm.starts_with(prefix) {
            return true;
        }
    }

    false
}

/// Flattens one cluster's nanosecond CPU times into milliseconds (`ns / 1_000_000`),
/// writing into `out_ms[out_offset..]` while `index < out_cap`.
///
/// Returns `out_offset.saturating_add(cluster_len)` to match the frequency-count
/// validation semantics of `KernelSingleProcessCpuThreadReader`.
///
/// # Safety
/// - When `cluster_len > 0`, `cluster_ns` must be valid for reads of `cluster_len` `u64`s.
/// - When `out_cap > 0`, `out_ms` must be valid for writes of `out_cap` `i64`s.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn yasvara_kcpu_flatten_cluster_ns_to_ms(
    cluster_ns: *const u64,
    cluster_len: usize,
    out_ms: *mut i64,
    out_offset: usize,
    out_cap: usize,
) -> usize {
    if cluster_len == 0 {
        return out_offset;
    }

    if !cluster_ns.is_null() && !out_ms.is_null() && out_offset < out_cap {
        let writable = (out_cap - out_offset).min(cluster_len);
        // SAFETY: Validated non-null and bounded by `cluster_len` / `out_cap`.
        let src = unsafe { slice::from_raw_parts(cluster_ns, writable) };
        let dst = unsafe { slice::from_raw_parts_mut(out_ms.add(out_offset), writable) };

        for (d, &ns) in dst.iter_mut().zip(src.iter()) {
            *d = (ns / NSEC_PER_MSEC) as i64;
        }
    }

    out_offset.saturating_add(cluster_len)
}

/// Adds `selected_ms[i]` into `all_ms[i]` for `0 <= i < count` in place.
///
/// # Safety
/// When `count > 0`, `all_ms` and `selected_ms` must be valid for `count` `i64`s
/// and must not alias.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn yasvara_kcpu_accumulate_selected_ms(
    all_ms: *mut i64,
    selected_ms: *const i64,
    count: usize,
) {
    if count == 0 || all_ms.is_null() || selected_ms.is_null() {
        return;
    }

    // SAFETY: Caller guarantees valid, non-aliasing slices of length `count`.
    let dst = unsafe { slice::from_raw_parts_mut(all_ms, count) };
    let src = unsafe { slice::from_raw_parts(selected_ms, count) };

    for (a, &s) in dst.iter_mut().zip(src.iter()) {
        *a = a.wrapping_add(s);
    }
}

/// Parses a `MockCpuTimeInStateReader` aggregation string formatted as
/// `"aggKey:t0_0 t0_1 ...:t1_0 t1_1 ..."` in a single zero-alloc pass.
///
/// # Safety
/// - When `line_len > 0`, `line` must be valid for reads of `line_len` bytes.
/// - Any non-null output pointer must be valid for writes of its specified capacity.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn yasvara_kcpu_parse_mock_agg_line(
    line: *const u8,
    line_len: usize,
    out_agg_key: *mut u16,
    out_times: *mut u64,
    max_times: usize,
    out_cluster_sizes: *mut usize,
    max_clusters: usize,
    out_cluster_count: *mut usize,
) -> isize {
    if line_len == 0 || line.is_null() {
        return -1;
    }

    // SAFETY: Validated non-null and caller guarantees `line_len` readable bytes.
    let bytes = unsafe { slice::from_raw_parts(line, line_len) };

    let mut fields = bytes.split(|&b| b == b':');
    let Some(key_bytes) = fields.next() else {
        return -1;
    };

    let Some((key_u64, key_rest)) = parse_u64_prefix(key_bytes) else {
        return -1;
    };
    if !key_rest.is_empty() || key_u64 > u16::MAX as u64 {
        return -1;
    }

    if !out_agg_key.is_null() {
        // SAFETY: Caller guarantees `out_agg_key` is writable when non-null.
        unsafe {
            *out_agg_key = key_u64 as u16;
        }
    }

    let times_buf = if !out_times.is_null() && max_times > 0 {
        // SAFETY: Caller guarantees `max_times` writable u64s.
        unsafe { slice::from_raw_parts_mut(out_times, max_times) }
    } else {
        &mut []
    };

    let cluster_sizes_buf = if !out_cluster_sizes.is_null() && max_clusters > 0 {
        // SAFETY: Caller guarantees `max_clusters` writable usizes.
        unsafe { slice::from_raw_parts_mut(out_cluster_sizes, max_clusters) }
    } else {
        &mut []
    };

    let mut total_times = 0usize;
    let mut cluster_count = 0usize;

    for cluster_field in fields {
        let mut cluster_len = 0usize;
        for token in cluster_field.split(|&b| b == b' ') {
            if token.is_empty() {
                continue;
            }
            let Some((val, rest)) = parse_u64_prefix(token) else {
                return -1;
            };
            if !rest.is_empty() {
                return -1;
            }
            if total_times < times_buf.len() {
                times_buf[total_times] = val;
            }
            total_times += 1;
            cluster_len += 1;
        }
        if cluster_count < cluster_sizes_buf.len() {
            cluster_sizes_buf[cluster_count] = cluster_len;
        }
        cluster_count += 1;
    }

    if !out_cluster_count.is_null() {
        // SAFETY: Caller guarantees `out_cluster_count` is writable when non-null.
        unsafe {
            *out_cluster_count = cluster_count;
        }
    }

    isize::try_from(total_times).unwrap_or(-1)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_parse_time_in_state_single_and_multi_cluster() {
        let sample = b"cpu0\n300000 12\n691200 5\n\ncpu4\n710400 100\n2803200 250\n";
        let mut all = [10u64, 20, 30, 40];
        let mut sel = [1u64, 2, 3, 4];

        let parsed = unsafe {
            yasvara_kcpu_parse_time_in_state(
                sample.as_ptr(),
                sample.len(),
                10, // 10ms per jiffy (USER_HZ = 100)
                true,
                all.as_mut_ptr(),
                sel.as_mut_ptr(),
                all.len(),
            )
        };

        assert_eq!(parsed, 4);
        assert_eq!(all, [130, 70, 1030, 2540]);
        assert_eq!(sel, [121, 52, 1003, 2504]);
    }

    #[test]
    fn test_parse_time_in_state_unselected_does_not_touch_selected() {
        let sample = b"300000\t4\r\n576000   7\r\n";
        let mut all = [0u64; 2];
        let mut sel = [99u64; 2];

        let parsed = unsafe {
            yasvara_kcpu_parse_time_in_state(
                sample.as_ptr(),
                sample.len(),
                10,
                false,
                all.as_mut_ptr(),
                sel.as_mut_ptr(),
                2,
            )
        };

        assert_eq!(parsed, 2);
        assert_eq!(all, [40, 70]);
        assert_eq!(sel, [99, 99]);
    }

    #[test]
    fn test_parse_time_in_state_extra_entries_and_errors() {
        // More frequencies in file than output buffer: parses all, writes bounded.
        let sample = b"100 1\n200 2\n300 3";
        let mut all = [0u64; 2];
        let parsed = unsafe {
            yasvara_kcpu_parse_time_in_state(
                sample.as_ptr(),
                sample.len(),
                1,
                false,
                all.as_mut_ptr(),
                ptr::null_mut(),
                2,
            )
        };
        assert_eq!(parsed, 3);
        assert_eq!(all, [1, 2]);

        // Malformed line (missing time column)
        let bad = b"300000\n";
        assert_eq!(
            unsafe {
                yasvara_kcpu_parse_time_in_state(
                    bad.as_ptr(),
                    bad.len(),
                    10,
                    false,
                    all.as_mut_ptr(),
                    ptr::null_mut(),
                    2,
                )
            },
            -1
        );

        // Null buffer with non-zero len
        assert_eq!(
            unsafe {
                yasvara_kcpu_parse_time_in_state(
                    ptr::null(),
                    5,
                    10,
                    false,
                    all.as_mut_ptr(),
                    ptr::null_mut(),
                    2,
                )
            },
            -1
        );
    }

    #[test]
    fn test_extract_stat_comm_nested_parens_and_spaces() {
        let stat = b"12345 (Binder:123 (pool) #2) S 1 12345 0 0 -1";
        let mut out = [0u8; 64];
        let len = unsafe {
            yasvara_kcpu_extract_stat_comm(stat.as_ptr(), stat.len(), out.as_mut_ptr(), out.len())
        };
        assert_eq!(len, 20);
        assert_eq!(&out[..20], b"Binder:123 (pool) #2");
        assert_eq!(out[20], 0);

        // Truncated output buffer still returns full length and NUL-terminates.
        let mut small = [0xAAu8; 7];
        let len2 = unsafe {
            yasvara_kcpu_extract_stat_comm(
                stat.as_ptr(),
                stat.len(),
                small.as_mut_ptr(),
                small.len(),
            )
        };
        assert_eq!(len2, 20);
        assert_eq!(&small[..6], b"Binder");
        assert_eq!(small[6], 0);
    }

    #[test]
    fn test_extract_stat_comm_malformed() {
        let missing_close = b"123 (RenderThread S 1 2";
        assert_eq!(
            unsafe {
                yasvara_kcpu_extract_stat_comm(
                    missing_close.as_ptr(),
                    missing_close.len(),
                    ptr::null_mut(),
                    0,
                )
            },
            -1
        );

        let inverted = b"123 )bad( S";
        assert_eq!(
            unsafe {
                yasvara_kcpu_extract_stat_comm(
                    inverted.as_ptr(),
                    inverted.len(),
                    ptr::null_mut(),
                    0,
                )
            },
            -1
        );
    }

    #[test]
    fn test_stat_matches_prefix_explicit_and_cstr() {
        let stat = b"4200 (Binder:4200_3) S 100 4200";
        let p1 = b"RenderThread\0";
        let p2 = b"Binder:\0";
        let ptrs = [p1.as_ptr(), p2.as_ptr()];
        let lens = [12usize, 7];

        // Explicit lengths
        assert!(unsafe {
            yasvara_kcpu_stat_matches_prefix(
                stat.as_ptr(),
                stat.len(),
                ptrs.as_ptr(),
                lens.as_ptr(),
                ptrs.len(),
            )
        });

        // NUL-terminated mode (`prefix_lens == NULL`)
        assert!(unsafe {
            yasvara_kcpu_stat_matches_prefix(
                stat.as_ptr(),
                stat.len(),
                ptrs.as_ptr(),
                ptr::null(),
                ptrs.len(),
            )
        });

        // Non-matching prefix
        let p3 = b"AsyncTask\0";
        let nomatch = [p3.as_ptr()];
        assert!(!unsafe {
            yasvara_kcpu_stat_matches_prefix(
                stat.as_ptr(),
                stat.len(),
                nomatch.as_ptr(),
                ptr::null(),
                nomatch.len(),
            )
        });
    }

    #[test]
    fn test_flatten_and_accumulate_ms() {
        let c0 = [1_500_000u64, 2_999_999, 0];
        let c1 = [5_000_000u64, 10_000_000];
        let mut all_ms = [0i64; 5];
        let mut sel_ms = [10i64, 20, 30, 40, 50];

        let mut offset = 0usize;
        offset = unsafe {
            yasvara_kcpu_flatten_cluster_ns_to_ms(
                c0.as_ptr(),
                c0.len(),
                all_ms.as_mut_ptr(),
                offset,
                all_ms.len(),
            )
        };
        assert_eq!(offset, 3);
        offset = unsafe {
            yasvara_kcpu_flatten_cluster_ns_to_ms(
                c1.as_ptr(),
                c1.len(),
                all_ms.as_mut_ptr(),
                offset,
                all_ms.len(),
            )
        };
        assert_eq!(offset, 5);
        assert_eq!(all_ms, [1, 2, 0, 5, 10]);

        unsafe {
            yasvara_kcpu_accumulate_selected_ms(all_ms.as_mut_ptr(), sel_ms.as_ptr(), all_ms.len());
        }
        assert_eq!(all_ms, [11, 22, 30, 45, 60]);

        // Verify overflow of out_cap still reports total count for mismatch detection.
        let extra = [1_000_000u64; 2];
        let final_idx = unsafe {
            yasvara_kcpu_flatten_cluster_ns_to_ms(
                extra.as_ptr(),
                extra.len(),
                sel_ms.as_mut_ptr(),
                4,
                5,
            )
        };
        assert_eq!(final_idx, 6);
        assert_eq!(sel_ms[4], 1);
    }

    #[test]
    fn test_parse_mock_agg_line() {
        let line = b"1:1000000 2000000 3000000:4000000 5000000";
        let mut agg_key = 0u16;
        let mut times = [0u64; 8];
        let mut cluster_sizes = [0usize; 4];
        let mut cluster_count = 0usize;

        let total = unsafe {
            yasvara_kcpu_parse_mock_agg_line(
                line.as_ptr(),
                line.len(),
                &mut agg_key,
                times.as_mut_ptr(),
                times.len(),
                cluster_sizes.as_mut_ptr(),
                cluster_sizes.len(),
                &mut cluster_count,
            )
        };

        assert_eq!(total, 5);
        assert_eq!(agg_key, 1);
        assert_eq!(cluster_count, 2);
        assert_eq!(&cluster_sizes[..2], &[3, 2]);
        assert_eq!(&times[..5], &[1_000_000, 2_000_000, 3_000_000, 4_000_000, 5_000_000]);

        // Malformed aggregation key
        let bad = b"70000:1 2";
        assert_eq!(
            unsafe {
                yasvara_kcpu_parse_mock_agg_line(
                    bad.as_ptr(),
                    bad.len(),
                    &mut agg_key,
                    ptr::null_mut(),
                    0,
                    ptr::null_mut(),
                    0,
                    &mut cluster_count,
                )
            },
            -1
        );
    }
}
