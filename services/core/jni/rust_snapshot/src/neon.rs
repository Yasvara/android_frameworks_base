// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

//! Purely hand-written AArch64 NEON SIMD pixel conversion & downscaling kernels
//! with bit-exact portable scalar fallbacks for `rust_test_host`.
//!
//! Strictly NEON-only (no SVE/SVE2 instructions) for SM8735 (Cortex-A720 / Cortex-X4).

#[inline(always)]
fn expand_r5(v: u16) -> u8 {
    let r = (v >> 11) as u8;
    (r << 3) | (r >> 2)
}

#[inline(always)]
fn expand_g6(v: u16) -> u8 {
    let g = ((v >> 5) & 0x3F) as u8;
    (g << 2) | (g >> 4)
}

#[inline(always)]
fn expand_b5(v: u16) -> u8 {
    let b = (v & 0x1F) as u8;
    (b << 3) | (b >> 2)
}

#[inline(always)]
fn pack_rgb565(r: u8, g: u8, b: u8) -> u16 {
    (((r as u16) & 0xF8) << 8) | (((g as u16) & 0xFC) << 3) | ((b as u16) >> 3)
}

/// Converts `pixel_count` RGBA_8888 / RGBX_8888 pixels to packed RGB_888.
pub fn rgba8888_to_rgb888_row(src_rgba: &[u8], dst_rgb: &mut [u8], pixel_count: usize) {
    debug_assert!(src_rgba.len() >= pixel_count * 4);
    debug_assert!(dst_rgb.len() >= pixel_count * 3);

    let mut i = 0usize;

    #[cfg(target_arch = "aarch64")]
    // SAFETY: Bounds checked via `i + 64 <= pixel_count` and `i + 16 <= pixel_count`;
    // `src_rgba` has >= pixel_count * 4 bytes and `dst_rgb` has >= pixel_count * 3 bytes.
    // AArch64 NEON is mandatory on ARMv9.2 (SM8735).
    unsafe {
        use core::arch::aarch64::*;
        use core::arch::asm;

        let src_base = src_rgba.as_ptr();
        let dst_base = dst_rgb.as_mut_ptr();

        // 4x unrolled 64-pixel inner loop (256 B read -> 192 B write) with L1 prefetch.
        while i + 64 <= pixel_count {
            let s = src_base.add(i * 4);
            let d = dst_base.add(i * 3);
            asm!(
                "prfm pldl1keep, [{p}, #256]",
                p = in(reg) s,
                options(nostack, readonly, preserves_flags)
            );
            let p0 = vld4q_u8(s);
            let p1 = vld4q_u8(s.add(64));
            let p2 = vld4q_u8(s.add(128));
            let p3 = vld4q_u8(s.add(192));

            vst3q_u8(d, uint8x16x3_t(p0.0, p0.1, p0.2));
            vst3q_u8(d.add(48), uint8x16x3_t(p1.0, p1.1, p1.2));
            vst3q_u8(d.add(96), uint8x16x3_t(p2.0, p2.1, p2.2));
            vst3q_u8(d.add(144), uint8x16x3_t(p3.0, p3.1, p3.2));
            i += 64;
        }

        while i + 16 <= pixel_count {
            let p = vld4q_u8(src_base.add(i * 4));
            vst3q_u8(dst_base.add(i * 3), uint8x16x3_t(p.0, p.1, p.2));
            i += 16;
        }
    }

    while i < pixel_count {
        let s = i * 4;
        let d = i * 3;
        dst_rgb[d] = src_rgba[s];
        dst_rgb[d + 1] = src_rgba[s + 1];
        dst_rgb[d + 2] = src_rgba[s + 2];
        i += 1;
    }
}

