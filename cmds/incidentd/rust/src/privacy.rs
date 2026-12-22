// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

//! Privacy policy definitions and NEON-accelerated protobuf wire-format privacy filter.
//!
//! Mirrors `Privacy.cpp` and `PrivacyFilter.cpp` with safe bounds-checked wire traversal.

use std::io::Write;

use crate::args::IncidentReportArgs;
use crate::proto::{
    decode_len_delimited, decode_varint, make_tag, skip_field, tag_field_id, tag_wire_type,
    write_bytes_field, write_varint, IncidentMetadata, ProtoError, FIELD_ID_HEADER,
    FIELD_ID_METADATA, WIRE_TYPE_FIXED32, WIRE_TYPE_FIXED64, WIRE_TYPE_LEN_DELIMITED,
    WIRE_TYPE_VARINT,
};
use crate::sections::section_requires_specific_mention;
use crate::simd::{
    neon_count_varint_terminators, neon_find_byte, neon_replace_byte, neon_sanitize_control_bytes,
    section_checksum_crc32c,
};

/// Matches `frameworks/base/libs/incident/include/android/os/IncidentReportArgs.h`
/// and `frameworks/base/core/proto/android/privacy.proto`.
pub const PRIVACY_POLICY_LOCAL: u8 = 0;
pub const PRIVACY_POLICY_EXPLICIT: u8 = 100;
pub const PRIVACY_POLICY_AUTOMATIC: u8 = 200;
pub const PRIVACY_POLICY_UNSET: u8 = 255;

/// Clamps any arbitrary integer privacy policy to the next more restrictive valid policy.
#[inline]
pub fn cleanup_privacy_policy(policy: i32) -> u8 {
    if policy < 0 {
        return PRIVACY_POLICY_AUTOMATIC;
    }
    let p = policy.min(255) as u8;
    if p >= PRIVACY_POLICY_AUTOMATIC {
        PRIVACY_POLICY_AUTOMATIC
    } else if p >= PRIVACY_POLICY_EXPLICIT {
        PRIVACY_POLICY_EXPLICIT
    } else {
        PRIVACY_POLICY_LOCAL
    }
}

#[inline]
pub fn privacy_policy_to_metadata_dest(policy: u8) -> i32 {
    match policy {
        PRIVACY_POLICY_AUTOMATIC => 0, // AUTOMATIC
        PRIVACY_POLICY_EXPLICIT => 1,  // EXPLICIT
        PRIVACY_POLICY_LOCAL => 2,     // LOCAL
        _ => 0,
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, PartialOrd, Ord)]
pub struct PrivacySpec {
    policy: u8,
}

impl PrivacySpec {
    #[inline]
    pub fn new(policy: u8) -> Self {
        let normalized = match policy {
            PRIVACY_POLICY_LOCAL | PRIVACY_POLICY_EXPLICIT | PRIVACY_POLICY_AUTOMATIC => policy,
            _ => PRIVACY_POLICY_AUTOMATIC,
        };
        Self { policy: normalized }
    }

    #[inline]
    pub fn policy(&self) -> u8 {
        self.policy
    }

    #[inline]
    pub fn require_all(&self) -> bool {
        self.policy == PRIVACY_POLICY_LOCAL
    }

    /// Returns `true` if a field tagged with `field_policy` is permitted under `self`.
    #[inline]
    pub fn is_allowed(&self, field_policy: u8) -> bool {
        match field_policy {
            PRIVACY_POLICY_LOCAL => self.policy == PRIVACY_POLICY_LOCAL,
            PRIVACY_POLICY_EXPLICIT | PRIVACY_POLICY_UNSET => {
                self.policy == PRIVACY_POLICY_LOCAL
                    || self.policy == PRIVACY_POLICY_EXPLICIT
                    || self.policy == PRIVACY_POLICY_UNSET
            }
            PRIVACY_POLICY_AUTOMATIC => true,
            _ => false,
        }
    }
}

/// Static node in a section's privacy schema tree.
#[derive(Debug, Clone, Copy)]
pub struct PrivacyNode {
    pub field_id: u32,
    pub field_type: u8,
    pub policy: u8,
    pub children: &'static [PrivacyNode],
}

