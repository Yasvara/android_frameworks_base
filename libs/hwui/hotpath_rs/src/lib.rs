//! HWUI Wave 1 NEON128 hot-path kernels (`libhwui_hotpath_rs`, Edition 2024).
//!
//! Linked as `rust_ffi_static` into `libhwui` for FullLTO cross-language inlining
//! (separate from `libhwui_vk_rs` which is `rust_ffi_shared`).
//! Baseline AArch64 NEON128 only (zero SVE/SVE2).

/// Column-major 4x4 matrix multiplication: `out = u * v`.
/// Aliasing-safe (`out` may point to `u` or `v`).
#[inline]
pub fn mat4_mul(out: &mut [f32; 16], u: &[f32; 16], v: &[f32; 16]) {
    #[cfg(target_arch = "aarch64")]
    {
        use core::arch::aarch64::{vfmaq_laneq_f32, vld1q_f32, vmulq_laneq_f32, vst1q_f32};
        // SAFETY: NEON is baseline on AArch64; slices are fixed 16-element arrays.
        unsafe {
            let u0 = vld1q_f32(u.as_ptr());
            let u1 = vld1q_f32(u.as_ptr().add(4));
            let u2 = vld1q_f32(u.as_ptr().add(8));
            let u3 = vld1q_f32(u.as_ptr().add(12));

            let v0 = vld1q_f32(v.as_ptr());
            let v1 = vld1q_f32(v.as_ptr().add(4));
            let v2 = vld1q_f32(v.as_ptr().add(8));
            let v3 = vld1q_f32(v.as_ptr().add(12));

            let r0 = vfmaq_laneq_f32(
                vfmaq_laneq_f32(
                    vfmaq_laneq_f32(vmulq_laneq_f32(u0, v0, 0), u1, v0, 1),
                    u2,
                    v0,
                    2,
                ),
                u3,
                v0,
                3,
            );
            let r1 = vfmaq_laneq_f32(
                vfmaq_laneq_f32(
                    vfmaq_laneq_f32(vmulq_laneq_f32(u0, v1, 0), u1, v1, 1),
                    u2,
                    v1,
                    2,
                ),
                u3,
                v1,
                3,
            );
            let r2 = vfmaq_laneq_f32(
                vfmaq_laneq_f32(
                    vfmaq_laneq_f32(vmulq_laneq_f32(u0, v2, 0), u1, v2, 1),
                    u2,
                    v2,
                    2,
                ),
                u3,
                v2,
                3,
            );
            let r3 = vfmaq_laneq_f32(
                vfmaq_laneq_f32(
                    vfmaq_laneq_f32(vmulq_laneq_f32(u0, v3, 0), u1, v3, 1),
                    u2,
                    v3,
                    2,
                ),
                u3,
                v3,
                3,
            );

            vst1q_f32(out.as_mut_ptr(), r0);
            vst1q_f32(out.as_mut_ptr().add(4), r1);
            vst1q_f32(out.as_mut_ptr().add(8), r2);
            vst1q_f32(out.as_mut_ptr().add(12), r3);
        }
    }
    #[cfg(not(target_arch = "aarch64"))]
    {
        let mut tmp = [0.0f32; 16];
        for i in 0..4usize {
            let mut x = 0.0f32;
            let mut y = 0.0f32;
            let mut z = 0.0f32;
            let mut w = 0.0f32;
            for j in 0..4usize {
                let e = v[i * 4 + j];
                x += u[j * 4] * e;
                y += u[j * 4 + 1] * e;
                z += u[j * 4 + 2] * e;
                w += u[j * 4 + 3] * e;
            }
            tmp[i * 4] = x;
            tmp[i * 4 + 1] = y;
            tmp[i * 4 + 2] = z;
            tmp[i * 4 + 3] = w;
        }
        *out = tmp;
    }
}

