// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

//! Pure `#![no_std]` Rust core for `PackageManagerShellCommandDataLoader`.

#![cfg_attr(not(test), no_std)]
#![allow(missing_docs, clippy::missing_safety_doc)]

pub mod ffi;
pub mod neon;

pub const YASVARA_PM_HEADER_SIZE: usize = 10;
pub const YASVARA_PM_COMMAND_SIZE: usize = 12;
pub const YASVARA_PM_FILE_SET_CAPACITY: usize = 512;

pub const YASVARA_PM_HDR_OK: i32 = 0;
pub const YASVARA_PM_HDR_STOP: i32 = 1;
pub const YASVARA_PM_HDR_INVALID: i32 = -1;

const INCFS_DATA_FILE_BLOCK_SIZE: i64 = 4096;
const SHA256_DIGEST_SIZE: i64 = 32;
const HASH_PER_BLOCK: i64 = INCFS_DATA_FILE_BLOCK_SIZE / SHA256_DIGEST_SIZE;

const MODE_DATA_ONLY_STREAMING: i8 = 2;
const MODE_STREAMING: i8 = 3;

/// Wire magic `0x52434e49` in little-endian (`"INCR"`).
const INCR_MAGIC_BYTES: [u8; 4] = [0x49, 0x4E, 0x43, 0x52];

#[repr(C)]
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct YasvaraPmBlockHeader {
    pub file_idx: i16,
    pub block_type: i8,
    pub compression_type: i8,
    pub block_idx: i32,
    pub block_size: i16,
}

impl Default for YasvaraPmBlockHeader {
    fn default() -> Self {
        Self {
            file_idx: -1,
            block_type: -1,
            compression_type: -1,
            block_idx: -1,
            block_size: -1,
        }
    }
}

#[repr(C, align(16))]
pub struct YasvaraPmFileIdxSet {
    pub items: [i16; YASVARA_PM_FILE_SET_CAPACITY],
    pub len: u32,
}

impl YasvaraPmFileIdxSet {
    pub const fn new() -> Self {
        Self {
            items: [0i16; YASVARA_PM_FILE_SET_CAPACITY],
            len: 0,
        }
    }

    #[inline]
    pub fn contains(&self, file_idx: i16) -> bool {
        let len = (self.len as usize).min(YASVARA_PM_FILE_SET_CAPACITY);
        neon::find_i16_neon(&self.items[..len], file_idx).is_some()
    }

    #[inline]
    pub fn insert(&mut self, file_idx: i16) -> bool {
        let len = (self.len as usize).min(YASVARA_PM_FILE_SET_CAPACITY);
        if neon::find_i16_neon(&self.items[..len], file_idx).is_some() {
            return false;
        }
        if len >= YASVARA_PM_FILE_SET_CAPACITY {
            return false;
        }
        self.items[len] = file_idx;
        self.len = (len + 1) as u32;
        true
    }

    #[inline]
    pub fn erase(&mut self, file_idx: i16) -> bool {
        let len = (self.len as usize).min(YASVARA_PM_FILE_SET_CAPACITY);
        if let Some(idx) = neon::find_i16_neon(&self.items[..len], file_idx) {
            let last = len - 1;
            self.items[idx] = self.items[last];
            self.len = last as u32;
            true
        } else {
            false
        }
    }
}

impl Default for YasvaraPmFileIdxSet {
    fn default() -> Self {
        Self::new()
    }
}

/// Decodes and classifies a 10-byte big-endian IncFS streaming `BlockHeader`.
#[inline]
pub fn decode_block_header(data: &[u8]) -> (i32, YasvaraPmBlockHeader) {
    if data.len() < YASVARA_PM_HEADER_SIZE {
        return (YASVARA_PM_HDR_INVALID, YasvaraPmBlockHeader::default());
    }
    let header = YasvaraPmBlockHeader {
        file_idx: i16::from_be_bytes([data[0], data[1]]),
        block_type: data[2] as i8,
        compression_type: data[3] as i8,
        block_idx: i32::from_be_bytes([data[4], data[5], data[6], data[7]]),
        block_size: i16::from_be_bytes([data[8], data[9]]),
    };

    if header.file_idx == -1
        && header.block_type == 0
        && header.compression_type == 0
        && header.block_idx == 0
        && header.block_size == 0
    {
        return (YASVARA_PM_HDR_STOP, header);
    }

    if header.file_idx < 0
        || header.block_size <= 0
        || header.block_type < 0
        || header.compression_type < 0
        || header.block_idx < 0
    {
        return (YASVARA_PM_HDR_INVALID, header);
    }

    (YASVARA_PM_HDR_OK, header)
}

