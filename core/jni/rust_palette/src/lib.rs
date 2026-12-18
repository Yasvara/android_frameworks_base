// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

//! Fast Rust + AArch64 NEON implementation of Celebi's color quantization algorithm
//! (`WuQuantizer` + `WSMeansQuantizer` in CIE L*a*b* D50) for Android `WallpaperColors`.

#![allow(clippy::missing_safety_doc)]

use std::slice;

// ---------------------------------------------------------------------------
// Constants
// ---------------------------------------------------------------------------

const WU_BITS: usize = 5;
const WU_MAX_INDEX: usize = 32;
const WU_SIDE_LENGTH: usize = 33;
const WU_TOTAL_SIZE: usize = WU_SIDE_LENGTH * WU_SIDE_LENGTH * WU_SIDE_LENGTH; // 35_937

const WSMEANS_MAX_ITERATIONS: usize = 10;
// L*a*b* delta E < 3.0 is considered imperceptible (matches WSMeansQuantizer.java).
const WSMEANS_MIN_MOVEMENT_DISTANCE: f32 = 3.0;

// CIE LAB (D50) constants matching android.graphics.ColorSpace.Lab.
const ILLUMINANT_D50_X: f32 = 0.964212;
const ILLUMINANT_D50_Y: f32 = 1.0;
const ILLUMINANT_D50_Z: f32 = 0.825188;
const INV_D50_X: f32 = 1.0 / ILLUMINANT_D50_X;
const INV_D50_Z: f32 = 1.0 / ILLUMINANT_D50_Z;

const LAB_A: f32 = 216.0 / 24389.0;
const LAB_B: f32 = 841.0 / 108.0;
const LAB_INV_B: f32 = 108.0 / 841.0;
const LAB_C: f32 = 4.0 / 29.0;
const LAB_D: f32 = 6.0 / 29.0;

// Bradford-adapted linear sRGB (D65) -> CIE XYZ (D50) matrix matching ColorSpace.java.
const SRGB_TO_XYZ_D50: [[f32; 3]; 3] = [
    [0.43602193, 0.38510887, 0.14308120],
    [0.22247518, 0.71690661, 0.06061820],
    [0.01392813, 0.09710154, 0.71415833],
];

// Inverse Bradford-adapted CIE XYZ (D50) -> linear sRGB (D65) matrix.
const XYZ_D50_TO_SRGB: [[f32; 3]; 3] = [
    [3.13431120, -1.61723252, -0.49068570],
    [-0.97874369, 1.91611407, 0.03344977],
    [0.07194824, -0.22898649, 1.40527145],
];

// Exact sRGB EOTF LUT for 8-bit channel values 0..=255.
const SRGB_TO_LINEAR: [f32; 256] = [
    0.00000000, 0.00030353, 0.00060705, 0.00091058, 0.00121411, 0.00151763, 0.00182116, 0.00212469,
    0.00242822, 0.00273174, 0.00303527, 0.00334654, 0.00367651, 0.00402472, 0.00439144, 0.00477695,
    0.00518152, 0.00560539, 0.00604883, 0.00651209, 0.00699541, 0.00749903, 0.00802319, 0.00856813,
    0.00913406, 0.00972122, 0.01032982, 0.01096009, 0.01161225, 0.01228649, 0.01298303, 0.01370208,
    0.01444384, 0.01520851, 0.01599629, 0.01680738, 0.01764195, 0.01850022, 0.01938236, 0.02028856,
    0.02121901, 0.02217388, 0.02315337, 0.02415763, 0.02518686, 0.02624122, 0.02732089, 0.02842604,
    0.02955683, 0.03071344, 0.03189603, 0.03310477, 0.03433981, 0.03560131, 0.03688945, 0.03820437,
    0.03954624, 0.04091520, 0.04231141, 0.04373503, 0.04518620, 0.04666509, 0.04817182, 0.04970657,
    0.05126946, 0.05286065, 0.05448028, 0.05612849, 0.05780543, 0.05951124, 0.06124605, 0.06301002,
    0.06480327, 0.06662594, 0.06847817, 0.07036010, 0.07227185, 0.07421357, 0.07618538, 0.07818742,
    0.08021982, 0.08228271, 0.08437621, 0.08650046, 0.08865559, 0.09084171, 0.09305896, 0.09530747,
    0.09758735, 0.09989873, 0.10224173, 0.10461648, 0.10702310, 0.10946171, 0.11193243, 0.11443537,
    0.11697067, 0.11953843, 0.12213877, 0.12477182, 0.12743768, 0.13013648, 0.13286832, 0.13563333,
    0.13843162, 0.14126329, 0.14412847, 0.14702727, 0.14995979, 0.15292615, 0.15592646, 0.15896084,
    0.16202938, 0.16513219, 0.16826940, 0.17144110, 0.17464740, 0.17788842, 0.18116424, 0.18447499,
    0.18782077, 0.19120168, 0.19461783, 0.19806932, 0.20155625, 0.20507874, 0.20863687, 0.21223076,
    0.21586050, 0.21952620, 0.22322796, 0.22696587, 0.23074005, 0.23455058, 0.23839757, 0.24228112,
    0.24620133, 0.25015828, 0.25415209, 0.25818285, 0.26225066, 0.26635560, 0.27049779, 0.27467731,
    0.27889426, 0.28314874, 0.28744084, 0.29177065, 0.29613827, 0.30054379, 0.30498731, 0.30946892,
    0.31398871, 0.31854678, 0.32314321, 0.32777810, 0.33245154, 0.33716362, 0.34191442, 0.34670406,
    0.35153260, 0.35640014, 0.36130678, 0.36625260, 0.37123768, 0.37626212, 0.38132601, 0.38642943,
    0.39157248, 0.39675523, 0.40197778, 0.40724021, 0.41254261, 0.41788507, 0.42326767, 0.42869050,
    0.43415364, 0.43965717, 0.44520119, 0.45078578, 0.45641102, 0.46207700, 0.46778380, 0.47353150,
    0.47932018, 0.48514994, 0.49102085, 0.49693300, 0.50288646, 0.50888132, 0.51491767, 0.52099557,
    0.52711513, 0.53327640, 0.53947949, 0.54572446, 0.55201140, 0.55834039, 0.56471151, 0.57112483,
    0.57758044, 0.58407842, 0.59061884, 0.59720179, 0.60382734, 0.61049557, 0.61720656, 0.62396039,
    0.63075714, 0.63759687, 0.64447968, 0.65140564, 0.65837482, 0.66538730, 0.67244316, 0.67954247,
    0.68668531, 0.69387176, 0.70110189, 0.70837578, 0.71569350, 0.72305513, 0.73046074, 0.73791041,
    0.74540421, 0.75294222, 0.76052450, 0.76815115, 0.77582222, 0.78353779, 0.79129794, 0.79910274,
    0.80695226, 0.81484657, 0.82278575, 0.83076988, 0.83879901, 0.84687323, 0.85499261, 0.86315721,
    0.87136712, 0.87962240, 0.88792312, 0.89626935, 0.90466117, 0.91309865, 0.92158186, 0.93011086,
    0.93868573, 0.94730654, 0.95597335, 0.96468625, 0.97344529, 0.98225055, 0.99110210, 1.00000000,
];

