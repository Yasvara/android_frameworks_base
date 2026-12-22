// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

//! Hand-written AArch64 NEON + ARMv8 CRC32C USB descriptor & AppFuse hardening kernels.

/// Minimum size of Linux `struct fuse_in_header` (40 bytes).
const FUSE_IN_HEADER_BYTES: u32 = 40;

/// Walks USB TLV descriptors `[bLength, bDescriptorType, ...]` and returns the exact
/// valid prefix length (stopping cleanly before any malformed `bLength < 2` or truncated record).
pub fn validate_usb_descriptors(raw: &[u8]) -> usize {
    let mut off = 0usize;
    let n = raw.len();
    while off + 2 <= n {
        let b_len = raw[off] as usize;
        if b_len < 2 || off + b_len > n {
            break;
        }
        off += b_len;
    }
    off
}

/// AArch64 NEON 8-lane UTF-16LE scanner returning the index of the first NUL (`0x0000`)
/// or `ucs2.len()` if none exists.
#[inline]
pub fn clean_ucs2_len(ucs2: &[u16]) -> usize {
    let n = ucs2.len();
    let mut i = 0usize;

    #[cfg(target_arch = "aarch64")]
    {
        use core::arch::aarch64::*;
        // SAFETY: NEON is mandatory on AArch64; `i + 8 <= n` guarantees valid 16B load.
        unsafe {
            let v_zero = vdupq_n_u16(0);
            let ptr = ucs2.as_ptr();
            while i + 8 <= n {
                let v = vld1q_u16(ptr.add(i));
                let eq = vceqq_u16(v, v_zero);
                if vmaxvq_u16(eq) != 0 {
                    let mut lane = 0usize;
                    while lane < 8 {
                        if ucs2[i + lane] == 0 {
                            return i + lane;
                        }
                        lane += 1;
                    }
                }
                i += 8;
            }
        }
    }

    while i < n {
        if ucs2[i] == 0 {
            return i;
        }
        i += 1;
    }
    n
}

/// Validates a Linux FUSE request header (`packet_len`, `opcode`) for AppFuse safety.
#[inline]
pub const fn validate_fuse_header(packet_len: u32, opcode: u32, max_packet: u32) -> bool {
    if packet_len < FUSE_IN_HEADER_BYTES || packet_len > max_packet {
        return false;
    }
    // AppFuse supported FUSE opcodes (LOOKUP=1, FORGET=2, GETATTR=3, OPEN=14, READ=15,
    // WRITE=16, RELEASE=18, FSYNC=20, FLUSH=25, INIT=26).
    matches!(opcode, 1 | 2 | 3 | 14 | 15 | 16 | 18 | 20 | 25 | 26)
}

#[inline]
pub fn fuse_mount_hash(mount_id: i32) -> u32 {
    #[cfg(target_arch = "aarch64")]
    {
        // SAFETY: ARMv8.0+ CRC32C is mandatory on SM8735 (ARMv9.2).
        unsafe { core::arch::aarch64::__crc32cw(0x9E37_79B9, mount_id as u32) }
    }
    #[cfg(not(target_arch = "aarch64"))]
    {
        let mut h = (mount_id as u32).wrapping_mul(0x9E37_79B1);
        h ^= h >> 16;
        h.wrapping_mul(0x85EB_CA6B)
    }
}
