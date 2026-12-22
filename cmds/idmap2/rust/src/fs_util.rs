// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

//! Leak-free, RAII-FD filesystem, permission, and cache fingerprinting utilities.

use std::ffi::CString;
use std::fs::{self, File};
use std::io::{Read, Write};
use std::os::fd::{FromRawFd, OwnedFd};
use std::os::unix::fs::MetadataExt;
use std::path::Path;

use crate::simd::{hw_crc32c, neon_replace_slash_with_at, neon_zeroize};

pub const IDMAP_CACHE_DIR: &str = "/data/resource-cache";
pub const FRRO_MAGIC: u32 = 0x4F52_5246; // "FRRO" little-endian
pub const AID_ROOT: u32 = 0;
pub const AID_SYSTEM: u32 = 1000;
/// Hard cap (64 MiB) for reading `.idmap` files into memory to guard `idmap2d` against OOM.
pub const MAX_IDMAP_FILE_SIZE: u64 = 64 * 1024 * 1024;

/// Computes the canonical idmap cache path for an overlay APK/FRRO path:
/// strips leading `/`, replaces `/` with `@` via NEON SIMD, and appends `@idmap`.
///
/// Mirrors `Idmap::CanonicalIdmapPathFor(absolute_dir, absolute_apk_path)`.
pub fn canonical_idmap_path_for(absolute_dir: &str, absolute_apk_path: &str) -> String {
    let trimmed = absolute_apk_path.strip_prefix('/').unwrap_or(absolute_apk_path);
    let mut out = Vec::with_capacity(absolute_dir.len() + 1 + trimmed.len() + 6);
    out.extend_from_slice(absolute_dir.as_bytes());
    out.push(b'/');
    neon_replace_slash_with_at(trimmed.as_bytes(), &mut out);
    out.extend_from_slice(b"@idmap");
    // SAFETY: `absolute_dir` and `trimmed` are valid UTF-8, and replacing ASCII '/' with '@'
    // preserves UTF-8 validity.
    unsafe { String::from_utf8_unchecked(out) }
}

/// Checks whether `uid` has write access to `path` under Android's `/data/resource-cache`
/// restriction (only `AID_ROOT` and `AID_SYSTEM` may write under `/data/resource-cache`).
/// Always returns `true` on host builds, matching `libidmap2/FileUtils.cpp`.
pub fn uid_has_write_access_to_path(uid: u32, path: &str) -> bool {
    #[cfg(target_os = "android")]
    {
        let parent = Path::new(path).parent().unwrap_or_else(|| Path::new("/"));
        let canonical = match fs::canonicalize(parent) {
            Ok(p) => p,
            Err(_) => return false,
        };
        let canonical_str = canonical.to_string_lossy();
        if let Some(rest) = canonical_str.strip_prefix(IDMAP_CACHE_DIR) {
            if rest.is_empty() || rest.starts_with('/') {
                return uid == AID_ROOT || uid == AID_SYSTEM;
            }
        }
        true
    }
    #[cfg(not(target_os = "android"))]
    {
        let _ = (uid, path);
        true
    }
}

/// Writes `data` to `path` using a leak-free RAII `OwnedFd` opened with
/// `O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC` and mode `0o644` (matching
/// `umask(0o022)` / `kIdmapFilePermissionMask`). Unlinks `path` on any write failure.
pub fn write_file_raii(path: &str, data: &[u8]) -> Result<(), String> {
    let c_path = CString::new(path).map_err(|_| format!("invalid path '{}'", path))?;

    // Apply 0o644 explicitly via fchmod so process umask cannot break world-readability
    // of /data/resource-cache/*.idmap or *.frro files mapped by apps.
    let raw_fd = unsafe {
        libc::open(
            c_path.as_ptr(),
            libc::O_WRONLY | libc::O_CREAT | libc::O_TRUNC | libc::O_CLOEXEC,
            0o644 as libc::mode_t,
        )
    };
    if raw_fd < 0 {
        let err = std::io::Error::last_os_error();
        return Err(format!("failed to open '{}': {}", path, err));
    }

    // RAII ownership: fd is guaranteed closed on every exit path.
    let owned_fd = unsafe { OwnedFd::from_raw_fd(raw_fd) };
    let _ = unsafe { libc::fchmod(raw_fd, 0o644) };

    let mut file = File::from(owned_fd);
    if let Err(e) = file.write_all(data) {
        drop(file);
        let _ = fs::remove_file(path);
        return Err(format!("failed to write to '{}': {}", path, e));
    }
    Ok(())
}