// ---------------------------------------------------------------------------
// FFI Entry Point
// ---------------------------------------------------------------------------

const MAX_PALETTE_COLORS: usize = 256;

#[no_mangle]
pub unsafe extern "C" fn yasvara_celebi_quantize(
    pixels: *const u32,
    len: usize,
    max_colors: u32,
    out_colors: *mut u32,
    out_pops: *mut u32,
    out_cap: usize,
) -> usize {
    if pixels.is_null()
        || out_colors.is_null()
        || out_pops.is_null()
        || len == 0
        || max_colors == 0
        || out_cap == 0
    {
        return 0;
    }

    let capped_max = (max_colors as usize).min(MAX_PALETTE_COLORS);
    let pixel_slice = slice::from_raw_parts(pixels, len);
    let results = celebi_quantize(pixel_slice, capped_max);
    let write_count = results.len().min(out_cap);

    let out_c = slice::from_raw_parts_mut(out_colors, write_count);
    let out_p = slice::from_raw_parts_mut(out_pops, write_count);
    for (i, &(color, pop)) in results.iter().take(write_count).enumerate() {
        out_c[i] = color;
        out_p[i] = pop;
    }
    write_count
}

// ---------------------------------------------------------------------------
// Compact Open-Addressed Opaque Color Map (Zero Per-Pixel Heap Allocations)
// ---------------------------------------------------------------------------

struct ColorMap {
    // `(argb, count)` where `argb == 0` denotes an empty slot (opaque pixels always have alpha == 0xFF).
    slots: Vec<(u32, u32)>,
    mask: usize,
    len: usize,
    grow_at: usize,
}

impl ColorMap {
    fn with_estimated_len(pixel_count: usize) -> Self {
        let cap = (pixel_count.min(16_384).saturating_mul(2))
            .max(64)
            .next_power_of_two();
        Self {
            slots: vec![(0, 0); cap],
            mask: cap - 1,
            len: 0,
            grow_at: (cap * 7) / 10,
        }
    }

    #[inline(always)]
    fn hash_argb(argb: u32) -> usize {
        // Mix low 24 RGB bits with Murmur3 finalizer step.
        let mut h = argb & 0x00FF_FFFF;
        h ^= h >> 16;
        h = h.wrapping_mul(0x45d9_f3b);
        h ^= h >> 16;
        h as usize
    }

    #[inline(always)]
    fn insert(&mut self, argb: u32) {
        if self.len >= self.grow_at {
            self.grow();
        }
        let mut idx = Self::hash_argb(argb) & self.mask;
        loop {
            let slot = &mut self.slots[idx];
            if slot.0 == argb {
                slot.1 = slot.1.saturating_add(1);
                return;
            }
            if slot.0 == 0 {
                *slot = (argb, 1);
                self.len += 1;
                return;
            }
            idx = (idx + 1) & self.mask;
        }
    }

    #[cold]
    fn grow(&mut self) {
        let new_cap = self.slots.len() * 2;
        let new_mask = new_cap - 1;
        let mut new_slots = vec![(0u32, 0u32); new_cap];
        for &(k, v) in &self.slots {
            if k != 0 {
                let mut idx = Self::hash_argb(k) & new_mask;
                while new_slots[idx].0 != 0 {
                    idx = (idx + 1) & new_mask;
                }
                new_slots[idx] = (k, v);
            }
        }
        self.slots = new_slots;
        self.mask = new_mask;
        self.grow_at = (new_cap * 7) / 10;
    }

    fn to_vec(&self) -> Vec<(u32, u32)> {
        let mut out = Vec::with_capacity(self.len);
        for &(k, v) in &self.slots {
            if k != 0 {
                out.push((k, v));
            }
        }
        out
    }
}

/// Filters opaque pixels (`alpha == 0xFF`) and builds the unique `(argb, count)` list.
fn build_opaque_color_counts(pixels: &[u32]) -> Vec<(u32, u32)> {
    let mut map = ColorMap::with_estimated_len(pixels.len());

    #[cfg(target_arch = "aarch64")]
    {
        // SAFETY: NEON is mandatory on all AArch64 targets.
        unsafe {
            build_opaque_color_counts_neon(pixels, &mut map);
        }
    }

    #[cfg(not(target_arch = "aarch64"))]
    {
        for &p in pixels {
            if (p & 0xFF00_0000) == 0xFF00_0000 {
                map.insert(p);
            }
        }
    }

    map.to_vec()
}

#[cfg(target_arch = "aarch64")]
#[target_feature(enable = "neon")]
unsafe fn build_opaque_color_counts_neon(pixels: &[u32], map: &mut ColorMap) {
    use core::arch::aarch64::*;

    let alpha_mask = vdupq_n_u32(0xFF00_0000);
    let mut i = 0usize;
    let n = pixels.len();
    let ptr = pixels.as_ptr();

    while i + 4 <= n {
        let v = vld1q_u32(ptr.add(i));
        let is_opaque = vceqq_u32(vandq_u32(v, alpha_mask), alpha_mask);
        // Fast skip if all 4 pixels are transparent/semi-transparent.
        if vmaxvq_u32(is_opaque) != 0 {
            let mut lanes = [0u32; 4];
            let mut mask_lanes = [0u32; 4];
            vst1q_u32(lanes.as_mut_ptr(), v);
            vst1q_u32(mask_lanes.as_mut_ptr(), is_opaque);
            for k in 0..4 {
                if mask_lanes[k] != 0 {
                    map.insert(lanes[k]);
                }
            }
        }
        i += 4;
    }

    while i < n {
        let p = *ptr.add(i);
        if (p & 0xFF00_0000) == 0xFF00_0000 {
            map.insert(p);
        }
        i += 1;
    }
}

// ---------------------------------------------------------------------------
// CIE L*a*b* (D50) <-> sRGB Conversions (Exact Match to ColorSpace.java)
// ---------------------------------------------------------------------------

