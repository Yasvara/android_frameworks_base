// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

//! Zero-allocation canonical proto3 wire encoder for `com.android.server.wm.TaskSnapshotProto`
//! (`frameworks/base/proto/src/windowmanager.proto`).

/// Wire-compatible POD for `TaskSnapshotProto`.
#[repr(C)]
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub struct YasvaraTaskSnapshotMeta {
    pub id: i64,
    pub orientation: i32,
    pub rotation: i32,
    pub task_width: i32,
    pub task_height: i32,
    pub inset_left: i32,
    pub inset_top: i32,
    pub inset_right: i32,
    pub inset_bottom: i32,
    pub letterbox_inset_left: i32,
    pub letterbox_inset_top: i32,
    pub letterbox_inset_right: i32,
    pub letterbox_inset_bottom: i32,
    pub windowing_mode: i32,
    pub appearance: i32,
    pub ui_mode: i32,
    pub density_dpi: i32,
    pub is_real_snapshot: u8,
    pub is_translucent: u8,
    pub _pad: [u8; 2],
}

const WIRE_VARINT: u32 = 0;
const WIRE_LEN: u32 = 2;

struct ProtoWriter<'a> {
    buf: &'a mut [u8],
    pos: usize,
}

impl<'a> ProtoWriter<'a> {
    #[inline]
    fn new(buf: &'a mut [u8]) -> Self {
        Self { buf, pos: 0 }
    }

    #[inline]
    fn write_u64_varint(&mut self, mut val: u64) -> bool {
        loop {
            if self.pos >= self.buf.len() {
                return false;
            }
            if val < 0x80 {
                self.buf[self.pos] = val as u8;
                self.pos += 1;
                return true;
            }
            self.buf[self.pos] = ((val as u8) & 0x7F) | 0x80;
            self.pos += 1;
            val >>= 7;
        }
    }

    #[inline]
    fn write_tag(&mut self, field_number: u32, wire_type: u32) -> bool {
        self.write_u64_varint(((field_number << 3) | wire_type) as u64)
    }

    #[inline]
    fn write_int32_field(&mut self, field_number: u32, val: i32) -> bool {
        if val == 0 {
            return true;
        }
        // Proto3 int32 negative values are sign-extended to 64-bit two's complement (10-byte varint).
        self.write_tag(field_number, WIRE_VARINT) && self.write_u64_varint(val as i64 as u64)
    }

    #[inline]
    fn write_int64_field(&mut self, field_number: u32, val: i64) -> bool {
        if val == 0 {
            return true;
        }
        self.write_tag(field_number, WIRE_VARINT) && self.write_u64_varint(val as u64)
    }

    #[inline]
    fn write_bool_field(&mut self, field_number: u32, val: u8) -> bool {
        if val == 0 {
            return true;
        }
        self.write_tag(field_number, WIRE_VARINT) && self.write_u64_varint(1)
    }

    #[inline]
    fn write_bytes_field(&mut self, field_number: u32, bytes: &[u8]) -> bool {
        if bytes.is_empty() {
            return true;
        }
        if !self.write_tag(field_number, WIRE_LEN) {
            return false;
        }
        if !self.write_u64_varint(bytes.len() as u64) {
            return false;
        }
        let end = match self.pos.checked_add(bytes.len()) {
            Some(e) if e <= self.buf.len() => e,
            _ => return false,
        };
        self.buf[self.pos..end].copy_from_slice(bytes);
        self.pos = end;
        true
    }
}

/// Encodes `TaskSnapshotProto` in canonical field-number order (1..=22) directly into `out`.
/// Returns `Some(written_len)` on success, or `None` if `out` is too small.
pub fn encode_task_snapshot_proto(
    meta: &YasvaraTaskSnapshotMeta,
    top_component_utf8: &[u8],
    out: &mut [u8],
) -> Option<usize> {
    let mut w = ProtoWriter::new(out);
    if !w.write_int32_field(1, meta.orientation) { return None; }
    if !w.write_int32_field(2, meta.inset_left) { return None; }
    if !w.write_int32_field(3, meta.inset_top) { return None; }
    if !w.write_int32_field(4, meta.inset_right) { return None; }
    if !w.write_int32_field(5, meta.inset_bottom) { return None; }
    if !w.write_bool_field(6, meta.is_real_snapshot) { return None; }
    if !w.write_int32_field(7, meta.windowing_mode) { return None; }
    // field 8: system_ui_visibility [deprecated]
    if !w.write_bool_field(9, meta.is_translucent) { return None; }
    if !w.write_bytes_field(10, top_component_utf8) { return None; }
    // field 11: legacy_scale [deprecated]
    if !w.write_int64_field(12, meta.id) { return None; }
    if !w.write_int32_field(13, meta.rotation) { return None; }
    if !w.write_int32_field(14, meta.task_width) { return None; }
    if !w.write_int32_field(15, meta.task_height) { return None; }
    if !w.write_int32_field(16, meta.appearance) { return None; }
    if !w.write_int32_field(17, meta.letterbox_inset_left) { return None; }
    if !w.write_int32_field(18, meta.letterbox_inset_top) { return None; }
    if !w.write_int32_field(19, meta.letterbox_inset_right) { return None; }
    if !w.write_int32_field(20, meta.letterbox_inset_bottom) { return None; }
    if !w.write_int32_field(21, meta.ui_mode) { return None; }
    if !w.write_int32_field(22, meta.density_dpi) { return None; }
    Some(w.pos)
}
