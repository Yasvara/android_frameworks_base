// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

//! Pure-Rust bounds-checked binary `.idmap` v0x0B parser, validator, policy
//! bitmask codec, and fallback pretty/raw dumper (NEON + HW CRC32C accelerated).

use std::collections::HashSet;
use std::fmt::Write as _;

use crate::simd::{
    neon_find_u32, neon_is_all_zero, neon_memeq, neon_read_u32_le_batch, Crc32cBuildHasher,
};

pub const IDMAP_MAGIC: u32 = 0x504D_4449; // "IDMP"
pub const IDMAP_CURRENT_VERSION: u32 = 0x0000_000B;

/// OverlayablePolicy flags matching `ResTable_overlayable_policy_header::PolicyFlags`
/// and `android/os/OverlayablePolicy.aidl`.
pub mod policy {
    pub const NONE: u32 = 0x0000_0000;
    pub const PUBLIC: u32 = 0x0000_0001;
    pub const SYSTEM_PARTITION: u32 = 0x0000_0002;
    pub const VENDOR_PARTITION: u32 = 0x0000_0004;
    pub const PRODUCT_PARTITION: u32 = 0x0000_0008;
    pub const SIGNATURE: u32 = 0x0000_0010;
    pub const ODM_PARTITION: u32 = 0x0000_0020;
    pub const OEM_PARTITION: u32 = 0x0000_0040;
    pub const ACTOR_SIGNATURE: u32 = 0x0000_0080;
    pub const CONFIG_SIGNATURE: u32 = 0x0000_0100;

    pub const POLICY_TABLE: &[(&str, u32)] = &[
        ("actor", ACTOR_SIGNATURE),
        ("odm", ODM_PARTITION),
        ("oem", OEM_PARTITION),
        ("product", PRODUCT_PARTITION),
        ("public", PUBLIC),
        ("config_signature", CONFIG_SIGNATURE),
        ("signature", SIGNATURE),
        ("system", SYSTEM_PARTITION),
        ("vendor", VENDOR_PARTITION),
    ];

    pub fn policies_to_bitmask(policies: &[String]) -> Result<u32, String> {
        let mut unknown = Vec::new();
        let mut mask = 0u32;
        for p in policies {
            if let Some((_, flag)) = POLICY_TABLE
                .iter()
                .find(|(name, _)| super::neon_memeq(name.as_bytes(), p.as_bytes()))
            {
                mask |= *flag;
            } else {
                unknown.push(if p.is_empty() { "empty" } else { p.as_str() });
            }
        }
        if unknown.is_empty() {
            Ok(mask)
        } else {
            let prefix = if unknown.len() == 1 { "policy" } else { "policies" };
            Err(format!("unknown {}: \"{}\"", prefix, unknown.join(",")))
        }
    }

    pub fn bitmask_to_debug_string(mask: u32) -> String {
        let mut parts = Vec::new();
        let mut remaining = mask;
        for &(name, flag) in POLICY_TABLE {
            if (mask & flag) == flag {
                parts.push(name.to_string());
                remaining &= !flag;
            }
        }
        if remaining != 0 {
            parts.push(format!("0x{:08x}", remaining));
        }
        if parts.is_empty() {
            "none".to_string()
        } else {
            parts.join("|")
        }
    }
}

#[inline]
pub const fn calculate_padding(len: usize) -> usize {
    (4 - (len % 4)) % 4
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct IdmapHeader {
    pub magic: u32,
    pub version: u32,
    pub target_crc: u32,
    pub overlay_crc: u32,
    pub fulfilled_policies: u32,
    pub enforce_overlayable: bool,
    pub target_path: String,
    pub overlay_path: String,
    pub overlay_name: String,
    pub debug_info: String,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash)]
pub struct IdmapConstraint {
    pub constraint_type: u32,
    pub constraint_value: u32,
}

#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct IdmapConstraints {
    pub constraints: HashSet<IdmapConstraint, Crc32cBuildHasher>,
}

