// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

//! Safe, bounds-checked wire-format, header, parcel-count, and section-filtering
//! helpers for `frameworks/base/libs/incident`, exported via C FFI.

use core::ffi::c_char;
use core::slice;

pub const YASVARA_INCIDENT_OK: i32 = 0;
pub const YASVARA_INCIDENT_ERR_NULL_PTR: i32 = -1;
pub const YASVARA_INCIDENT_ERR_OUT_OF_BOUNDS: i32 = -2;
pub const YASVARA_INCIDENT_ERR_INVALID_COUNT: i32 = -3;
pub const YASVARA_INCIDENT_ERR_INVALID_WIRE_FORMAT: i32 = -4;
pub const YASVARA_INCIDENT_ERR_VARINT_OVERFLOW: i32 = -5;
pub const YASVARA_INCIDENT_ERR_TRUNCATED: i32 = -6;
pub const YASVARA_INCIDENT_ERR_SIZE_LIMIT: i32 = -7;

pub const YASVARA_INCIDENT_MAX_SECTIONS: usize = 65_536;
pub const YASVARA_INCIDENT_MAX_HEADERS: usize = 4_096;
pub const YASVARA_INCIDENT_MAX_HEADER_BYTES: usize = 16 * 1024 * 1024;
pub const YASVARA_INCIDENT_MAX_STRING_BYTES: usize = 4_096;

pub const PRIVACY_POLICY_LOCAL: i32 = 0;
pub const PRIVACY_POLICY_EXPLICIT: i32 = 100;
pub const PRIVACY_POLICY_AUTOMATIC: i32 = 200;
pub const PRIVACY_POLICY_UNSET: i32 = 255;

// Protobuf wire types (proto2/proto3 binary wire format).
const WIRE_TYPE_VARINT: u64 = 0;
const WIRE_TYPE_FIXED64: u64 = 1;
const WIRE_TYPE_LEN_DELIMITED: u64 = 2;
const WIRE_TYPE_FIXED32: u64 = 5;

/// Zero-copy parsed view over a serialized `android.os.IncidentHeaderProto` buffer.
#[repr(C)]
#[derive(Debug, Default, Clone, Copy, PartialEq, Eq)]
pub struct YasvaraIncidentHeaderView {
    pub has_alert_id: bool,
    pub alert_id: i64,
    pub has_reason: bool,
    pub reason_offset: usize,
    pub reason_len: usize,
    pub has_config_key: bool,
    pub config_key_uid: i32,
    pub config_key_id: i64,
    pub has_trigger_details: bool,
    pub trigger_details_offset: usize,
    pub trigger_details_len: usize,
    pub unknown_field_count: u32,
}

#[inline]
fn decode_varint(buf: &[u8], pos: &mut usize) -> Result<u64, i32> {
    let mut result: u64 = 0;
    let mut shift: u32 = 0;

    for i in 0..10 {
        let byte = *buf.get(*pos).ok_or(YASVARA_INCIDENT_ERR_TRUNCATED)?;
        *pos += 1;

        if i == 9 && (byte & 0xfe) != 0 {
            return Err(YASVARA_INCIDENT_ERR_VARINT_OVERFLOW);
        }

        result |= u64::from(byte & 0x7f) << shift;
        if (byte & 0x80) == 0 {
            return Ok(result);
        }
        shift += 7;
    }

    Err(YASVARA_INCIDENT_ERR_VARINT_OVERFLOW)
}

#[inline]
fn decode_len_delimited_range(buf: &[u8], pos: &mut usize) -> Result<(usize, usize), i32> {
    let raw_len = decode_varint(buf, pos)?;
    let len = usize::try_from(raw_len).map_err(|_| YASVARA_INCIDENT_ERR_OUT_OF_BOUNDS)?;
    let start = *pos;
    let end = start
        .checked_add(len)
        .ok_or(YASVARA_INCIDENT_ERR_OUT_OF_BOUNDS)?;
    if end > buf.len() {
        return Err(YASVARA_INCIDENT_ERR_TRUNCATED);
    }
    *pos = end;
    Ok((start, len))
}

