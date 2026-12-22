// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

//! Pure `#![no_std]` (`core`-only) Baseline JFIF 4:2:0 JPEG encoder with hand-written
//! AArch64 NEON SIMD (`RGBA_8888 -> YCbCr 4:2:0` + 8x8 Loeffler Integer FDCT + 8x8 transpose).
//!
//! Zero external crates, zero heap allocations, zero `libjpeg` dependency, zero SVE/SVE2.

/// Callback invoked by the streaming encoder to flush compressed JPEG chunks.
pub type WriteFn = unsafe extern "C" fn(ctx: *mut core::ffi::c_void, data: *const u8, len: usize) -> bool;

/// ITU-T T.81 Annex K.1 standard luminance quantization table (natural order).
const STD_LUMA_QUANT: [u8; 64] = [
    16, 11, 10, 16,  24,  40,  51,  61,
    12, 12, 14, 19,  26,  58,  60,  55,
    14, 13, 16, 24,  40,  57,  69,  56,
    14, 17, 22, 29,  51,  87,  80,  62,
    18, 22, 37, 56,  68, 109, 103,  77,
    24, 35, 55, 64,  81, 104, 113,  92,
    49, 64, 78, 87, 103, 121, 120, 101,
    72, 92, 95, 98, 112, 100, 103,  99,
];

/// ITU-T T.81 Annex K.1 standard chrominance quantization table (natural order).
const STD_CHROMA_QUANT: [u8; 64] = [
    17, 18, 24, 47, 99, 99, 99, 99,
    18, 21, 26, 66, 99, 99, 99, 99,
    24, 26, 56, 99, 99, 99, 99, 99,
    47, 66, 99, 99, 99, 99, 99, 99,
    99, 99, 99, 99, 99, 99, 99, 99,
    99, 99, 99, 99, 99, 99, 99, 99,
    99, 99, 99, 99, 99, 99, 99, 99,
    99, 99, 99, 99, 99, 99, 99, 99,
];

/// Zigzag scan order: natural index for each zigzag position `0..64`.
const ZIGZAG: [u8; 64] = [
     0,  1,  8, 16,  9,  2,  3, 10,
    17, 24, 32, 25, 18, 11,  4,  5,
    12, 19, 26, 33, 40, 48, 41, 34,
    27, 20, 13,  6,  7, 14, 21, 28,
    35, 42, 49, 56, 57, 50, 43, 36,
    29, 22, 15, 23, 30, 37, 44, 51,
    58, 59, 52, 45, 38, 31, 39, 46,
    53, 60, 61, 54, 47, 55, 62, 63,
];

// ITU-T T.81 Annex K.3 standard Huffman tables.
const DC_LUMA_BITS: [u8; 16] = [0, 1, 5, 1, 1, 1, 1, 1, 1, 0, 0, 0, 0, 0, 0, 0];
const DC_LUMA_VALS: [u8; 12] = [0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11];

const DC_CHROMA_BITS: [u8; 16] = [0, 3, 1, 1, 1, 1, 1, 1, 1, 1, 1, 0, 0, 0, 0, 0];
const DC_CHROMA_VALS: [u8; 12] = [0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11];

const AC_LUMA_BITS: [u8; 16] = [0, 2, 1, 3, 3, 2, 4, 3, 5, 5, 4, 4, 0, 0, 1, 125];
const AC_LUMA_VALS: [u8; 162] = [
    0x01, 0x02, 0x03, 0x00, 0x04, 0x11, 0x05, 0x12,
    0x21, 0x31, 0x41, 0x06, 0x13, 0x51, 0x61, 0x07,
    0x22, 0x71, 0x14, 0x32, 0x81, 0x91, 0xa1, 0x08,
    0x23, 0x42, 0xb1, 0xc1, 0x15, 0x52, 0xd1, 0xf0,
    0x24, 0x33, 0x62, 0x72, 0x82, 0x09, 0x0a, 0x16,
    0x17, 0x18, 0x19, 0x1a, 0x25, 0x26, 0x27, 0x28,
    0x29, 0x2a, 0x34, 0x35, 0x36, 0x37, 0x38, 0x39,
    0x3a, 0x43, 0x44, 0x45, 0x46, 0x47, 0x48, 0x49,
    0x4a, 0x53, 0x54, 0x55, 0x56, 0x57, 0x58, 0x59,
    0x5a, 0x63, 0x64, 0x65, 0x66, 0x67, 0x68, 0x69,
    0x6a, 0x73, 0x74, 0x75, 0x76, 0x77, 0x78, 0x79,
    0x7a, 0x83, 0x84, 0x85, 0x86, 0x87, 0x88, 0x89,
    0x8a, 0x92, 0x93, 0x94, 0x95, 0x96, 0x97, 0x98,
    0x99, 0x9a, 0xa2, 0xa3, 0xa4, 0xa5, 0xa6, 0xa7,
    0xa8, 0xa9, 0xaa, 0xb2, 0xb3, 0xb4, 0xb5, 0xb6,
    0xb7, 0xb8, 0xb9, 0xba, 0xc2, 0xc3, 0xc4, 0xc5,
    0xc6, 0xc7, 0xc8, 0xc9, 0xca, 0xd2, 0xd3, 0xd4,
    0xd5, 0xd6, 0xd7, 0xd8, 0xd9, 0xda, 0xe1, 0xe2,
    0xe3, 0xe4, 0xe5, 0xe6, 0xe7, 0xe8, 0xe9, 0xea,
    0xf1, 0xf2, 0xf3, 0xf4, 0xf5, 0xf6, 0xf7, 0xf8,
    0xf9, 0xfa,
];