/// Reads an entire file into memory via RAII `File`, bounded by `MAX_IDMAP_FILE_SIZE`.
pub fn read_file_raii(path: &str) -> Result<Vec<u8>, String> {
    let file = File::open(path).map_err(|e| format!("failed to open '{}': {}", path, e))?;
    let cap = file
        .metadata()
        .map(|m| (m.len().min(MAX_IDMAP_FILE_SIZE)) as usize)
        .unwrap_or(0);
    let mut buf = Vec::with_capacity(cap);
    file.take(MAX_IDMAP_FILE_SIZE + 1)
        .read_to_end(&mut buf)
        .map_err(|e| format!("failed to read '{}': {}", path, e))?;
    if buf.len() as u64 > MAX_IDMAP_FILE_SIZE {
        return Err(format!(
            "file '{}' exceeds maximum allowed size ({} bytes)",
            path, MAX_IDMAP_FILE_SIZE
        ));
    }
    Ok(buf)
}

/// Generates an alphanumeric random suffix of `length` characters using `/dev/urandom`
/// via RAII `File`, matching `RandomStringForPath`.
pub fn random_string_for_path(length: usize) -> String {
    const CHARS: &[u8] = b"0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ";
    let mut rnd = vec![0u8; length];
    if let Ok(mut f) = File::open("/dev/urandom") {
        let _ = f.read_exact(&mut rnd);
    } else {
        // Deterministic fallback if /dev/urandom is unavailable (e.g. restricted sandbox)
        let seed = hw_crc32c(0x1234_5678, &(length as u64).to_le_bytes());
        for (i, b) in rnd.iter_mut().enumerate() {
            *b = (seed.wrapping_mul((i as u32) + 1) >> 8) as u8;
        }
    }
    let mut out = String::with_capacity(length);
    for &b in &rnd {
        out.push(CHARS[(b as usize) % CHARS.len()] as char);
    }
    neon_zeroize(&mut rnd);
    out
}

/// Returns `true` if `path` ends with `.frro` and starts with the 4-byte `FRRO` magic.
pub fn is_fabricated_overlay(path: &Path) -> bool {
    if path.extension().and_then(|e| e.to_str()) != Some("frro") {
        return false;
    }
    let mut file = match File::open(path) {
        Ok(f) => f,
        Err(_) => return false,
    };
    let mut magic = [0u8; 4];
    if file.read_exact(&mut magic).is_err() {
        return false;
    }
    u32::from_le_bytes(magic) == FRRO_MAGIC
}

/// Stat-based file identity fingerprint used to validate cached target containers in `idmap2d`.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct FileFingerprint {
    pub dev: u64,
    pub ino: u64,
    pub size: u64,
    pub mtime_sec: i64,
    pub mtime_nsec: i64,
    pub hw_tag: u32,
}

impl FileFingerprint {
    pub fn from_path(path: &str) -> Option<Self> {
        let meta = fs::metadata(path).ok()?;
        let dev = meta.dev();
        let ino = meta.ino();
        let size = meta.size();
        let mtime_sec = meta.mtime();
        let mtime_nsec = meta.mtime_nsec();
        let mut raw = [0u8; 40];
        raw[0..8].copy_from_slice(&dev.to_le_bytes());
        raw[8..16].copy_from_slice(&ino.to_le_bytes());
        raw[16..24].copy_from_slice(&size.to_le_bytes());
        raw[24..32].copy_from_slice(&mtime_sec.to_le_bytes());
        raw[32..40].copy_from_slice(&mtime_nsec.to_le_bytes());
        let hw_tag = hw_crc32c(0, &raw);
        Some(Self {
            dev,
            ino,
            size,
            mtime_sec,
            mtime_nsec,
            hw_tag,
        })
    }
}