#[inline(always)]
fn argb_to_lab(argb: u32) -> [f32; 3] {
    let r = SRGB_TO_LINEAR[((argb >> 16) & 0xFF) as usize];
    let g = SRGB_TO_LINEAR[((argb >> 8) & 0xFF) as usize];
    let b = SRGB_TO_LINEAR[(argb & 0xFF) as usize];

    let x = SRGB_TO_XYZ_D50[0][0] * r + SRGB_TO_XYZ_D50[0][1] * g + SRGB_TO_XYZ_D50[0][2] * b;
    let y = SRGB_TO_XYZ_D50[1][0] * r + SRGB_TO_XYZ_D50[1][1] * g + SRGB_TO_XYZ_D50[1][2] * b;
    let z = SRGB_TO_XYZ_D50[2][0] * r + SRGB_TO_XYZ_D50[2][1] * g + SRGB_TO_XYZ_D50[2][2] * b;

    let xr = x * INV_D50_X;
    let yr = y; // ILLUMINANT_D50_Y == 1.0
    let zr = z * INV_D50_Z;

    let fx = if xr > LAB_A { xr.cbrt() } else { LAB_B * xr + LAB_C };
    let fy = if yr > LAB_A { yr.cbrt() } else { LAB_B * yr + LAB_C };
    let fz = if zr > LAB_A { zr.cbrt() } else { LAB_B * zr + LAB_C };

    let l = (116.0 * fy - 16.0).clamp(0.0, 100.0);
    let a = (500.0 * (fx - fy)).clamp(-128.0, 128.0);
    let b_ch = (200.0 * (fy - fz)).clamp(-128.0, 128.0);
    [l, a, b_ch]
}

#[inline(always)]
fn linear_to_srgb_u8(v: f32) -> u32 {
    let clamped = v.clamp(0.0, 1.0);
    let s = if clamped <= 0.0031308 {
        12.92 * clamped
    } else {
        1.055 * clamped.powf(1.0 / 2.4) - 0.055
    };
    (s.clamp(0.0, 1.0) * 255.0 + 0.5) as u32
}

#[inline(always)]
fn lab_to_argb(lab: [f32; 3]) -> u32 {
    let l = lab[0].clamp(0.0, 100.0);
    let a = lab[1].clamp(-128.0, 128.0);
    let b = lab[2].clamp(-128.0, 128.0);

    let fy = (l + 16.0) / 116.0;
    let fx = fy + a * 0.002;
    let fz = fy - b * 0.005;

    let xr = if fx > LAB_D {
        fx * fx * fx
    } else {
        LAB_INV_B * (fx - LAB_C)
    };
    let yr = if fy > LAB_D {
        fy * fy * fy
    } else {
        LAB_INV_B * (fy - LAB_C)
    };
    let zr = if fz > LAB_D {
        fz * fz * fz
    } else {
        LAB_INV_B * (fz - LAB_C)
    };

    let x = xr * ILLUMINANT_D50_X;
    let y = yr * ILLUMINANT_D50_Y;
    let z = zr * ILLUMINANT_D50_Z;

    let r = XYZ_D50_TO_SRGB[0][0] * x + XYZ_D50_TO_SRGB[0][1] * y + XYZ_D50_TO_SRGB[0][2] * z;
    let g = XYZ_D50_TO_SRGB[1][0] * x + XYZ_D50_TO_SRGB[1][1] * y + XYZ_D50_TO_SRGB[1][2] * z;
    let bl = XYZ_D50_TO_SRGB[2][0] * x + XYZ_D50_TO_SRGB[2][1] * y + XYZ_D50_TO_SRGB[2][2] * z;

    0xFF00_0000 | (linear_to_srgb_u8(r) << 16) | (linear_to_srgb_u8(g) << 8) | linear_to_srgb_u8(bl)
}

#[inline(always)]
fn lab_distance_sq(a: [f32; 3], b: [f32; 3]) -> f32 {
    let dl = a[0] - b[0];
    let da = a[1] - b[1];
    let db = a[2] - b[2];
    dl * dl + da * da + db * db
}

// ---------------------------------------------------------------------------
// Stage 1: Wu Quantizer (5-bit RGB, 33x33x33 3D Moments & Variance Splitting)
// ---------------------------------------------------------------------------

#[derive(Clone, Copy, Default)]
struct WuBox {
    r0: usize,
    r1: usize,
    g0: usize,
    g1: usize,
    b0: usize,
    b1: usize,
    vol: usize,
}

#[derive(Clone, Copy)]
enum Direction {
    Red,
    Green,
    Blue,
}

#[inline(always)]
const fn wu_index(r: usize, g: usize, b: usize) -> usize {
    // 33 * 33 * r + 33 * g + b == (r << 10) + (r << 6) + (g << 5) + r + g + b
    (r << 10) + (r << 6) + (g << 5) + r + g + b
}

struct WuQuantizer {
    weights: Vec<i64>,
    moments_r: Vec<i64>,
    moments_g: Vec<i64>,
    moments_b: Vec<i64>,
    moments: Vec<f64>,
}

impl WuQuantizer {
    fn new() -> Self {
        Self {
            weights: vec![0; WU_TOTAL_SIZE],
            moments_r: vec![0; WU_TOTAL_SIZE],
            moments_g: vec![0; WU_TOTAL_SIZE],
            moments_b: vec![0; WU_TOTAL_SIZE],
            moments: vec![0.0; WU_TOTAL_SIZE],
        }
    }

    fn construct_histogram(&mut self, color_counts: &[(u32, u32)]) {
        #[cfg(target_arch = "aarch64")]
        {
            // SAFETY: NEON is mandatory on all AArch64 targets.
            unsafe {
                self.construct_histogram_neon(color_counts);
            }
        }

        #[cfg(not(target_arch = "aarch64"))]
        {
            let shift = 8 - WU_BITS;
            for &(pixel, count) in color_counts {
                let r = ((pixel >> 16) & 0xFF) as i64;
                let g = ((pixel >> 8) & 0xFF) as i64;
                let b = (pixel & 0xFF) as i64;
                let ir = ((r as usize) >> shift) + 1;
                let ig = ((g as usize) >> shift) + 1;
                let ib = ((b as usize) >> shift) + 1;
                let idx = wu_index(ir, ig, ib);
                let c = count as i64;
                self.weights[idx] += c;
                self.moments_r[idx] += r * c;
                self.moments_g[idx] += g * c;
                self.moments_b[idx] += b * c;
                self.moments[idx] += (c as f64) * ((r * r + g * g + b * b) as f64);
            }
        }
    }

