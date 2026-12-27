// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

//! SPEC-0060: Zero-GC TaskSnapshotProto wire encoder and hand-written AArch64 NEON
//! pixel conversion & downscaling kernels for `SnapshotPersistQueue`.

#![cfg_attr(not(test), no_std)]

pub mod ffi;
pub mod jpeg;
pub mod neon;
pub mod proto;

#[cfg(test)]
mod tests {
    use super::neon;
    use super::proto::{encode_task_snapshot_proto, YasvaraTaskSnapshotMeta};

    fn decode_varint(buf: &[u8], pos: &mut usize) -> u64 {
        let mut val = 0u64;
        let mut shift = 0u32;
        loop {
            let b = buf[*pos];
            *pos += 1;
            val |= ((b & 0x7F) as u64) << shift;
            if (b & 0x80) == 0 {
                return val;
            }
            shift += 7;
        }
    }

    #[test]
    fn proto_roundtrip_all_fields() {
        let meta = YasvaraTaskSnapshotMeta {
            id: 1_797_813_069_860,
            orientation: 1,
            rotation: 3,
            task_width: 1280,
            task_height: 2772,
            inset_left: 0,
            inset_top: 170,
            inset_right: 0,
            inset_bottom: 48,
            letterbox_inset_left: -1,
            letterbox_inset_top: 0,
            letterbox_inset_right: 12,
            letterbox_inset_bottom: 0,
            windowing_mode: 1,
            appearance: 24,
            ui_mode: 21,
            density_dpi: 504,
            is_real_snapshot: 1,
            is_translucent: 1,
            _pad: [0; 2],
        };
        let comp = b"org.yasvara.laras/.MainActivity";
        let mut buf = [0u8; 256];
        let n = encode_task_snapshot_proto(&meta, comp, &mut buf).expect("encode ok");
        assert!(n > 0);

        let mut pos = 0;
        let mut fields_seen = 0;
        while pos < n {
            let tag = decode_varint(&buf[..n], &mut pos);
            let field_num = (tag >> 3) as u32;
            let wire_type = (tag & 0x7) as u32;
            fields_seen += 1;
            match (field_num, wire_type) {
                (1, 0) => assert_eq!(decode_varint(&buf[..n], &mut pos) as i32, 1),
                (3, 0) => assert_eq!(decode_varint(&buf[..n], &mut pos) as i32, 170),
                (5, 0) => assert_eq!(decode_varint(&buf[..n], &mut pos) as i32, 48),
                (6, 0) => assert_eq!(decode_varint(&buf[..n], &mut pos), 1),
                (7, 0) => assert_eq!(decode_varint(&buf[..n], &mut pos) as i32, 1),
                (9, 0) => assert_eq!(decode_varint(&buf[..n], &mut pos), 1),
                (10, 2) => {
                    let len = decode_varint(&buf[..n], &mut pos) as usize;
                    assert_eq!(&buf[pos..pos + len], comp);
                    pos += len;
                }
                (12, 0) => assert_eq!(decode_varint(&buf[..n], &mut pos) as i64, 1_797_813_069_860),
                (13, 0) => assert_eq!(decode_varint(&buf[..n], &mut pos) as i32, 3),
                (14, 0) => assert_eq!(decode_varint(&buf[..n], &mut pos) as i32, 1280),
                (15, 0) => assert_eq!(decode_varint(&buf[..n], &mut pos) as i32, 2772),
                (16, 0) => assert_eq!(decode_varint(&buf[..n], &mut pos) as i32, 24),
                (17, 0) => assert_eq!(decode_varint(&buf[..n], &mut pos) as i32, -1),
                (19, 0) => assert_eq!(decode_varint(&buf[..n], &mut pos) as i32, 12),
                (21, 0) => assert_eq!(decode_varint(&buf[..n], &mut pos) as i32, 21),
                (22, 0) => assert_eq!(decode_varint(&buf[..n], &mut pos) as i32, 504),
                other => panic!("unexpected field: {:?}", other),
            }
        }
        assert_eq!(fields_seen, 16);
    }

    #[test]
    fn proto_empty_and_overflow() {
        let zero = YasvaraTaskSnapshotMeta::default();
        let mut buf = [0u8; 16];
        assert_eq!(encode_task_snapshot_proto(&zero, b"", &mut buf), Some(0));

        let non_empty = YasvaraTaskSnapshotMeta {
            id: 42,
            ..Default::default()
        };
        let mut tiny = [0u8; 1];
        assert_eq!(encode_task_snapshot_proto(&non_empty, b"a/b", &mut tiny), None);
    }

    #[test]
    fn rgba8888_to_rgb888_odd_and_wide() {
        let pixels = 73usize;
        let mut src = vec![0u8; pixels * 4];
        for i in 0..pixels {
            src[i * 4] = (i * 3) as u8;
            src[i * 4 + 1] = (i * 5 + 1) as u8;
            src[i * 4 + 2] = (i * 7 + 2) as u8;
            src[i * 4 + 3] = 255;
        }
        let mut dst = vec![0u8; pixels * 3];
        neon::rgba8888_to_rgb888_row(&src, &mut dst, pixels);
        for i in 0..pixels {
            assert_eq!(dst[i * 3], src[i * 4]);
            assert_eq!(dst[i * 3 + 1], src[i * 4 + 1]);
            assert_eq!(dst[i * 3 + 2], src[i * 4 + 2]);
        }
    }