const AC_CHROMA_BITS: [u8; 16] = [0, 2, 1, 2, 4, 4, 3, 4, 7, 5, 4, 4, 0, 1, 2, 119];
const AC_CHROMA_VALS: [u8; 162] = [
    0x00, 0x01, 0x02, 0x03, 0x11, 0x04, 0x05, 0x21,
    0x31, 0x06, 0x12, 0x41, 0x51, 0x07, 0x61, 0x71,
    0x13, 0x22, 0x32, 0x81, 0x08, 0x14, 0x42, 0x91,
    0xa1, 0xb1, 0xc1, 0x09, 0x23, 0x33, 0x52, 0xf0,
    0x15, 0x62, 0x72, 0xd1, 0x0a, 0x16, 0x24, 0x34,
    0xe1, 0x25, 0xf1, 0x17, 0x18, 0x19, 0x1a, 0x26,
    0x27, 0x28, 0x29, 0x2a, 0x35, 0x36, 0x37, 0x38,
    0x39, 0x3a, 0x43, 0x44, 0x45, 0x46, 0x47, 0x48,
    0x49, 0x4a, 0x53, 0x54, 0x55, 0x56, 0x57, 0x58,
    0x59, 0x5a, 0x63, 0x64, 0x65, 0x66, 0x67, 0x68,
    0x69, 0x6a, 0x73, 0x74, 0x75, 0x76, 0x77, 0x78,
    0x79, 0x7a, 0x82, 0x83, 0x84, 0x85, 0x86, 0x87,
    0x88, 0x89, 0x8a, 0x92, 0x93, 0x94, 0x95, 0x96,
    0x97, 0x98, 0x99, 0x9a, 0xa2, 0xa3, 0xa4, 0xa5,
    0xa6, 0xa7, 0xa8, 0xa9, 0xaa, 0xb2, 0xb3, 0xb4,
    0xb5, 0xb6, 0xb7, 0xb8, 0xb9, 0xba, 0xc2, 0xc3,
    0xc4, 0xc5, 0xc6, 0xc7, 0xc8, 0xc9, 0xca, 0xd2,
    0xd3, 0xd4, 0xd5, 0xd6, 0xd7, 0xd8, 0xd9, 0xda,
    0xe2, 0xe3, 0xe4, 0xe5, 0xe6, 0xe7, 0xe8, 0xe9,
    0xea, 0xf2, 0xf3, 0xf4, 0xf5, 0xf6, 0xf7, 0xf8,
    0xf9, 0xfa,
];

#[derive(Clone, Copy)]
struct HuffCode {
    code: u16,
    len: u8,
}

#[derive(Clone, Copy)]
struct HuffTable {
    entries: [HuffCode; 256],
}

impl HuffTable {
    const fn build(bits: &[u8; 16], vals: &[u8]) -> Self {
        let mut entries = [HuffCode { code: 0, len: 0 }; 256];
        let mut code: u32 = 0;
        let mut idx: usize = 0;
        let mut bit_len: usize = 0;
        while bit_len < 16 {
            let count = bits[bit_len] as usize;
            let mut j = 0;
            while j < count {
                let sym = vals[idx] as usize;
                entries[sym] = HuffCode {
                    code: code as u16,
                    len: (bit_len + 1) as u8,
                };
                code += 1;
                idx += 1;
                j += 1;
            }
            code <<= 1;
            bit_len += 1;
        }
        Self { entries }
    }
}

const HUFF_DC_LUMA: HuffTable = HuffTable::build(&DC_LUMA_BITS, &DC_LUMA_VALS);
const HUFF_DC_CHROMA: HuffTable = HuffTable::build(&DC_CHROMA_BITS, &DC_CHROMA_VALS);
const HUFF_AC_LUMA: HuffTable = HuffTable::build(&AC_LUMA_BITS, &AC_LUMA_VALS);
const HUFF_AC_CHROMA: HuffTable = HuffTable::build(&AC_CHROMA_BITS, &AC_CHROMA_VALS);

struct QuantTable {
    q_zz: [u8; 64],
    /// Reciprocal multipliers in Q20 for `round(val / (8 * q))` without division.
    recip_q20: [u32; 64],
    half_q: [i32; 64],
}

impl QuantTable {
    fn from_quality(base: &[u8; 64], quality: i32) -> Self {
        let q = quality.clamp(1, 100);
        let scale = if q < 50 { 5000 / q } else { 200 - q * 2 };
        let mut q_zz = [1u8; 64];
        let mut recip_q20 = [0u32; 64];
        let mut half_q = [0i32; 64];

        for zz in 0..64 {
            let nat = ZIGZAG[zz] as usize;
            let v = (((base[nat] as i32) * scale + 50) / 100).clamp(1, 255) as u8;
            q_zz[zz] = v;
            let div = (v as u32) * 8;
            // Ceiling reciprocal so `((abs_val + half) * recip) >> 20` is exact for |val| < 16384.
            recip_q20[nat] = ((1u64 << 20) + (div as u64) - 1) as u32 / div;
            half_q[nat] = (div >> 1) as i32;
        }
        Self { q_zz, recip_q20, half_q }
    }
}

struct BitWriter {
    write_fn: WriteFn,
    ctx: *mut core::ffi::c_void,
    buf: [u8; 32768],
    pos: usize,
    bit_buf: u64,
    bit_cnt: u32,
    ok: bool,
}

impl BitWriter {
    fn new(write_fn: WriteFn, ctx: *mut core::ffi::c_void) -> Self {
        Self {
            write_fn,
            ctx,
            buf: [0u8; 32768],
            pos: 0,
            bit_buf: 0,
            bit_cnt: 0,
            ok: true,
        }
    }

    #[inline(never)]
    fn flush_buf(&mut self) {
        if self.pos > 0 && self.ok {
            // SAFETY: callback contract guaranteed by FFI caller.
            self.ok = unsafe { (self.write_fn)(self.ctx, self.buf.as_ptr(), self.pos) };
            self.pos = 0;
        }
    }

    #[inline(always)]
    fn put_byte(&mut self, b: u8) {
        if self.pos >= self.buf.len() {
            self.flush_buf();
        }
        self.buf[self.pos] = b;
        self.pos += 1;
    }

    fn put_slice(&mut self, data: &[u8]) {
        for &b in data {
            self.put_byte(b);
        }
    }