    #[cfg(target_arch = "aarch64")]
    #[target_feature(enable = "neon")]
    unsafe fn construct_histogram_neon(&mut self, color_counts: &[(u32, u32)]) {
        use core::arch::aarch64::*;

        let mask_ff = vdupq_n_u32(0xFF);
        let ones = vdupq_n_u32(1);
        let mul_1089 = vdupq_n_u32(1089);
        let mul_33 = vdupq_n_u32(33);

        let mut i = 0usize;
        let n = color_counts.len();

        while i + 4 <= n {
            let p_arr = [
                color_counts[i].0,
                color_counts[i + 1].0,
                color_counts[i + 2].0,
                color_counts[i + 3].0,
            ];
            let pv = vld1q_u32(p_arr.as_ptr());

            let rv = vandq_u32(vshrq_n_u32::<16>(pv), mask_ff);
            let gv = vandq_u32(vshrq_n_u32::<8>(pv), mask_ff);
            let bv = vandq_u32(pv, mask_ff);

            // 5-bit bin indices: (channel >> 3) + 1
            let ir = vaddq_u32(vshrq_n_u32::<3>(rv), ones);
            let ig = vaddq_u32(vshrq_n_u32::<3>(gv), ones);
            let ib = vaddq_u32(vshrq_n_u32::<3>(bv), ones);

            // idx = ir * 1089 + ig * 33 + ib
            let idx_v = vmlaq_u32(vmlaq_u32(ib, ig, mul_33), ir, mul_1089);
            // sq = r*r + g*g + b*b
            let sq_v = vmlaq_u32(vmlaq_u32(vmulq_u32(rv, rv), gv, gv), bv, bv);

            let mut idxs = [0u32; 4];
            let mut rs = [0u32; 4];
            let mut gs = [0u32; 4];
            let mut bs = [0u32; 4];
            let mut sqs = [0u32; 4];
            vst1q_u32(idxs.as_mut_ptr(), idx_v);
            vst1q_u32(rs.as_mut_ptr(), rv);
            vst1q_u32(gs.as_mut_ptr(), gv);
            vst1q_u32(bs.as_mut_ptr(), bv);
            vst1q_u32(sqs.as_mut_ptr(), sq_v);

            for k in 0..4 {
                let idx = idxs[k] as usize;
                let c = color_counts[i + k].1 as i64;
                self.weights[idx] += c;
                self.moments_r[idx] += (rs[k] as i64) * c;
                self.moments_g[idx] += (gs[k] as i64) * c;
                self.moments_b[idx] += (bs[k] as i64) * c;
                self.moments[idx] += (c as f64) * (sqs[k] as f64);
            }
            i += 4;
        }

        let shift = 8 - WU_BITS;
        while i < n {
            let (pixel, count) = color_counts[i];
            let r = ((pixel >> 16) & 0xFF) as i64;
            let g = ((pixel >> 8) & 0xFF) as i64;
            let b = (pixel & 0xFF) as i64;
            let idx = wu_index(
                ((r as usize) >> shift) + 1,
                ((g as usize) >> shift) + 1,
                ((b as usize) >> shift) + 1,
            );
            let c = count as i64;
            self.weights[idx] += c;
            self.moments_r[idx] += r * c;
            self.moments_g[idx] += g * c;
            self.moments_b[idx] += b * c;
            self.moments[idx] += (c as f64) * ((r * r + g * g + b * b) as f64);
            i += 1;
        }
    }

    fn create_moments(&mut self) {
        for r in 1..WU_SIDE_LENGTH {
            let mut area = [0i64; WU_SIDE_LENGTH];
            let mut area_r = [0i64; WU_SIDE_LENGTH];
            let mut area_g = [0i64; WU_SIDE_LENGTH];
            let mut area_b = [0i64; WU_SIDE_LENGTH];
            let mut area2 = [0.0f64; WU_SIDE_LENGTH];

            for g in 1..WU_SIDE_LENGTH {
                let mut line = 0i64;
                let mut line_r = 0i64;
                let mut line_g = 0i64;
                let mut line_b = 0i64;
                let mut line2 = 0.0f64;

                for b in 1..WU_SIDE_LENGTH {
                    let idx = wu_index(r, g, b);
                    line += self.weights[idx];
                    line_r += self.moments_r[idx];
                    line_g += self.moments_g[idx];
                    line_b += self.moments_b[idx];
                    line2 += self.moments[idx];

                    area[b] += line;
                    area_r[b] += line_r;
                    area_g[b] += line_g;
                    area_b[b] += line_b;
                    area2[b] += line2;

                    let prev = wu_index(r - 1, g, b);
                    self.weights[idx] = self.weights[prev] + area[b];
                    self.moments_r[idx] = self.moments_r[prev] + area_r[b];
                    self.moments_g[idx] = self.moments_g[prev] + area_g[b];
                    self.moments_b[idx] = self.moments_b[prev] + area_b[b];
                    self.moments[idx] = self.moments[prev] + area2[b];
                }
            }
        }
    }

    #[inline(always)]
    fn volume_i64(cube: &WuBox, moment: &[i64]) -> i64 {
        moment[wu_index(cube.r1, cube.g1, cube.b1)]
            - moment[wu_index(cube.r1, cube.g1, cube.b0)]
            - moment[wu_index(cube.r1, cube.g0, cube.b1)]
            + moment[wu_index(cube.r1, cube.g0, cube.b0)]
            - moment[wu_index(cube.r0, cube.g1, cube.b1)]
            + moment[wu_index(cube.r0, cube.g1, cube.b0)]
            + moment[wu_index(cube.r0, cube.g0, cube.b1)]
            - moment[wu_index(cube.r0, cube.g0, cube.b0)]
    }

    #[inline(always)]
    fn bottom_i64(cube: &WuBox, dir: Direction, moment: &[i64]) -> i64 {
        match dir {
            Direction::Red => {
                -moment[wu_index(cube.r0, cube.g1, cube.b1)]
                    + moment[wu_index(cube.r0, cube.g1, cube.b0)]
                    + moment[wu_index(cube.r0, cube.g0, cube.b1)]
                    - moment[wu_index(cube.r0, cube.g0, cube.b0)]
            }
            Direction::Green => {
                -moment[wu_index(cube.r1, cube.g0, cube.b1)]
                    + moment[wu_index(cube.r1, cube.g0, cube.b0)]
                    + moment[wu_index(cube.r0, cube.g0, cube.b1)]
                    - moment[wu_index(cube.r0, cube.g0, cube.b0)]
            }
            Direction::Blue => {
                -moment[wu_index(cube.r1, cube.g1, cube.b0)]
                    + moment[wu_index(cube.r1, cube.g0, cube.b0)]
                    + moment[wu_index(cube.r0, cube.g1, cube.b0)]
                    - moment[wu_index(cube.r0, cube.g0, cube.b0)]
            }
        }
    }