    #[test]
    fn rgb565_to_rgb888_exact() {
        let src: [u16; 11] = [
            0x0000, 0xFFFF, 0xF800, 0x07E0, 0x001F, 0x8410, 0x1234, 0xABCD, 0x5555, 0xAAAA, 0x7BEF,
        ];
        let mut dst = [0u8; 33];
        neon::rgb565_to_rgb888_row(&src, &mut dst, src.len());
        assert_eq!(&dst[0..3], &[0, 0, 0]);
        assert_eq!(&dst[3..6], &[255, 255, 255]);
        assert_eq!(&dst[6..9], &[255, 0, 0]);
        assert_eq!(&dst[9..12], &[0, 255, 0]);
        assert_eq!(&dst[12..15], &[0, 0, 255]);
    }

    #[test]
    fn downscale_2x_rgba8888_dual_output() {
        let dst_w = 19usize;
        let src_w = dst_w * 2;
        let mut r0 = vec![0u8; src_w * 4];
        let mut r1 = vec![0u8; src_w * 4];
        for i in 0..src_w {
            r0[i * 4] = ((i * 7) & 0xFF) as u8;
            r0[i * 4 + 1] = ((i * 11 + 3) & 0xFF) as u8;
            r0[i * 4 + 2] = ((i * 13 + 5) & 0xFF) as u8;
            r0[i * 4 + 3] = 200;
            r1[i * 4] = ((i * 5 + 17) & 0xFF) as u8;
            r1[i * 4 + 1] = ((i * 3 + 19) & 0xFF) as u8;
            r1[i * 4 + 2] = ((i * 9 + 23) & 0xFF) as u8;
            r1[i * 4 + 3] = 250;
        }
        let mut out_rgb = vec![0u8; dst_w * 3];
        let mut out_rgba = vec![0u8; dst_w * 4];
        neon::downscale_2x_rgba8888_row(
            &r0,
            &r1,
            src_w,
            Some(&mut out_rgb),
            Some(&mut out_rgba),
            dst_w,
        );
        for x in 0..dst_w {
            let s = x * 8;
            let er = ((r0[s] as u16 + r0[s + 4] as u16 + r1[s] as u16 + r1[s + 4] as u16 + 2) >> 2)
                as u8;
            let eg = ((r0[s + 1] as u16
                + r0[s + 5] as u16
                + r1[s + 1] as u16
                + r1[s + 5] as u16
                + 2)
                >> 2) as u8;
            let eb = ((r0[s + 2] as u16
                + r0[s + 6] as u16
                + r1[s + 2] as u16
                + r1[s + 6] as u16
                + 2)
                >> 2) as u8;
            assert_eq!(out_rgb[x * 3], er);
            assert_eq!(out_rgb[x * 3 + 1], eg);
            assert_eq!(out_rgb[x * 3 + 2], eb);
            assert_eq!(out_rgba[x * 4], er);
            assert_eq!(out_rgba[x * 4 + 1], eg);
            assert_eq!(out_rgba[x * 4 + 2], eb);
            assert_eq!(out_rgba[x * 4 + 3], 225);
        }
    }

    #[test]
    fn downscale_bilinear_rgba8888_identity_and_half() {
        let r0 = [100u8, 150, 200, 255, 100, 150, 200, 255, 100, 150, 200, 255];
        let r1 = [200u8, 50, 100, 255, 200, 50, 100, 255, 200, 50, 100, 255];
        let mut out_rgb = [0u8; 6];
        neon::downscale_bilinear_rgba8888_row(&r0, &r1, 3, 128, Some(&mut out_rgb), None, 2);
        assert_eq!(&out_rgb, &[150, 100, 150, 150, 100, 150]);
    }