    #[inline(always)]
    fn put_bits(&mut self, bits: u32, count: u32) {
        self.bit_buf = (self.bit_buf << count) | ((bits as u64) & ((1u64 << count) - 1));
        self.bit_cnt += count;
        while self.bit_cnt >= 8 {
            self.bit_cnt -= 8;
            let byte = ((self.bit_buf >> self.bit_cnt) & 0xFF) as u8;
            self.put_byte(byte);
            if byte == 0xFF {
                self.put_byte(0x00);
            }
        }
    }

    fn flush_bits(&mut self) {
        if self.bit_cnt > 0 {
            let pad = 8 - self.bit_cnt;
            self.put_bits((1u32 << pad) - 1, pad);
        }
    }

    fn write_headers(&mut self, width: u16, height: u16, luma_q: &QuantTable, chroma_q: &QuantTable) {
        // SOI + APP0 (JFIF 1.01)
        self.put_slice(&[
            0xFF, 0xD8,
            0xFF, 0xE0, 0x00, 0x10,
            b'J', b'F', b'I', b'F', 0x00,
            0x01, 0x01, 0x00, 0x00, 0x01, 0x00, 0x01, 0x00, 0x00,
        ]);
        // DQT 0 (Luma)
        self.put_slice(&[0xFF, 0xDB, 0x00, 0x43, 0x00]);
        self.put_slice(&luma_q.q_zz);
        // DQT 1 (Chroma)
        self.put_slice(&[0xFF, 0xDB, 0x00, 0x43, 0x01]);
        self.put_slice(&chroma_q.q_zz);
        // SOF0 (Baseline DCT, 8-bit, 3 components: Y=2x2, Cb=1x1, Cr=1x1)
        self.put_slice(&[
            0xFF, 0xC0, 0x00, 0x11, 0x08,
            (height >> 8) as u8, (height & 0xFF) as u8,
            (width >> 8) as u8, (width & 0xFF) as u8,
            0x03,
            0x01, 0x22, 0x00,
            0x02, 0x11, 0x01,
            0x03, 0x11, 0x01,
        ]);
        // DHT DC0, AC0, DC1, AC1
        self.write_dht(0x00, &DC_LUMA_BITS, &DC_LUMA_VALS);
        self.write_dht(0x10, &AC_LUMA_BITS, &AC_LUMA_VALS);
        self.write_dht(0x01, &DC_CHROMA_BITS, &DC_CHROMA_VALS);
        self.write_dht(0x11, &AC_CHROMA_BITS, &AC_CHROMA_VALS);
        // SOS
        self.put_slice(&[
            0xFF, 0xDA, 0x00, 0x0C, 0x03,
            0x01, 0x00,
            0x02, 0x11,
            0x03, 0x11,
            0x00, 0x3F, 0x00,
        ]);
    }

    fn write_dht(&mut self, class_id: u8, bits: &[u8; 16], vals: &[u8]) {
        let len = (2 + 1 + 16 + vals.len()) as u16;
        self.put_slice(&[0xFF, 0xC4, (len >> 8) as u8, (len & 0xFF) as u8, class_id]);
        self.put_slice(bits);
        self.put_slice(vals);
    }

    fn finish(mut self) -> bool {
        self.flush_bits();
        self.put_slice(&[0xFF, 0xD9]); // EOI
        self.flush_buf();
        self.ok
    }
}

/// Computes Huffman magnitude category (0..=11) using hardware `clz`.
#[inline(always)]
fn bit_size(abs_val: u32) -> u32 {
    32 - abs_val.leading_zeros()
}

