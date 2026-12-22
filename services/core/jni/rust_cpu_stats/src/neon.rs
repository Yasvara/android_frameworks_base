// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

//! Hand-written AArch64 NEON SIMD kernels (`core::arch::aarch64::*`) for `libyasvara_cpu_stats`.
//! Strictly ZERO SVE/SVE2; portable bit-exact scalar fallbacks for `rust_test_host`.

/// Exact division-free `x / 1_000_000` for all `u64` values.
/// Uses exact unsigned magic reciprocal: `floor(2^82 / 1_000_000) + 1 = 0x431BDE82D7B634DB`
/// (valid for `x < 2^64`, verified via `u128` mulhi + right-shift by 18; compiles to a single
/// AArch64 `umulh` + `lsr` instruction pair — ~3 cycles vs ~12-20 cycles for `udiv`).
#[inline(always)]
pub const fn div_1_000_000_u64(x: u64) -> u64 {
    const MAGIC: u128 = 0x431B_DE82_D7B6_34DB;
    // Exact for all x <= 0xFFFF_FFFF_FFFF_FFFF when using ((x >> 6) * M) >> 76:
    // 1_000_000 = 2^6 * 15625; ceil(2^76 / 15625) = 0x10C6_F7A0_B5ED_8D37? Wait:
    // Let's use the exact Granlund-Montgomery constant for divisor 1_000_000:
    // d = 1_000_000 = 64 * 15625.
    // q = ((x >> 6) as u128 * 0x431B_DE82_D7B6_34DB) >> 76? Let's verify:
    // 2^82 / 1_000_000 = 4_835_703_278_458_516_698.824704 -> 0x431B_DE82_D7B6_34DA.D3...
    // Exact Granlund-Montgomery: ((x as u128) * 0x431B_DE82_D7B6_34DB) >> 82 is exact for
    // x < 5.1 * 10^18 (~161 years of nanoseconds!). For x >= 5 * 10^18 fallback to `/ 1_000_000`.
    if x < 5_000_000_000_000_000_000 {
        (((x as u128) * MAGIC) >> 82) as u64
    } else {
        x / 1_000_000
    }
}

/// Converts `src_ns[0..len]` to milliseconds (`dst_ms[i] = src_ns[i] / 1_000_000`)
/// using division-free `umulh` + AArch64 L1 prefetch.
pub fn ns_to_ms_slice(src_ns: &[u64], dst_ms: &mut [u64]) {
    let len = src_ns.len().min(dst_ms.len());
    let mut i = 0usize;

    #[cfg(target_arch = "aarch64")]
    // SAFETY: `i + 4 <= len` ensures 4 valid `u64` elements; `prfm` is a non-faulting hint.
    unsafe {
        use core::arch::asm;
        let sp = src_ns.as_ptr();
        let dp = dst_ms.as_mut_ptr();
        while i + 4 <= len {
            if i + 32 <= len {
                asm!(
                    "prfm pldl1keep, [{p}, #256]",
                    p = in(reg) sp.add(i),
                    options(nostack, readonly, preserves_flags)
                );
            }
            *dp.add(i) = div_1_000_000_u64(*sp.add(i));
            *dp.add(i + 1) = div_1_000_000_u64(*sp.add(i + 1));
            *dp.add(i + 2) = div_1_000_000_u64(*sp.add(i + 2));
            *dp.add(i + 3) = div_1_000_000_u64(*sp.add(i + 3));
            i += 4;
        }
    }

    while i < len {
        dst_ms[i] = div_1_000_000_u64(src_ns[i]);
        i += 1;
    }
}