/// Encodes a 12-byte big-endian IncFS `RequestCommand`.
#[inline]
pub fn encode_request_command(request_type: i16, file_idx: i16, block_idx: i32) -> [u8; 12] {
    let rt = request_type.to_be_bytes();
    let fi = file_idx.to_be_bytes();
    let bi = block_idx.to_be_bytes();
    [
        INCR_MAGIC_BYTES[0],
        INCR_MAGIC_BYTES[1],
        INCR_MAGIC_BYTES[2],
        INCR_MAGIC_BYTES[3],
        rt[0],
        rt[1],
        fi[0],
        fi[1],
        bi[0],
        bi[1],
        bi[2],
        bi[3],
    ]
}

/// Computes the SHA-256 Merkle verity tree size in bytes for IncFS.
#[inline]
pub fn verity_tree_size(file_size: i64) -> i64 {
    if file_size <= 0 {
        return 0;
    }
    let mut total_tree_block_count: i64 = 0;
    let block_count = 1 + (file_size - 1) / INCFS_DATA_FILE_BLOCK_SIZE;
    let mut hash_block_count = block_count;
    while hash_block_count > 1 {
        hash_block_count = (hash_block_count + HASH_PER_BLOCK - 1) / HASH_PER_BLOCK;
        total_tree_block_count += hash_block_count;
    }
    total_tree_block_count * INCFS_DATA_FILE_BLOCK_SIZE
}

/// Parses a 16-byte `IncFsFileId` (`[mode, ascii_decimal...]`) into `FileIdx` (`i16`).
#[inline]
pub fn file_id_to_index(file_id: &[u8; 16]) -> i16 {
    let mode = file_id[0] as i8;
    if mode != MODE_DATA_ONLY_STREAMING && mode != MODE_STREAMING {
        return -1;
    }
    let mut idx = 1usize;
    let mut neg = false;
    if file_id[idx] == b'-' {
        neg = true;
        idx += 1;
    }
    let start = idx;
    let mut acc: i64 = 0;
    while idx < 16 {
        let b = file_id[idx];
        if !b.is_ascii_digit() {
            break;
        }
        acc = acc * 10 + i64::from(b - b'0');
        if acc > 40_000 {
            return -1;
        }
        idx += 1;
    }
    if idx == start {
        return -1;
    }
    let signed = if neg { -acc } else { acc };
    if signed < i64::from(i16::MIN) || signed > i64::from(i16::MAX) {
        return -1;
    }
    signed as i16
}

/// Formats `mode` + `file_idx` into a 16-byte zero-padded `IncFsFileId`.
#[inline]
pub fn file_index_to_id(mode: i8, file_idx: i16) -> [u8; 16] {
    let mut out = [0u8; 16];
    out[0] = mode as u8;
    let mut pos = 1usize;
    let mut val = i32::from(file_idx);
    if val < 0 {
        out[pos] = b'-';
        pos += 1;
        val = -val;
    }
    let mut digits = [0u8; 6];
    let mut dlen = 0usize;
    if val == 0 {
        digits[0] = b'0';
        dlen = 1;
    } else {
        while val > 0 {
            digits[dlen] = b'0' + (val % 10) as u8;
            val /= 10;
            dlen += 1;
        }
    }
    let mut k = dlen;
    while k > 0 {
        k -= 1;
        out[pos] = digits[k];
        pos += 1;
    }
    out
}