/// Converts `pixel_count` RGB_565 pixels to packed RGB_888.
pub fn rgb565_to_rgb888_row(src_rgb565: &[u16], dst_rgb: &mut [u8], pixel_count: usize) {
    debug_assert!(src_rgb565.len() >= pixel_count);
    debug_assert!(dst_rgb.len() >= pixel_count * 3);

    let mut i = 0usize;

    #[cfg(target_arch = "aarch64")]
    // SAFETY: Bounds checked via `i + 8 <= pixel_count`; NEON is mandatory on AArch64.
    unsafe {
        use core::arch::aarch64::*;

        let src_base = src_rgb565.as_ptr();
        let dst_base = dst_rgb.as_mut_ptr();
        let mask_g6 = vdupq_n_u16(0x003F);
        let mask_b5 = vdupq_n_u16(0x001F);

        while i + 8 <= pixel_count {
            let px = vld1q_u16(src_base.add(i));
            let r5 = vmovn_u16(vshrq_n_u16::<11>(px));
            let g6 = vmovn_u16(vandq_u16(vshrq_n_u16::<5>(px), mask_g6));
            let b5 = vmovn_u16(vandq_u16(px, mask_b5));

            let r8 = vorr_u8(vshl_n_u8::<3>(r5), vshr_n_u8::<2>(r5));
            let g8 = vorr_u8(vshl_n_u8::<2>(g6), vshr_n_u8::<4>(g6));
            let b8 = vorr_u8(vshl_n_u8::<3>(b5), vshr_n_u8::<2>(b5));

            vst3_u8(dst_base.add(i * 3), uint8x8x3_t(r8, g8, b8));
            i += 8;
        }
    }

    while i < pixel_count {
        let px = src_rgb565[i];
        let d = i * 3;
        dst_rgb[d] = expand_r5(px);
        dst_rgb[d + 1] = expand_g6(px);
        dst_rgb[d + 2] = expand_b5(px);
        i += 1;
    }
}

/// Single-pass exact 2x2 box downscale of two RGBA_8888 rows (`src_row0`, `src_row1`).
/// Emits `dst_rgb` (if `Some`) and/or `dst_rgba` (if `Some`) in a single memory read pass.
pub fn downscale_2x_rgba8888_row(
    src_row0: &[u8],
    src_row1: &[u8],
    src_width: usize,
    mut dst_rgb: Option<&mut [u8]>,
    mut dst_rgba: Option<&mut [u8]>,
    dst_width: usize,
) {
    if dst_width == 0 || src_width < dst_width * 2 {
        return;
    }
    debug_assert!(src_row0.len() >= dst_width * 8);
    debug_assert!(src_row1.len() >= dst_width * 8);

    let mut x = 0usize;

    #[cfg(target_arch = "aarch64")]
    // SAFETY: `x + 8 <= dst_width` guarantees `16` source pixels (`64` bytes) in both rows
    // and `8` output pixels (`24` bytes in `dst_rgb`, `32` bytes in `dst_rgba`).
    unsafe {
        use core::arch::aarch64::*;
        use core::arch::asm;

        let r0_base = src_row0.as_ptr();
        let r1_base = src_row1.as_ptr();

        while x + 8 <= dst_width {
            let s0 = r0_base.add(x * 8);
            let s1 = r1_base.add(x * 8);
            asm!(
                "prfm pldl1keep, [{p0}, #128]",
                "prfm pldl1keep, [{p1}, #128]",
                p0 = in(reg) s0,
                p1 = in(reg) s1,
                options(nostack, readonly, preserves_flags)
            );

            let a = vld4q_u8(s0);
            let b = vld4q_u8(s1);

            let r8 = vrshrn_n_u16::<2>(vaddq_u16(vpaddlq_u8(a.0), vpaddlq_u8(b.0)));
            let g8 = vrshrn_n_u16::<2>(vaddq_u16(vpaddlq_u8(a.1), vpaddlq_u8(b.1)));
            let b8 = vrshrn_n_u16::<2>(vaddq_u16(vpaddlq_u8(a.2), vpaddlq_u8(b.2)));

            if let Some(ref mut rgb) = dst_rgb {
                vst3_u8(rgb.as_mut_ptr().add(x * 3), uint8x8x3_t(r8, g8, b8));
            }
            if let Some(ref mut rgba) = dst_rgba {
                let a8 = vrshrn_n_u16::<2>(vaddq_u16(vpaddlq_u8(a.3), vpaddlq_u8(b.3)));
                vst4_u8(rgba.as_mut_ptr().add(x * 4), uint8x8x4_t(r8, g8, b8, a8));
            }
            x += 8;
        }
    }

    while x < dst_width {
        let s = x * 8;
        let r = ((src_row0[s] as u16
            + src_row0[s + 4] as u16
            + src_row1[s] as u16
            + src_row1[s + 4] as u16
            + 2)
            >> 2) as u8;
        let g = ((src_row0[s + 1] as u16
            + src_row0[s + 5] as u16
            + src_row1[s + 1] as u16
            + src_row1[s + 5] as u16
            + 2)
            >> 2) as u8;
        let b = ((src_row0[s + 2] as u16
            + src_row0[s + 6] as u16
            + src_row1[s + 2] as u16
            + src_row1[s + 6] as u16
            + 2)
            >> 2) as u8;

        if let Some(ref mut rgb) = dst_rgb {
            let d = x * 3;
            rgb[d] = r;
            rgb[d + 1] = g;
            rgb[d + 2] = b;
        }
        if let Some(ref mut rgba) = dst_rgba {
            let a = ((src_row0[s + 3] as u16
                + src_row0[s + 7] as u16
                + src_row1[s + 3] as u16
                + src_row1[s + 7] as u16
                + 2)
                >> 2) as u8;
            let d = x * 4;
            rgba[d] = r;
            rgba[d + 1] = g;
            rgba[d + 2] = b;
            rgba[d + 3] = a;
        }
        x += 1;
    }
}