impl IdmapConstraints {
    pub fn from_slice(items: &[IdmapConstraint]) -> Self {
        let mut set = HashSet::with_capacity_and_hasher(items.len(), Crc32cBuildHasher);
        for &c in items {
            set.insert(c);
        }
        Self { constraints: set }
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct IdmapDataHeader {
    pub target_entry_count: u32,
    pub target_inline_entry_count: u32,
    pub target_inline_entry_value_count: u32,
    pub config_count: u32,
    pub overlay_entry_count: u32,
    pub string_pool_index_offset: u32,
}

#[derive(Clone, Debug)]
pub struct ParsedIdmapMeta {
    pub header: IdmapHeader,
    pub constraints: IdmapConstraints,
    pub data_header: Option<IdmapDataHeader>,
    /// Structure-of-Arrays target resource IDs (for 4-lane NEON scanning).
    pub target_ids: Vec<u32>,
    /// Parallel overlay resource IDs corresponding 1:1 with `target_ids`.
    pub overlay_ids: Vec<u32>,
}

struct Cursor<'a> {
    buf: &'a [u8],
    pos: usize,
}

impl<'a> Cursor<'a> {
    fn new(buf: &'a [u8]) -> Self {
        Self { buf, pos: 0 }
    }

    #[inline]
    fn remaining(&self) -> usize {
        self.buf.len().saturating_sub(self.pos)
    }

    fn read_slice(&mut self, len: usize) -> Result<&'a [u8], String> {
        let end = self
            .pos
            .checked_add(len)
            .ok_or_else(|| "idmap offset overflow".to_string())?;
        if end > self.buf.len() {
            return Err(format!(
                "truncated idmap at offset {} (need {} bytes, {} left)",
                self.pos,
                len,
                self.remaining()
            ));
        }
        let slice = &self.buf[self.pos..end];
        self.pos = end;
        Ok(slice)
    }

    fn read_u32(&mut self) -> Result<u32, String> {
        let bytes = self.read_slice(4)?;
        Ok(u32::from_le_bytes([bytes[0], bytes[1], bytes[2], bytes[3]]))
    }

    fn read_u32_vec(&mut self, count: usize) -> Result<Vec<u32>, String> {
        let byte_len = count
            .checked_mul(4)
            .ok_or_else(|| "idmap u32 array size overflow".to_string())?;
        let raw = self.read_slice(byte_len)?;
        let mut out = Vec::with_capacity(count);
        neon_read_u32_le_batch(raw, &mut out);
        Ok(out)
    }

    fn read_string(&mut self) -> Result<String, String> {
        let len = self.read_u32()? as usize;
        if len == 0 {
            return Ok(String::new());
        }
        let pad = calculate_padding(len);
        let total = len
            .checked_add(pad)
            .ok_or_else(|| "idmap string length overflow".to_string())?;
        let end = self
            .pos
            .checked_add(total)
            .ok_or_else(|| "idmap string offset overflow".to_string())?;
        if end > self.buf.len() {
            return Err(format!(
                "truncated idmap string at offset {} (need {} bytes, {} left)",
                self.pos,
                total,
                self.buf.len() - self.pos
            ));
        }
        let str_bytes = &self.buf[self.pos..self.pos + len];
        let pad_bytes = &self.buf[self.pos + len..end];
        if !neon_is_all_zero(pad_bytes) {
            return Err(format!("non-zero idmap string padding at offset {}", self.pos + len));
        }
        self.pos = end;
        Ok(String::from_utf8_lossy(str_bytes).into_owned())
    }
}

impl IdmapHeader {
    /// Parses only the `.idmap` header and constraints in pure Rust (bounds-checked,
    /// NEON zero-padding verified) for fast `verifyIdmap` and `scan`.
    pub fn parse_header_and_constraints(
        buf: &[u8],
    ) -> Result<(IdmapHeader, IdmapConstraints, usize), String> {
        let mut cur = Cursor::new(buf);
        let magic = cur.read_u32()?;
        let version = cur.read_u32()?;
        if magic != IDMAP_MAGIC {
            return Err(format!(
                "bad magic: actual 0x{:08x}, expected 0x{:08x}",
                magic, IDMAP_MAGIC
            ));
        }
        if version != IDMAP_CURRENT_VERSION {
            return Err(format!(
                "bad version: actual 0x{:08x}, expected 0x{:08x}",
                version, IDMAP_CURRENT_VERSION
            ));
        }

        let target_crc = cur.read_u32()?;
        let overlay_crc = cur.read_u32()?;
        let fulfilled_policies = cur.read_u32()?;
        let enforce_overlayable = cur.read_u32()? != 0;
        let target_path = cur.read_string()?;
        let overlay_path = cur.read_string()?;
        let overlay_name = cur.read_string()?;
        let debug_info = cur.read_string()?;

        let constraint_count = cur.read_u32()? as usize;
        let constraint_bytes = constraint_count
            .checked_mul(8)
            .ok_or_else(|| "idmap constraint count overflow".to_string())?;
        if constraint_bytes > cur.remaining() {
            return Err(format!(
                "truncated idmap constraints: need {} bytes for {} constraints, {} left",
                constraint_bytes,
                constraint_count,
                cur.remaining()
            ));
        }
        let mut constraints =
            HashSet::with_capacity_and_hasher(constraint_count.min(4096), Crc32cBuildHasher);
        for _ in 0..constraint_count {
            let constraint_type = cur.read_u32()?;
            let constraint_value = cur.read_u32()?;
            constraints.insert(IdmapConstraint {
                constraint_type,
                constraint_value,
            });
        }

        Ok((
            IdmapHeader {
                magic,
                version,
                target_crc,
                overlay_crc,
                fulfilled_policies,
                enforce_overlayable,
                target_path,
                overlay_path,
                overlay_name,
                debug_info,
            },
            IdmapConstraints { constraints },
            cur.pos,
        ))
    }