impl PrivacyNode {
    pub fn lookup(&self, field_id: u32) -> Option<&'static PrivacyNode> {
        self.children
            .binary_search_by_key(&field_id, |n| n.field_id)
            .ok()
            .map(|idx| &self.children[idx])
    }

    pub fn print_tree(&self, out: &mut dyn Write, indent: usize) {
        let pad = " ".repeat(indent);
        let _ = writeln!(
            out,
            "{}id:{}, type:{}, dest:{}",
            pad, self.field_id, self.field_type, self.policy
        );
        for child in self.children {
            child.print_tree(out, indent + 2);
        }
    }
}

/// Output of privacy filtering a single section payload.
#[derive(Debug, Clone)]
pub struct FilteredSection {
    pub payload: Vec<u8>,
    pub crc32c: u32,
    pub varint_terminators: usize,
}

const MAX_RECURSION_DEPTH: usize = 32;

fn strip_message_fields(
    input: &[u8],
    parent: &PrivacyNode,
    spec: PrivacySpec,
    out: &mut Vec<u8>,
    depth: usize,
) -> Result<(), ProtoError> {
    if depth > MAX_RECURSION_DEPTH {
        return Err(ProtoError::RecursionLimit);
    }
    let mut pos = 0usize;
    while pos < input.len() {
        let field_start = pos;
        let tag = decode_varint(input, &mut pos)?;
        let fid = tag_field_id(tag);
        let wt = tag_wire_type(tag);
        if fid == 0 {
            return Err(ProtoError::InvalidFieldNumber);
        }

        let child_node = parent.lookup(fid);
        let effective_policy = child_node.map(|n| n.policy).unwrap_or(parent.policy);

        if let Some(node) = child_node {
            if !node.children.is_empty() && wt == WIRE_TYPE_LEN_DELIMITED {
                let sub = decode_len_delimited(input, &mut pos)?;
                let mut sub_out = Vec::with_capacity(sub.len());
                strip_message_fields(sub, node, spec, &mut sub_out, depth + 1)?;
                if !sub_out.is_empty() {
                    write_bytes_field(out, fid, &sub_out);
                }
                continue;
            }
        }

        let allowed = spec.is_allowed(effective_policy);
        match wt {
            WIRE_TYPE_VARINT => {
                let _ = decode_varint(input, &mut pos)?;
                if allowed {
                    out.extend_from_slice(&input[field_start..pos]);
                }
            }
            WIRE_TYPE_FIXED64 => {
                let end = pos.checked_add(8).ok_or(ProtoError::Truncated)?;
                if end > input.len() {
                    return Err(ProtoError::Truncated);
                }
                pos = end;
                if allowed {
                    out.extend_from_slice(&input[field_start..pos]);
                }
            }
            WIRE_TYPE_LEN_DELIMITED => {
                let _ = decode_len_delimited(input, &mut pos)?;
                if allowed {
                    out.extend_from_slice(&input[field_start..pos]);
                }
            }
            WIRE_TYPE_FIXED32 => {
                let end = pos.checked_add(4).ok_or(ProtoError::Truncated)?;
                if end > input.len() {
                    return Err(ProtoError::Truncated);
                }
                pos = end;
                if allowed {
                    out.extend_from_slice(&input[field_start..pos]);
                }
            }
            other => return Err(ProtoError::InvalidWireType(other)),
        }
    }
    Ok(())
}

/// Filters a raw section payload according to `section_policy` and `spec`,
/// returning the filtered payload plus its HW CRC32C digest and NEON varint count.
pub fn filter_section_payload(
    section_id: i32,
    raw: &[u8],
    section_policy: &PrivacyNode,
    spec: PrivacySpec,
) -> FilteredSection {
    let payload = if spec.require_all() {
        raw.to_vec()
    } else if section_policy.children.is_empty() {
        if spec.is_allowed(section_policy.policy) {
            raw.to_vec()
        } else {
            Vec::new()
        }
    } else {
        let mut out = Vec::with_capacity(raw.len());
        if strip_message_fields(raw, section_policy, spec, &mut out, 0).is_ok() {
            out
        } else if spec.is_allowed(section_policy.policy) {
            raw.to_vec()
        } else {
            Vec::new()
        }
    };

    let varint_terminators = neon_count_varint_terminators(&payload);
    let crc32c = section_checksum_crc32c(section_id, &payload);
    FilteredSection {
        payload,
        crc32c,
        varint_terminators,
    }
}