/// Portable scalar reference for Q8 fixed-point bilinear downscale of two RGBA_8888 rows.
pub fn downscale_bilinear_rgba8888_row_scalar(
    src_row0: &[u8],
    src_row1: &[u8],
    src_width: usize,
    fy_q8: u32,
    mut dst_rgb: Option<&mut [u8]>,
    mut dst_rgba: Option<&mut [u8]>,
    dst_width: usize,
) {
    if dst_width == 0 || src_width == 0 {
        return;
    }
    let fy = fy_q8.min(256);
    let inv_fy = 256 - fy;
    let max_x = src_width - 1;
    let step_q16: u64 = ((src_width as u64) << 16) / (dst_width as u64);

    for x in 0..dst_width {
        let sx_q16 = (x as u64) * step_q16;
        let x0 = ((sx_q16 >> 16) as usize).min(max_x);
        let x1 = (x0 + 1).min(max_x);
        let fx = ((sx_q16 >> 8) & 0xFF) as u32;
        let inv_fx = 256 - fx;

        let w00 = inv_fx * inv_fy;
        let w01 = fx * inv_fy;
        let w10 = inv_fx * fy;
        let w11 = fx * fy;

        let i0 = x0 * 4;
        let i1 = x1 * 4;

        let r = ((src_row0[i0] as u32 * w00
            + src_row0[i1] as u32 * w01
            + src_row1[i0] as u32 * w10
            + src_row1[i1] as u32 * w11
            + 32768)
            >> 16) as u8;
        let g = ((src_row0[i0 + 1] as u32 * w00
            + src_row0[i1 + 1] as u32 * w01
            + src_row1[i0 + 1] as u32 * w10
            + src_row1[i1 + 1] as u32 * w11
            + 32768)
            >> 16) as u8;
        let b = ((src_row0[i0 + 2] as u32 * w00
            + src_row0[i1 + 2] as u32 * w01
            + src_row1[i0 + 2] as u32 * w10
            + src_row1[i1 + 2] as u32 * w11
            + 32768)
            >> 16) as u8;

        if let Some(ref mut rgb) = dst_rgb {
            let d = x * 3;
            rgb[d] = r;
            rgb[d + 1] = g;
            rgb[d + 2] = b;
        }
        if let Some(ref mut rgba) = dst_rgba {
            let a = ((src_row0[i0 + 3] as u32 * w00
                + src_row0[i1 + 3] as u32 * w01
                + src_row1[i0 + 3] as u32 * w10
                + src_row1[i1 + 3] as u32 * w11
                + 32768)
                >> 16) as u8;
            let d = x * 4;
            rgba[d] = r;
            rgba[d + 1] = g;
            rgba[d + 2] = b;
            rgba[d + 3] = a;
        }
    }
}