/// 8x8 Loeffler exact integer FDCT (scaled by 8x, matching ITU-T T.81 / IJG `jfdctint`).
/// On AArch64: runs all 8 rows in parallel in NEON `int32x4_t`, transposes 8x8 in NEON,
/// and runs all 8 columns in parallel in NEON.
#[cfg(target_arch = "aarch64")]
fn fdct_8x8(block: &mut [i32; 64]) {
    use core::arch::aarch64::*;

    #[inline(always)]
    unsafe fn butterfly_4(
        mut d0: int32x4_t, mut d1: int32x4_t, mut d2: int32x4_t, mut d3: int32x4_t,
        mut d4: int32x4_t, mut d5: int32x4_t, mut d6: int32x4_t, mut d7: int32x4_t,
        is_pass2: bool,
    ) -> [int32x4_t; 8] {
        let tmp0 = vaddq_s32(d0, d7);
        let tmp7 = vsubq_s32(d0, d7);
        let tmp1 = vaddq_s32(d1, d6);
        let tmp6 = vsubq_s32(d1, d6);
        let tmp2 = vaddq_s32(d2, d5);
        let tmp5 = vsubq_s32(d2, d5);
        let tmp3 = vaddq_s32(d3, d4);
        let tmp4 = vsubq_s32(d3, d4);

        let tmp10 = vaddq_s32(tmp0, tmp3);
        let tmp13 = vsubq_s32(tmp0, tmp3);
        let tmp11 = vaddq_s32(tmp1, tmp2);
        let tmp12 = vsubq_s32(tmp1, tmp2);

        if is_pass2 {
            d0 = vrshrq_n_s32::<2>(vaddq_s32(tmp10, tmp11));
            d4 = vrshrq_n_s32::<2>(vsubq_s32(tmp10, tmp11));
        } else {
            d0 = vshlq_n_s32::<2>(vaddq_s32(tmp10, tmp11));
            d4 = vshlq_n_s32::<2>(vsubq_s32(tmp10, tmp11));
        }

        let z1_e = vmulq_n_s32(vaddq_s32(tmp12, tmp13), 4433);
        let raw2 = vmlaq_n_s32(z1_e, tmp13, 6270);
        let raw6 = vmlaq_n_s32(z1_e, tmp12, -15137);

        let z1 = vaddq_s32(tmp4, tmp7);
        let z2 = vaddq_s32(tmp5, tmp6);
        let z3 = vaddq_s32(tmp4, tmp6);
        let z4 = vaddq_s32(tmp5, tmp7);
        let z5 = vmulq_n_s32(vaddq_s32(z3, z4), 9633);

        let t4 = vmulq_n_s32(tmp4, 2446);
        let t5 = vmulq_n_s32(tmp5, 16819);
        let t6 = vmulq_n_s32(tmp6, 25172);
        let t7 = vmulq_n_s32(tmp7, 12299);

        let z1m = vmulq_n_s32(z1, -7373);
        let z2m = vmulq_n_s32(z2, -20995);
        let z3m = vmlaq_n_s32(z5, z3, -16069);
        let z4m = vmlaq_n_s32(z5, z4, -3196);

        let raw7 = vaddq_s32(vaddq_s32(t4, z1m), z3m);
        let raw5 = vaddq_s32(vaddq_s32(t5, z2m), z4m);
        let raw3 = vaddq_s32(vaddq_s32(t6, z2m), z3m);
        let raw1 = vaddq_s32(vaddq_s32(t7, z1m), z4m);

        if is_pass2 {
            d2 = vrshrq_n_s32::<15>(raw2);
            d6 = vrshrq_n_s32::<15>(raw6);
            d7 = vrshrq_n_s32::<15>(raw7);
            d5 = vrshrq_n_s32::<15>(raw5);
            d3 = vrshrq_n_s32::<15>(raw3);
            d1 = vrshrq_n_s32::<15>(raw1);
        } else {
            d2 = vrshrq_n_s32::<11>(raw2);
            d6 = vrshrq_n_s32::<11>(raw6);
            d7 = vrshrq_n_s32::<11>(raw7);
            d5 = vrshrq_n_s32::<11>(raw5);
            d3 = vrshrq_n_s32::<11>(raw3);
            d1 = vrshrq_n_s32::<11>(raw1);
        }
        [d0, d1, d2, d3, d4, d5, d6, d7]
    }

    #[inline(always)]
    unsafe fn transpose_4x4(
        r0: int32x4_t, r1: int32x4_t, r2: int32x4_t, r3: int32x4_t,
    ) -> (int32x4_t, int32x4_t, int32x4_t, int32x4_t) {
        let t0 = vtrn1q_s32(r0, r1);
        let t1 = vtrn2q_s32(r0, r1);
        let t2 = vtrn1q_s32(r2, r3);
        let t3 = vtrn2q_s32(r2, r3);
        (
            vreinterpretq_s32_s64(vtrn1q_s64(vreinterpretq_s64_s32(t0), vreinterpretq_s64_s32(t2))),
            vreinterpretq_s32_s64(vtrn1q_s64(vreinterpretq_s64_s32(t1), vreinterpretq_s64_s32(t3))),
            vreinterpretq_s32_s64(vtrn2q_s64(vreinterpretq_s64_s32(t0), vreinterpretq_s64_s32(t2))),
            vreinterpretq_s32_s64(vtrn2q_s64(vreinterpretq_s64_s32(t1), vreinterpretq_s64_s32(t3))),
        )
    }

    // SAFETY: `block` has length 64 (`8x8` i32s); NEON is mandatory on AArch64.
    unsafe {
        let p = block.as_mut_ptr();
        // Load 8x8 block as two 8x4 halves (left cols 0..4, right cols 4..8).
        let l = [
            vld1q_s32(p),      vld1q_s32(p.add(8)),  vld1q_s32(p.add(16)), vld1q_s32(p.add(24)),
            vld1q_s32(p.add(32)), vld1q_s32(p.add(40)), vld1q_s32(p.add(48)), vld1q_s32(p.add(56)),
        ];
        let r = [
            vld1q_s32(p.add(4)),  vld1q_s32(p.add(12)), vld1q_s32(p.add(20)), vld1q_s32(p.add(28)),
            vld1q_s32(p.add(36)), vld1q_s32(p.add(44)), vld1q_s32(p.add(52)), vld1q_s32(p.add(60)),
        ];

        // Transpose 8x8 so columns become rows, then run Pass 1 across all 8 original rows in parallel.
        let (tl0, tl1, tl2, tl3) = transpose_4x4(l[0], l[1], l[2], l[3]);
        let (bl0, bl1, bl2, bl3) = transpose_4x4(l[4], l[5], l[6], l[7]);
        let (tr0, tr1, tr2, tr3) = transpose_4x4(r[0], r[1], r[2], r[3]);
        let (br0, br1, br2, br3) = transpose_4x4(r[4], r[5], r[6], r[7]);

        // Rows 0..4 (top 4 rows):
        let p1_top = butterfly_4(tl0, tl1, tl2, tl3, tr0, tr1, tr2, tr3, false);
        // Rows 4..8 (bottom 4 rows):
        let p1_bot = butterfly_4(bl0, bl1, bl2, bl3, br0, br1, br2, br3, false);

        // Transpose back so columns 0..8 are vectors of length 8 (top 4 + bottom 4).
        let (c0l, c1l, c2l, c3l) = transpose_4x4(p1_top[0], p1_top[1], p1_top[2], p1_top[3]);
        let (c0r, c1r, c2r, c3r) = transpose_4x4(p1_top[4], p1_top[5], p1_top[6], p1_top[7]);
        let (c4l, c5l, c6l, c7l) = transpose_4x4(p1_bot[0], p1_bot[1], p1_bot[2], p1_bot[3]);
        let (c4r, c5r, c6r, c7r) = transpose_4x4(p1_bot[4], p1_bot[5], p1_bot[6], p1_bot[7]);

        // Pass 2: columns 0..4 and columns 4..8 in parallel!
        let p2_l = butterfly_4(c0l, c1l, c2l, c3l, c4l, c5l, c6l, c7l, true);
        let p2_r = butterfly_4(c0r, c1r, c2r, c3r, c4r, c5r, c6r, c7r, true);

        for row in 0..8 {
            vst1q_s32(p.add(row * 8), p2_l[row]);
            vst1q_s32(p.add(row * 8 + 4), p2_r[row]);
        }
    }
}