/// Sanitizes NUL and non-whitespace ASCII control bytes in text dump payloads in-place
/// using hand-written 128-bit AArch64 NEON (`neon_find_byte`, `neon_replace_byte`,
/// and `neon_sanitize_control_bytes`).
#[inline]
pub fn sanitize_text_dump_in_place(buf: &mut [u8]) {
    if neon_find_byte(buf, 0).is_some() {
        neon_replace_byte(buf, 0, b' ');
    }
    neon_sanitize_control_bytes(buf, b' ');
}

/// Filters a persisted `IncidentProto` data stream for a specific receiver's `args`,
/// prepending its headers (field 1) and filtered `IncidentMetadata` (field 2),
/// and keeping only sections requested by `args` and allowed by `args.effective_privacy_policy()`.
pub fn filter_persisted_incident_proto<W: Write>(
    data_proto: &[u8],
    full_metadata: &IncidentMetadata,
    report_id: i64,
    args: &IncidentReportArgs,
    mut writer: W,
) -> Result<usize, std::io::Error> {
    let spec = PrivacySpec::new(args.effective_privacy_policy());
    let mut written = 0usize;

    // 1. Write caller-provided IncidentHeaderProto entries (field 1).
    for hdr in &args.headers {
        let mut field = Vec::with_capacity(hdr.len() + 12);
        write_bytes_field(&mut field, FIELD_ID_HEADER, hdr);
        writer.write_all(&field)?;
        written += field.len();
    }

    // 2. Write filtered IncidentMetadata (field 2).
    let mut filtered_meta = IncidentMetadata {
        report_id,
        dest: privacy_policy_to_metadata_dest(spec.policy()),
        sections: Vec::new(),
    };
    for sec in &full_metadata.sections {
        if args.contains_section(sec.id, section_requires_specific_mention(sec.id)) {
            filtered_meta.sections.push(sec.clone());
        }
    }
    let meta_bytes = filtered_meta.encode();
    let mut meta_field = Vec::with_capacity(meta_bytes.len() + 12);
    write_bytes_field(&mut meta_field, FIELD_ID_METADATA, &meta_bytes);
    writer.write_all(&meta_field)?;
    written += meta_field.len();

    // 3. Stream-filter top-level sections from the persisted IncidentProto data file.
    let mut pos = 0usize;
    while pos < data_proto.len() {
        let tag = match decode_varint(data_proto, &mut pos) {
            Ok(t) => t,
            Err(_) => break,
        };
        let fid = tag_field_id(tag);
        let wt = tag_wire_type(tag);
        if wt == WIRE_TYPE_LEN_DELIMITED {
            let payload = match decode_len_delimited(data_proto, &mut pos) {
                Ok(p) => p,
                Err(_) => break,
            };
            let sec_id = fid as i32;
            if sec_id <= 2 {
                continue;
            }
            if !args.contains_section(sec_id, section_requires_specific_mention(sec_id)) {
                continue;
            }
            let policy = crate::sections::get_privacy_of_section(sec_id);
            let filtered = filter_section_payload(sec_id, payload, &policy, spec);
            if !filtered.payload.is_empty() {
                let mut hdr = Vec::with_capacity(16);
                write_varint(&mut hdr, make_tag(fid, WIRE_TYPE_LEN_DELIMITED));
                write_varint(&mut hdr, filtered.payload.len() as u64);
                writer.write_all(&hdr)?;
                writer.write_all(&filtered.payload)?;
                written += hdr.len() + filtered.payload.len();
            }
        } else if skip_field(data_proto, &mut pos, wt).is_err() {
            break;
        }
    }

    writer.flush()?;
    Ok(written)
}