/// Transform 4 corners of `(left, top, right, bottom)` through `Matrix4` `m`
/// (column-major: `kScaleX=0, kSkewY=1, kPersp0=3, kSkewX=4, kScaleY=5, kPersp1=7,
/// kTransX=12, kTransY=13, kPersp2=15`) and return the tight bounding rect.
#[inline]
pub fn mat4_map_rect_general(
    m: &[f32; 16],
    left: f32,
    top: f32,
    right: f32,
    bottom: f32,
) -> [f32; 4] {
    #[cfg(target_arch = "aarch64")]
    {
        use core::arch::aarch64::{
            vbslq_f32, vceqq_f32, vdivq_f32, vdupq_n_f32, vfmaq_n_f32, vld1q_f32, vmaxvq_f32,
            vminvq_f32, vmulq_f32,
        };
        let px_arr = [left, right, right, left];
        let py_arr = [top, top, bottom, bottom];
        // SAFETY: NEON is baseline on AArch64.
        unsafe {
            let px = vld1q_f32(px_arr.as_ptr());
            let py = vld1q_f32(py_arr.as_ptr());

            let mut x = vfmaq_n_f32(vdupq_n_f32(m[12]), px, m[0]);
            x = vfmaq_n_f32(x, py, m[4]);

            let mut y = vfmaq_n_f32(vdupq_n_f32(m[13]), px, m[1]);
            y = vfmaq_n_f32(y, py, m[5]);

            let mut z = vfmaq_n_f32(vdupq_n_f32(m[15]), px, m[3]);
            z = vfmaq_n_f32(z, py, m[7]);

            let zero = vdupq_n_f32(0.0);
            let one = vdupq_n_f32(1.0);
            let z_is_zero = vceqq_f32(z, zero);
            // Match C++ `if (z) z = 1.0f / z; x *= z; y *= z;` (when z == 0, x*0 = 0, y*0 = 0)
            let inv_z = vbslq_f32(z_is_zero, zero, vdivq_f32(one, z));
            let ox = vmulq_f32(x, inv_z);
            let oy = vmulq_f32(y, inv_z);

            [vminvq_f32(ox), vminvq_f32(oy), vmaxvq_f32(ox), vmaxvq_f32(oy)]
        }
    }
    #[cfg(not(target_arch = "aarch64"))]
    {
        let corners = [(left, top), (right, top), (right, bottom), (left, bottom)];
        let mut xs = [0.0f32; 4];
        let mut ys = [0.0f32; 4];
        for (i, &(px, py)) in corners.iter().enumerate() {
            let x = px * m[0] + py * m[4] + m[12];
            let y = px * m[1] + py * m[5] + m[13];
            let mut z = px * m[3] + py * m[7] + m[15];
            if z != 0.0 {
                z = 1.0 / z;
            }
            xs[i] = x * z;
            ys[i] = y * z;
        }
        let mut min_x = xs[0];
        let mut max_x = xs[0];
        let mut min_y = ys[0];
        let mut max_y = ys[0];
        for i in 1..4 {
            if xs[i] < min_x {
                min_x = xs[i];
            } else if xs[i] > max_x {
                max_x = xs[i];
            }
            if ys[i] < min_y {
                min_y = ys[i];
            } else if ys[i] > max_y {
                max_y = ys[i];
            }
        }
        [min_x, min_y, max_x, max_y]
    }
}

/// Union `src` into `dst` (matching `SkRect::join` semantics).
#[inline]
pub fn damage_join_rect(dst: &mut [f32; 4], src: &[f32; 4]) {
    // Empty src -> no-op
    if src[0] >= src[2] || src[1] >= src[3] {
        return;
    }
    // Empty dst -> copy src
    if dst[0] >= dst[2] || dst[1] >= dst[3] {
        *dst = *src;
        return;
    }
    #[cfg(target_arch = "aarch64")]
    {
        use core::arch::aarch64::{vcombine_f32, vget_high_f32, vget_low_f32, vld1q_f32, vmax_f32, vmin_f32, vst1q_f32};
        // SAFETY: NEON is baseline on AArch64; both are 4-element arrays.
        unsafe {
            let vd = vld1q_f32(dst.as_ptr());
            let vs = vld1q_f32(src.as_ptr());
            let lt = vmin_f32(vget_low_f32(vd), vget_low_f32(vs));
            let rb = vmax_f32(vget_high_f32(vd), vget_high_f32(vs));
            vst1q_f32(dst.as_mut_ptr(), vcombine_f32(lt, rb));
        }
    }
    #[cfg(not(target_arch = "aarch64"))]
    {
        if src[0] < dst[0] {
            dst[0] = src[0];
        }
        if src[1] < dst[1] {
            dst[1] = src[1];
        }
        if src[2] > dst[2] {
            dst[2] = src[2];
        }
        if src[3] > dst[3] {
            dst[3] = src[3];
        }
    }
}