/// Single-pass Q8 fixed-point bilinear downscale of two RGBA_8888 rows (`fy_q8` in `0..=256`).
///
/// AArch64 path processes 4 pixels (16 RGBA bytes) per iteration using 128-bit NEON
/// (`vmull_u8` / `vmlal_u8` / `vaddw_u8` exact Q8 horizontal pass without intermediate rounding,
/// followed by `vrshrn_n_u16::<8>` for `fy == 0 || fy == 256` or exact `vmull_n_u16` /
/// `vmlal_n_u16` / `vrshrn_n_u32::<16>` vertical pass), `vqtbl1q_u8` RGB packing, and L1
/// prefetching — guaranteeing 0-LSB drift vs `downscale_bilinear_rgba8888_row_scalar`.
#[allow(unused_mut)]
pub fn downscale_bilinear_rgba8888_row(
    src_row0: &[u8],
    src_row1: &[u8],
    src_width: usize,
    fy_q8: u32,
    mut dst_rgb: Option<&mut [u8]>,
    mut dst_rgba: Option<&mut [u8]>,
    dst_width: usize,
) {
    if dst_width == 0 || src_width == 0 {
        return;
    }

    #[cfg(target_arch = "aarch64")]
    {
        let fy = fy_q8.min(256);
        let inv_fy = 256 - fy;
        let max_x = src_width - 1;
        let step_q16: u64 = ((src_width as u64) << 16) / (dst_width as u64);

        let rgb_ok = dst_rgb.as_ref().map_or(true, |b| b.len() >= dst_width * 3);
        let rgba_ok = dst_rgba.as_ref().map_or(true, |b| b.len() >= dst_width * 4);
        if src_row0.len() >= src_width * 4 && src_row1.len() >= src_width * 4 && rgb_ok && rgba_ok {
            use core::arch::aarch64::*;
            use core::arch::asm;

            let src0_ptr = src_row0.as_ptr();
            let src1_ptr = src_row1.as_ptr();
            let mut rgb_ptr = dst_rgb.as_deref_mut().map(|b| b.as_mut_ptr());
            let mut rgba_ptr = dst_rgba.as_deref_mut().map(|b| b.as_mut_ptr());

            // SAFETY: Bounds of src_row0, src_row1, dst_rgb, and dst_rgba verified above.
            // Strictly NEON-only (zero SVE/SVE2), mandatory on SM8735 (ARMv9.2).
            unsafe {
                const RGB_PACK_IDX: [u8; 16] =
                    [0, 1, 2, 4, 5, 6, 8, 9, 10, 12, 13, 14, 0, 0, 0, 0];
                let v_rgb_tbl = vld1q_u8(RGB_PACK_IDX.as_ptr());
                let fy_u16 = fy as u16;
                let inv_fy_u16 = inv_fy as u16;

                let mut x = 0usize;
                let mut sx_q16 = 0u64;

                while x + 4 <= dst_width {
                    let s0 = sx_q16;
                    let s1 = s0 + step_q16;
                    let s2 = s1 + step_q16;
                    let s3 = s2 + step_q16;
                    sx_q16 = s3 + step_q16;

                    let x0_0 = ((s0 >> 16) as usize).min(max_x);
                    let x1_0 = (x0_0 + 1).min(max_x);
                    let x0_1 = ((s1 >> 16) as usize).min(max_x);
                    let x1_1 = (x0_1 + 1).min(max_x);
                    let x0_2 = ((s2 >> 16) as usize).min(max_x);
                    let x1_2 = (x0_2 + 1).min(max_x);
                    let x0_3 = ((s3 >> 16) as usize).min(max_x);
                    let x1_3 = (x0_3 + 1).min(max_x);

                    // Prefetch upcoming source cache line for next 4-pixel batch.
                    let pf_x = ((sx_q16 >> 16) as usize).min(max_x) * 4;
                    asm!(
                        "prfm pldl1keep, [{p0}]",
                        "prfm pldl1keep, [{p1}]",
                        p0 = in(reg) src0_ptr.add(pf_x),
                        p1 = in(reg) src1_ptr.add(pf_x),
                        options(nostack, readonly, preserves_flags)
                    );

                    // Gather 4 pixels per corner into 128-bit registers (16 RGBA bytes each).
                    let p00_arr: [u32; 4] = [
                        core::ptr::read_unaligned(src0_ptr.add(x0_0 * 4) as *const u32),
                        core::ptr::read_unaligned(src0_ptr.add(x0_1 * 4) as *const u32),
                        core::ptr::read_unaligned(src0_ptr.add(x0_2 * 4) as *const u32),
                        core::ptr::read_unaligned(src0_ptr.add(x0_3 * 4) as *const u32),
                    ];
                    let p01_arr: [u32; 4] = [
                        core::ptr::read_unaligned(src0_ptr.add(x1_0 * 4) as *const u32),
                        core::ptr::read_unaligned(src0_ptr.add(x1_1 * 4) as *const u32),
                        core::ptr::read_unaligned(src0_ptr.add(x1_2 * 4) as *const u32),
                        core::ptr::read_unaligned(src0_ptr.add(x1_3 * 4) as *const u32),
                    ];
                    let p10_arr: [u32; 4] = [
                        core::ptr::read_unaligned(src1_ptr.add(x0_0 * 4) as *const u32),
                        core::ptr::read_unaligned(src1_ptr.add(x0_1 * 4) as *const u32),
                        core::ptr::read_unaligned(src1_ptr.add(x0_2 * 4) as *const u32),
                        core::ptr::read_unaligned(src1_ptr.add(x0_3 * 4) as *const u32),
                    ];
                    let p11_arr: [u32; 4] = [
                        core::ptr::read_unaligned(src1_ptr.add(x1_0 * 4) as *const u32),
                        core::ptr::read_unaligned(src1_ptr.add(x1_1 * 4) as *const u32),
                        core::ptr::read_unaligned(src1_ptr.add(x1_2 * 4) as *const u32),
                        core::ptr::read_unaligned(src1_ptr.add(x1_3 * 4) as *const u32),
                    ];

                    // Replicate each pixel's fx (0..=255) across all 4 RGBA byte lanes.
                    let fx_arr: [u32; 4] = [
                        (((s0 >> 8) & 0xFF) as u32) * 0x0101_0101,
                        (((s1 >> 8) & 0xFF) as u32) * 0x0101_0101,
                        (((s2 >> 8) & 0xFF) as u32) * 0x0101_0101,
                        (((s3 >> 8) & 0xFF) as u32) * 0x0101_0101,
                    ];

                    let v_p00 = vreinterpretq_u8_u32(vld1q_u32(p00_arr.as_ptr()));
                    let v_p01 = vreinterpretq_u8_u32(vld1q_u32(p01_arr.as_ptr()));
                    let v_p10 = vreinterpretq_u8_u32(vld1q_u32(p10_arr.as_ptr()));
                    let v_p11 = vreinterpretq_u8_u32(vld1q_u32(p11_arr.as_ptr()));
                    let v_fx = vreinterpretq_u8_u32(vld1q_u32(fx_arr.as_ptr()));
                    // inv_fx = 256 - fx = (255 - fx) + 1; vmvnq_u8(fx) = 255 - fx.
                    let v_inv_m1 = vmvnq_u8(v_fx);

                    // Exact horizontal Q8 blend in u16 (max = 255 * 256 = 65280 <= u16::MAX):
                    // h0 = p00 * (255 - fx) + p01 * fx + p00 == p00 * (256 - fx) + p01 * fx.
                    let p00_lo = vget_low_u8(v_p00);
                    let p01_lo = vget_low_u8(v_p01);
                    let fx_lo = vget_low_u8(v_fx);
                    let inv_lo = vget_low_u8(v_inv_m1);

                    let h0_lo = vaddw_u8(vmlal_u8(vmull_u8(p00_lo, inv_lo), p01_lo, fx_lo), p00_lo);
                    let h0_hi = vaddw_high_u8(
                        vmlal_high_u8(vmull_high_u8(v_p00, v_inv_m1), v_p01, v_fx),
                        v_p00,
                    );

                    let out_rgba = if fy == 0 {
                        // Exact: (h0 * 256 + 32768) >> 16 == (h0 + 128) >> 8 == vrshrn_n_u16::<8>(h0)
                        vcombine_u8(vrshrn_n_u16::<8>(h0_lo), vrshrn_n_u16::<8>(h0_hi))
                    } else if fy == 256 {
                        let p10_lo = vget_low_u8(v_p10);
                        let p11_lo = vget_low_u8(v_p11);
                        let h1_lo =
                            vaddw_u8(vmlal_u8(vmull_u8(p10_lo, inv_lo), p11_lo, fx_lo), p10_lo);
                        let h1_hi = vaddw_high_u8(
                            vmlal_high_u8(vmull_high_u8(v_p10, v_inv_m1), v_p11, v_fx),
                            v_p10,
                        );
                        vcombine_u8(vrshrn_n_u16::<8>(h1_lo), vrshrn_n_u16::<8>(h1_hi))
                    } else {
                        let p10_lo = vget_low_u8(v_p10);
                        let p11_lo = vget_low_u8(v_p11);
                        let h1_lo =
                            vaddw_u8(vmlal_u8(vmull_u8(p10_lo, inv_lo), p11_lo, fx_lo), p10_lo);
                        let h1_hi = vaddw_high_u8(
                            vmlal_high_u8(vmull_high_u8(v_p10, v_inv_m1), v_p11, v_fx),
                            v_p10,
                        );

                        // Exact vertical Q8 blend in u32: (h0 * inv_fy + h1 * fy + 32768) >> 16.
                        let acc0 = vmlal_n_u16(
                            vmull_n_u16(vget_low_u16(h0_lo), inv_fy_u16),
                            vget_low_u16(h1_lo),
                            fy_u16,
                        );
                        let acc1 = vmlal_n_u16(
                            vmull_n_u16(vget_high_u16(h0_lo), inv_fy_u16),
                            vget_high_u16(h1_lo),
                            fy_u16,
                        );
                        let acc2 = vmlal_n_u16(
                            vmull_n_u16(vget_low_u16(h0_hi), inv_fy_u16),
                            vget_low_u16(h1_hi),
                            fy_u16,
                        );
                        let acc3 = vmlal_n_u16(
                            vmull_n_u16(vget_high_u16(h0_hi), inv_fy_u16),
                            vget_high_u16(h1_hi),
                            fy_u16,
                        );

                        let r_lo16 = vcombine_u16(vrshrn_n_u32::<16>(acc0), vrshrn_n_u32::<16>(acc1));
                        let r_hi16 = vcombine_u16(vrshrn_n_u32::<16>(acc2), vrshrn_n_u32::<16>(acc3));
                        vcombine_u8(vmovn_u16(r_lo16), vmovn_u16(r_hi16))
                    };

                    if let Some(p) = rgba_ptr.as_mut() {
                        vst1q_u8((*p).add(x * 4), out_rgba);
                    }
                    if let Some(p) = rgb_ptr.as_mut() {
                        // Pack 4 RGBA pixels -> 12 contiguous RGB bytes via single TBL instruction.
                        let packed = vqtbl1q_u8(out_rgba, v_rgb_tbl);
                        let d = (*p).add(x * 3);
                        let lo8 = vgetq_lane_u64::<0>(vreinterpretq_u64_u8(packed));
                        let hi4 = vgetq_lane_u32::<2>(vreinterpretq_u32_u8(packed));
                        core::ptr::write_unaligned(d as *mut u64, lo8);
                        core::ptr::write_unaligned(d.add(8) as *mut u32, hi4);
                    }

                    x += 4;
                }

                // Exact scalar tail for remaining 0..3 pixels.
                while x < dst_width {
                    let x0 = ((sx_q16 >> 16) as usize).min(max_x);
                    let x1 = (x0 + 1).min(max_x);
                    let fx = ((sx_q16 >> 8) & 0xFF) as u32;
                    let inv_fx = 256 - fx;
                    sx_q16 += step_q16;

                    let w00 = inv_fx * inv_fy;
                    let w01 = fx * inv_fy;
                    let w10 = inv_fx * fy;
                    let w11 = fx * fy;

                    let i0 = x0 * 4;
                    let i1 = x1 * 4;

                    let r = ((*src0_ptr.add(i0) as u32 * w00
                        + *src0_ptr.add(i1) as u32 * w01
                        + *src1_ptr.add(i0) as u32 * w10
                        + *src1_ptr.add(i1) as u32 * w11
                        + 32768)
                        >> 16) as u8;
                    let g = ((*src0_ptr.add(i0 + 1) as u32 * w00
                        + *src0_ptr.add(i1 + 1) as u32 * w01
                        + *src1_ptr.add(i0 + 1) as u32 * w10
                        + *src1_ptr.add(i1 + 1) as u32 * w11
                        + 32768)
                        >> 16) as u8;
                    let b = ((*src0_ptr.add(i0 + 2) as u32 * w00
                        + *src0_ptr.add(i1 + 2) as u32 * w01
                        + *src1_ptr.add(i0 + 2) as u32 * w10
                        + *src1_ptr.add(i1 + 2) as u32 * w11
                        + 32768)
                        >> 16) as u8;

                    if let Some(p) = rgb_ptr.as_mut() {
                        let d = (*p).add(x * 3);
                        *d = r;
                        *d.add(1) = g;
                        *d.add(2) = b;
                    }
                    if let Some(p) = rgba_ptr.as_mut() {
                        let a = ((*src0_ptr.add(i0 + 3) as u32 * w00
                            + *src0_ptr.add(i1 + 3) as u32 * w01
                            + *src1_ptr.add(i0 + 3) as u32 * w10
                            + *src1_ptr.add(i1 + 3) as u32 * w11
                            + 32768)
                            >> 16) as u8;
                        let d = (*p).add(x * 4);
                        *d = r;
                        *d.add(1) = g;
                        *d.add(2) = b;
                        *d.add(3) = a;
                    }
                    x += 1;
                }
            }
            return;
        }
    }

    downscale_bilinear_rgba8888_row_scalar(
        src_row0,
        src_row1,
        src_width,
        fy_q8,
        dst_rgb,
        dst_rgba,
        dst_width,
    );
}

