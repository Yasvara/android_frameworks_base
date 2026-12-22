// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

//! Pure Rust zero-copy `mmap`-backed ZIP archive reader.
//!
//! Supports STORED (method 0, zero-copy `&[u8]` slices directly from the
//! memory-mapped archive) and DEFLATED (method 8, inflated via `libz.so`).
//! Zero external Rust crates.

use std::fs::File;
use std::os::unix::io::AsRawFd;
use std::ptr;
use std::slice;

use crate::sys;

const EOCD_SIG: u32 = 0x0605_4b50;
const CD_SIG: u32 = 0x0201_4b50;
const LFH_SIG: u32 = 0x0403_4b50;

pub const METHOD_STORED: u16 = 0;
pub const METHOD_DEFLATED: u16 = 8;

#[derive(Clone, Debug)]
pub struct ZipEntry {
    pub name: String,
    pub method: u16,
    pub compressed_size: usize,
    pub uncompressed_size: usize,
    pub data_offset: usize,
}

/// Immutable memory-mapped ZIP archive.
///
/// Safe to share across decode threads via `Arc<ZipArchive>` because the
/// mapping is read-only (`PROT_READ | MAP_SHARED`) for its entire lifetime.
pub struct ZipArchive {
    ptr: *mut u8,
    len: usize,
    entries: Vec<ZipEntry>,
}

// SAFETY: The underlying `mmap` region is `PROT_READ` immutable memory and is
// unmapped only in `Drop` when no references remain.
unsafe impl Send for ZipArchive {}
unsafe impl Sync for ZipArchive {}

impl Drop for ZipArchive {
    fn drop(&mut self) {
        if !self.ptr.is_null() && self.len > 0 {
            unsafe {
                sys::munmap(self.ptr as *mut std::ffi::c_void, self.len);
            }
        }
    }
}

impl ZipArchive {
    pub fn open(path: &str) -> Option<Self> {
        let file = File::open(path).ok()?;
        let len = file.metadata().ok()?.len() as usize;
        if len < 22 {
            return None;
        }
        let mapped = unsafe {
            sys::mmap(
                ptr::null_mut(),
                len,
                sys::PROT_READ,
                sys::MAP_SHARED,
                file.as_raw_fd(),
                0,
            )
        };
        if mapped == sys::MAP_FAILED || mapped.is_null() {
            return None;
        }
        let mut archive = Self {
            ptr: mapped as *mut u8,
            len,
            entries: Vec::new(),
        };
        let parsed = parse_central_directory(archive.as_bytes())?;
        archive.entries = parsed;
        Some(archive)
    }

    #[inline]
    pub fn as_bytes(&self) -> &[u8] {
        if self.ptr.is_null() || self.len == 0 {
            &[]
        } else {
            unsafe { slice::from_raw_parts(self.ptr, self.len) }
        }
    }

    #[inline]
    pub fn entries(&self) -> &[ZipEntry] {
        &self.entries
    }

    pub fn find_entry(&self, name: &str) -> Option<&ZipEntry> {
        self.entries.iter().find(|e| e.name == name)
    }

    /// Returns a zero-copy byte slice for a STORED (uncompressed) entry.
    pub fn entry_stored_slice(&self, entry: &ZipEntry) -> Option<&[u8]> {
        if entry.method != METHOD_STORED {
            return None;
        }
        let end = entry.data_offset.checked_add(entry.uncompressed_size)?;
        let bytes = self.as_bytes();
        if end > bytes.len() {
            return None;
        }
        Some(&bytes[entry.data_offset..end])
    }

    /// Reads an entry by name (supports both STORED and DEFLATED).
    pub fn read_entry(&self, name: &str) -> Option<Vec<u8>> {
        let entry = self.find_entry(name)?;
        self.read_entry_data(entry)
    }

