// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

//! Pure-Rust protobuf wire-format codec for `incidentd`.
//!
//! Encodes and decodes `ReportFileProto`, `IncidentMetadata`, `SectionStats`,
//! and top-level `IncidentProto` containers without C++ protobuf dependencies,
//! using NEON-accelerated varint scanning for fast wire validation.

use crate::simd::neon_find_varint_end;

pub const WIRE_TYPE_VARINT: u32 = 0;
pub const WIRE_TYPE_FIXED64: u32 = 1;
pub const WIRE_TYPE_LEN_DELIMITED: u32 = 2;
pub const WIRE_TYPE_FIXED32: u32 = 5;

pub const FIELD_ID_HEADER: u32 = 1;
pub const FIELD_ID_METADATA: u32 = 2;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ProtoError {
    Truncated,
    VarintOverflow,
    InvalidWireType(u32),
    InvalidFieldNumber,
    RecursionLimit,
}

#[inline]
pub const fn make_tag(field_id: u32, wire_type: u32) -> u64 {
    ((field_id as u64) << 3) | ((wire_type & 0x7) as u64)
}

#[inline]
pub const fn tag_field_id(tag: u64) -> u32 {
    (tag >> 3) as u32
}

#[inline]
pub const fn tag_wire_type(tag: u64) -> u32 {
    (tag & 0x7) as u32
}

#[inline]
pub const fn varint_len(val: u64) -> usize {
    let highest_bit = 63 - (val | 1).leading_zeros();
    (highest_bit / 7 + 1) as usize
}

#[inline]
pub fn write_varint(out: &mut Vec<u8>, mut val: u64) {
    loop {
        if val < 0x80 {
            out.push(val as u8);
            return;
        }
        out.push(((val & 0x7F) as u8) | 0x80);
        val >>= 7;
    }
}

#[inline]
pub fn decode_varint(buf: &[u8], pos: &mut usize) -> Result<u64, ProtoError> {
    let start = *pos;
    if start >= buf.len() {
        return Err(ProtoError::Truncated);
    }
    // Fast path for single-byte varints (most tags and small lengths).
    let b0 = buf[start];
    if (b0 & 0x80) == 0 {
        *pos = start + 1;
        return Ok(b0 as u64);
    }

    let end = neon_find_varint_end(buf, start).ok_or_else(|| {
        if buf.len().saturating_sub(start) >= 10 {
            ProtoError::VarintOverflow
        } else {
            ProtoError::Truncated
        }
    })?;
    let count = end - start + 1;
    if count > 10 || (count == 10 && buf[end] > 0x01) {
        return Err(ProtoError::VarintOverflow);
    }

    let mut val = 0u64;
    let mut shift = 0u32;
    for &b in &buf[start..=end] {
        val |= ((b & 0x7F) as u64) << shift;
        shift += 7;
    }
    *pos = end + 1;
    Ok(val)
}

#[inline]
pub fn decode_len_delimited<'a>(buf: &'a [u8], pos: &mut usize) -> Result<&'a [u8], ProtoError> {
    let raw_len = decode_varint(buf, pos)?;
    let len = usize::try_from(raw_len).map_err(|_| ProtoError::Truncated)?;
    let start = *pos;
    let end = start.checked_add(len).ok_or(ProtoError::Truncated)?;
    if end > buf.len() {
        return Err(ProtoError::Truncated);
    }
    *pos = end;
    Ok(&buf[start..end])
}

#[inline]
pub fn skip_field(buf: &[u8], pos: &mut usize, wire_type: u32) -> Result<(), ProtoError> {
    match wire_type {
        WIRE_TYPE_VARINT => {
            let _ = decode_varint(buf, pos)?;
            Ok(())
        }
        WIRE_TYPE_FIXED64 => {
            let end = pos.checked_add(8).ok_or(ProtoError::Truncated)?;
            if end > buf.len() {
                return Err(ProtoError::Truncated);
            }
            *pos = end;
            Ok(())
        }
        WIRE_TYPE_LEN_DELIMITED => {
            let _ = decode_len_delimited(buf, pos)?;
            Ok(())
        }
        WIRE_TYPE_FIXED32 => {
            let end = pos.checked_add(4).ok_or(ProtoError::Truncated)?;
            if end > buf.len() {
                return Err(ProtoError::Truncated);
            }
            *pos = end;
            Ok(())
        }
        other => Err(ProtoError::InvalidWireType(other)),
    }
}