#[inline]
fn skip_wire_field(buf: &[u8], pos: &mut usize, wire_type: u64) -> Result<(), i32> {
    match wire_type {
        WIRE_TYPE_VARINT => {
            let _ = decode_varint(buf, pos)?;
            Ok(())
        }
        WIRE_TYPE_FIXED64 => {
            let end = pos
                .checked_add(8)
                .ok_or(YASVARA_INCIDENT_ERR_OUT_OF_BOUNDS)?;
            if end > buf.len() {
                return Err(YASVARA_INCIDENT_ERR_TRUNCATED);
            }
            *pos = end;
            Ok(())
        }
        WIRE_TYPE_LEN_DELIMITED => {
            let _ = decode_len_delimited_range(buf, pos)?;
            Ok(())
        }
        WIRE_TYPE_FIXED32 => {
            let end = pos
                .checked_add(4)
                .ok_or(YASVARA_INCIDENT_ERR_OUT_OF_BOUNDS)?;
            if end > buf.len() {
                return Err(YASVARA_INCIDENT_ERR_TRUNCATED);
            }
            *pos = end;
            Ok(())
        }
        _ => Err(YASVARA_INCIDENT_ERR_INVALID_WIRE_FORMAT),
    }
}

fn parse_statsd_config_key(buf: &[u8]) -> Result<(i32, i64), i32> {
    let mut uid: i32 = 0;
    let mut id: i64 = 0;
    let mut pos: usize = 0;

    while pos < buf.len() {
        let tag = decode_varint(buf, &mut pos)?;
        let field_number = tag >> 3;
        let wire_type = tag & 0x07;
        if field_number == 0 {
            return Err(YASVARA_INCIDENT_ERR_INVALID_WIRE_FORMAT);
        }

        match (field_number, wire_type) {
            (1, WIRE_TYPE_VARINT) => {
                uid = decode_varint(buf, &mut pos)? as i32;
            }
            (2, WIRE_TYPE_VARINT) => {
                id = decode_varint(buf, &mut pos)? as i64;
            }
            (1, _) | (2, _) => {
                return Err(YASVARA_INCIDENT_ERR_INVALID_WIRE_FORMAT);
            }
            (_, wt) => {
                skip_wire_field(buf, &mut pos, wt)?;
            }
        }
    }

    Ok((uid, id))
}

/// Safe pure-Rust parser for `android.os.IncidentHeaderProto` wire bytes.
pub fn parse_header_proto_slice(buf: &[u8]) -> Result<YasvaraIncidentHeaderView, i32> {
    if buf.len() > YASVARA_INCIDENT_MAX_HEADER_BYTES {
        return Err(YASVARA_INCIDENT_ERR_SIZE_LIMIT);
    }

    let mut view = YasvaraIncidentHeaderView::default();
    let mut pos: usize = 0;

    while pos < buf.len() {
        let tag = decode_varint(buf, &mut pos)?;
        let field_number = tag >> 3;
        let wire_type = tag & 0x07;
        if field_number == 0 {
            return Err(YASVARA_INCIDENT_ERR_INVALID_WIRE_FORMAT);
        }

        match (field_number, wire_type) {
            // optional int64 alert_id = 1;
            (1, WIRE_TYPE_VARINT) => {
                view.alert_id = decode_varint(buf, &mut pos)? as i64;
                view.has_alert_id = true;
            }
            // optional string reason = 2;
            (2, WIRE_TYPE_LEN_DELIMITED) => {
                let (start, len) = decode_len_delimited_range(buf, &mut pos)?;
                let reason_bytes = &buf[start..start + len];
                if core::str::from_utf8(reason_bytes).is_err() {
                    return Err(YASVARA_INCIDENT_ERR_INVALID_WIRE_FORMAT);
                }
                view.reason_offset = start;
                view.reason_len = len;
                view.has_reason = true;
            }
            // optional StatsdConfigKey config_key = 3;
            (3, WIRE_TYPE_LEN_DELIMITED) => {
                let (start, len) = decode_len_delimited_range(buf, &mut pos)?;
                let (uid, id) = parse_statsd_config_key(&buf[start..start + len])?;
                view.config_key_uid = uid;
                view.config_key_id = id;
                view.has_config_key = true;
            }
            // optional bytes trigger_details = 4;
            (4, WIRE_TYPE_LEN_DELIMITED) => {
                let (start, len) = decode_len_delimited_range(buf, &mut pos)?;
                view.trigger_details_offset = start;
                view.trigger_details_len = len;
                view.has_trigger_details = true;
            }
            // Mismatched wire type on a known field.
            (1..=4, _) => {
                return Err(YASVARA_INCIDENT_ERR_INVALID_WIRE_FORMAT);
            }
            // Unknown fields are skipped for proto2 forward compatibility.
            (_, wt) => {
                skip_wire_field(buf, &mut pos, wt)?;
                view.unknown_field_count = view.unknown_field_count.saturating_add(1);
            }
        }
    }

    Ok(view)
}