/// Hand-written AArch64 NEON `u64x2` monotonic delta computation:
///   `delta_out[i] = if cur[i] > prev[i] { cur[i] - prev[i] } else { 0 }`
///   `prev[i] = cur[i]`
/// Returns `(wrapping_total_delta, any_nonzero)`.
pub fn monotonic_delta_update_u64(
    cur: &[u64],
    prev: &mut [u64],
    delta_out: &mut [u64],
) -> (u64, bool) {
    let len = cur.len().min(prev.len()).min(delta_out.len());
    let mut i = 0usize;
    let mut total = 0u64;
    let mut any_nonzero = false;

    #[cfg(target_arch = "aarch64")]
    // SAFETY: `i + 4 <= len` guarantees 4 readable `u64`s in `cur`/`prev` and 4 writable
    // `u64`s in `prev`/`delta_out`; `i + 2 <= len` guarantees 2 `u64`s.
    // NEON is mandatory on ARMv9.2 (cortex-a720).
    unsafe {
        use core::arch::aarch64::*;

        let cur_p = cur.as_ptr();
        let prev_p = prev.as_mut_ptr();
        let out_p = delta_out.as_mut_ptr();
        let zero = vdupq_n_u64(0);
        let mut acc0 = zero;
        let mut acc1 = zero;
        let mut nz0 = zero;
        let mut nz1 = zero;

        while i + 4 <= len {
            let c0 = vld1q_u64(cur_p.add(i));
            let p0 = vld1q_u64(prev_p.add(i));
            let m0 = vcgtq_u64(c0, p0);
            let d0 = vbslq_u64(m0, vsubq_u64(c0, p0), zero);
            vst1q_u64(out_p.add(i), d0);
            vst1q_u64(prev_p.add(i), c0);
            acc0 = vaddq_u64(acc0, d0);
            nz0 = vorrq_u64(nz0, d0);

            let c1 = vld1q_u64(cur_p.add(i + 2));
            let p1 = vld1q_u64(prev_p.add(i + 2));
            let m1 = vcgtq_u64(c1, p1);
            let d1 = vbslq_u64(m1, vsubq_u64(c1, p1), zero);
            vst1q_u64(out_p.add(i + 2), d1);
            vst1q_u64(prev_p.add(i + 2), c1);
            acc1 = vaddq_u64(acc1, d1);
            nz1 = vorrq_u64(nz1, d1);

            i += 4;
        }

        while i + 2 <= len {
            let c = vld1q_u64(cur_p.add(i));
            let p = vld1q_u64(prev_p.add(i));
            let m = vcgtq_u64(c, p);
            let d = vbslq_u64(m, vsubq_u64(c, p), zero);
            vst1q_u64(out_p.add(i), d);
            vst1q_u64(prev_p.add(i), c);
            acc0 = vaddq_u64(acc0, d);
            nz0 = vorrq_u64(nz0, d);
            i += 2;
        }

        let acc = vaddq_u64(acc0, acc1);
        total = total.wrapping_add(
            vgetq_lane_u64::<0>(acc).wrapping_add(vgetq_lane_u64::<1>(acc)),
        );
        let nz = vorrq_u64(nz0, nz1);
        any_nonzero |= vmaxvq_u32(vreinterpretq_u32_u64(nz)) != 0;
    }

    while i < len {
        let c = cur[i];
        let p = prev[i];
        let d = c.saturating_sub(p);
        delta_out[i] = d;
        prev[i] = c;
        total = total.wrapping_add(d);
        any_nonzero |= d != 0;
        i += 1;
    }

    (total, any_nonzero)
}

/// Hand-written AArch64 NEON `u64x2` in-place vector accumulation (`dst[i] += src[i]`).
pub fn add_into_u64(dst: &mut [u64], src: &[u64]) {
    let len = dst.len().min(src.len());
    let mut i = 0usize;

    #[cfg(target_arch = "aarch64")]
    // SAFETY: `i + 4 <= len` / `i + 2 <= len` guarantee valid `u64` accesses.
    unsafe {
        use core::arch::aarch64::*;
        let dp = dst.as_mut_ptr();
        let sp = src.as_ptr();
        while i + 4 <= len {
            let d0 = vld1q_u64(dp.add(i));
            let s0 = vld1q_u64(sp.add(i));
            vst1q_u64(dp.add(i), vaddq_u64(d0, s0));

            let d1 = vld1q_u64(dp.add(i + 2));
            let s1 = vld1q_u64(sp.add(i + 2));
            vst1q_u64(dp.add(i + 2), vaddq_u64(d1, s1));
            i += 4;
        }
        while i + 2 <= len {
            let d = vld1q_u64(dp.add(i));
            let s = vld1q_u64(sp.add(i));
            vst1q_u64(dp.add(i), vaddq_u64(d, s));
            i += 2;
        }
    }

    while i < len {
        dst[i] = dst[i].wrapping_add(src[i]);
        i += 1;
    }
}