#[cfg(not(target_arch = "aarch64"))]
fn fdct_8x8(block: &mut [i32; 64]) {
    // Pass 1: rows
    for row in 0..8 {
        let o = row * 8;
        let tmp0 = block[o] + block[o + 7];
        let tmp7 = block[o] - block[o + 7];
        let tmp1 = block[o + 1] + block[o + 6];
        let tmp6 = block[o + 1] - block[o + 6];
        let tmp2 = block[o + 2] + block[o + 5];
        let tmp5 = block[o + 2] - block[o + 5];
        let tmp3 = block[o + 3] + block[o + 4];
        let tmp4 = block[o + 3] - block[o + 4];

        let tmp10 = tmp0 + tmp3;
        let tmp13 = tmp0 - tmp3;
        let tmp11 = tmp1 + tmp2;
        let tmp12 = tmp1 - tmp2;

        block[o] = (tmp10 + tmp11) << 2;
        block[o + 4] = (tmp10 - tmp11) << 2;

        let z1 = (tmp12 + tmp13) * 4433;
        block[o + 2] = (z1 + tmp13 * 6270 + (1 << 10)) >> 11;
        block[o + 6] = (z1 - tmp12 * 15137 + (1 << 10)) >> 11;

        let z1 = tmp4 + tmp7;
        let z2 = tmp5 + tmp6;
        let z3 = tmp4 + tmp6;
        let z4 = tmp5 + tmp7;
        let z5 = (z3 + z4) * 9633;

        let t4 = tmp4 * 2446;
        let t5 = tmp5 * 16819;
        let t6 = tmp6 * 25172;
        let t7 = tmp7 * 12299;
        let z1m = z1 * -7373;
        let z2m = z2 * -20995;
        let z3m = z3 * -16069 + z5;
        let z4m = z4 * -3196 + z5;

        block[o + 7] = (t4 + z1m + z3m + (1 << 10)) >> 11;
        block[o + 5] = (t5 + z2m + z4m + (1 << 10)) >> 11;
        block[o + 3] = (t6 + z2m + z3m + (1 << 10)) >> 11;
        block[o + 1] = (t7 + z1m + z4m + (1 << 10)) >> 11;
    }

    // Pass 2: columns
    for col in 0..8 {
        let tmp0 = block[col] + block[col + 56];
        let tmp7 = block[col] - block[col + 56];
        let tmp1 = block[col + 8] + block[col + 48];
        let tmp6 = block[col + 8] - block[col + 48];
        let tmp2 = block[col + 16] + block[col + 40];
        let tmp5 = block[col + 16] - block[col + 40];
        let tmp3 = block[col + 24] + block[col + 32];
        let tmp4 = block[col + 24] - block[col + 32];

        let tmp10 = tmp0 + tmp3;
        let tmp13 = tmp0 - tmp3;
        let tmp11 = tmp1 + tmp2;
        let tmp12 = tmp1 - tmp2;

        block[col] = (tmp10 + tmp11 + 2) >> 2;
        block[col + 32] = (tmp10 - tmp11 + 2) >> 2;

        let z1 = (tmp12 + tmp13) * 4433;
        block[col + 16] = (z1 + tmp13 * 6270 + (1 << 14)) >> 15;
        block[col + 48] = (z1 - tmp12 * 15137 + (1 << 14)) >> 15;

        let z1 = tmp4 + tmp7;
        let z2 = tmp5 + tmp6;
        let z3 = tmp4 + tmp6;
        let z4 = tmp5 + tmp7;
        let z5 = (z3 + z4) * 9633;

        let t4 = tmp4 * 2446;
        let t5 = tmp5 * 16819;
        let t6 = tmp6 * 25172;
        let t7 = tmp7 * 12299;
        let z1m = z1 * -7373;
        let z2m = z2 * -20995;
        let z3m = z3 * -16069 + z5;
        let z4m = z4 * -3196 + z5;

        block[col + 56] = (t4 + z1m + z3m + (1 << 14)) >> 15;
        block[col + 40] = (t5 + z2m + z4m + (1 << 14)) >> 15;
        block[col + 24] = (t6 + z2m + z3m + (1 << 14)) >> 15;
        block[col + 8] = (t7 + z1m + z4m + (1 << 14)) >> 15;
    }
}

#[inline(always)]
fn quantize_coeff(val: i32, half: i32, recip_q20: u32) -> i32 {
    if val >= 0 {
        (((val + half) as u64 * recip_q20 as u64) >> 20) as i32
    } else {
        -(((((-val) + half) as u64 * recip_q20 as u64) >> 20) as i32)
    }
}

fn encode_block(
    bw: &mut BitWriter,
    block: &mut [i32; 64],
    qt: &QuantTable,
    dc_huff: &HuffTable,
    ac_huff: &HuffTable,
    prev_dc: &mut i32,
) {
    fdct_8x8(block);

    // DC coefficient
    let dc = quantize_coeff(block[0], qt.half_q[0], qt.recip_q20[0]);
    let diff = dc - *prev_dc;
    *prev_dc = dc;

    if diff == 0 {
        let h = dc_huff.entries[0];
        bw.put_bits(h.code as u32, h.len as u32);
    } else {
        let abs_d = diff.unsigned_abs();
        let nbits = bit_size(abs_d);
        let h = dc_huff.entries[nbits as usize];
        bw.put_bits(h.code as u32, h.len as u32);
        let val = if diff > 0 { diff as u32 } else { (diff - 1) as u32 };
        bw.put_bits(val, nbits);
    }

    // AC coefficients in zigzag order
    let mut zero_run: u32 = 0;
    for &nat_u8 in &ZIGZAG[1..] {
        let nat = nat_u8 as usize;
        let ac = quantize_coeff(block[nat], qt.half_q[nat], qt.recip_q20[nat]);
        if ac == 0 {
            zero_run += 1;
        } else {
            while zero_run >= 16 {
                let zrl = ac_huff.entries[0xF0];
                bw.put_bits(zrl.code as u32, zrl.len as u32);
                zero_run -= 16;
            }
            let abs_a = ac.unsigned_abs();
            let nbits = bit_size(abs_a);
            let sym = ((zero_run << 4) | nbits) as usize;
            let h = ac_huff.entries[sym];
            bw.put_bits(h.code as u32, h.len as u32);
            let val = if ac > 0 { ac as u32 } else { (ac - 1) as u32 };
            bw.put_bits(val, nbits);
            zero_run = 0;
        }
    }
    if zero_run > 0 {
        let eob = ac_huff.entries[0x00];
        bw.put_bits(eob.code as u32, eob.len as u32);
    }
}