    #[inline(always)]
    fn top_i64(cube: &WuBox, dir: Direction, pos: usize, moment: &[i64]) -> i64 {
        match dir {
            Direction::Red => {
                moment[wu_index(pos, cube.g1, cube.b1)]
                    - moment[wu_index(pos, cube.g1, cube.b0)]
                    - moment[wu_index(pos, cube.g0, cube.b1)]
                    + moment[wu_index(pos, cube.g0, cube.b0)]
            }
            Direction::Green => {
                moment[wu_index(cube.r1, pos, cube.b1)]
                    - moment[wu_index(cube.r1, pos, cube.b0)]
                    - moment[wu_index(cube.r0, pos, cube.b1)]
                    + moment[wu_index(cube.r0, pos, cube.b0)]
            }
            Direction::Blue => {
                moment[wu_index(cube.r1, cube.g1, pos)]
                    - moment[wu_index(cube.r1, cube.g0, pos)]
                    - moment[wu_index(cube.r0, cube.g1, pos)]
                    + moment[wu_index(cube.r0, cube.g0, pos)]
            }
        }
    }

    fn variance(&self, cube: &WuBox) -> f64 {
        let dr = Self::volume_i64(cube, &self.moments_r) as f64;
        let dg = Self::volume_i64(cube, &self.moments_g) as f64;
        let db = Self::volume_i64(cube, &self.moments_b) as f64;
        let xx = self.moments[wu_index(cube.r1, cube.g1, cube.b1)]
            - self.moments[wu_index(cube.r1, cube.g1, cube.b0)]
            - self.moments[wu_index(cube.r1, cube.g0, cube.b1)]
            + self.moments[wu_index(cube.r1, cube.g0, cube.b0)]
            - self.moments[wu_index(cube.r0, cube.g1, cube.b1)]
            + self.moments[wu_index(cube.r0, cube.g1, cube.b0)]
            + self.moments[wu_index(cube.r0, cube.g0, cube.b1)]
            - self.moments[wu_index(cube.r0, cube.g0, cube.b0)];
        let hyp = dr * dr + dg * dg + db * db;
        let vol = Self::volume_i64(cube, &self.weights) as f64;
        if vol <= 0.0 {
            0.0
        } else {
            xx - (hyp / vol)
        }
    }

    #[allow(clippy::too_many_arguments)]
    fn maximize(
        &self,
        cube: &WuBox,
        dir: Direction,
        first: usize,
        last: usize,
        whole_r: i64,
        whole_g: i64,
        whole_b: i64,
        whole_w: i64,
    ) -> (Option<usize>, f64) {
        let base_r = Self::bottom_i64(cube, dir, &self.moments_r);
        let base_g = Self::bottom_i64(cube, dir, &self.moments_g);
        let base_b = Self::bottom_i64(cube, dir, &self.moments_b);
        let base_w = Self::bottom_i64(cube, dir, &self.weights);

        let mut max_val = 0.0f64;
        let mut cut: Option<usize> = None;

        for pos in first..last {
            let mut half_r = base_r + Self::top_i64(cube, dir, pos, &self.moments_r);
            let mut half_g = base_g + Self::top_i64(cube, dir, pos, &self.moments_g);
            let mut half_b = base_b + Self::top_i64(cube, dir, pos, &self.moments_b);
            let mut half_w = base_w + Self::top_i64(cube, dir, pos, &self.weights);
            if half_w == 0 {
                continue;
            }

            let mut temp = ((half_r as f64) * (half_r as f64)
                + (half_g as f64) * (half_g as f64)
                + (half_b as f64) * (half_b as f64))
                / (half_w as f64);

            half_r = whole_r - half_r;
            half_g = whole_g - half_g;
            half_b = whole_b - half_b;
            half_w = whole_w - half_w;
            if half_w == 0 {
                continue;
            }

            temp += ((half_r as f64) * (half_r as f64)
                + (half_g as f64) * (half_g as f64)
                + (half_b as f64) * (half_b as f64))
                / (half_w as f64);

            if temp > max_val {
                max_val = temp;
                cut = Some(pos);
            }
        }
        (cut, max_val)
    }

    fn cut(&self, one: &mut WuBox, two: &mut WuBox) -> bool {
        let whole_r = Self::volume_i64(one, &self.moments_r);
        let whole_g = Self::volume_i64(one, &self.moments_g);
        let whole_b = Self::volume_i64(one, &self.moments_b);
        let whole_w = Self::volume_i64(one, &self.weights);

        let (cut_r, max_r) = self.maximize(
            one,
            Direction::Red,
            one.r0 + 1,
            one.r1,
            whole_r,
            whole_g,
            whole_b,
            whole_w,
        );
        let (cut_g, max_g) = self.maximize(
            one,
            Direction::Green,
            one.g0 + 1,
            one.g1,
            whole_r,
            whole_g,
            whole_b,
            whole_w,
        );
        let (cut_b, max_b) = self.maximize(
            one,
            Direction::Blue,
            one.b0 + 1,
            one.b1,
            whole_r,
            whole_g,
            whole_b,
            whole_w,
        );

        let dir = if max_r >= max_g && max_r >= max_b {
            if cut_r.is_none() {
                return false;
            }
            Direction::Red
        } else if max_g >= max_r && max_g >= max_b {
            if cut_g.is_none() {
                return false;
            }
            Direction::Green
        } else {
            if cut_b.is_none() {
                return false;
            }
            Direction::Blue
        };

        two.r1 = one.r1;
        two.g1 = one.g1;
        two.b1 = one.b1;

        match dir {
            Direction::Red => {
                one.r1 = cut_r.unwrap();
                two.r0 = one.r1;
                two.g0 = one.g0;
                two.b0 = one.b0;
            }
            Direction::Green => {
                one.g1 = cut_g.unwrap();
                two.r0 = one.r0;
                two.g0 = one.g1;
                two.b0 = one.b0;
            }
            Direction::Blue => {
                one.b1 = cut_b.unwrap();
                two.r0 = one.r0;
                two.g0 = one.g0;
                two.b0 = one.b1;
            }
        }

        one.vol = (one.r1 - one.r0) * (one.g1 - one.g0) * (one.b1 - one.b0);
        two.vol = (two.r1 - two.r0) * (two.g1 - two.g0) * (two.b1 - two.b0);
        true
    }