#[no_mangle]
pub extern "C" fn yasvara_incident_validate_header_buffer(buf: *const u8, len: usize) -> i32 {
    if len == 0 {
        return YASVARA_INCIDENT_OK;
    }
    if buf.is_null() {
        return YASVARA_INCIDENT_ERR_NULL_PTR;
    }
    if len > YASVARA_INCIDENT_MAX_HEADER_BYTES || len > isize::MAX as usize {
        return YASVARA_INCIDENT_ERR_SIZE_LIMIT;
    }
    YASVARA_INCIDENT_OK
}

#[no_mangle]
pub extern "C" fn yasvara_incident_copy_header_bytes(
    src: *const u8,
    src_len: usize,
    dst: *mut u8,
    dst_cap: usize,
    out_written: *mut usize,
) -> i32 {
    let status = yasvara_incident_validate_header_buffer(src, src_len);
    if status != YASVARA_INCIDENT_OK {
        return status;
    }
    if src_len > dst_cap {
        return YASVARA_INCIDENT_ERR_OUT_OF_BOUNDS;
    }
    if src_len > 0 {
        if dst.is_null() {
            return YASVARA_INCIDENT_ERR_NULL_PTR;
        }
        // SAFETY: Both `src` and `dst` are non-null, `src_len <= isize::MAX`, and
        // `src_len <= dst_cap`. Caller guarantees valid backing buffers of those sizes.
        let src_slice = unsafe { slice::from_raw_parts(src, src_len) };
        let dst_slice = unsafe { slice::from_raw_parts_mut(dst, src_len) };
        dst_slice.copy_from_slice(src_slice);
    }
    if !out_written.is_null() {
        // SAFETY: `out_written` is non-null and points to caller-owned `usize`.
        unsafe {
            *out_written = src_len;
        }
    }
    YASVARA_INCIDENT_OK
}

#[no_mangle]
pub extern "C" fn yasvara_incident_parse_header_proto(
    buf: *const u8,
    len: usize,
    out: *mut YasvaraIncidentHeaderView,
) -> i32 {
    if out.is_null() {
        return YASVARA_INCIDENT_ERR_NULL_PTR;
    }
    let status = yasvara_incident_validate_header_buffer(buf, len);
    if status != YASVARA_INCIDENT_OK {
        return status;
    }
    let data: &[u8] = if len == 0 {
        &[]
    } else {
        // SAFETY: `yasvara_incident_validate_header_buffer` confirmed `buf` is non-null
        // and `len <= YASVARA_INCIDENT_MAX_HEADER_BYTES <= isize::MAX`.
        unsafe { slice::from_raw_parts(buf, len) }
    };

    match parse_header_proto_slice(data) {
        Ok(view) => {
            // SAFETY: `out` was verified non-null above.
            unsafe {
                *out = view;
            }
            YASVARA_INCIDENT_OK
        }
        Err(err) => err,
    }
}

#[no_mangle]
pub extern "C" fn yasvara_incident_validate_section_count(
    count: i32,
    remaining_bytes: usize,
) -> i32 {
    if count < 0 {
        return YASVARA_INCIDENT_ERR_INVALID_COUNT;
    }
    let count_usize = count as usize;
    if count_usize > YASVARA_INCIDENT_MAX_SECTIONS {
        return YASVARA_INCIDENT_ERR_SIZE_LIMIT;
    }
    let required_bytes = match count_usize.checked_mul(core::mem::size_of::<i32>()) {
        Some(bytes) => bytes,
        None => return YASVARA_INCIDENT_ERR_OUT_OF_BOUNDS,
    };
    if required_bytes > remaining_bytes {
        return YASVARA_INCIDENT_ERR_TRUNCATED;
    }
    YASVARA_INCIDENT_OK
}

#[no_mangle]
pub extern "C" fn yasvara_incident_validate_header_count(count: i32) -> i32 {
    if count < 0 {
        return YASVARA_INCIDENT_ERR_INVALID_COUNT;
    }
    if (count as usize) > YASVARA_INCIDENT_MAX_HEADERS {
        return YASVARA_INCIDENT_ERR_SIZE_LIMIT;
    }
    YASVARA_INCIDENT_OK
}