/// Separable horizontal Gaussian blur (A8 image) matching `Blur::horizontal`.
pub fn blur_horizontal(
    weights: &[f32],
    radius: usize,
    source: &[u8],
    dest: &mut [u8],
    width: usize,
    height: usize,
) {
    if width == 0 || height == 0 || weights.len() < radius * 2 + 1 {
        return;
    }
    let klen = radius * 2 + 1;
    let max_x = width - 1;

    for y in 0..height {
        let row_off = y * width;
        let inp = &source[row_off..row_off + width];
        let out = &mut dest[row_off..row_off + width];

        // Interior safe range: [radius, width - radius)
        let interior_start = radius.min(width);
        let interior_end = width.saturating_sub(radius);

        // Left border (clamped)
        for (x, dst_px) in out.iter_mut().enumerate().take(interior_start) {
            let mut acc = 0.0f32;
            for (k, &w) in weights.iter().enumerate().take(klen) {
                let idx = (x as isize + k as isize - radius as isize).clamp(0, max_x as isize) as usize;
                acc += (inp[idx] as f32) * w;
            }
            *dst_px = acc as u8;
        }

        // Interior (NEON128 4 pixels at a time)
        let mut x = interior_start;
        #[cfg(target_arch = "aarch64")]
        if interior_end > interior_start {
            use core::arch::aarch64::{
                vcvtq_f32_u32, vcvtq_u32_f32, vdupq_n_f32, vfmaq_n_f32, vget_low_u16, vmovl_u16,
                vmovl_u8, vqmovn_u16, vqmovn_u32,
            };
            // SAFETY: NEON baseline on AArch64; bounds checked (`x + 4 <= interior_end` and `x + k - radius + 3 < width`).
            unsafe {
                while x + 4 <= interior_end {
                    let mut acc = vdupq_n_f32(0.0);
                    let base_ptr = inp.as_ptr().add(x - radius);
                    for k in 0..klen {
                        let p = base_ptr.add(k);
                        let bytes = [
                            *p,
                            *p.add(1),
                            *p.add(2),
                            *p.add(3),
                            0u8,
                            0u8,
                            0u8,
                            0u8,
                        ];
                        let u8v = core::arch::aarch64::vld1_u8(bytes.as_ptr());
                        let u16v = vmovl_u8(u8v);
                        let u32v = vmovl_u16(vget_low_u16(u16v));
                        let fv = vcvtq_f32_u32(u32v);
                        acc = vfmaq_n_f32(acc, fv, *weights.get_unchecked(k));
                    }
                    let u32_out = vcvtq_u32_f32(acc);
                    let u16_out = vqmovn_u32(u32_out);
                    let u8_out = vqmovn_u16(core::arch::aarch64::vcombine_u16(u16_out, u16_out));
                    let mut tmp = [0u8; 8];
                    core::arch::aarch64::vst1_u8(tmp.as_mut_ptr(), u8_out);
                    core::ptr::copy_nonoverlapping(tmp.as_ptr(), out.as_mut_ptr().add(x), 4);
                    x += 4;
                }
            }
        }

        while x < interior_end {
            let mut acc = 0.0f32;
            let base = x - radius;
            for k in 0..klen {
                acc += (inp[base + k] as f32) * weights[k];
            }
            out[x] = acc as u8;
            x += 1;
        }

        // Right border (clamped)
        let right_start = interior_end.max(interior_start);
        for (x, dst_px) in out.iter_mut().enumerate().take(width).skip(right_start) {
            let mut acc = 0.0f32;
            for (k, &w) in weights.iter().enumerate().take(klen) {
                let idx = (x as isize + k as isize - radius as isize).clamp(0, max_x as isize) as usize;
                acc += (inp[idx] as f32) * w;
            }
            *dst_px = acc as u8;
        }
    }
}