/// Single-pass 2x2 box downscale of two RGB_565 rows into optional `dst_rgb` and/or `dst_rgb565`.
pub fn downscale_2x_rgb565_row(
    src_row0: &[u16],
    src_row1: &[u16],
    src_width: usize,
    mut dst_rgb: Option<&mut [u8]>,
    mut dst_rgb565: Option<&mut [u16]>,
    dst_width: usize,
) {
    if dst_width == 0 || src_width < dst_width * 2 {
        return;
    }

    let mut x = 0usize;

    #[cfg(target_arch = "aarch64")]
    // SAFETY: `x + 4 <= dst_width` guarantees 8 source pixels in both rows and 4 output pixels.
    unsafe {
        use core::arch::aarch64::*;

        let r0_base = src_row0.as_ptr();
        let r1_base = src_row1.as_ptr();
        let mask_g6 = vdupq_n_u16(0x003F);
        let mask_b5 = vdupq_n_u16(0x001F);

        while x + 8 <= dst_width {
            // Process 16 source pixels per row (two 8-pixel loads) -> 8 output pixels.
            let p0a = vld1q_u16(r0_base.add(x * 2));
            let p0b = vld1q_u16(r0_base.add(x * 2 + 8));
            let p1a = vld1q_u16(r1_base.add(x * 2));
            let p1b = vld1q_u16(r1_base.add(x * 2 + 8));

            let expand_rgb = |p: uint16x8_t| -> (uint8x8_t, uint8x8_t, uint8x8_t) {
                let r5 = vmovn_u16(vshrq_n_u16::<11>(p));
                let g6 = vmovn_u16(vandq_u16(vshrq_n_u16::<5>(p), mask_g6));
                let b5 = vmovn_u16(vandq_u16(p, mask_b5));
                (
                    vorr_u8(vshl_n_u8::<3>(r5), vshr_n_u8::<2>(r5)),
                    vorr_u8(vshl_n_u8::<2>(g6), vshr_n_u8::<4>(g6)),
                    vorr_u8(vshl_n_u8::<3>(b5), vshr_n_u8::<2>(b5)),
                )
            };

            let (r0a, g0a, b0a) = expand_rgb(p0a);
            let (r0b, g0b, b0b) = expand_rgb(p0b);
            let (r1a, g1a, b1a) = expand_rgb(p1a);
            let (r1b, g1b, b1b) = expand_rgb(p1b);

            let r8 = vrshrn_n_u16::<2>(vaddq_u16(
                vpaddlq_u8(vcombine_u8(r0a, r0b)),
                vpaddlq_u8(vcombine_u8(r1a, r1b)),
            ));
            let g8 = vrshrn_n_u16::<2>(vaddq_u16(
                vpaddlq_u8(vcombine_u8(g0a, g0b)),
                vpaddlq_u8(vcombine_u8(g1a, g1b)),
            ));
            let b8 = vrshrn_n_u16::<2>(vaddq_u16(
                vpaddlq_u8(vcombine_u8(b0a, b0b)),
                vpaddlq_u8(vcombine_u8(b1a, b1b)),
            ));

            if let Some(ref mut rgb) = dst_rgb {
                vst3_u8(rgb.as_mut_ptr().add(x * 3), uint8x8x3_t(r8, g8, b8));
            }
            if let Some(ref mut out565) = dst_rgb565 {
                let r16 = vshlq_n_u16::<8>(vandq_u16(vmovl_u8(r8), vdupq_n_u16(0xF8)));
                let g16 = vshlq_n_u16::<3>(vandq_u16(vmovl_u8(g8), vdupq_n_u16(0xFC)));
                let b16 = vshrq_n_u16::<3>(vmovl_u8(b8));
                vst1q_u16(out565.as_mut_ptr().add(x), vorrq_u16(vorrq_u16(r16, g16), b16));
            }
            x += 8;
        }
    }

    while x < dst_width {
        let s = x * 2;
        let (p00, p01, p10, p11) = (src_row0[s], src_row0[s + 1], src_row1[s], src_row1[s + 1]);
        let r = ((expand_r5(p00) as u16
            + expand_r5(p01) as u16
            + expand_r5(p10) as u16
            + expand_r5(p11) as u16
            + 2)
            >> 2) as u8;
        let g = ((expand_g6(p00) as u16
            + expand_g6(p01) as u16
            + expand_g6(p10) as u16
            + expand_g6(p11) as u16
            + 2)
            >> 2) as u8;
        let b = ((expand_b5(p00) as u16
            + expand_b5(p01) as u16
            + expand_b5(p10) as u16
            + expand_b5(p11) as u16
            + 2)
            >> 2) as u8;

        if let Some(ref mut rgb) = dst_rgb {
            let d = x * 3;
            rgb[d] = r;
            rgb[d + 1] = g;
            rgb[d + 2] = b;
        }
        if let Some(ref mut out565) = dst_rgb565 {
            out565[x] = pack_rgb565(r, g, b);
        }
        x += 1;
    }
}