    pub fn read_entry_data(&self, entry: &ZipEntry) -> Option<Vec<u8>> {
        let bytes = self.as_bytes();
        match entry.method {
            METHOD_STORED => {
                let end = entry.data_offset.checked_add(entry.uncompressed_size)?;
                if end > bytes.len() {
                    return None;
                }
                Some(bytes[entry.data_offset..end].to_vec())
            }
            METHOD_DEFLATED => {
                let end = entry.data_offset.checked_add(entry.compressed_size)?;
                if end > bytes.len() {
                    return None;
                }
                sys::inflate_raw(&bytes[entry.data_offset..end], entry.uncompressed_size)
            }
            _ => None,
        }
    }

    pub fn read_entry_string(&self, name: &str) -> Option<String> {
        let data = self.read_entry(name)?;
        Some(String::from_utf8_lossy(&data).into_owned())
    }
}

#[inline]
fn read_u16_le(data: &[u8], off: usize) -> Option<u16> {
    let s = data.get(off..off + 2)?;
    Some(u16::from_le_bytes([s[0], s[1]]))
}

#[inline]
fn read_u32_le(data: &[u8], off: usize) -> Option<u32> {
    let s = data.get(off..off + 4)?;
    Some(u32::from_le_bytes([s[0], s[1], s[2], s[3]]))
}