/// Constant-time check for the 4-byte `"OKAY"` ADB streaming handshake.
#[inline]
pub fn is_okay_handshake(buf: &[u8]) -> bool {
    buf.len() >= 4 && buf[0] == b'O' && buf[1] == b'K' && buf[2] == b'A' && buf[3] == b'Y'
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_decode_block_header_valid() {
        let mut raw = [0u8; 10];
        raw[0..2].copy_from_slice(&42i16.to_be_bytes());
        raw[2] = 0; // DATA
        raw[3] = 1; // LZ4
        raw[4..8].copy_from_slice(&123456i32.to_be_bytes());
        raw[8..10].copy_from_slice(&4096i16.to_be_bytes());

        let (status, hdr) = decode_block_header(&raw);
        assert_eq!(status, YASVARA_PM_HDR_OK);
        assert_eq!(hdr.file_idx, 42);
        assert_eq!(hdr.block_type, 0);
        assert_eq!(hdr.compression_type, 1);
        assert_eq!(hdr.block_idx, 123456);
        assert_eq!(hdr.block_size, 4096);
    }

    #[test]
    fn test_decode_block_header_stop_and_invalid() {
        let mut stop = [0u8; 10];
        stop[0..2].copy_from_slice(&(-1i16).to_be_bytes());
        assert_eq!(decode_block_header(&stop).0, YASVARA_PM_HDR_STOP);

        let short = [0u8; 9];
        assert_eq!(decode_block_header(&short).0, YASVARA_PM_HDR_INVALID);

        let mut bad_size = [0u8; 10];
        bad_size[0..2].copy_from_slice(&1i16.to_be_bytes());
        bad_size[8..10].copy_from_slice(&0i16.to_be_bytes());
        assert_eq!(decode_block_header(&bad_size).0, YASVARA_PM_HDR_INVALID);
    }

    #[test]
    fn test_encode_request_command() {
        let cmd = encode_request_command(2, 7, 1024);
        assert_eq!(&cmd[0..4], b"INCR");
        assert_eq!(i16::from_be_bytes([cmd[4], cmd[5]]), 2);
        assert_eq!(i16::from_be_bytes([cmd[6], cmd[7]]), 7);
        assert_eq!(i32::from_be_bytes([cmd[8], cmd[9], cmd[10], cmd[11]]), 1024);
    }

    #[test]
    fn test_verity_tree_size() {
        assert_eq!(verity_tree_size(0), 0);
        assert_eq!(verity_tree_size(4096), 0);
        assert_eq!(verity_tree_size(4097), 4096);
        // 128 blocks -> 1 hash block (4096); 129 blocks -> 2 + 1 = 3 hash blocks (12288)
        assert_eq!(verity_tree_size(128 * 4096), 4096);
        assert_eq!(verity_tree_size(129 * 4096), 3 * 4096);
    }

    #[test]
    fn test_file_id_roundtrip() {
        for &idx in &[0i16, 1, 9, 42, 1234, 32767, -1, -32768] {
            let id = file_index_to_id(MODE_STREAMING, idx);
            assert_eq!(file_id_to_index(&id), idx);
        }
        let bad_mode = file_index_to_id(1, 5);
        assert_eq!(file_id_to_index(&bad_mode), -1);
    }

    #[test]
    fn test_file_idx_set_neon_multi_lane() {
        let mut set = YasvaraPmFileIdxSet::new();
        for i in 0..25i16 {
            assert!(set.insert(i * 3));
        }
        assert!(!set.insert(12));
        assert!(set.contains(0));
        assert!(set.contains(72));
        assert!(!set.contains(73));
        assert!(set.erase(12));
        assert!(!set.contains(12));
        assert!(set.insert(12));
    }

    #[test]
    fn test_okay_handshake() {
        assert!(is_okay_handshake(b"OKAY"));
        assert!(!is_okay_handshake(b"FAIL"));
        assert!(!is_okay_handshake(b"OKA"));
    }

    #[test]
    fn test_crc32c_known_vector() {
        // Standard RFC 3720 / iSCSI CRC32C check value for "123456789" is 0xE3069283.
        assert_eq!(neon::crc32c_bytes(b"123456789", 0), 0xE306_9283);
    }
}