    #[test]
    fn downscale_bilinear_rgba8888_zero_lsb_drift_vs_scalar() {
        let cases: &[(usize, usize)] = &[
            (1, 1),
            (3, 2),
            (5, 3),
            (13, 13),
            (17, 7),
            (32, 11),
            (73, 29),
            (128, 64),
            (199, 83),
            (320, 121),
            (4, 15),
        ];
        let fy_values: &[u32] = &[0, 1, 63, 127, 128, 193, 255, 256];

        for &(src_w, dst_w) in cases {
            let mut r0 = vec![0u8; src_w * 4];
            let mut r1 = vec![0u8; src_w * 4];
            for i in 0..src_w {
                // High-contrast pseudo-random pattern covering extreme 0/255 edges and rounding halves.
                r0[i * 4] = ((i * 53 + 17) & 0xFF) as u8;
                r0[i * 4 + 1] = ((i * 97 + 251) & 0xFF) as u8;
                r0[i * 4 + 2] = if (i & 1) == 0 { 0 } else { 255 };
                r0[i * 4 + 3] = ((i * 37 + 128) & 0xFF) as u8;

                r1[i * 4] = ((i * 89 + 211) & 0xFF) as u8;
                r1[i * 4 + 1] = ((i * 41 + 3) & 0xFF) as u8;
                r1[i * 4 + 2] = if (i & 1) == 0 { 255 } else { 0 };
                r1[i * 4 + 3] = ((i * 61 + 7) & 0xFF) as u8;
            }

            for &fy in fy_values {
                let mut got_rgb = vec![0xAAu8; dst_w * 3];
                let mut got_rgba = vec![0x55u8; dst_w * 4];
                let mut exp_rgb = vec![0xAAu8; dst_w * 3];
                let mut exp_rgba = vec![0x55u8; dst_w * 4];

                neon::downscale_bilinear_rgba8888_row(
                    &r0,
                    &r1,
                    src_w,
                    fy,
                    Some(&mut got_rgb),
                    Some(&mut got_rgba),
                    dst_w,
                );
                neon::downscale_bilinear_rgba8888_row_scalar(
                    &r0,
                    &r1,
                    src_w,
                    fy,
                    Some(&mut exp_rgb),
                    Some(&mut exp_rgba),
                    dst_w,
                );

                assert_eq!(
                    got_rgb, exp_rgb,
                    "RGB mismatch for src_w={src_w} dst_w={dst_w} fy={fy}"
                );
                assert_eq!(
                    got_rgba, exp_rgba,
                    "RGBA mismatch for src_w={src_w} dst_w={dst_w} fy={fy}"
                );
            }
        }
    }

    unsafe extern "C" fn vec_writer(
        ctx: *mut core::ffi::c_void,
        data: *const u8,
        len: usize,
    ) -> bool {
        // SAFETY: `ctx` points to the test's local `Vec<u8>`.
        let out = unsafe { &mut *(ctx as *mut Vec<u8>) };
        // SAFETY: `data` is valid for `len` bytes per `WriteFn` contract.
        let slice = unsafe { core::slice::from_raw_parts(data, len) };
        out.extend_from_slice(slice);
        true
    }

    #[test]
    fn jpeg_encode_rgba8888_valid_jfif_and_odd_dims() {
        let w = 37usize;
        let h = 29usize;
        let stride = 40usize;
        let mut rgba = vec![0u8; stride * h * 4];
        for y in 0..h {
            for x in 0..w {
                let idx = (y * stride + x) * 4;
                rgba[idx] = ((x * 7) & 0xFF) as u8;
                rgba[idx + 1] = ((y * 9) & 0xFF) as u8;
                rgba[idx + 2] = (((x + y) * 5) & 0xFF) as u8;
                rgba[idx + 3] = 255;
            }
        }
        let mut jpg = Vec::new();
        let ok = super::jpeg::encode_jpeg_rgba8888(
            &rgba,
            w,
            h,
            stride,
            95,
            vec_writer,
            (&mut jpg as *mut Vec<u8>).cast(),
        );
        assert!(ok);
        assert!(jpg.len() > 620);
        // SOI + APP0 JFIF
        assert_eq!(&jpg[0..4], &[0xFF, 0xD8, 0xFF, 0xE0]);
        assert_eq!(&jpg[6..11], b"JFIF\0");
        // EOI
        assert_eq!(&jpg[jpg.len() - 2..], &[0xFF, 0xD9]);
        // Verify SOF0 (0xFF 0xC0) encodes exact height & width
        let sof = jpg
            .windows(9)
            .find(|win| win[0] == 0xFF && win[1] == 0xC0)
            .expect("SOF0 marker present");
        let enc_h = u16::from_be_bytes([sof[5], sof[6]]) as usize;
        let enc_w = u16::from_be_bytes([sof[7], sof[8]]) as usize;
        assert_eq!((enc_w, enc_h), (w, h));
    }

    #[test]
    fn jpeg_encode_rgb565_valid_jfif() {
        let w = 24usize;
        let h = 20usize;
        let stride = 32usize;
        let mut rgb565 = vec![0u16; stride * h];
        for y in 0..h {
            for x in 0..w {
                let r5 = (x & 0x1F) as u16;
                let g6 = ((y * 3) & 0x3F) as u16;
                let b5 = ((x + y) & 0x1F) as u16;
                rgb565[y * stride + x] = (r5 << 11) | (g6 << 5) | b5;
            }
        }
        let mut jpg = Vec::new();
        let ok = super::jpeg::encode_jpeg_rgb565(
            &rgb565,
            w,
            h,
            stride,
            90,
            vec_writer,
            (&mut jpg as *mut Vec<u8>).cast(),
        );
        assert!(ok);
        assert_eq!(&jpg[0..4], &[0xFFu8, 0xD8, 0xFF, 0xE0]);
        assert_eq!(&jpg[jpg.len() - 2..], &[0xFFu8, 0xD9]);
    }
}