/// Validates that `buf` is a well-formed top-level protobuf wire message.
pub fn validate_proto_wire(buf: &[u8]) -> Result<usize, ProtoError> {
    let mut pos = 0usize;
    let mut fields = 0usize;
    while pos < buf.len() {
        let tag = decode_varint(buf, &mut pos)?;
        let fid = tag_field_id(tag);
        if fid == 0 {
            return Err(ProtoError::InvalidFieldNumber);
        }
        skip_field(buf, &mut pos, tag_wire_type(tag))?;
        fields += 1;
    }
    Ok(fields)
}

#[inline]
pub fn write_varint_field(out: &mut Vec<u8>, field_id: u32, val: u64) {
    write_varint(out, make_tag(field_id, WIRE_TYPE_VARINT));
    write_varint(out, val);
}

#[inline]
pub fn write_bool_field(out: &mut Vec<u8>, field_id: u32, val: bool) {
    write_varint_field(out, field_id, u64::from(val));
}

#[inline]
pub fn write_int32_field(out: &mut Vec<u8>, field_id: u32, val: i32) {
    write_varint_field(out, field_id, val as i64 as u64);
}

#[inline]
pub fn write_int64_field(out: &mut Vec<u8>, field_id: u32, val: i64) {
    write_varint_field(out, field_id, val as u64);
}

#[inline]
pub fn write_bytes_field(out: &mut Vec<u8>, field_id: u32, payload: &[u8]) {
    write_varint(out, make_tag(field_id, WIRE_TYPE_LEN_DELIMITED));
    write_varint(out, payload.len() as u64);
    out.extend_from_slice(payload);
}

#[inline]
pub fn write_string_field(out: &mut Vec<u8>, field_id: u32, s: &str) {
    write_bytes_field(out, field_id, s.as_bytes());
}

// ============================================================================
// IncidentMetadata & SectionStats (frameworks/base/core/proto/android/os/metadata.proto)
// ============================================================================

#[derive(Debug, Default, Clone)]
pub struct SectionStats {
    pub id: i32,
    pub success: bool,
    pub report_size_bytes: i32,
    pub exec_duration_ms: i64,
    pub dump_size_bytes: i32,
    pub dump_duration_ms: i64,
    pub timed_out: bool,
    pub is_truncated: bool,
    pub error_msg: String,
}

impl SectionStats {
    pub fn encode(&self) -> Vec<u8> {
        let mut out = Vec::with_capacity(64 + self.error_msg.len());
        write_int32_field(&mut out, 1, self.id);
        write_bool_field(&mut out, 2, self.success);
        write_int32_field(&mut out, 3, self.report_size_bytes);
        write_int64_field(&mut out, 4, self.exec_duration_ms);
        write_int32_field(&mut out, 5, self.dump_size_bytes);
        write_int64_field(&mut out, 6, self.dump_duration_ms);
        if self.timed_out {
            write_bool_field(&mut out, 7, true);
        }
        if self.is_truncated {
            write_bool_field(&mut out, 8, true);
        }
        if !self.error_msg.is_empty() {
            write_string_field(&mut out, 9, &self.error_msg);
        }
        out
    }