    fn quantize(&mut self, color_counts: &[(u32, u32)], max_colors: usize) -> Vec<u32> {
        self.construct_histogram(color_counts);
        self.create_moments();

        let mut cubes = vec![WuBox::default(); max_colors];
        let mut volume_variance = vec![0.0f64; max_colors];
        cubes[0].r1 = WU_MAX_INDEX;
        cubes[0].g1 = WU_MAX_INDEX;
        cubes[0].b1 = WU_MAX_INDEX;

        let mut generated = 1usize;
        let mut next = 0usize;
        let mut i = 1usize;

        while i < max_colors {
            let mut one = cubes[next];
            let mut two = WuBox::default();
            if self.cut(&mut one, &mut two) {
                cubes[next] = one;
                cubes[i] = two;
                volume_variance[next] = if one.vol > 1 { self.variance(&one) } else { 0.0 };
                volume_variance[i] = if two.vol > 1 { self.variance(&two) } else { 0.0 };
                generated = i + 1;
                i += 1;
            } else {
                volume_variance[next] = 0.0;
            }

            next = 0;
            let mut temp = volume_variance[0];
            for (k, &v) in volume_variance.iter().enumerate().take(generated).skip(1) {
                if v > temp {
                    temp = v;
                    next = k;
                }
            }
            if temp <= 0.0 {
                break;
            }
        }

        let mut colors = Vec::with_capacity(generated);
        for cube in cubes.iter().take(generated) {
            let weight = Self::volume_i64(cube, &self.weights);
            if weight > 0 {
                let r = (Self::volume_i64(cube, &self.moments_r) / weight).clamp(0, 255) as u32;
                let g = (Self::volume_i64(cube, &self.moments_g) / weight).clamp(0, 255) as u32;
                let b = (Self::volume_i64(cube, &self.moments_b) / weight).clamp(0, 255) as u32;
                colors.push(0xFF00_0000 | (r << 16) | (g << 8) | b);
            }
        }
        colors
    }
}

// ---------------------------------------------------------------------------
// Stage 2: WSMeans Quantizer (Weighted K-Means in CIE L*a*b*)
// ---------------------------------------------------------------------------

#[cfg(target_arch = "aarch64")]
#[target_feature(enable = "neon")]
unsafe fn find_nearest_cluster_neon(
    point: [f32; 3],
    clusters_l: &[f32],
    clusters_a: &[f32],
    clusters_b: &[f32],
) -> usize {
    use core::arch::aarch64::*;

    let k = clusters_l.len();
    let pl = vdupq_n_f32(point[0]);
    let pa = vdupq_n_f32(point[1]);
    let pb = vdupq_n_f32(point[2]);

    let mut best_idx = 0usize;
    let mut best_dist = f32::INFINITY;
    let mut j = 0usize;

    while j + 4 <= k {
        let dl = vsubq_f32(pl, vld1q_f32(clusters_l.as_ptr().add(j)));
        let da = vsubq_f32(pa, vld1q_f32(clusters_a.as_ptr().add(j)));
        let db = vsubq_f32(pb, vld1q_f32(clusters_b.as_ptr().add(j)));
        let d2 = vfmaq_f32(vfmaq_f32(vmulq_f32(dl, dl), da, da), db, db);

        let min4 = vminvq_f32(d2);
        if min4 < best_dist {
            let mut lanes = [0.0f32; 4];
            vst1q_f32(lanes.as_mut_ptr(), d2);
            for lane in 0..4 {
                if lanes[lane] < best_dist {
                    best_dist = lanes[lane];
                    best_idx = j + lane;
                }
            }
        }
        j += 4;
    }

    while j < k {
        let dl = point[0] - clusters_l[j];
        let da = point[1] - clusters_a[j];
        let db = point[2] - clusters_b[j];
        let d2 = dl * dl + da * da + db * db;
        if d2 < best_dist {
            best_dist = d2;
            best_idx = j;
        }
        j += 1;
    }

    best_idx
}

#[cfg(not(target_arch = "aarch64"))]
#[inline(always)]
fn find_nearest_cluster_scalar(point: [f32; 3], clusters: &[[f32; 3]]) -> usize {
    let mut best_idx = 0usize;
    let mut best_dist = f32::INFINITY;
    for (j, &c) in clusters.iter().enumerate() {
        let d2 = lab_distance_sq(point, c);
        if d2 < best_dist {
            best_dist = d2;
            best_idx = j;
        }
    }
    best_idx
}

fn wsmeans_quantize(
    color_counts: &[(u32, u32)],
    starting_colors: &[u32],
    max_colors: usize,
) -> Vec<(u32, u32)> {
    let n = color_counts.len();
    let k = max_colors
        .min(MAX_PALETTE_COLORS)
        .min(starting_colors.len())
        .min(n);
    if k == 0 {
        return Vec::new();
    }
    let Some(matrix_len) = k.checked_mul(k) else {
        return Vec::new();
    };

    // Flat contiguous arrays: zero per-pixel heap allocations.
    let mut points = Vec::with_capacity(n);
    let mut counts = Vec::with_capacity(n);
    for &(argb, count) in color_counts {
        points.push(argb_to_lab(argb));
        counts.push(count);
    }

    let mut clusters: Vec<[f32; 3]> = starting_colors
        .iter()
        .take(k)
        .map(|&c| argb_to_lab(c))
        .collect();

    let mut cluster_indices = vec![0usize; n];
    let mut cluster_pops = vec![0u32; k];
    let mut sum_l = vec![0.0f64; k];
    let mut sum_a = vec![0.0f64; k];
    let mut sum_b = vec![0.0f64; k];

    // Iteration 0: exact nearest initial assignment to Wu centroids.
    #[cfg(target_arch = "aarch64")]
    {
        let mut cl_l = Vec::with_capacity(k);
        let mut cl_a = Vec::with_capacity(k);
        let mut cl_b = Vec::with_capacity(k);
        for c in &clusters {
            cl_l.push(c[0]);
            cl_a.push(c[1]);
            cl_b.push(c[2]);
        }
        for (i, &pt) in points.iter().enumerate() {
            // SAFETY: NEON is mandatory on all AArch64 targets.
            cluster_indices[i] = unsafe { find_nearest_cluster_neon(pt, &cl_l, &cl_a, &cl_b) };
        }
    }
    #[cfg(not(target_arch = "aarch64"))]
    {
        for (i, &pt) in points.iter().enumerate() {
            cluster_indices[i] = find_nearest_cluster_scalar(pt, &clusters);
        }
    }

    recalculate_centers(
        &points,
        &counts,
        &cluster_indices,
        &mut clusters,
        &mut cluster_pops,
        &mut sum_l,
        &mut sum_a,
        &mut sum_b,
    );

    // Pre-allocated flat matrices for Celebi triangle-inequality pruning.
    let mut dist_matrix = Vec::new();
    let mut index_matrix = Vec::new();
    if dist_matrix.try_reserve_exact(matrix_len).is_err()
        || index_matrix.try_reserve_exact(matrix_len).is_err()
    {
        return Vec::new();
    }
    dist_matrix.resize(matrix_len, 0.0f32);
    index_matrix.resize(matrix_len, 0usize);
    let mut sort_scratch: Vec<(usize, f32)> = Vec::with_capacity(k);

    for _iter in 1..WSMEANS_MAX_ITERATIONS {
        // Compute pairwise squared cluster distances and sorted neighbor indices.
        for i in 0..k {
            dist_matrix[i * k + i] = 0.0;
            for j in (i + 1)..k {
                let d = lab_distance_sq(clusters[i], clusters[j]);
                dist_matrix[i * k + j] = d;
                dist_matrix[j * k + i] = d;
            }
        }

        for i in 0..k {
            sort_scratch.clear();
            let row = &dist_matrix[i * k..(i + 1) * k];
            for (idx, &d) in row.iter().enumerate() {
                sort_scratch.push((idx, d));
            }
            sort_scratch.sort_unstable_by(|a, b| a.1.total_cmp(&b.1));
            let idx_row = &mut index_matrix[i * k..(i + 1) * k];
            for (j, &(idx, _)) in sort_scratch.iter().enumerate() {
                idx_row[j] = idx;
            }
        }

        // Reassign points using triangle inequality bound: d(c_prev, c_t) >= 4 * d(p, c_prev).
        let mut color_moved = false;
        for (i, &pt) in points.iter().enumerate() {
            let prev_idx = cluster_indices[i];
            let prev_dist = lab_distance_sq(pt, clusters[prev_idx]);
            let threshold = 4.0 * prev_dist;

            let mut min_dist = prev_dist;
            let mut new_idx: Option<usize> = None;
            let idx_row = &index_matrix[prev_idx * k..(prev_idx + 1) * k];
            let dist_row = &dist_matrix[prev_idx * k..(prev_idx + 1) * k];

            for &t in idx_row.iter().skip(1) {
                if dist_row[t] >= threshold {
                    break;
                }
                let d = lab_distance_sq(pt, clusters[t]);
                if d < min_dist {
                    min_dist = d;
                    new_idx = Some(t);
                }
            }

            if let Some(best) = new_idx {
                let delta = (min_dist.sqrt() - prev_dist.sqrt()).abs();
                if delta > WSMEANS_MIN_MOVEMENT_DISTANCE {
                    color_moved = true;
                    cluster_indices[i] = best;
                }
            }
        }

        if !color_moved {
            break;
        }

        recalculate_centers(
            &points,
            &counts,
            &cluster_indices,
            &mut clusters,
            &mut cluster_pops,
            &mut sum_l,
            &mut sum_a,
            &mut sum_b,
        );
    }

    // Convert non-empty cluster centroids back to opaque ARGB, merging any identical 8-bit outputs.
    let mut results: Vec<(u32, u32)> = Vec::with_capacity(k);
    for i in 0..k {
        let pop = cluster_pops[i];
        if pop == 0 {
            continue;
        }
        let argb = lab_to_argb(clusters[i]);
        if let Some(existing) = results.iter_mut().find(|(c, _)| *c == argb) {
            existing.1 = existing.1.saturating_add(pop);
        } else {
            results.push((argb, pop));
        }
    }
    results
}