pub fn parse_central_directory(data: &[u8]) -> Option<Vec<ZipEntry>> {
    if data.len() < 22 {
        return None;
    }

    // Locate EOCD scanning backwards from EOF (max comment length = 65535).
    let min_eocd_pos = data.len().saturating_sub(22 + 65535);
    let mut eocd_pos = None;
    let mut pos = data.len() - 22;
    loop {
        if read_u32_le(data, pos)? == EOCD_SIG {
            let comment_len = read_u16_le(data, pos + 20)? as usize;
            if pos + 22 + comment_len == data.len() {
                eocd_pos = Some(pos);
                break;
            }
        }
        if pos == min_eocd_pos {
            break;
        }
        pos -= 1;
    }
    let eocd = eocd_pos?;

    let total_entries = read_u16_le(data, eocd + 10)? as usize;
    let cd_size = read_u32_le(data, eocd + 12)? as usize;
    let cd_offset = read_u32_le(data, eocd + 16)? as usize;
    let cd_end = cd_offset.checked_add(cd_size)?;
    if cd_end > data.len() {
        return None;
    }

    let mut entries = Vec::with_capacity(total_entries);
    let mut cur = cd_offset;
    for _ in 0..total_entries {
        if cur + 46 > cd_end || read_u32_le(data, cur)? != CD_SIG {
            break;
        }
        let method = read_u16_le(data, cur + 10)?;
        let compressed_size = read_u32_le(data, cur + 20)? as usize;
        let uncompressed_size = read_u32_le(data, cur + 24)? as usize;
        let name_len = read_u16_le(data, cur + 28)? as usize;
        let extra_len = read_u16_le(data, cur + 30)? as usize;
        let comment_len = read_u16_le(data, cur + 32)? as usize;
        let lfh_offset = read_u32_le(data, cur + 42)? as usize;

        let name_start = cur + 46;
        let name_end = name_start.checked_add(name_len)?;
        if name_end > cd_end {
            return None;
        }
        let name = String::from_utf8_lossy(&data[name_start..name_end]).into_owned();

        // Compute exact data offset from Local File Header.
        if lfh_offset + 30 <= data.len() && read_u32_le(data, lfh_offset)? == LFH_SIG {
            let lfh_name_len = read_u16_le(data, lfh_offset + 26)? as usize;
            let lfh_extra_len = read_u16_le(data, lfh_offset + 28)? as usize;
            let data_offset = lfh_offset
                .checked_add(30)?
                .checked_add(lfh_name_len)?
                .checked_add(lfh_extra_len)?;
            let payload_len = if method == METHOD_STORED {
                uncompressed_size
            } else {
                compressed_size
            };
            if data_offset.checked_add(payload_len)? <= data.len() {
                entries.push(ZipEntry {
                    name,
                    method,
                    compressed_size,
                    uncompressed_size,
                    data_offset,
                });
            }
        }

        cur = name_end.checked_add(extra_len)?.checked_add(comment_len)?;
    }

    Some(entries)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn build_stored_zip(files: &[(&str, &[u8])]) -> Vec<u8> {
        let mut out = Vec::new();
        let mut cd = Vec::new();
        for (name, content) in files {
            let lfh_off = out.len() as u32;
            out.extend_from_slice(&LFH_SIG.to_le_bytes());
            out.extend_from_slice(&20u16.to_le_bytes()); // version
            out.extend_from_slice(&0u16.to_le_bytes()); // flags
            out.extend_from_slice(&METHOD_STORED.to_le_bytes());
            out.extend_from_slice(&0u16.to_le_bytes()); // time
            out.extend_from_slice(&0u16.to_le_bytes()); // date
            out.extend_from_slice(&0u32.to_le_bytes()); // crc
            out.extend_from_slice(&(content.len() as u32).to_le_bytes());
            out.extend_from_slice(&(content.len() as u32).to_le_bytes());
            out.extend_from_slice(&(name.len() as u16).to_le_bytes());
            out.extend_from_slice(&0u16.to_le_bytes()); // extra len
            out.extend_from_slice(name.as_bytes());
            out.extend_from_slice(content);

            cd.extend_from_slice(&CD_SIG.to_le_bytes());
            cd.extend_from_slice(&20u16.to_le_bytes());
            cd.extend_from_slice(&20u16.to_le_bytes());
            cd.extend_from_slice(&0u16.to_le_bytes());
            cd.extend_from_slice(&METHOD_STORED.to_le_bytes());
            cd.extend_from_slice(&0u16.to_le_bytes());
            cd.extend_from_slice(&0u16.to_le_bytes());
            cd.extend_from_slice(&0u32.to_le_bytes());
            cd.extend_from_slice(&(content.len() as u32).to_le_bytes());
            cd.extend_from_slice(&(content.len() as u32).to_le_bytes());
            cd.extend_from_slice(&(name.len() as u16).to_le_bytes());
            cd.extend_from_slice(&0u16.to_le_bytes());
            cd.extend_from_slice(&0u16.to_le_bytes());
            cd.extend_from_slice(&0u16.to_le_bytes());
            cd.extend_from_slice(&0u16.to_le_bytes());
            cd.extend_from_slice(&0u32.to_le_bytes());
            cd.extend_from_slice(&lfh_off.to_le_bytes());
            cd.extend_from_slice(name.as_bytes());
        }
        let cd_off = out.len() as u32;
        let cd_sz = cd.len() as u32;
        out.extend_from_slice(&cd);
        out.extend_from_slice(&EOCD_SIG.to_le_bytes());
        out.extend_from_slice(&0u16.to_le_bytes());
        out.extend_from_slice(&0u16.to_le_bytes());
        out.extend_from_slice(&(files.len() as u16).to_le_bytes());
        out.extend_from_slice(&(files.len() as u16).to_le_bytes());
        out.extend_from_slice(&cd_sz.to_le_bytes());
        out.extend_from_slice(&cd_off.to_le_bytes());
        out.extend_from_slice(&0u16.to_le_bytes());
        out
    }

    #[test]
    fn parses_stored_entries() {
        let zip = build_stored_zip(&[
            ("desc.txt", b"1080 2400 60\np 1 0 part0\n"),
            ("part0/0000.png", b"\x89PNG\r\n\x1a\n"),
        ]);
        let entries = parse_central_directory(&zip).expect("valid zip");
        assert_eq!(entries.len(), 2);
        assert_eq!(entries[0].name, "desc.txt");
        assert_eq!(
            &zip[entries[0].data_offset..entries[0].data_offset + entries[0].uncompressed_size],
            b"1080 2400 60\np 1 0 part0\n"
        );
        assert_eq!(entries[1].name, "part0/0000.png");
    }
}