    pub fn decode(buf: &[u8]) -> Result<Self, ProtoError> {
        let mut s = Self::default();
        let mut pos = 0usize;
        while pos < buf.len() {
            let tag = decode_varint(buf, &mut pos)?;
            let fid = tag_field_id(tag);
            let wt = tag_wire_type(tag);
            match (fid, wt) {
                (1, WIRE_TYPE_VARINT) => s.id = decode_varint(buf, &mut pos)? as i32,
                (2, WIRE_TYPE_VARINT) => s.success = decode_varint(buf, &mut pos)? != 0,
                (3, WIRE_TYPE_VARINT) => s.report_size_bytes = decode_varint(buf, &mut pos)? as i32,
                (4, WIRE_TYPE_VARINT) => s.exec_duration_ms = decode_varint(buf, &mut pos)? as i64,
                (5, WIRE_TYPE_VARINT) => s.dump_size_bytes = decode_varint(buf, &mut pos)? as i32,
                (6, WIRE_TYPE_VARINT) => s.dump_duration_ms = decode_varint(buf, &mut pos)? as i64,
                (7, WIRE_TYPE_VARINT) => s.timed_out = decode_varint(buf, &mut pos)? != 0,
                (8, WIRE_TYPE_VARINT) => s.is_truncated = decode_varint(buf, &mut pos)? != 0,
                (9, WIRE_TYPE_LEN_DELIMITED) => {
                    let b = decode_len_delimited(buf, &mut pos)?;
                    s.error_msg = String::from_utf8_lossy(b).into_owned();
                }
                _ => skip_field(buf, &mut pos, wt)?,
            }
        }
        Ok(s)
    }
}

#[derive(Debug, Default, Clone)]
pub struct IncidentMetadata {
    pub report_id: i64,
    pub dest: i32, // 0=AUTOMATIC, 1=EXPLICIT, 2=LOCAL
    pub sections: Vec<SectionStats>,
}

impl IncidentMetadata {
    pub fn encode(&self) -> Vec<u8> {
        let mut out = Vec::with_capacity(32 + self.sections.len() * 48);
        write_int64_field(&mut out, 1, self.report_id);
        write_int32_field(&mut out, 3, self.dest);
        for sec in &self.sections {
            let enc = sec.encode();
            write_bytes_field(&mut out, 6, &enc);
        }
        out
    }

    pub fn decode(buf: &[u8]) -> Result<Self, ProtoError> {
        let mut m = Self::default();
        let mut pos = 0usize;
        while pos < buf.len() {
            let tag = decode_varint(buf, &mut pos)?;
            let fid = tag_field_id(tag);
            let wt = tag_wire_type(tag);
            match (fid, wt) {
                (1, WIRE_TYPE_VARINT) => m.report_id = decode_varint(buf, &mut pos)? as i64,
                (3, WIRE_TYPE_VARINT) => m.dest = decode_varint(buf, &mut pos)? as i32,
                (6, WIRE_TYPE_LEN_DELIMITED) => {
                    let sub = decode_len_delimited(buf, &mut pos)?;
                    m.sections.push(SectionStats::decode(sub)?);
                }
                _ => skip_field(buf, &mut pos, wt)?,
            }
        }
        Ok(m)
    }
}

// ============================================================================
// ReportFileProto (frameworks/base/cmds/incidentd/src/report_file.proto)
// ============================================================================

#[derive(Debug, Default, Clone)]
pub struct ReportEntryProto {
    pub pkg: String,
    pub cls: String,
    pub privacy_policy: u32,
    pub all_sections: bool,
    pub sections: Vec<i32>,
    pub headers: Vec<Vec<u8>>,
    pub share_approved: bool,
    pub gzip: bool,
}

impl ReportEntryProto {
    pub fn encode(&self) -> Vec<u8> {
        let mut out = Vec::with_capacity(64);
        if !self.pkg.is_empty() {
            write_string_field(&mut out, 1, &self.pkg);
        }
        if !self.cls.is_empty() {
            write_string_field(&mut out, 2, &self.cls);
        }
        write_varint_field(&mut out, 4, self.privacy_policy as u64);
        if self.all_sections {
            write_bool_field(&mut out, 5, true);
        }
        for &sec in &self.sections {
            write_int32_field(&mut out, 6, sec);
        }
        for hdr in &self.headers {
            write_bytes_field(&mut out, 7, hdr);
        }
        if self.share_approved {
            write_bool_field(&mut out, 8, true);
        }
        if self.gzip {
            write_bool_field(&mut out, 9, true);
        }
        out
    }