#[allow(clippy::too_many_arguments)]
fn recalculate_centers(
    points: &[[f32; 3]],
    counts: &[u32],
    cluster_indices: &[usize],
    clusters: &mut [[f32; 3]],
    cluster_pops: &mut [u32],
    sum_l: &mut [f64],
    sum_a: &mut [f64],
    sum_b: &mut [f64],
) {
    cluster_pops.fill(0);
    sum_l.fill(0.0);
    sum_a.fill(0.0);
    sum_b.fill(0.0);

    for i in 0..points.len() {
        let c_idx = cluster_indices[i];
        let cnt = counts[i];
        let pt = points[i];
        let cnt_f = cnt as f64;
        cluster_pops[c_idx] = cluster_pops[c_idx].saturating_add(cnt);
        sum_l[c_idx] += (pt[0] as f64) * cnt_f;
        sum_a[c_idx] += (pt[1] as f64) * cnt_f;
        sum_b[c_idx] += (pt[2] as f64) * cnt_f;
    }

    for i in 0..clusters.len() {
        let pop = cluster_pops[i];
        if pop > 0 {
            let inv = 1.0 / (pop as f64);
            clusters[i] = [
                (sum_l[i] * inv) as f32,
                (sum_a[i] * inv) as f32,
                (sum_b[i] * inv) as f32,
            ];
        }
    }
}

// ---------------------------------------------------------------------------
// Top-Level Celebi Quantizer
// ---------------------------------------------------------------------------

pub fn celebi_quantize(pixels: &[u32], max_colors: usize) -> Vec<(u32, u32)> {
    if pixels.is_empty() || max_colors == 0 {
        return Vec::new();
    }

    let color_counts = build_opaque_color_counts(pixels);
    if color_counts.is_empty() {
        return Vec::new();
    }

    // Fast path: fewer or equal unique opaque colors than max_colors.
    if color_counts.len() <= max_colors {
        return color_counts;
    }

    let mut wu = WuQuantizer::new();
    let wu_colors = wu.quantize(&color_counts, max_colors);
    if wu_colors.is_empty() {
        return Vec::new();
    }

    wsmeans_quantize(&color_counts, &wu_colors, max_colors)
}

// ---------------------------------------------------------------------------
// Unit Tests
// ---------------------------------------------------------------------------

#[cfg(test)]
mod tests {
    use super::*;

    fn channel_diff(a: u32, b: u32) -> i32 {
        let dr = (((a >> 16) & 0xFF) as i32 - ((b >> 16) & 0xFF) as i32).abs();
        let dg = (((a >> 8) & 0xFF) as i32 - ((b >> 8) & 0xFF) as i32).abs();
        let db = ((a & 0xFF) as i32 - (b & 0xFF) as i32).abs();
        dr.max(dg).max(db)
    }

    #[test]
    fn test_srgb_lab_roundtrip() {
        let primaries = [
            0xFF00_0000,
            0xFFFF_FFFF,
            0xFFFF_0000,
            0xFF00_FF00,
            0xFF00_00FF,
            0xFFFF_FF00,
            0xFF00_FFFF,
            0xFFFF_00FF,
            0xFF80_8080,
            0xFF12_3456,
            0xFFFE_DCBA,
        ];
        for &c in &primaries {
            let lab = argb_to_lab(c);
            let back = lab_to_argb(lab);
            assert!(
                channel_diff(c, back) <= 1,
                "roundtrip mismatch: {:08X} -> {:?} -> {:08X}",
                c,
                lab,
                back
            );
        }

        // Sweep 1000 sampled colors across the RGB cube.
        for r in (0..=255).step_by(28) {
            for g in (0..=255).step_by(28) {
                for b in (0..=255).step_by(28) {
                    let c = 0xFF00_0000 | (r << 16) | (g << 8) | b;
                    let back = lab_to_argb(argb_to_lab(c));
                    assert!(
                        channel_diff(c, back) <= 1,
                        "grid mismatch: {:08X} -> {:08X}",
                        c,
                        back
                    );
                }
            }
        }
    }

    #[test]
    fn test_solid_color() {
        let pixels = vec![0xFF1E_88E5u32; 112 * 112];
        let res = celebi_quantize(&pixels, 16);
        assert_eq!(res.len(), 1);
        assert_eq!(res[0].0, 0xFF1E_88E5);
        assert_eq!(res[0].1, (112 * 112) as u32);
    }

