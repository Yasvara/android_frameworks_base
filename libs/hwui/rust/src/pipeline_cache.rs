/*
 * Copyright (C) 2026 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

//! Atomic, CRC32C-verified Vulkan pipeline cache storage for HWUI.
//!
//! On-disk format (little-endian):
//! `[magic: b"YVPC" (4B)][version: u32 = 1][crc32c: u32][key_len: u32][data_len: u32][key][data]`
//!
//! CRC32C (Castagnoli) covers bytes `[12..end]` (`key_len`, `data_len`, `key`, `data`).
//! Files are read into owned heap buffers (eliminating `mmap` `SIGBUS` and misaligned
//! `munmap(EINVAL)` leaks) and written atomically via `<path>.tmp.<pid>` + `rename`.

use std::ffi::{c_char, c_void, CStr, OsStr, OsString};
use std::fs::{self, OpenOptions};
use std::io::{Read, Write};
use std::path::{Path, PathBuf};
use std::ptr;
use std::slice;
use std::sync::atomic::{AtomicU64, AtomicUsize, Ordering};
use std::sync::{Arc, Condvar, Mutex};
use std::thread::{self, JoinHandle};
use std::time::{Duration, Instant};

#[cfg(unix)]
use std::os::unix::ffi::OsStrExt;
#[cfg(unix)]
use std::os::unix::fs::OpenOptionsExt;

const MAGIC: [u8; 4] = *b"YVPC";
const FORMAT_VERSION: u32 = 1;
const HEADER_LEN: usize = 20;
const CRC_OFFSET: usize = 12;
const MAX_DATA_LEN: usize = 16 * 1024 * 1024;
const MAX_FILE_LEN: u64 = 32 * 1024 * 1024;

#[cfg(not(all(target_arch = "aarch64", target_feature = "crc")))]
const CRC32C_POLY: u32 = 0x82F6_3B78;

#[cfg(not(all(target_arch = "aarch64", target_feature = "crc")))]
const fn make_crc32c_table() -> [u32; 256] {
    let mut table = [0u32; 256];
    let mut i = 0usize;
    while i < 256 {
        let mut crc = i as u32;
        let mut j = 0;
        while j < 8 {
            if (crc & 1) != 0 {
                crc = (crc >> 1) ^ CRC32C_POLY;
            } else {
                crc >>= 1;
            }
            j += 1;
        }
        table[i] = crc;
        i += 1;
    }
    table
}

#[cfg(not(all(target_arch = "aarch64", target_feature = "crc")))]
const CRC32C_TABLE: [u32; 256] = make_crc32c_table();

#[cfg(all(target_arch = "aarch64", target_feature = "crc"))]
fn crc32c(bytes: &[u8]) -> u32 {
    use std::arch::aarch64::{__crc32cb, __crc32cd, __crc32ch, __crc32cw};
    let mut crc = 0xFFFF_FFFFu32;
    let mut chunks = bytes.chunks_exact(8);
    // SAFETY: Compiled only when aarch64 +crc (ARMv8.1+/ARMv9.2-A) is enabled.
    unsafe {
        for chunk in &mut chunks {
            let val = u64::from_le_bytes(chunk.try_into().unwrap());
            crc = __crc32cd(crc, val);
        }
        let mut rem = chunks.remainder();
        if rem.len() >= 4 {
            let val = u32::from_le_bytes(rem[..4].try_into().unwrap());
            crc = __crc32cw(crc, val);
            rem = &rem[4..];
        }
        if rem.len() >= 2 {
            let val = u16::from_le_bytes(rem[..2].try_into().unwrap());
            crc = __crc32ch(crc, val);
            rem = &rem[2..];
        }
        if let Some(&b) = rem.first() {
            crc = __crc32cb(crc, b);
        }
    }
    !crc
}

#[cfg(not(all(target_arch = "aarch64", target_feature = "crc")))]
fn crc32c(bytes: &[u8]) -> u32 {
    let mut crc = 0xFFFF_FFFFu32;
    for &b in bytes {
        let idx = ((crc ^ (b as u32)) & 0xFF) as usize;
        crc = (crc >> 8) ^ CRC32C_TABLE[idx];
    }
    !crc
}

/// Loaded pipeline cache payload returned to C++ callers.
#[repr(C)]
pub struct HwuiPipelineCacheLoaded {
    /// Pointer to the validated cache key bytes inside the owned buffer.
    pub key_ptr: *const u8,
    /// Length in bytes of the cache key.
    pub key_len: usize,
    /// Pointer to the validated cache payload bytes inside the owned buffer.
    pub data_ptr: *const u8,
    /// Length in bytes of the cache payload.
    pub data_len: usize,
    /// Opaque handle to release the backing buffer via [`hwui_vk_rs_pipeline_cache_release_buffer`].
    pub release_ctx: *mut c_void,
}

/// Runtime persistence statistics for an [`HwuiPipelineCacheStore`].
#[repr(C)]
pub struct HwuiPipelineCacheStats {
    /// Size in bytes of the most recently written cache file.
    pub size_bytes: usize,
    /// Number of failed file-open operations.
    pub file_open_failed_count: u64,
    /// Number of failed file-write operations.
    pub file_write_failed_count: u64,
    /// Number of zero-byte write occurrences.
    pub zero_byte_write_count: u64,
    /// Number of partial write occurrences.
    pub partial_write_count: u64,
}

struct OwnedCacheBuffer {
    _buf: Box<[u8]>,
}

struct AtomicStats {
    size_bytes: AtomicUsize,
    file_open_failed_count: AtomicU64,
    file_write_failed_count: AtomicU64,
    zero_byte_write_count: AtomicU64,
    partial_write_count: AtomicU64,
}

impl AtomicStats {
    fn new() -> Self {
        Self {
            size_bytes: AtomicUsize::new(0),
            file_open_failed_count: AtomicU64::new(0),
            file_write_failed_count: AtomicU64::new(0),
            zero_byte_write_count: AtomicU64::new(0),
            partial_write_count: AtomicU64::new(0),
        }
    }

    fn snapshot(&self) -> HwuiPipelineCacheStats {
        HwuiPipelineCacheStats {
            size_bytes: self.size_bytes.load(Ordering::Relaxed),
            file_open_failed_count: self.file_open_failed_count.load(Ordering::Relaxed),
            file_write_failed_count: self.file_write_failed_count.load(Ordering::Relaxed),
            zero_byte_write_count: self.zero_byte_write_count.load(Ordering::Relaxed),
            partial_write_count: self.partial_write_count.load(Ordering::Relaxed),
        }
    }
}

struct PendingWrite {
    key: Vec<u8>,
    data: Vec<u8>,
}

struct WorkerState {
    pending: Option<PendingWrite>,
    generation: u64,
    completed_generation: u64,
    write_in_progress: bool,
    flush_requested: bool,
    shutdown: bool,
}

struct StoreShared {
    path: PathBuf,
    throttle: Duration,
    state: Mutex<WorkerState>,
    worker_cv: Condvar,
    flush_cv: Condvar,
    stats: AtomicStats,
}

/// Opaque handle to a background-throttled Vulkan pipeline cache writer.
pub struct HwuiPipelineCacheStore {
    shared: Arc<StoreShared>,
    worker: Option<JoinHandle<()>>,
}

unsafe fn path_from_c_str(path: *const c_char) -> Option<PathBuf> {
    if path.is_null() {
        return None;
    }
    // SAFETY: Caller guarantees `path` is a valid NUL-terminated C string when non-null.
    let bytes = unsafe { CStr::from_ptr(path).to_bytes() };
    if bytes.is_empty() {
        return None;
    }
    #[cfg(unix)]
    {
        Some(PathBuf::from(OsStr::from_bytes(bytes)))
    }
    #[cfg(not(unix))]
    {
        std::str::from_utf8(bytes).ok().map(PathBuf::from)
    }
}

fn read_u32_le(bytes: &[u8], offset: usize) -> u32 {
    let arr: [u8; 4] = [
        bytes[offset],
        bytes[offset + 1],
        bytes[offset + 2],
        bytes[offset + 3],
    ];
    u32::from_le_bytes(arr)
}

fn validate_and_parse(buf: &[u8]) -> Option<(usize, usize)> {
    if buf.len() < HEADER_LEN {
        return None;
    }
    if buf[0..4] != MAGIC {
        return None;
    }
    let version = read_u32_le(buf, 4);
    if version != FORMAT_VERSION {
        return None;
    }
    let stored_crc = read_u32_le(buf, 8);
    let key_len = read_u32_le(buf, 12) as usize;
    let data_len = read_u32_le(buf, 16) as usize;

    if key_len == 0 || data_len == 0 || data_len > MAX_DATA_LEN {
        return None;
    }
    let expected_len = HEADER_LEN.checked_add(key_len)?.checked_add(data_len)?;
    if expected_len != buf.len() {
        return None;
    }

    let computed_crc = crc32c(&buf[CRC_OFFSET..]);
    if computed_crc != stored_crc {
        return None;
    }

    Some((key_len, data_len))
}

fn load_file_checked(path: &Path) -> Option<(Box<[u8]>, usize, usize)> {
    let mut file = fs::File::open(path).ok()?;
    let meta = file.metadata().ok()?;
    let file_len = meta.len();
    if file_len < HEADER_LEN as u64 || file_len > MAX_FILE_LEN {
        return None;
    }

    let mut buf = Vec::with_capacity(file_len as usize);
    file.read_to_end(&mut buf).ok()?;
    let (key_len, data_len) = validate_and_parse(&buf)?;
    Some((buf.into_boxed_slice(), key_len, data_len))
}

fn serialize_record(key: &[u8], data: &[u8]) -> Option<Vec<u8>> {
    if key.is_empty() || data.is_empty() || data.len() > MAX_DATA_LEN {
        return None;
    }
    let key_len_u32 = u32::try_from(key.len()).ok()?;
    let data_len_u32 = u32::try_from(data.len()).ok()?;
    let total_len = HEADER_LEN.checked_add(key.len())?.checked_add(data.len())?;

    let mut buf = Vec::with_capacity(total_len);
    buf.extend_from_slice(&MAGIC);
    buf.extend_from_slice(&FORMAT_VERSION.to_le_bytes());
    buf.extend_from_slice(&0u32.to_le_bytes());
    buf.extend_from_slice(&key_len_u32.to_le_bytes());
    buf.extend_from_slice(&data_len_u32.to_le_bytes());
    buf.extend_from_slice(key);
    buf.extend_from_slice(data);

    let checksum = crc32c(&buf[CRC_OFFSET..]);
    buf[8..12].copy_from_slice(&checksum.to_le_bytes());
    Some(buf)
}

fn make_tmp_path(path: &Path) -> PathBuf {
    let mut tmp = OsString::from(path.as_os_str());
    tmp.push(format!(".tmp.{}", std::process::id()));
    PathBuf::from(tmp)
}

fn write_atomic(path: &Path, key: &[u8], data: &[u8], stats: &AtomicStats) {
    let Some(encoded) = serialize_record(key, data) else {
        return;
    };

    let tmp_path = make_tmp_path(path);
    let mut opts = OpenOptions::new();
    opts.write(true).create(true).truncate(true);
    #[cfg(unix)]
    {
        opts.mode(0o600);
    }

    let mut file = match opts.open(&tmp_path) {
        Ok(f) => f,
        Err(_) => {
            stats.file_open_failed_count.fetch_add(1, Ordering::Relaxed);
            return;
        }
    };

    if file.write_all(&encoded).is_err() || file.sync_data().is_err() {
        drop(file);
        let _ = fs::remove_file(&tmp_path);
        stats.file_write_failed_count.fetch_add(1, Ordering::Relaxed);
        return;
    }
    drop(file);

    if fs::rename(&tmp_path, path).is_err() {
        let _ = fs::remove_file(&tmp_path);
        stats.file_write_failed_count.fetch_add(1, Ordering::Relaxed);
        return;
    }

    stats.size_bytes.store(encoded.len(), Ordering::Relaxed);
}

fn worker_loop(shared: Arc<StoreShared>) {
    let mut state = match shared.state.lock() {
        Ok(guard) => guard,
        Err(poisoned) => poisoned.into_inner(),
    };

    loop {
        while !state.shutdown && state.pending.is_none() {
            state = match shared.worker_cv.wait(state) {
                Ok(guard) => guard,
                Err(poisoned) => poisoned.into_inner(),
            };
        }

        if state.shutdown && !state.flush_requested {
            break;
        }

        if !state.flush_requested && !shared.throttle.is_zero() {
            let deadline = Instant::now() + shared.throttle;
            while !state.shutdown && !state.flush_requested {
                let remaining = deadline.saturating_duration_since(Instant::now());
                if remaining.is_zero() {
                    break;
                }
                let (guard, timeout_res) = match shared.worker_cv.wait_timeout(state, remaining) {
                    Ok(res) => res,
                    Err(poisoned) => poisoned.into_inner(),
                };
                state = guard;
                if timeout_res.timed_out() {
                    break;
                }
            }
        }

        if state.shutdown && !state.flush_requested {
            break;
        }

        let Some(req) = state.pending.take() else {
            state.flush_requested = false;
            shared.flush_cv.notify_all();
            continue;
        };
        let req_gen = state.generation;
        state.flush_requested = false;
        state.write_in_progress = true;
        drop(state);

        write_atomic(&shared.path, &req.key, &req.data, &shared.stats);

        state = match shared.state.lock() {
            Ok(guard) => guard,
            Err(poisoned) => poisoned.into_inner(),
        };
        state.write_in_progress = false;
        if req_gen > state.completed_generation {
            state.completed_generation = req_gen;
        }
        shared.flush_cv.notify_all();
    }
}

/// Loads and CRC32C-verifies a pipeline cache file at `path` into `out`.
///
/// # Safety
/// `path` must be a valid NUL-terminated C string (or null) and `out` must be
/// a valid writable pointer to [`HwuiPipelineCacheLoaded`] (or null).
#[no_mangle]
pub unsafe extern "C" fn hwui_vk_rs_pipeline_cache_load(
    path: *const c_char,
    out: *mut HwuiPipelineCacheLoaded,
) -> bool {
    if out.is_null() {
        return false;
    }
    // SAFETY: Caller guarantees `out` is valid and writable when non-null.
    unsafe {
        *out = HwuiPipelineCacheLoaded {
            key_ptr: ptr::null(),
            key_len: 0,
            data_ptr: ptr::null(),
            data_len: 0,
            release_ctx: ptr::null_mut(),
        };
    }

    // SAFETY: Caller guarantees `path` is null or a valid NUL-terminated C string.
    let Some(path_buf) = (unsafe { path_from_c_str(path) }) else {
        return false;
    };

    let Some((buf, key_len, data_len)) = load_file_checked(&path_buf) else {
        return false;
    };

    let raw_owned = Box::into_raw(Box::new(OwnedCacheBuffer { _buf: buf }));
    // SAFETY: `raw_owned` was just allocated via `Box::into_raw` and remains live until release.
    let base_ptr = unsafe { (*raw_owned)._buf.as_ptr() };
    let release_ctx = raw_owned as *mut c_void;

    // SAFETY: `out` is valid/writable and `load_file_checked` verified `HEADER_LEN + key_len + data_len <= buf.len()`.
    unsafe {
        (*out).key_ptr = base_ptr.add(HEADER_LEN);
        (*out).key_len = key_len;
        (*out).data_ptr = base_ptr.add(HEADER_LEN + key_len);
        (*out).data_len = data_len;
        (*out).release_ctx = release_ctx;
    }
    true
}

/// Releases the backing buffer returned by [`hwui_vk_rs_pipeline_cache_load`].
///
/// # Safety
/// `release_ctx` must be null or a pointer previously returned via
/// [`HwuiPipelineCacheLoaded::release_ctx`] and not yet released.
#[no_mangle]
pub unsafe extern "C" fn hwui_vk_rs_pipeline_cache_release_buffer(release_ctx: *mut c_void) {
    if release_ctx.is_null() {
        return;
    }
    // SAFETY: Caller guarantees `release_ctx` came from `Box::into_raw` in `hwui_vk_rs_pipeline_cache_load` and is released at most once.
    unsafe {
        drop(Box::from_raw(release_ctx as *mut OwnedCacheBuffer));
    }
}

/// Creates a background-throttled pipeline cache store targeting `path`.
///
/// # Safety
/// `path` must be a valid NUL-terminated C string (or null).
#[no_mangle]
pub unsafe extern "C" fn hwui_vk_rs_pipeline_cache_store_create(
    path: *const c_char,
    throttle_ms: u64,
) -> *mut HwuiPipelineCacheStore {
    // SAFETY: Caller guarantees `path` is null or a valid NUL-terminated C string.
    let Some(path_buf) = (unsafe { path_from_c_str(path) }) else {
        return ptr::null_mut();
    };

    let shared = Arc::new(StoreShared {
        path: path_buf,
        throttle: Duration::from_millis(throttle_ms),
        state: Mutex::new(WorkerState {
            pending: None,
            generation: 0,
            completed_generation: 0,
            write_in_progress: false,
            flush_requested: false,
            shutdown: false,
        }),
        worker_cv: Condvar::new(),
        flush_cv: Condvar::new(),
        stats: AtomicStats::new(),
    });

    let thread_shared = Arc::clone(&shared);
    let worker = match thread::Builder::new()
        .name("hwui-vk-pcache".to_string())
        .spawn(move || worker_loop(thread_shared))
    {
        Ok(handle) => handle,
        Err(_) => return ptr::null_mut(),
    };

    Box::into_raw(Box::new(HwuiPipelineCacheStore {
        shared,
        worker: Some(worker),
    }))
}

/// Schedules an asynchronous atomic write of `(key, data)` on `store`.
///
/// # Safety
/// `store` must be null or a valid [`HwuiPipelineCacheStore`] pointer, and
/// `key_ptr`/`data_ptr` must be valid for `key_len`/`data_len` readable bytes.
#[no_mangle]
pub unsafe extern "C" fn hwui_vk_rs_pipeline_cache_store_schedule(
    store: *mut HwuiPipelineCacheStore,
    key_ptr: *const u8,
    key_len: usize,
    data_ptr: *const u8,
    data_len: usize,
) {
    if store.is_null() || key_ptr.is_null() || data_ptr.is_null() {
        return;
    }
    if key_len == 0 || data_len == 0 || data_len > MAX_DATA_LEN {
        return;
    }
    if u32::try_from(key_len).is_err() || u32::try_from(data_len).is_err() {
        return;
    }

    // SAFETY: Caller guarantees `store` is a valid live `HwuiPipelineCacheStore` pointer.
    let store_ref = unsafe { &*store };
    // SAFETY: Caller guarantees `key_ptr` is valid for `key_len` readable bytes.
    let key = unsafe { slice::from_raw_parts(key_ptr, key_len) }.to_vec();
    // SAFETY: Caller guarantees `data_ptr` is valid for `data_len` readable bytes.
    let data = unsafe { slice::from_raw_parts(data_ptr, data_len) }.to_vec();

    let mut state = match store_ref.shared.state.lock() {
        Ok(guard) => guard,
        Err(poisoned) => poisoned.into_inner(),
    };
    if state.shutdown {
        return;
    }
    state.pending = Some(PendingWrite { key, data });
    state.generation = state.generation.wrapping_add(1);
    store_ref.shared.worker_cv.notify_one();
}

/// Flushes all pending pipeline cache writes on `store` and waits for completion.
///
/// # Safety
/// `store` must be null or a valid [`HwuiPipelineCacheStore`] pointer.
#[no_mangle]
pub unsafe extern "C" fn hwui_vk_rs_pipeline_cache_store_flush(store: *mut HwuiPipelineCacheStore) {
    if store.is_null() {
        return;
    }
    // SAFETY: Caller guarantees `store` is a valid live `HwuiPipelineCacheStore` pointer.
    let store_ref = unsafe { &*store };
    let mut state = match store_ref.shared.state.lock() {
        Ok(guard) => guard,
        Err(poisoned) => poisoned.into_inner(),
    };
    if state.shutdown {
        return;
    }
    let target_gen = state.generation;
    if state.pending.is_some() {
        state.flush_requested = true;
        store_ref.shared.worker_cv.notify_one();
    }
    while !state.shutdown && (state.completed_generation < target_gen || state.write_in_progress) {
        state = match store_ref.shared.flush_cv.wait(state) {
            Ok(guard) => guard,
            Err(poisoned) => poisoned.into_inner(),
        };
    }
}

/// Copies a snapshot of persistence statistics from `store` into `out`.
///
/// # Safety
/// `store` must be null or a valid [`HwuiPipelineCacheStore`] pointer, and
/// `out` must be null or a valid writable [`HwuiPipelineCacheStats`] pointer.
#[no_mangle]
pub unsafe extern "C" fn hwui_vk_rs_pipeline_cache_store_get_stats(
    store: *const HwuiPipelineCacheStore,
    out: *mut HwuiPipelineCacheStats,
) {
    if out.is_null() {
        return;
    }
    if store.is_null() {
        // SAFETY: Caller guarantees `out` is valid and writable when non-null.
        unsafe {
            *out = HwuiPipelineCacheStats {
                size_bytes: 0,
                file_open_failed_count: 0,
                file_write_failed_count: 0,
                zero_byte_write_count: 0,
                partial_write_count: 0,
            };
        }
        return;
    }
    // SAFETY: Caller guarantees `store` is a valid live `HwuiPipelineCacheStore` pointer.
    let store_ref = unsafe { &*store };
    // SAFETY: Caller guarantees `out` is valid and writable when non-null.
    unsafe {
        *out = store_ref.shared.stats.snapshot();
    }
}

/// Stops the background writer thread and frees `store`.
///
/// # Safety
/// `store` must be null or a pointer previously returned by
/// [`hwui_vk_rs_pipeline_cache_store_create`] and not yet destroyed.
#[no_mangle]
pub unsafe extern "C" fn hwui_vk_rs_pipeline_cache_store_destroy(
    store: *mut HwuiPipelineCacheStore,
) {
    if store.is_null() {
        return;
    }
    // SAFETY: Caller guarantees `store` was created by `hwui_vk_rs_pipeline_cache_store_create` and is destroyed at most once.
    let mut boxed = unsafe { Box::from_raw(store) };
    {
        let mut state = match boxed.shared.state.lock() {
            Ok(guard) => guard,
            Err(poisoned) => poisoned.into_inner(),
        };
        state.shutdown = true;
        boxed.shared.worker_cv.notify_all();
        boxed.shared.flush_cv.notify_all();
    }
    if let Some(handle) = boxed.worker.take() {
        let _ = handle.join();
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::ffi::CString;
    use std::sync::atomic::AtomicU64;

    static TEST_SEQ: AtomicU64 = AtomicU64::new(0);

    struct TempCacheFile {
        path: PathBuf,
        c_path: CString,
    }

    impl TempCacheFile {
        fn new(tag: &str) -> Self {
            let seq = TEST_SEQ.fetch_add(1, Ordering::Relaxed);
            let mut path = std::env::temp_dir();
            path.push(format!(
                "hwui_pcache_test_{}_{}_{}.bin",
                std::process::id(),
                tag,
                seq
            ));
            let _ = fs::remove_file(&path);
            let c_path = CString::new(path.to_str().unwrap()).unwrap();
            Self { path, c_path }
        }
    }

    impl Drop for TempCacheFile {
        fn drop(&mut self) {
            let _ = fs::remove_file(&self.path);
            let _ = fs::remove_file(make_tmp_path(&self.path));
        }
    }

    #[test]
    fn crc32c_matches_rfc3720_test_vector() {
        assert_eq!(crc32c(b"123456789"), 0xE306_9283);
        assert_eq!(crc32c(b""), 0x0000_0000);
    }

    #[test]
    fn roundtrip_store_and_load() {
        let tmp = TempCacheFile::new("roundtrip");
        let key = b"vk_pipeline_key_v1";
        let data = b"compiled_vulkan_pipeline_blob_payload_0123456789";

        unsafe {
            let store = hwui_vk_rs_pipeline_cache_store_create(tmp.c_path.as_ptr(), 50);
            assert!(!store.is_null());

            hwui_vk_rs_pipeline_cache_store_schedule(
                store,
                key.as_ptr(),
                key.len(),
                data.as_ptr(),
                data.len(),
            );
            hwui_vk_rs_pipeline_cache_store_flush(store);

            let mut stats = HwuiPipelineCacheStats {
                size_bytes: 0,
                file_open_failed_count: 0,
                file_write_failed_count: 0,
                zero_byte_write_count: 0,
                partial_write_count: 0,
            };
            hwui_vk_rs_pipeline_cache_store_get_stats(store, &mut stats);
            assert_eq!(stats.size_bytes, HEADER_LEN + key.len() + data.len());
            assert_eq!(stats.file_open_failed_count, 0);
            assert_eq!(stats.file_write_failed_count, 0);

            hwui_vk_rs_pipeline_cache_store_destroy(store);

            let mut loaded = HwuiPipelineCacheLoaded {
                key_ptr: ptr::null(),
                key_len: 0,
                data_ptr: ptr::null(),
                data_len: 0,
                release_ctx: ptr::null_mut(),
            };
            assert!(hwui_vk_rs_pipeline_cache_load(
                tmp.c_path.as_ptr(),
                &mut loaded
            ));
            assert_eq!(
                slice::from_raw_parts(loaded.key_ptr, loaded.key_len),
                key
            );
            assert_eq!(
                slice::from_raw_parts(loaded.data_ptr, loaded.data_len),
                data
            );
            assert!(!loaded.release_ctx.is_null());
            hwui_vk_rs_pipeline_cache_release_buffer(loaded.release_ctx);
        }

        // Verify file permissions are 0600 on Unix.
        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            let mode = fs::metadata(&tmp.path).unwrap().permissions().mode() & 0o777;
            assert_eq!(mode, 0o600);
        }
    }

    #[test]
    fn rejects_legacy_headerless_and_truncated_files() {
        let tmp = TempCacheFile::new("legacy");

        // Legacy AOSP format: [key_len: u32][key][data] (no YVPC magic)
        let mut legacy = Vec::new();
        legacy.extend_from_slice(&4u32.to_le_bytes());
        legacy.extend_from_slice(b"key1");
        legacy.extend_from_slice(b"payload_data_bytes");
        fs::write(&tmp.path, &legacy).unwrap();

        let mut loaded = HwuiPipelineCacheLoaded {
            key_ptr: ptr::null(),
            key_len: 0,
            data_ptr: ptr::null(),
            data_len: 0,
            release_ctx: ptr::null_mut(),
        };
        unsafe {
            assert!(!hwui_vk_rs_pipeline_cache_load(
                tmp.c_path.as_ptr(),
                &mut loaded
            ));
            assert!(loaded.release_ctx.is_null());
        }

        // Too-short file (< 20 bytes)
        fs::write(&tmp.path, b"YVPC\x01\x00\x00\x00").unwrap();
        unsafe {
            assert!(!hwui_vk_rs_pipeline_cache_load(
                tmp.c_path.as_ptr(),
                &mut loaded
            ));
        }

        // Wrong version
        let mut bad_ver = serialize_record(b"k", b"v").unwrap();
        bad_ver[4..8].copy_from_slice(&2u32.to_le_bytes());
        fs::write(&tmp.path, &bad_ver).unwrap();
        unsafe {
            assert!(!hwui_vk_rs_pipeline_cache_load(
                tmp.c_path.as_ptr(),
                &mut loaded
            ));
        }
    }

    #[test]
    fn rejects_corrupted_crc_and_trailing_bytes() {
        let tmp = TempCacheFile::new("badcrc");
        let valid = serialize_record(b"my_key", b"my_pipeline_blob").unwrap();

        // Flip a bit in the payload
        let mut corrupted = valid.clone();
        let last = corrupted.len() - 1;
        corrupted[last] ^= 0x01;
        fs::write(&tmp.path, &corrupted).unwrap();

        let mut loaded = HwuiPipelineCacheLoaded {
            key_ptr: ptr::null(),
            key_len: 0,
            data_ptr: ptr::null(),
            data_len: 0,
            release_ctx: ptr::null_mut(),
        };
        unsafe {
            assert!(!hwui_vk_rs_pipeline_cache_load(
                tmp.c_path.as_ptr(),
                &mut loaded
            ));
        }

        // Append trailing garbage byte (breaks 20 + key_len + data_len == file.len())
        let mut trailing = valid;
        trailing.push(0xAA);
        fs::write(&tmp.path, &trailing).unwrap();
        unsafe {
            assert!(!hwui_vk_rs_pipeline_cache_load(
                tmp.c_path.as_ptr(),
                &mut loaded
            ));
        }
    }

    #[test]
    fn coalesces_rapid_updates_during_throttle() {
        let tmp = TempCacheFile::new("coalesce");

        unsafe {
            let store = hwui_vk_rs_pipeline_cache_store_create(tmp.c_path.as_ptr(), 120);
            assert!(!store.is_null());

            for i in 0u32..10 {
                let key = format!("key_{}", i);
                let data = format!("pipeline_blob_iteration_{}", i);
                hwui_vk_rs_pipeline_cache_store_schedule(
                    store,
                    key.as_bytes().as_ptr(),
                    key.len(),
                    data.as_bytes().as_ptr(),
                    data.len(),
                );
            }

            // Wait past the throttle interval so the background worker writes automatically.
            thread::sleep(Duration::from_millis(250));
            hwui_vk_rs_pipeline_cache_store_flush(store);
            hwui_vk_rs_pipeline_cache_store_destroy(store);

            let mut loaded = HwuiPipelineCacheLoaded {
                key_ptr: ptr::null(),
                key_len: 0,
                data_ptr: ptr::null(),
                data_len: 0,
                release_ctx: ptr::null_mut(),
            };
            assert!(hwui_vk_rs_pipeline_cache_load(
                tmp.c_path.as_ptr(),
                &mut loaded
            ));
            assert_eq!(
                slice::from_raw_parts(loaded.key_ptr, loaded.key_len),
                b"key_9"
            );
            assert_eq!(
                slice::from_raw_parts(loaded.data_ptr, loaded.data_len),
                b"pipeline_blob_iteration_9"
            );
            hwui_vk_rs_pipeline_cache_release_buffer(loaded.release_ctx);
        }
    }

    #[test]
    fn atomic_overwrite_replaces_existing_file_and_cleans_tmp() {
        let tmp = TempCacheFile::new("overwrite");
        fs::write(&tmp.path, b"corrupt_old_contents").unwrap();

        unsafe {
            let store = hwui_vk_rs_pipeline_cache_store_create(tmp.c_path.as_ptr(), 0);
            assert!(!store.is_null());

            let k1 = b"first_key";
            let d1 = b"first_data_blob";
            hwui_vk_rs_pipeline_cache_store_schedule(
                store,
                k1.as_ptr(),
                k1.len(),
                d1.as_ptr(),
                d1.len(),
            );
            hwui_vk_rs_pipeline_cache_store_flush(store);

            let k2 = b"second_key";
            let d2 = b"second_larger_pipeline_data_blob_xyz";
            hwui_vk_rs_pipeline_cache_store_schedule(
                store,
                k2.as_ptr(),
                k2.len(),
                d2.as_ptr(),
                d2.len(),
            );
            hwui_vk_rs_pipeline_cache_store_flush(store);
            hwui_vk_rs_pipeline_cache_store_destroy(store);

            assert!(!make_tmp_path(&tmp.path).exists());

            let mut loaded = HwuiPipelineCacheLoaded {
                key_ptr: ptr::null(),
                key_len: 0,
                data_ptr: ptr::null(),
                data_len: 0,
                release_ctx: ptr::null_mut(),
            };
            assert!(hwui_vk_rs_pipeline_cache_load(
                tmp.c_path.as_ptr(),
                &mut loaded
            ));
            assert_eq!(slice::from_raw_parts(loaded.key_ptr, loaded.key_len), k2);
            assert_eq!(slice::from_raw_parts(loaded.data_ptr, loaded.data_len), d2);
            hwui_vk_rs_pipeline_cache_release_buffer(loaded.release_ctx);
        }
    }

    #[test]
    fn null_and_zero_length_guards() {
        let tmp = TempCacheFile::new("guards");
        let mut loaded = HwuiPipelineCacheLoaded {
            key_ptr: ptr::null(),
            key_len: 0,
            data_ptr: ptr::null(),
            data_len: 0,
            release_ctx: ptr::null_mut(),
        };

        unsafe {
            assert!(!hwui_vk_rs_pipeline_cache_load(ptr::null(), &mut loaded));
            assert!(!hwui_vk_rs_pipeline_cache_load(
                tmp.c_path.as_ptr(),
                ptr::null_mut()
            ));
            hwui_vk_rs_pipeline_cache_release_buffer(ptr::null_mut());

            assert!(hwui_vk_rs_pipeline_cache_store_create(ptr::null(), 0).is_null());
            let empty = CString::new("").unwrap();
            assert!(hwui_vk_rs_pipeline_cache_store_create(empty.as_ptr(), 0).is_null());

            hwui_vk_rs_pipeline_cache_store_schedule(
                ptr::null_mut(),
                b"k".as_ptr(),
                1,
                b"d".as_ptr(),
                1,
            );
            hwui_vk_rs_pipeline_cache_store_flush(ptr::null_mut());
            hwui_vk_rs_pipeline_cache_store_destroy(ptr::null_mut());

            let store = hwui_vk_rs_pipeline_cache_store_create(tmp.c_path.as_ptr(), 0);
            assert!(!store.is_null());

            // Zero-length key/data and null pointers must be ignored without creating a file.
            hwui_vk_rs_pipeline_cache_store_schedule(store, ptr::null(), 1, b"d".as_ptr(), 1);
            hwui_vk_rs_pipeline_cache_store_schedule(store, b"k".as_ptr(), 1, ptr::null(), 1);
            hwui_vk_rs_pipeline_cache_store_schedule(store, b"k".as_ptr(), 0, b"d".as_ptr(), 1);
            hwui_vk_rs_pipeline_cache_store_schedule(store, b"k".as_ptr(), 1, b"d".as_ptr(), 0);
            hwui_vk_rs_pipeline_cache_store_flush(store);
            hwui_vk_rs_pipeline_cache_store_destroy(store);

            assert!(!tmp.path.exists());
        }
    }
}