#[no_mangle]
pub extern "C" fn yasvara_incident_checked_i32_count(
    count: usize,
    max_allowed: usize,
    out: *mut i32,
) -> i32 {
    if out.is_null() {
        return YASVARA_INCIDENT_ERR_NULL_PTR;
    }
    if count > max_allowed {
        return YASVARA_INCIDENT_ERR_SIZE_LIMIT;
    }
    match i32::try_from(count) {
        Ok(val) => {
            // SAFETY: `out` was verified non-null above.
            unsafe {
                *out = val;
            }
            YASVARA_INCIDENT_OK
        }
        Err(_) => YASVARA_INCIDENT_ERR_OUT_OF_BOUNDS,
    }
}

#[no_mangle]
pub extern "C" fn yasvara_incident_section_match(
    all: bool,
    specific: bool,
    found_in_sections: bool,
) -> bool {
    if specific {
        found_in_sections
    } else {
        all || found_in_sections
    }
}

#[no_mangle]
pub extern "C" fn yasvara_incident_section_filter_contains(
    all: bool,
    specific: bool,
    sections: *const i32,
    sections_len: usize,
    target_section: i32,
) -> bool {
    if !specific && all {
        return true;
    }
    if sections.is_null() || sections_len == 0 {
        return false;
    }
    if sections_len > YASVARA_INCIDENT_MAX_SECTIONS {
        return false;
    }
    // SAFETY: `sections` is non-null and bounded by `YASVARA_INCIDENT_MAX_SECTIONS`.
    let slice = unsafe { slice::from_raw_parts(sections, sections_len) };
    slice.binary_search(&target_section).is_ok()
}

#[no_mangle]
pub extern "C" fn yasvara_incident_filter_sections(
    all: bool,
    sections: *const i32,
    sections_len: usize,
    candidates: *const i32,
    candidates_len: usize,
    out_matched: *mut i32,
    out_cap: usize,
    out_count: *mut usize,
) -> i32 {
    if out_count.is_null() {
        return YASVARA_INCIDENT_ERR_NULL_PTR;
    }
    if sections_len > YASVARA_INCIDENT_MAX_SECTIONS || candidates_len > YASVARA_INCIDENT_MAX_SECTIONS
    {
        return YASVARA_INCIDENT_ERR_SIZE_LIMIT;
    }
    if sections_len > 0 && sections.is_null() {
        return YASVARA_INCIDENT_ERR_NULL_PTR;
    }
    if candidates_len > 0 && candidates.is_null() {
        return YASVARA_INCIDENT_ERR_NULL_PTR;
    }
    if out_cap > 0 && out_matched.is_null() {
        return YASVARA_INCIDENT_ERR_NULL_PTR;
    }

    let sections_slice: &[i32] = if sections_len == 0 {
        &[]
    } else {
        // SAFETY: Non-null and bounded above.
        unsafe { slice::from_raw_parts(sections, sections_len) }
    };
    let candidates_slice: &[i32] = if candidates_len == 0 {
        &[]
    } else {
        // SAFETY: Non-null and bounded above.
        unsafe { slice::from_raw_parts(candidates, candidates_len) }
    };
    let out_slice: &mut [i32] = if out_cap == 0 {
        &mut []
    } else {
        // SAFETY: Non-null and caller-provided capacity `out_cap`.
        unsafe { slice::from_raw_parts_mut(out_matched, out_cap) }
    };

    let mut written: usize = 0;
    for &candidate in candidates_slice {
        if all || sections_slice.binary_search(&candidate).is_ok() {
            if written >= out_slice.len() {
                return YASVARA_INCIDENT_ERR_OUT_OF_BOUNDS;
            }
            out_slice[written] = candidate;
            written += 1;
        }
    }

    // SAFETY: `out_count` was verified non-null above.
    unsafe {
        *out_count = written;
    }
    YASVARA_INCIDENT_OK
}

#[no_mangle]
pub extern "C" fn yasvara_incident_validate_cstr(
    ptr: *const c_char,
    max_len: usize,
    out_len: *mut usize,
) -> i32 {
    if ptr.is_null() || out_len.is_null() {
        return YASVARA_INCIDENT_ERR_NULL_PTR;
    }
    let limit = max_len.min(YASVARA_INCIDENT_MAX_STRING_BYTES);
    let mut len: usize = 0;
    while len <= limit {
        // SAFETY: Scanning caller's NUL-terminated C string up to `limit` bytes.
        let ch = unsafe { *ptr.add(len) };
        if ch == 0 {
            // SAFETY: `out_len` was verified non-null above.
            unsafe {
                *out_len = len;
            }
            return YASVARA_INCIDENT_OK;
        }
        len += 1;
    }
    YASVARA_INCIDENT_ERR_SIZE_LIMIT
}