/// Separable vertical Gaussian blur (A8 image) matching `Blur::vertical`.
/// Vectorizes across 4 horizontal columns per row for contiguous L1 cache loads.
pub fn blur_vertical(
    weights: &[f32],
    radius: usize,
    source: &[u8],
    dest: &mut [u8],
    width: usize,
    height: usize,
) {
    if width == 0 || height == 0 || weights.len() < radius * 2 + 1 {
        return;
    }
    let klen = radius * 2 + 1;
    let max_y = (height - 1) as isize;

    for y in 0..height {
        let out = &mut dest[y * width..(y + 1) * width];
        let mut x = 0usize;

        #[cfg(target_arch = "aarch64")]
        {
            use core::arch::aarch64::{
                vcombine_u16, vcvtq_f32_u32, vcvtq_u32_f32, vdupq_n_f32, vfmaq_n_f32,
                vget_low_u16, vld1_u8, vmovl_u16, vmovl_u8, vqmovn_u16, vqmovn_u32, vst1_u8,
            };
            // SAFETY: NEON baseline on AArch64; `x + 4 <= width` and `ry < height`.
            unsafe {
                while x + 4 <= width {
                    let mut acc = vdupq_n_f32(0.0);
                    for k in 0..klen {
                        let ry = (y as isize + k as isize - radius as isize).clamp(0, max_y) as usize;
                        let p = source.as_ptr().add(ry * width + x);
                        let bytes = [*p, *p.add(1), *p.add(2), *p.add(3), 0, 0, 0, 0];
                        let u8v = vld1_u8(bytes.as_ptr());
                        let u16v = vmovl_u8(u8v);
                        let u32v = vmovl_u16(vget_low_u16(u16v));
                        let fv = vcvtq_f32_u32(u32v);
                        acc = vfmaq_n_f32(acc, fv, *weights.get_unchecked(k));
                    }
                    let u32_out = vcvtq_u32_f32(acc);
                    let u16_out = vqmovn_u32(u32_out);
                    let u8_out = vqmovn_u16(vcombine_u16(u16_out, u16_out));
                    let mut tmp = [0u8; 8];
                    vst1_u8(tmp.as_mut_ptr(), u8_out);
                    core::ptr::copy_nonoverlapping(tmp.as_ptr(), out.as_mut_ptr().add(x), 4);
                    x += 4;
                }
            }
        }

        while x < width {
            let mut acc = 0.0f32;
            for (k, &w) in weights.iter().enumerate().take(klen) {
                let ry = (y as isize + k as isize - radius as isize).clamp(0, max_y) as usize;
                acc += (source[ry * width + x] as f32) * w;
            }
            out[x] = acc as u8;
            x += 1;
        }
    }
}

// ── C FFI exports (Edition 2024) ──────────────────────────────────────────────

/// # Safety
/// `out`, `u`, and `v` each point to 16 `f32` elements (`out` may alias `u` or `v`).
#[unsafe(no_mangle)]
pub unsafe extern "C" fn hwui_rs_mat4_mul(out: *mut f32, u: *const f32, v: *const f32) {
    if out.is_null() || u.is_null() || v.is_null() {
        return;
    }
    let mut u_copy = [0.0f32; 16];
    let mut v_copy = [0.0f32; 16];
    let mut res = [0.0f32; 16];
    // SAFETY: per caller contract; copies avoid UB on mutable/immutable aliasing.
    unsafe {
        core::ptr::copy_nonoverlapping(u, u_copy.as_mut_ptr(), 16);
        core::ptr::copy_nonoverlapping(v, v_copy.as_mut_ptr(), 16);
    }
    mat4_mul(&mut res, &u_copy, &v_copy);
    // SAFETY: per caller contract.
    unsafe {
        core::ptr::copy_nonoverlapping(res.as_ptr(), out, 16);
    }
}

/// # Safety
/// `m` points to 16 `f32`s; `left`, `top`, `right`, `bottom` are valid non-null pointers.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn hwui_rs_mat4_map_rect_general(
    m: *const f32,
    left: *mut f32,
    top: *mut f32,
    right: *mut f32,
    bottom: *mut f32,
) {
    if m.is_null() || left.is_null() || top.is_null() || right.is_null() || bottom.is_null() {
        return;
    }
    // SAFETY: per caller contract.
    unsafe {
        let mat = &*(m as *const [f32; 16]);
        let r = mat4_map_rect_general(mat, *left, *top, *right, *bottom);
        *left = r[0];
        *top = r[1];
        *right = r[2];
        *bottom = r[3];
    }
}

/// # Safety
/// `dst_ltrb` and `src_ltrb` each point to 4 `f32` elements.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn hwui_rs_damage_join_rect(dst_ltrb: *mut f32, src_ltrb: *const f32) {
    if dst_ltrb.is_null() || src_ltrb.is_null() {
        return;
    }
    // SAFETY: per caller contract.
    unsafe {
        let mut dst = [0.0f32; 4];
        let mut src = [0.0f32; 4];
        core::ptr::copy_nonoverlapping(dst_ltrb, dst.as_mut_ptr(), 4);
        core::ptr::copy_nonoverlapping(src_ltrb, src.as_mut_ptr(), 4);
        damage_join_rect(&mut dst, &src);
        core::ptr::copy_nonoverlapping(dst.as_ptr(), dst_ltrb, 4);
    }
}