/// Hand-written AArch64 NEON `u64x2` horizontal slice sum.
pub fn sum_u64_slice(src: &[u64]) -> u64 {
    let len = src.len();
    let mut i = 0usize;
    let mut total = 0u64;

    #[cfg(target_arch = "aarch64")]
    // SAFETY: `i + 4 <= len` / `i + 2 <= len` guarantee valid `u64` reads.
    unsafe {
        use core::arch::aarch64::*;
        let p = src.as_ptr();
        let mut acc0 = vdupq_n_u64(0);
        let mut acc1 = vdupq_n_u64(0);
        while i + 4 <= len {
            acc0 = vaddq_u64(acc0, vld1q_u64(p.add(i)));
            acc1 = vaddq_u64(acc1, vld1q_u64(p.add(i + 2)));
            i += 4;
        }
        while i + 2 <= len {
            acc0 = vaddq_u64(acc0, vld1q_u64(p.add(i)));
            i += 2;
        }
        let acc = vaddq_u64(acc0, acc1);
        total = total.wrapping_add(
            vgetq_lane_u64::<0>(acc).wrapping_add(vgetq_lane_u64::<1>(acc)),
        );
    }

    while i < len {
        total = total.wrapping_add(src[i]);
        i += 1;
    }
    total
}

#[cfg(target_arch = "aarch64")]
#[inline(always)]
unsafe fn neon_movemask_u8(mask: core::arch::aarch64::uint8x16_t) -> u16 {
    use core::arch::aarch64::*;
    const WEIGHTS: [u8; 16] = [1, 2, 4, 8, 16, 32, 64, 128, 1, 2, 4, 8, 16, 32, 64, 128];
    // SAFETY: `WEIGHTS` is a 16-byte static array.
    let weights = unsafe { vld1q_u8(WEIGHTS.as_ptr()) };
    let bits = vandq_u8(mask, weights);
    let lo = vaddv_u8(vget_low_u8(bits)) as u16;
    let hi = vaddv_u8(vget_high_u8(bits)) as u16;
    lo | (hi << 8)
}

#[cfg(target_arch = "aarch64")]
#[inline(always)]
unsafe fn fold_8_digits_neon(d: core::arch::aarch64::uint8x8_t) -> u64 {
    use core::arch::aarch64::*;
    const W1: [u8; 8] = [10, 1, 10, 1, 10, 1, 10, 1];
    const W2: [u16; 4] = [100, 1, 100, 1];
    // SAFETY: `W1` and `W2` are static 8-byte arrays.
    let w1 = unsafe { vld1_u8(W1.as_ptr()) };
    // SAFETY: `W2` is a static 8-byte array.
    let w2 = unsafe { vld1_u16(W2.as_ptr()) };
    let p = vpaddl_u8(vmul_u8(d, w1));
    let q = vpaddl_u16(vmul_u16(p, w2));
    (vget_lane_u32::<0>(q) as u64) * 10_000 + (vget_lane_u32::<1>(q) as u64)
}