#[no_mangle]
pub extern "C" fn yasvara_incident_normalize_bool_i32(raw: i32, current: bool) -> bool {
    if raw != 0 {
        true
    } else {
        current
    }
}

#[no_mangle]
pub extern "C" fn yasvara_incident_is_known_privacy_policy(policy: i32) -> bool {
    matches!(
        policy,
        PRIVACY_POLICY_LOCAL
            | PRIVACY_POLICY_EXPLICIT
            | PRIVACY_POLICY_AUTOMATIC
            | PRIVACY_POLICY_UNSET
    )
}

#[no_mangle]
pub extern "C" fn yasvara_incident_merge_all_flag(
    dst_all: bool,
    src_all: bool,
    out_clear_dst_sections: *mut bool,
    out_copy_src_sections: *mut bool,
) -> bool {
    let (merged_all, clear_dst, copy_src) = if dst_all {
        (true, false, false)
    } else if src_all {
        (true, true, false)
    } else {
        (false, false, true)
    };

    if !out_clear_dst_sections.is_null() {
        // SAFETY: Checked non-null immediately above.
        unsafe {
            *out_clear_dst_sections = clear_dst;
        }
    }
    if !out_copy_src_sections.is_null() {
        // SAFETY: Checked non-null immediately above.
        unsafe {
            *out_copy_src_sections = copy_src;
        }
    }
    merged_all
}

#[cfg(test)]
mod tests {
    use super::*;

    fn encode_varint(mut v: u64, out: &mut Vec<u8>) {
        loop {
            let mut b = (v & 0x7f) as u8;
            v >>= 7;
            if v != 0 {
                b |= 0x80;
            }
            out.push(b);
            if v == 0 {
                break;
            }
        }
    }

    fn encode_tag(field_number: u64, wire_type: u64, out: &mut Vec<u8>) {
        encode_varint((field_number << 3) | wire_type, out);
    }

    #[test]
    fn test_validate_header_buffer_bounds() {
        assert_eq!(
            yasvara_incident_validate_header_buffer(core::ptr::null(), 0),
            YASVARA_INCIDENT_OK
        );
        assert_eq!(
            yasvara_incident_validate_header_buffer(core::ptr::null(), 4),
            YASVARA_INCIDENT_ERR_NULL_PTR
        );
        let data = [1u8, 2, 3, 4];
        assert_eq!(
            yasvara_incident_validate_header_buffer(data.as_ptr(), data.len()),
            YASVARA_INCIDENT_OK
        );
        assert_eq!(
            yasvara_incident_validate_header_buffer(
                data.as_ptr(),
                YASVARA_INCIDENT_MAX_HEADER_BYTES + 1
            ),
            YASVARA_INCIDENT_ERR_SIZE_LIMIT
        );
    }

    #[test]
    fn test_copy_header_bytes_safe() {
        let src = [0x01u8, 0x02, 0x22, 0x33];
        let mut dst = [0u8; 4];
        let mut written = 0usize;
        assert_eq!(
            yasvara_incident_copy_header_bytes(
                src.as_ptr(),
                src.len(),
                dst.as_mut_ptr(),
                dst.len(),
                &mut written
            ),
            YASVARA_INCIDENT_OK
        );
        assert_eq!(written, 4);
        assert_eq!(dst, src);

        // Empty copy succeeds even with null pointers.
        assert_eq!(
            yasvara_incident_copy_header_bytes(
                core::ptr::null(),
                0,
                core::ptr::null_mut(),
                0,
                &mut written
            ),
            YASVARA_INCIDENT_OK
        );
        assert_eq!(written, 0);

        // Destination too small is rejected cleanly.
        assert_eq!(
            yasvara_incident_copy_header_bytes(
                src.as_ptr(),
                src.len(),
                dst.as_mut_ptr(),
                2,
                &mut written
            ),
            YASVARA_INCIDENT_ERR_OUT_OF_BOUNDS
        );
    }