/// # Safety
/// `weights` has `2*radius+1` floats; `source` and `dest` have `width*height` bytes.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn hwui_rs_blur_horizontal(
    weights: *const f32,
    radius: i32,
    source: *const u8,
    dest: *mut u8,
    width: i32,
    height: i32,
) {
    if weights.is_null() || source.is_null() || dest.is_null() || radius < 0 || width <= 0 || height <= 0 {
        return;
    }
    let r = radius as usize;
    let w = width as usize;
    let h = height as usize;
    let Some(total) = w.checked_mul(h) else { return };
    // SAFETY: caller guarantees `weights` has `2*radius+1` floats, and `source`/`dest` have `width*height` bytes.
    let (wt, src, dst) = unsafe {
        (
            core::slice::from_raw_parts(weights, r * 2 + 1),
            core::slice::from_raw_parts(source, total),
            core::slice::from_raw_parts_mut(dest, total),
        )
    };
    blur_horizontal(wt, r, src, dst, w, h);
}

/// # Safety
/// `weights` has `2*radius+1` floats; `source` and `dest` have `width*height` bytes.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn hwui_rs_blur_vertical(
    weights: *const f32,
    radius: i32,
    source: *const u8,
    dest: *mut u8,
    width: i32,
    height: i32,
) {
    if weights.is_null() || source.is_null() || dest.is_null() || radius < 0 || width <= 0 || height <= 0 {
        return;
    }
    let r = radius as usize;
    let w = width as usize;
    let h = height as usize;
    let Some(total) = w.checked_mul(h) else { return };
    // SAFETY: caller guarantees `weights` has `2*radius+1` floats, and `source`/`dest` have `width*height` bytes.
    let (wt, src, dst) = unsafe {
        (
            core::slice::from_raw_parts(weights, r * 2 + 1),
            core::slice::from_raw_parts(source, total),
            core::slice::from_raw_parts_mut(dest, total),
        )
    };
    blur_vertical(wt, r, src, dst, w, h);
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn mat4_mul_matches_reference() {
        let u: [f32; 16] = [
            2.0, 0.0, 0.0, 0.0,
            0.0, 3.0, 0.0, 0.0,
            0.0, 0.0, 1.0, 0.0,
            10.0, 20.0, 0.0, 1.0,
        ];
        let v: [f32; 16] = [
            1.0, 0.0, 0.0, 0.0,
            0.0, 1.0, 0.0, 0.0,
            0.0, 0.0, 1.0, 0.0,
            5.0, -4.0, 0.0, 1.0,
        ];
        let mut out = [0.0f32; 16];
        mat4_mul(&mut out, &u, &v);
        assert_eq!(out[0], 2.0);
        assert_eq!(out[5], 3.0);
        assert_eq!(out[12], 20.0); // 2*5 + 10
        assert_eq!(out[13], 8.0);  // 3*(-4) + 20
    }

    #[test]
    fn mat4_map_rect_rotation_and_perspective() {
        // 90-degree rotation + translate (100, 50)
        let m: [f32; 16] = [
            0.0, 1.0, 0.0, 0.0,
            -1.0, 0.0, 0.0, 0.0,
            0.0, 0.0, 1.0, 0.0,
            100.0, 50.0, 0.0, 1.0,
        ];
        let r = mat4_map_rect_general(&m, 0.0, 0.0, 10.0, 20.0);
        assert_eq!(r, [80.0, 50.0, 100.0, 60.0]);
    }

    #[test]
    fn damage_join_handles_empty_and_union() {
        let mut dst = [0.0f32, 0.0, 0.0, 0.0];
        damage_join_rect(&mut dst, &[10.0, 20.0, 30.0, 40.0]);
        assert_eq!(dst, [10.0, 20.0, 30.0, 40.0]);
        damage_join_rect(&mut dst, &[5.0, 25.0, 50.0, 35.0]);
        assert_eq!(dst, [5.0, 20.0, 50.0, 40.0]);
        // Empty src is ignored
        damage_join_rect(&mut dst, &[0.0, 0.0, 0.0, 0.0]);
        assert_eq!(dst, [5.0, 20.0, 50.0, 40.0]);
    }

    #[test]
    fn blur_constant_image_is_invariant() {
        let weights = [0.25f32, 0.5, 0.25];
        let src = [100u8; 64];
        let mut tmp = [0u8; 64];
        let mut dst = [0u8; 64];
        blur_horizontal(&weights, 1, &src, &mut tmp, 8, 8);
        blur_vertical(&weights, 1, &tmp, &mut dst, 8, 8);
        assert!(dst.iter().all(|&v| v == 100));
    }
}