/// Single-pass Q8 bilinear downscale of two RGB_565 rows (`fy_q8` in `0..=256`).
pub fn downscale_bilinear_rgb565_row(
    src_row0: &[u16],
    src_row1: &[u16],
    src_width: usize,
    fy_q8: u32,
    mut dst_rgb: Option<&mut [u8]>,
    mut dst_rgb565: Option<&mut [u16]>,
    dst_width: usize,
) {
    if dst_width == 0 || src_width == 0 {
        return;
    }
    let fy = fy_q8.min(256);
    let inv_fy = 256 - fy;
    let max_x = src_width - 1;
    let step_q16: u64 = ((src_width as u64) << 16) / (dst_width as u64);

    for x in 0..dst_width {
        let sx_q16 = (x as u64) * step_q16;
        let x0 = ((sx_q16 >> 16) as usize).min(max_x);
        let x1 = (x0 + 1).min(max_x);
        let fx = ((sx_q16 >> 8) & 0xFF) as u32;
        let inv_fx = 256 - fx;

        let w00 = inv_fx * inv_fy;
        let w01 = fx * inv_fy;
        let w10 = inv_fx * fy;
        let w11 = fx * fy;

        let (p00, p01, p10, p11) = (src_row0[x0], src_row0[x1], src_row1[x0], src_row1[x1]);
        let r = ((expand_r5(p00) as u32 * w00
            + expand_r5(p01) as u32 * w01
            + expand_r5(p10) as u32 * w10
            + expand_r5(p11) as u32 * w11
            + 32768)
            >> 16) as u8;
        let g = ((expand_g6(p00) as u32 * w00
            + expand_g6(p01) as u32 * w01
            + expand_g6(p10) as u32 * w10
            + expand_g6(p11) as u32 * w11
            + 32768)
            >> 16) as u8;
        let b = ((expand_b5(p00) as u32 * w00
            + expand_b5(p01) as u32 * w01
            + expand_b5(p10) as u32 * w10
            + expand_b5(p11) as u32 * w11
            + 32768)
            >> 16) as u8;

        if let Some(ref mut rgb) = dst_rgb {
            let d = x * 3;
            rgb[d] = r;
            rgb[d + 1] = g;
            rgb[d + 2] = b;
        }
        if let Some(ref mut out565) = dst_rgb565 {
            out565[x] = pack_rgb565(r, g, b);
        }
    }
}