    /// Mirrors `IdmapHeader::IsUpToDate(...)` byte-for-byte with NEON string equality.
    pub fn is_up_to_date(
        &self,
        target_path: &str,
        overlay_path: &str,
        overlay_name: &str,
        target_crc: u32,
        overlay_crc: u32,
        fulfilled_policies: u32,
        enforce_overlayable: bool,
    ) -> Result<(), String> {
        if self.magic != IDMAP_MAGIC {
            return Err(format!(
                "bad magic: actual 0x{:08x}, expected 0x{:08x}",
                self.magic, IDMAP_MAGIC
            ));
        }
        if self.version != IDMAP_CURRENT_VERSION {
            return Err(format!(
                "bad version: actual 0x{:08x}, expected 0x{:08x}",
                self.version, IDMAP_CURRENT_VERSION
            ));
        }
        if self.target_crc != target_crc {
            return Err(format!(
                "bad target crc: idmap version 0x{:08x}, file system version 0x{:08x}",
                self.target_crc, target_crc
            ));
        }
        if self.overlay_crc != overlay_crc {
            return Err(format!(
                "bad overlay crc: idmap version 0x{:08x}, file system version 0x{:08x}",
                self.overlay_crc, overlay_crc
            ));
        }
        if self.fulfilled_policies != fulfilled_policies {
            return Err(format!(
                "bad fulfilled policies: idmap version 0x{:08x}, file system version 0x{:08x}",
                self.fulfilled_policies, fulfilled_policies
            ));
        }
        if self.enforce_overlayable != enforce_overlayable {
            return Err(format!(
                "bad enforce overlayable: idmap version {}, file system version {}",
                self.enforce_overlayable, enforce_overlayable
            ));
        }
        if !neon_memeq(target_path.as_bytes(), self.target_path.as_bytes()) {
            return Err(format!(
                "bad target path: idmap version {}, file system version {}",
                self.target_path, target_path
            ));
        }
        if !neon_memeq(overlay_path.as_bytes(), self.overlay_path.as_bytes()) {
            return Err(format!(
                "bad overlay path: idmap version {}, file system version {}",
                self.overlay_path, overlay_path
            ));
        }
        if !neon_memeq(overlay_name.as_bytes(), self.overlay_name.as_bytes()) {
            return Err(format!(
                "bad overlay name: idmap version {}, file system version {}",
                self.overlay_name, overlay_name
            ));
        }
        Ok(())
    }
}