    pub fn decode(buf: &[u8]) -> Result<Self, ProtoError> {
        let mut r = Self::default();
        let mut pos = 0usize;
        while pos < buf.len() {
            let tag = decode_varint(buf, &mut pos)?;
            let fid = tag_field_id(tag);
            let wt = tag_wire_type(tag);
            match (fid, wt) {
                (1, WIRE_TYPE_LEN_DELIMITED) => {
                    r.pkg = String::from_utf8_lossy(decode_len_delimited(buf, &mut pos)?).into_owned();
                }
                (2, WIRE_TYPE_LEN_DELIMITED) => {
                    r.cls = String::from_utf8_lossy(decode_len_delimited(buf, &mut pos)?).into_owned();
                }
                (4, WIRE_TYPE_VARINT) => r.privacy_policy = decode_varint(buf, &mut pos)? as u32,
                (5, WIRE_TYPE_VARINT) => r.all_sections = decode_varint(buf, &mut pos)? != 0,
                (6, WIRE_TYPE_VARINT) => r.sections.push(decode_varint(buf, &mut pos)? as i32),
                (7, WIRE_TYPE_LEN_DELIMITED) => {
                    r.headers.push(decode_len_delimited(buf, &mut pos)?.to_vec());
                }
                (8, WIRE_TYPE_VARINT) => r.share_approved = decode_varint(buf, &mut pos)? != 0,
                (9, WIRE_TYPE_VARINT) => r.gzip = decode_varint(buf, &mut pos)? != 0,
                _ => skip_field(buf, &mut pos, wt)?,
            }
        }
        Ok(r)
    }
}

#[derive(Debug, Default, Clone)]
pub struct ReportFileProto {
    pub metadata: IncidentMetadata,
    pub reports: Vec<ReportEntryProto>,
    pub data_file: String,
    pub privacy_policy: u32,
    pub data_file_size: i64,
    pub completed: bool,
}

impl ReportFileProto {
    pub fn encode(&self) -> Vec<u8> {
        let mut out = Vec::with_capacity(256);
        let meta_bytes = self.metadata.encode();
        write_bytes_field(&mut out, 1, &meta_bytes);
        for rep in &self.reports {
            let rep_bytes = rep.encode();
            write_bytes_field(&mut out, 2, &rep_bytes);
        }
        if !self.data_file.is_empty() {
            write_string_field(&mut out, 3, &self.data_file);
        }
        write_varint_field(&mut out, 4, self.privacy_policy as u64);
        write_int64_field(&mut out, 5, self.data_file_size);
        if self.completed {
            write_bool_field(&mut out, 6, true);
        }
        out
    }

    pub fn decode(buf: &[u8]) -> Result<Self, ProtoError> {
        let mut f = Self::default();
        let mut pos = 0usize;
        while pos < buf.len() {
            let tag = decode_varint(buf, &mut pos)?;
            let fid = tag_field_id(tag);
            let wt = tag_wire_type(tag);
            match (fid, wt) {
                (1, WIRE_TYPE_LEN_DELIMITED) => {
                    f.metadata = IncidentMetadata::decode(decode_len_delimited(buf, &mut pos)?)?;
                }
                (2, WIRE_TYPE_LEN_DELIMITED) => {
                    f.reports.push(ReportEntryProto::decode(decode_len_delimited(buf, &mut pos)?)?);
                }
                (3, WIRE_TYPE_LEN_DELIMITED) => {
                    f.data_file = String::from_utf8_lossy(decode_len_delimited(buf, &mut pos)?).into_owned();
                }
                (4, WIRE_TYPE_VARINT) => f.privacy_policy = decode_varint(buf, &mut pos)? as u32,
                (5, WIRE_TYPE_VARINT) => f.data_file_size = decode_varint(buf, &mut pos)? as i64,
                (6, WIRE_TYPE_VARINT) => f.completed = decode_varint(buf, &mut pos)? != 0,
                _ => skip_field(buf, &mut pos, wt)?,
            }
        }
        Ok(f)
    }
}