    #[test]
    fn test_parse_header_proto_full_message() {
        let mut cfg = Vec::new();
        encode_tag(1, WIRE_TYPE_VARINT, &mut cfg);
        encode_varint(1000, &mut cfg);
        encode_tag(2, WIRE_TYPE_VARINT, &mut cfg);
        encode_varint(999_999, &mut cfg);

        let mut msg = Vec::new();
        // alert_id = 42
        encode_tag(1, WIRE_TYPE_VARINT, &mut msg);
        encode_varint(42, &mut msg);
        // reason = "battery_drain"
        let reason = b"battery_drain";
        encode_tag(2, WIRE_TYPE_LEN_DELIMITED, &mut msg);
        encode_varint(reason.len() as u64, &mut msg);
        msg.extend_from_slice(reason);
        // config_key
        encode_tag(3, WIRE_TYPE_LEN_DELIMITED, &mut msg);
        encode_varint(cfg.len() as u64, &mut msg);
        msg.extend_from_slice(&cfg);
        // trigger_details
        let trigger = [0xdeu8, 0xad, 0xbe, 0xef];
        encode_tag(4, WIRE_TYPE_LEN_DELIMITED, &mut msg);
        encode_varint(trigger.len() as u64, &mut msg);
        msg.extend_from_slice(&trigger);
        // unknown field #99 (fixed32)
        encode_tag(99, WIRE_TYPE_FIXED32, &mut msg);
        msg.extend_from_slice(&[1, 2, 3, 4]);

        let mut view = YasvaraIncidentHeaderView::default();
        assert_eq!(
            yasvara_incident_parse_header_proto(msg.as_ptr(), msg.len(), &mut view),
            YASVARA_INCIDENT_OK
        );
        assert!(view.has_alert_id);
        assert_eq!(view.alert_id, 42);
        assert!(view.has_reason);
        assert_eq!(
            &msg[view.reason_offset..view.reason_offset + view.reason_len],
            reason
        );
        assert!(view.has_config_key);
        assert_eq!(view.config_key_uid, 1000);
        assert_eq!(view.config_key_id, 999_999);
        assert!(view.has_trigger_details);
        assert_eq!(
            &msg[view.trigger_details_offset
                ..view.trigger_details_offset + view.trigger_details_len],
            &trigger
        );
        assert_eq!(view.unknown_field_count, 1);
    }

    #[test]
    fn test_parse_header_proto_rejects_malformed() {
        // Truncated length-delimited field.
        let truncated = [0x12u8, 0x0a, b'a', b'b'];
        let mut view = YasvaraIncidentHeaderView::default();
        assert_eq!(
            yasvara_incident_parse_header_proto(truncated.as_ptr(), truncated.len(), &mut view),
            YASVARA_INCIDENT_ERR_TRUNCATED
        );

        // Invalid UTF-8 in reason string (field 2).
        let bad_utf8 = [0x12u8, 0x02, 0xff, 0xfe];
        assert_eq!(
            yasvara_incident_parse_header_proto(bad_utf8.as_ptr(), bad_utf8.len(), &mut view),
            YASVARA_INCIDENT_ERR_INVALID_WIRE_FORMAT
        );

        // Overlong varint (>10 bytes).
        let overlong = [0x08u8, 0x80, 0x80, 0x80, 0x80, 0x80, 0x80, 0x80, 0x80, 0x80, 0x80];
        assert_eq!(
            yasvara_incident_parse_header_proto(overlong.as_ptr(), overlong.len(), &mut view),
            YASVARA_INCIDENT_ERR_VARINT_OVERFLOW
        );

        // Field number 0 is invalid in protobuf.
        let zero_field = [0x00u8, 0x01];
        assert_eq!(
            yasvara_incident_parse_header_proto(zero_field.as_ptr(), zero_field.len(), &mut view),
            YASVARA_INCIDENT_ERR_INVALID_WIRE_FORMAT
        );
    }