impl ParsedIdmapMeta {
    /// Parses and bounds-checks `.idmap` v0x0B header, constraints, data header,
    /// target->overlay ID arrays (via 16-byte NEON bulk decode), and inline-entry /
    /// inline-value index bounds before any buffer is handed to C++ FFI.
    pub fn parse(buf: &[u8]) -> Result<Self, String> {
        let (header, constraints, next_pos) = IdmapHeader::parse_header_and_constraints(buf)?;
        let mut cur = Cursor {
            buf,
            pos: next_pos,
        };
        if cur.pos == buf.len() {
            return Ok(Self {
                header,
                constraints,
                data_header: None,
                target_ids: Vec::new(),
                overlay_ids: Vec::new(),
            });
        }
        let dh = IdmapDataHeader {
            target_entry_count: cur.read_u32()?,
            target_inline_entry_count: cur.read_u32()?,
            target_inline_entry_value_count: cur.read_u32()?,
            config_count: cur.read_u32()?,
            overlay_entry_count: cur.read_u32()?,
            string_pool_index_offset: cur.read_u32()?,
        };

        let target_count = dh.target_entry_count as usize;
        let inline_count = dh.target_inline_entry_count as usize;
        let inline_val_count = dh.target_inline_entry_value_count as usize;
        let overlay_count = dh.overlay_entry_count as usize;

        // Pre-validate aggregate minimum section byte requirements to reject corrupt
        // counts in O(1) before allocating.
        let min_required = target_count
            .checked_mul(8)
            .and_then(|n| inline_count.checked_mul(12).and_then(|m| n.checked_add(m)))
            .and_then(|n| inline_val_count.checked_mul(12).and_then(|m| n.checked_add(m)))
            .and_then(|n| overlay_count.checked_mul(8).and_then(|m| n.checked_add(m)))
            .ok_or_else(|| "idmap v0x0B data section size overflow".to_string())?;
        if min_required > cur.remaining() {
            return Err(format!(
                "truncated idmap v0x0B data section: need at least {} bytes, {} left",
                min_required,
                cur.remaining()
            ));
        }

        // Bulk-decode Structure-of-Arrays target_ids and overlay_ids via NEON.
        let target_ids = cur.read_u32_vec(target_count)?;
        let overlay_ids = cur.read_u32_vec(target_count)?;

        // Bounds-check inline entry index ranges (`values_offset + values_count <= inline_val_count`)
        // to protect C++ `IdmapData::FromBinaryStream` from out-of-bounds indexing.
        if inline_count > 0 {
            let _inline_target_ids = cur.read_slice(inline_count * 4)?;
            for idx in 0..inline_count {
                let values_offset = cur.read_u32()? as usize;
                let values_count = cur.read_u32()? as usize;
                let end = values_offset
                    .checked_add(values_count)
                    .ok_or_else(|| format!("inline entry {} range overflow", idx))?;
                if end > inline_val_count {
                    return Err(format!(
                        "inline entry {} out of bounds: {}..{} exceeds {}",
                        idx, values_offset, end, inline_val_count
                    ));
                }
            }
        }

        // Bounds-check inline value `config_index < config_count`.
        if inline_val_count > 0 {
            let cfg_count = dh.config_count as usize;
            if cfg_count == 0 {
                return Err("idmap has inline values but zero configurations".to_string());
            }
            for idx in 0..inline_val_count {
                let config_index = cur.read_u32()? as usize;
                if config_index >= cfg_count {
                    return Err(format!(
                        "inline value {} config_index {} out of bounds (config_count={})",
                        idx, config_index, cfg_count
                    ));
                }
                // Skip 3-byte padding + 1-byte data_type + 4-byte data_value
                let _ = cur.read_slice(8)?;
            }
        }

        Ok(Self {
            header,
            constraints,
            data_header: Some(dh),
            target_ids,
            overlay_ids,
        })
    }

    /// Looks up the mapped overlay resource ID for `target_id` using 4-lane NEON scan.
    #[inline]
    pub fn find_overlay_for_target(&self, target_id: u32) -> Option<u32> {
        let idx = neon_find_u32(&self.target_ids, target_id)?;
        self.overlay_ids.get(idx).copied()
    }

    /// Reverse-looks up the target resource ID for `overlay_id` using 4-lane NEON scan.
    #[inline]
    pub fn find_target_for_overlay(&self, overlay_id: u32) -> Option<u32> {
        let idx = neon_find_u32(&self.overlay_ids, overlay_id)?;
        self.target_ids.get(idx).copied()
    }

    /// Pure-Rust fallback pretty printer when APKs are unavailable.
    pub fn format_pretty_fallback(&self) -> String {
        let mut out = String::new();
        let _ = writeln!(out, "Paths:");
        let _ = writeln!(out, "    target path  : {}", self.header.target_path);
        let _ = writeln!(out, "    overlay path : {}", self.header.overlay_path);
        if !self.header.overlay_name.is_empty() {
            let _ = writeln!(out, "Overlay name: {}", self.header.overlay_name);
        }
        if !self.header.debug_info.is_empty() {
            let _ = writeln!(out, "Debug info:");
            for line in self.header.debug_info.lines() {
                let _ = writeln!(out, "    {}", line);
            }
        }
        let _ = writeln!(out, "Constraints:");
        if self.constraints.constraints.is_empty() {
            let _ = writeln!(out, "    None");
        } else {
            for c in &self.constraints.constraints {
                let _ = writeln!(
                    out,
                    "    Type: {}, Value: {}",
                    c.constraint_type, c.constraint_value
                );
            }
        }
        let _ = writeln!(out, "Mapping:");
        for (&tid, &oid) in self.target_ids.iter().zip(self.overlay_ids.iter()) {
            let _ = writeln!(out, "    0x{:08x} -> 0x{:08x} (??? -> ???)", tid, oid);
        }
        out
    }
}