    #[test]
    fn test_transparent_pixels_only() {
        let pixels = vec![0x00FF_0000u32, 0x7FFF_FF00, 0xFE00_FF00, 0x0000_0000];
        let res = celebi_quantize(&pixels, 16);
        assert!(res.is_empty());
    }

    #[test]
    fn test_mixed_transparent_and_opaque() {
        let mut pixels = Vec::new();
        pixels.extend(std::iter::repeat(0x00FF_0000u32).take(500));
        pixels.extend(std::iter::repeat(0x8000_FF00u32).take(300));
        pixels.extend(std::iter::repeat(0xFFFF_0000u32).take(200));
        pixels.extend(std::iter::repeat(0xFF00_00FFu32).take(100));

        let res = celebi_quantize(&pixels, 16);
        assert_eq!(res.len(), 2);
        let total_pop: u32 = res.iter().map(|&(_, p)| p).sum();
        assert_eq!(total_pop, 300);
        assert!(res.contains(&(0xFFFF_0000, 200)));
        assert!(res.contains(&(0xFF00_00FF, 100)));
    }

    #[test]
    fn test_gradient_bitmap() {
        // 128x128 smooth gradient across R and B with G varying slightly.
        let mut pixels = Vec::with_capacity(128 * 128);
        for y in 0..128u32 {
            for x in 0..128u32 {
                let r = (x * 2).min(255);
                let b = (y * 2).min(255);
                let g = ((x + y) / 2).min(255);
                pixels.push(0xFF00_0000 | (r << 16) | (g << 8) | b);
            }
        }

        let max_colors = 16;
        let res = celebi_quantize(&pixels, max_colors);
        assert!(!res.is_empty() && res.len() <= max_colors);
        let total_pop: u32 = res.iter().map(|&(_, p)| p).sum();
        assert_eq!(total_pop, (128 * 128) as u32);
        // All output colors must be opaque.
        for &(c, p) in &res {
            assert_eq!(c & 0xFF00_0000, 0xFF00_0000);
            assert!(p > 0);
        }
    }

    #[test]
    fn test_multicolor_bitmap_exact_and_reduced() {
        // 6 distinct noisy color regions (> 1000 unique colors total) to exercise Wu + WSMeans.
        let centers: [(u32, u32, u32, usize); 6] = [
            (230, 30, 30, 3000),  // red
            (30, 210, 40, 2500),  // green
            (30, 60, 230, 2000),  // blue
            (240, 220, 30, 1500), // yellow
            (220, 40, 210, 1000), // magenta
            (30, 210, 220, 800),  // cyan
        ];

        let mut pixels = Vec::new();
        for &(cr, cg, cb, count) in &centers {
            for i in 0..count {
                let dr = (i % 7) as i32 - 3;
                let dg = ((i / 7) % 7) as i32 - 3;
                let db = ((i / 49) % 7) as i32 - 3;
                let r = (cr as i32 + dr).clamp(0, 255) as u32;
                let g = (cg as i32 + dg).clamp(0, 255) as u32;
                let b = (cb as i32 + db).clamp(0, 255) as u32;
                pixels.push(0xFF00_0000 | (r << 16) | (g << 8) | b);
            }
        }

        let res = celebi_quantize(&pixels, 6);
        assert_eq!(res.len(), 6);
        let total_pop: u32 = res.iter().map(|&(_, p)| p).sum();
        assert_eq!(total_pop, pixels.len() as u32);

        // Each true center should have a quantized color within 10 RGB units.
        for &(cr, cg, cb, _) in &centers {
            let target = 0xFF00_0000 | (cr << 16) | (cg << 8) | cb;
            let closest = res
                .iter()
                .map(|&(c, _)| channel_diff(c, target))
                .min()
                .unwrap();
            assert!(
                closest <= 10,
                "expected color near {:08X}, closest diff was {} in {:?}",
                target,
                closest,
                res
            );
        }
    }

    #[test]
    fn test_ffi_entrypoint_and_bounds() {
        let pixels = vec![0xFFFF_0000u32, 0xFF00_FF00, 0xFF00_00FF, 0xFFFF_0000];
        let mut out_c = [0u32; 2];
        let mut out_p = [0u32; 2];

        unsafe {
            assert_eq!(
                yasvara_celebi_quantize(
                    std::ptr::null(),
                    4,
                    4,
                    out_c.as_mut_ptr(),
                    out_p.as_mut_ptr(),
                    2
                ),
                0
            );
            assert_eq!(
                yasvara_celebi_quantize(
                    pixels.as_ptr(),
                    0,
                    4,
                    out_c.as_mut_ptr(),
                    out_p.as_mut_ptr(),
                    2
                ),
                0
            );
            // out_cap = 2 limits written entries even when 3 unique colors exist.
            let n = yasvara_celebi_quantize(
                pixels.as_ptr(),
                pixels.len(),
                4,
                out_c.as_mut_ptr(),
                out_p.as_mut_ptr(),
                2,
            );
            assert_eq!(n, 2);
            for i in 0..n {
                assert_eq!(out_c[i] & 0xFF00_0000, 0xFF00_0000);
                assert!(out_p[i] > 0);
            }
        }
    }

    #[test]
    fn test_ffi_max_colors_clamped_and_zero_safe() {
        let mut pixels = Vec::with_capacity(512);
        for i in 0u32..512 {
            let r = (i * 5) & 0xFF;
            let g = (i * 11) & 0xFF;
            let b = (i * 17) & 0xFF;
            pixels.push(0xFF00_0000 | (r << 16) | (g << 8) | b);
        }
        let mut out_c = [0u32; 300];
        let mut out_p = [0u32; 300];

        unsafe {
            assert_eq!(
                yasvara_celebi_quantize(
                    pixels.as_ptr(),
                    pixels.len(),
                    0,
                    out_c.as_mut_ptr(),
                    out_p.as_mut_ptr(),
                    out_c.len(),
                ),
                0
            );

            let n256 = yasvara_celebi_quantize(
                pixels.as_ptr(),
                pixels.len(),
                256,
                out_c.as_mut_ptr(),
                out_p.as_mut_ptr(),
                out_c.len(),
            );
            assert!(n256 > 0 && n256 <= MAX_PALETTE_COLORS);

            // Huge max_colors (32768) must be safely clamped to MAX_PALETTE_COLORS without OOM.
            let n_huge = yasvara_celebi_quantize(
                pixels.as_ptr(),
                pixels.len(),
                32768,
                out_c.as_mut_ptr(),
                out_p.as_mut_ptr(),
                out_c.len(),
            );
            assert!(n_huge > 0 && n_huge <= MAX_PALETTE_COLORS);
        }
    }
}