#[inline(always)]
fn rgb_to_ycbcr_centered(r: i32, g: i32, b: i32) -> (i32, i32, i32) {
    let y = ((77 * r + 150 * g + 29 * b + 128) >> 8) - 128;
    let cb = (-43 * r - 85 * g + 128 * b + 128) >> 8;
    let cr = (128 * r - 107 * g - 21 * b + 128) >> 8;
    (y, cb, cr)
}

/// Fused hand-written AArch64 NEON conversion of one 16-pixel RGBA_8888 row into
/// centered Y (`[-128, 127]`), Cb, Cr (`[-128, 127]`) for fast 4:2:0 MCU extraction.
#[cfg(target_arch = "aarch64")]
#[inline(always)]
unsafe fn rgba16_to_ycbcr_neon(
    src_rgba: *const u8,
    y_out: &mut [i32; 16],
    cb_out: &mut [i16; 16],
    cr_out: &mut [i16; 16],
) {
    use core::arch::aarch64::*;

    let p = vld4q_u8(src_rgba);
    let r_lo = vget_low_u8(p.0);
    let r_hi = vget_high_u8(p.0);
    let g_lo = vget_low_u8(p.1);
    let g_hi = vget_high_u8(p.1);
    let b_lo = vget_low_u8(p.2);
    let b_hi = vget_high_u8(p.2);

    let c77 = vdup_n_u8(77);
    let c150 = vdup_n_u8(150);
    let c29 = vdup_n_u8(29);
    let c43 = vdup_n_u8(43);
    let c85 = vdup_n_u8(85);
    let c128 = vdup_n_u8(128);
    let c107 = vdup_n_u8(107);
    let c21 = vdup_n_u8(21);
    let bias128 = vdupq_n_s32(128);

    // Y = ((77*R + 150*G + 29*B + 128) >> 8) - 128
    let y0 = vrshrn_n_u16::<8>(vmlal_u8(vmlal_u8(vmull_u8(r_lo, c77), g_lo, c150), b_lo, c29));
    let y1 = vrshrn_n_u16::<8>(vmlal_u8(vmlal_u8(vmull_u8(r_hi, c77), g_hi, c150), b_hi, c29));
    let y0_16 = vreinterpretq_s16_u16(vmovl_u8(y0));
    let y1_16 = vreinterpretq_s16_u16(vmovl_u8(y1));

    vst1q_s32(y_out.as_mut_ptr(), vsubq_s32(vmovl_s16(vget_low_s16(y0_16)), bias128));
    vst1q_s32(y_out.as_mut_ptr().add(4), vsubq_s32(vmovl_s16(vget_high_s16(y0_16)), bias128));
    vst1q_s32(y_out.as_mut_ptr().add(8), vsubq_s32(vmovl_s16(vget_low_s16(y1_16)), bias128));
    vst1q_s32(y_out.as_mut_ptr().add(12), vsubq_s32(vmovl_s16(vget_high_s16(y1_16)), bias128));

    // Cb = (128*B - 43*R - 85*G + 128) >> 8
    let cb0_pos = vreinterpretq_s16_u16(vmull_u8(b_lo, c128));
    let cb0_neg = vreinterpretq_s16_u16(vmlal_u8(vmull_u8(r_lo, c43), g_lo, c85));
    let cb0 = vrshrq_n_s16::<8>(vsubq_s16(cb0_pos, cb0_neg));

    let cb1_pos = vreinterpretq_s16_u16(vmull_u8(b_hi, c128));
    let cb1_neg = vreinterpretq_s16_u16(vmlal_u8(vmull_u8(r_hi, c43), g_hi, c85));
    let cb1 = vrshrq_n_s16::<8>(vsubq_s16(cb1_pos, cb1_neg));

    vst1q_s16(cb_out.as_mut_ptr(), cb0);
    vst1q_s16(cb_out.as_mut_ptr().add(8), cb1);

    // Cr = (128*R - 107*G - 21*B + 128) >> 8
    let cr0_pos = vreinterpretq_s16_u16(vmull_u8(r_lo, c128));
    let cr0_neg = vreinterpretq_s16_u16(vmlal_u8(vmull_u8(g_lo, c107), b_lo, c21));
    let cr0 = vrshrq_n_s16::<8>(vsubq_s16(cr0_pos, cr0_neg));

    let cr1_pos = vreinterpretq_s16_u16(vmull_u8(r_hi, c128));
    let cr1_neg = vreinterpretq_s16_u16(vmlal_u8(vmull_u8(g_hi, c107), b_hi, c21));
    let cr1 = vrshrq_n_s16::<8>(vsubq_s16(cr1_pos, cr1_neg));

    vst1q_s16(cr_out.as_mut_ptr(), cr0);
    vst1q_s16(cr_out.as_mut_ptr().add(8), cr1);
}