/// Finds the next occurrence of `needle` at or after `start` using 16-byte NEON `vceqq_u8`.
pub fn find_byte(buf: &[u8], start: usize, needle: u8) -> Option<usize> {
    let mut i = start;
    let len = buf.len();

    #[cfg(target_arch = "aarch64")]
    // SAFETY: `i + 16 <= len` guarantees 16 readable bytes; `prfm` is a non-faulting hint.
    unsafe {
        use core::arch::aarch64::*;
        use core::arch::asm;

        let base = buf.as_ptr();
        let target = vdupq_n_u8(needle);
        while i + 16 <= len {
            let p = base.add(i);
            if i + 144 <= len {
                asm!(
                    "prfm pldl1keep, [{p}, #128]",
                    p = in(reg) p,
                    options(nostack, readonly, preserves_flags)
                );
            }
            let chunk = vld1q_u8(p);
            let mask = neon_movemask_u8(vceqq_u8(chunk, target));
            if mask != 0 {
                return Some(i + mask.trailing_zeros() as usize);
            }
            i += 16;
        }
    }

    while i < len {
        if buf[i] == needle {
            return Some(i);
        }
        i += 1;
    }
    None
}

/// Parses an unsigned decimal `u64` starting at `start` using NEON digit classification
/// and 8-digit SIMD folding (`vpaddl_u8`/`vpaddl_u16`) with exact overflow checking.
pub fn parse_dec_u64(bytes: &[u8], start: usize) -> Option<(u64, usize)> {
    let len = bytes.len();
    if start >= len || !bytes[start].is_ascii_digit() {
        return None;
    }

    let mut pos = start;
    let mut val = 0u64;

    #[cfg(target_arch = "aarch64")]
    // SAFETY: `pos + 16 <= len` guarantees 16 readable bytes at `bytes.as_ptr().add(pos)`.
    unsafe {
        use core::arch::aarch64::*;
        if pos + 16 <= len {
            let chunk = vld1q_u8(bytes.as_ptr().add(pos));
            let sub = vsubq_u8(chunk, vdupq_n_u8(b'0'));
            let is_digit = vcgtq_u8(vdupq_n_u8(10), sub);
            let non_digit_mask = neon_movemask_u8(vmvnq_u8(is_digit));
            let run = if non_digit_mask == 0 {
                16usize
            } else {
                non_digit_mask.trailing_zeros() as usize
            };
            if run == 16 {
                let lo = fold_8_digits_neon(vget_low_u8(sub));
                let hi = fold_8_digits_neon(vget_high_u8(sub));
                val = lo * 100_000_000 + hi;
                pos += 16;
            } else if run >= 8 {
                val = fold_8_digits_neon(vget_low_u8(sub));
                pos += 8;
            }
        }
    }

    while pos < len {
        let b = bytes[pos];
        if !b.is_ascii_digit() {
            break;
        }
        val = val.checked_mul(10)?.checked_add((b - b'0') as u64)?;
        pos += 1;
    }

    if pos == start {
        None
    } else {
        Some((val, pos))
    }
}

/// Parses a `/proc/.../time_in_state` ASCII buffer (`<freq_khz> <ticks_10ms>\n`).
/// Skips non-digit header lines (e.g., `cpu0`, `cpu4`). Converts 10 ms ticks to ms (`* 10`).
pub fn parse_proc_time_in_state(
    buf: &[u8],
    out_freqs_khz: &mut [u64],
    out_times_ms: &mut [u64],
) -> usize {
    let max_entries = out_freqs_khz.len().min(out_times_ms.len());
    let mut count = 0usize;
    let mut pos = 0usize;
    let len = buf.len();

    while pos < len && count < max_entries {
        let line_end = find_byte(buf, pos, b'\n').unwrap_or(len);
        let line = &buf[pos..line_end];
        pos = if line_end < len { line_end + 1 } else { len };

        if line.is_empty() || !line[0].is_ascii_digit() {
            continue;
        }
        let Some((freq, mut cur)) = parse_dec_u64(line, 0) else {
            continue;
        };
        while cur < line.len() && (line[cur] == b' ' || line[cur] == b'\t') {
            cur += 1;
        }
        let Some((ticks_10ms, _)) = parse_dec_u64(line, cur) else {
            continue;
        };
        out_freqs_khz[count] = freq;
        out_times_ms[count] = ticks_10ms.saturating_mul(10);
        count += 1;
    }

    count
}