    #[test]
    fn test_validate_parcel_counts() {
        assert_eq!(yasvara_incident_validate_section_count(0, 0), YASVARA_INCIDENT_OK);
        assert_eq!(yasvara_incident_validate_section_count(2, 8), YASVARA_INCIDENT_OK);
        assert_eq!(
            yasvara_incident_validate_section_count(-1, 100),
            YASVARA_INCIDENT_ERR_INVALID_COUNT
        );
        assert_eq!(
            yasvara_incident_validate_section_count(10, 12),
            YASVARA_INCIDENT_ERR_TRUNCATED
        );
        assert_eq!(
            yasvara_incident_validate_section_count((YASVARA_INCIDENT_MAX_SECTIONS + 1) as i32, usize::MAX),
            YASVARA_INCIDENT_ERR_SIZE_LIMIT
        );

        assert_eq!(yasvara_incident_validate_header_count(0), YASVARA_INCIDENT_OK);
        assert_eq!(
            yasvara_incident_validate_header_count(-5),
            YASVARA_INCIDENT_ERR_INVALID_COUNT
        );
        assert_eq!(
            yasvara_incident_validate_header_count((YASVARA_INCIDENT_MAX_HEADERS + 1) as i32),
            YASVARA_INCIDENT_ERR_SIZE_LIMIT
        );

        let mut out = 0i32;
        assert_eq!(
            yasvara_incident_checked_i32_count(12, YASVARA_INCIDENT_MAX_SECTIONS, &mut out),
            YASVARA_INCIDENT_OK
        );
        assert_eq!(out, 12);
        assert_eq!(
            yasvara_incident_checked_i32_count(
                YASVARA_INCIDENT_MAX_SECTIONS + 1,
                YASVARA_INCIDENT_MAX_SECTIONS,
                &mut out
            ),
            YASVARA_INCIDENT_ERR_SIZE_LIMIT
        );
    }

    #[test]
    fn test_section_filtering_and_merge() {
        let sections = [1000i32, 1001, 2005];
        assert!(yasvara_incident_section_filter_contains(
            false,
            false,
            sections.as_ptr(),
            sections.len(),
            1001
        ));
        assert!(!yasvara_incident_section_filter_contains(
            false,
            false,
            sections.as_ptr(),
            sections.len(),
            1002
        ));
        assert!(yasvara_incident_section_filter_contains(
            true,
            false,
            core::ptr::null(),
            0,
            9999
        ));
        assert!(!yasvara_incident_section_filter_contains(
            true,
            true,
            sections.as_ptr(),
            sections.len(),
            9999
        ));

        let candidates = [999i32, 1000, 1500, 2005];
        let mut matched = [0i32; 4];
        let mut count = 0usize;
        assert_eq!(
            yasvara_incident_filter_sections(
                false,
                sections.as_ptr(),
                sections.len(),
                candidates.as_ptr(),
                candidates.len(),
                matched.as_mut_ptr(),
                matched.len(),
                &mut count
            ),
            YASVARA_INCIDENT_OK
        );
        assert_eq!(count, 2);
        assert_eq!(&matched[..count], &[1000, 2005]);

        let mut clear_dst = false;
        let mut copy_src = false;
        assert!(yasvara_incident_merge_all_flag(
            false,
            true,
            &mut clear_dst,
            &mut copy_src
        ));
        assert!(clear_dst);
        assert!(!copy_src);

        assert!(!yasvara_incident_merge_all_flag(
            false,
            false,
            &mut clear_dst,
            &mut copy_src
        ));
        assert!(!clear_dst);
        assert!(copy_src);
    }

    #[test]
    fn test_cstr_and_privacy_policy_helpers() {
        let s = b"com.android.os\0";
        let mut len = 0usize;
        assert_eq!(
            yasvara_incident_validate_cstr(
                s.as_ptr() as *const c_char,
                YASVARA_INCIDENT_MAX_STRING_BYTES,
                &mut len
            ),
            YASVARA_INCIDENT_OK
        );
        assert_eq!(len, 14);

        assert_eq!(
            yasvara_incident_validate_cstr(core::ptr::null(), 64, &mut len),
            YASVARA_INCIDENT_ERR_NULL_PTR
        );
        assert_eq!(
            yasvara_incident_validate_cstr(s.as_ptr() as *const c_char, 5, &mut len),
            YASVARA_INCIDENT_ERR_SIZE_LIMIT
        );

        assert!(yasvara_incident_is_known_privacy_policy(PRIVACY_POLICY_LOCAL));
        assert!(yasvara_incident_is_known_privacy_policy(PRIVACY_POLICY_EXPLICIT));
        assert!(yasvara_incident_is_known_privacy_policy(PRIVACY_POLICY_AUTOMATIC));
        assert!(yasvara_incident_is_known_privacy_policy(PRIVACY_POLICY_UNSET));
        assert!(!yasvara_incident_is_known_privacy_policy(-1));
        assert!(!yasvara_incident_is_known_privacy_policy(42));
    }
}