/// Encodes a strided `RGBA_8888` / `RGBX_8888` image directly to baseline JFIF 4:2:0 JPEG.
/// Zero heap allocations; streams compressed bytes via `write_fn`.
pub fn encode_jpeg_rgba8888(
    src_rgba: &[u8],
    width: usize,
    height: usize,
    stride_pixels: usize,
    quality: i32,
    write_fn: WriteFn,
    ctx: *mut core::ffi::c_void,
) -> bool {
    if width == 0 || height == 0 || width > 65535 || height > 65535 || stride_pixels < width {
        return false;
    }
    let stride_bytes = stride_pixels * 4;
    if src_rgba.len() < (height - 1) * stride_bytes + width * 4 {
        return false;
    }

    let luma_q = QuantTable::from_quality(&STD_LUMA_QUANT, quality);
    let chroma_q = QuantTable::from_quality(&STD_CHROMA_QUANT, quality);
    let mut bw = BitWriter::new(write_fn, ctx);
    bw.write_headers(width as u16, height as u16, &luma_q, &chroma_q);

    let mut prev_dc_y = 0i32;
    let mut prev_dc_cb = 0i32;
    let mut prev_dc_cr = 0i32;

    let mut y_blocks = [[0i32; 64]; 4];
    let mut cb_block = [0i32; 64];
    let mut cr_block = [0i32; 64];

    let mut my = 0usize;
    while my < height {
        let mut mx = 0usize;
        while mx < width {
            let full_x = mx + 16 <= width;
            let mut cb_row0 = [0i16; 16];
            let mut cr_row0 = [0i16; 16];
            let mut cb_row1 = [0i16; 16];
            let mut cr_row1 = [0i16; 16];

            for dy_pair in 0..8 {
                let sy0 = (my + dy_pair * 2).min(height - 1);
                let sy1 = (my + dy_pair * 2 + 1).min(height - 1);
                let mut y_row0 = [0i32; 16];
                let mut y_row1 = [0i32; 16];

                if full_x {
                    #[cfg(target_arch = "aarch64")]
                    // SAFETY: `mx + 16 <= width` and `sy0, sy1 < height` guarantee 64 readable bytes.
                    unsafe {
                        let p0 = src_rgba.as_ptr().add(sy0 * stride_bytes + mx * 4);
                        let p1 = src_rgba.as_ptr().add(sy1 * stride_bytes + mx * 4);
                        rgba16_to_ycbcr_neon(p0, &mut y_row0, &mut cb_row0, &mut cr_row0);
                        rgba16_to_ycbcr_neon(p1, &mut y_row1, &mut cb_row1, &mut cr_row1);
                    }
                    #[cfg(not(target_arch = "aarch64"))]
                    {
                        for dx in 0..16 {
                            let o0 = sy0 * stride_bytes + (mx + dx) * 4;
                            let (y0, cb0, cr0) = rgb_to_ycbcr_centered(
                                src_rgba[o0] as i32, src_rgba[o0 + 1] as i32, src_rgba[o0 + 2] as i32,
                            );
                            y_row0[dx] = y0;
                            cb_row0[dx] = cb0 as i16;
                            cr_row0[dx] = cr0 as i16;

                            let o1 = sy1 * stride_bytes + (mx + dx) * 4;
                            let (y1, cb1, cr1) = rgb_to_ycbcr_centered(
                                src_rgba[o1] as i32, src_rgba[o1 + 1] as i32, src_rgba[o1 + 2] as i32,
                            );
                            y_row1[dx] = y1;
                            cb_row1[dx] = cb1 as i16;
                            cr_row1[dx] = cr1 as i16;
                        }
                    }
                } else {
                    for dx in 0..16 {
                        let sx = (mx + dx).min(width - 1);
                        let o0 = sy0 * stride_bytes + sx * 4;
                        let (y0, cb0, cr0) = rgb_to_ycbcr_centered(
                            src_rgba[o0] as i32, src_rgba[o0 + 1] as i32, src_rgba[o0 + 2] as i32,
                        );
                        y_row0[dx] = y0;
                        cb_row0[dx] = cb0 as i16;
                        cr_row0[dx] = cr0 as i16;

                        let o1 = sy1 * stride_bytes + sx * 4;
                        let (y1, cb1, cr1) = rgb_to_ycbcr_centered(
                            src_rgba[o1] as i32, src_rgba[o1 + 1] as i32, src_rgba[o1 + 2] as i32,
                        );
                        y_row1[dx] = y1;
                        cb_row1[dx] = cb1 as i16;
                        cr_row1[dx] = cr1 as i16;
                    }
                }

                // Scatter 2 rows of Y into the 4 8x8 luminance blocks (TL=0, TR=1, BL=2, BR=3).
                let blk_row_base = if dy_pair < 4 { 0 } else { 2 };
                let r0_in_blk = (dy_pair & 3) * 2;
                let r1_in_blk = r0_in_blk + 1;
                y_blocks[blk_row_base][r0_in_blk * 8..r0_in_blk * 8 + 8].copy_from_slice(&y_row0[0..8]);
                y_blocks[blk_row_base + 1][r0_in_blk * 8..r0_in_blk * 8 + 8].copy_from_slice(&y_row0[8..16]);
                y_blocks[blk_row_base][r1_in_blk * 8..r1_in_blk * 8 + 8].copy_from_slice(&y_row1[0..8]);
                y_blocks[blk_row_base + 1][r1_in_blk * 8..r1_in_blk * 8 + 8].copy_from_slice(&y_row1[8..16]);

                // 2x2 subsampled chroma row `dy_pair` (8 pixels).
                let c_off = dy_pair * 8;
                for cx in 0..8 {
                    let s = cx * 2;
                    cb_block[c_off + cx] = (cb_row0[s] as i32
                        + cb_row0[s + 1] as i32
                        + cb_row1[s] as i32
                        + cb_row1[s + 1] as i32
                        + 2)
                        >> 2;
                    cr_block[c_off + cx] = (cr_row0[s] as i32
                        + cr_row0[s + 1] as i32
                        + cr_row1[s] as i32
                        + cr_row1[s + 1] as i32
                        + 2)
                        >> 2;
                }
            }

            encode_block(&mut bw, &mut y_blocks[0], &luma_q, &HUFF_DC_LUMA, &HUFF_AC_LUMA, &mut prev_dc_y);
            encode_block(&mut bw, &mut y_blocks[1], &luma_q, &HUFF_DC_LUMA, &HUFF_AC_LUMA, &mut prev_dc_y);
            encode_block(&mut bw, &mut y_blocks[2], &luma_q, &HUFF_DC_LUMA, &HUFF_AC_LUMA, &mut prev_dc_y);
            encode_block(&mut bw, &mut y_blocks[3], &luma_q, &HUFF_DC_LUMA, &HUFF_AC_LUMA, &mut prev_dc_y);
            encode_block(&mut bw, &mut cb_block, &chroma_q, &HUFF_DC_CHROMA, &HUFF_AC_CHROMA, &mut prev_dc_cb);
            encode_block(&mut bw, &mut cr_block, &chroma_q, &HUFF_DC_CHROMA, &HUFF_AC_CHROMA, &mut prev_dc_cr);

            if !bw.ok {
                return false;
            }
            mx += 16;
        }
        my += 16;
    }

    bw.finish()
}

/// Encodes a strided `RGB_565` image directly to baseline JFIF 4:2:0 JPEG.
pub fn encode_jpeg_rgb565(
    src_rgb565: &[u16],
    width: usize,
    height: usize,
    stride_pixels: usize,
    quality: i32,
    write_fn: WriteFn,
    ctx: *mut core::ffi::c_void,
) -> bool {
    if width == 0 || height == 0 || width > 65535 || height > 65535 || stride_pixels < width {
        return false;
    }
    if src_rgb565.len() < (height - 1) * stride_pixels + width {
        return false;
    }

    let luma_q = QuantTable::from_quality(&STD_LUMA_QUANT, quality);
    let chroma_q = QuantTable::from_quality(&STD_CHROMA_QUANT, quality);
    let mut bw = BitWriter::new(write_fn, ctx);
    bw.write_headers(width as u16, height as u16, &luma_q, &chroma_q);

    let mut prev_dc_y = 0i32;
    let mut prev_dc_cb = 0i32;
    let mut prev_dc_cr = 0i32;

    let mut y_blocks = [[0i32; 64]; 4];
    let mut cb_block = [0i32; 64];
    let mut cr_block = [0i32; 64];

    #[inline(always)]
    fn unpack565(px: u16) -> (i32, i32, i32) {
        let r5 = (px >> 11) as i32;
        let g6 = ((px >> 5) & 0x3F) as i32;
        let b5 = (px & 0x1F) as i32;
        ((r5 << 3) | (r5 >> 2), (g6 << 2) | (g6 >> 4), (b5 << 3) | (b5 >> 2))
    }

    let mut my = 0usize;
    while my < height {
        let mut mx = 0usize;
        while mx < width {
            for dy_pair in 0..8 {
                let sy0 = (my + dy_pair * 2).min(height - 1);
                let sy1 = (my + dy_pair * 2 + 1).min(height - 1);
                let blk_row_base = if dy_pair < 4 { 0 } else { 2 };
                let r0_in_blk = (dy_pair & 3) * 2;
                let r1_in_blk = r0_in_blk + 1;

                for cx in 0..8 {
                    let sx0 = (mx + cx * 2).min(width - 1);
                    let sx1 = (mx + cx * 2 + 1).min(width - 1);
                    let (r00, g00, b00) = unpack565(src_rgb565[sy0 * stride_pixels + sx0]);
                    let (r01, g01, b01) = unpack565(src_rgb565[sy0 * stride_pixels + sx1]);
                    let (r10, g10, b10) = unpack565(src_rgb565[sy1 * stride_pixels + sx0]);
                    let (r11, g11, b11) = unpack565(src_rgb565[sy1 * stride_pixels + sx1]);

                    let (y00, cb00, cr00) = rgb_to_ycbcr_centered(r00, g00, b00);
                    let (y01, cb01, cr01) = rgb_to_ycbcr_centered(r01, g01, b01);
                    let (y10, cb10, cr10) = rgb_to_ycbcr_centered(r10, g10, b10);
                    let (y11, cb11, cr11) = rgb_to_ycbcr_centered(r11, g11, b11);

                    let b_idx = blk_row_base + (cx >> 2);
                    let bx = (cx & 3) * 2;
                    y_blocks[b_idx][r0_in_blk * 8 + bx] = y00;
                    y_blocks[b_idx][r0_in_blk * 8 + bx + 1] = y01;
                    y_blocks[b_idx][r1_in_blk * 8 + bx] = y10;
                    y_blocks[b_idx][r1_in_blk * 8 + bx + 1] = y11;

                    cb_block[dy_pair * 8 + cx] = (cb00 + cb01 + cb10 + cb11 + 2) >> 2;
                    cr_block[dy_pair * 8 + cx] = (cr00 + cr01 + cr10 + cr11 + 2) >> 2;
                }
            }

            encode_block(&mut bw, &mut y_blocks[0], &luma_q, &HUFF_DC_LUMA, &HUFF_AC_LUMA, &mut prev_dc_y);
            encode_block(&mut bw, &mut y_blocks[1], &luma_q, &HUFF_DC_LUMA, &HUFF_AC_LUMA, &mut prev_dc_y);
            encode_block(&mut bw, &mut y_blocks[2], &luma_q, &HUFF_DC_LUMA, &HUFF_AC_LUMA, &mut prev_dc_y);
            encode_block(&mut bw, &mut y_blocks[3], &luma_q, &HUFF_DC_LUMA, &HUFF_AC_LUMA, &mut prev_dc_y);
            encode_block(&mut bw, &mut cb_block, &chroma_q, &HUFF_DC_CHROMA, &HUFF_AC_CHROMA, &mut prev_dc_cb);
            encode_block(&mut bw, &mut cr_block, &chroma_q, &HUFF_DC_CHROMA, &HUFF_AC_CHROMA, &mut prev_dc_cr);

            if !bw.ok {
                return false;
            }
            mx += 16;
        }
        my += 16;
    }

    bw.finish()
}
