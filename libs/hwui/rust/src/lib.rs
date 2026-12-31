//! Rust helpers for HWUI Vulkan pipeline cache persistence, semaphore pooling,
//! and non-blocking sync-fence FD polling.

/// CRC32C-verified asynchronous Vulkan pipeline cache persistence.
pub mod pipeline_cache;
/// Lock-free fixed-capacity Vulkan semaphore handle pool.
pub mod sem_pool;
/// Non-blocking Android sync-fence FD polling helper.
pub mod sync_fd;

/// ARMv8.2 NEON 4-wide 64-bit pointer scanner for flat HWUI tables
/// (e.g., `HwuiGraphiteImageProvider` per-frame pinned image vectors).
/// Strictly uses ARMv8.2 NEON 128-bit SIMD (zero SVE/SVE2).
#[unsafe(no_mangle)]
pub unsafe extern "C" fn hwui_vk_rs_neon_find_ptr_u64(
    ptrs: *const usize,
    len: usize,
    needle: usize,
) -> i32 {
    if ptrs.is_null() || len == 0 {
        return -1;
    }

    #[cfg(all(target_arch = "aarch64", target_pointer_width = "64"))]
    {
        use core::arch::aarch64::{
            vceqq_u64, vdupq_n_u64, vgetq_lane_u64, vld1q_u64, vmaxvq_u32, vorrq_u64,
            vreinterpretq_u32_u64,
        };
        let p = ptrs as *const u64;
        // SAFETY: ARMv8 NEON is mandatory on aarch64.
        let v_needle = unsafe { vdupq_n_u64(needle as u64) };
        let mut i = 0usize;
        while i + 4 <= len {
            // SAFETY: caller guarantees `ptrs` points to at least `len` valid `usize` elements.
            unsafe {
                let v0 = vld1q_u64(p.add(i));
                let v1 = vld1q_u64(p.add(i + 2));
                let c0 = vceqq_u64(v0, v_needle);
                let c1 = vceqq_u64(v1, v_needle);
                let any = vorrq_u64(c0, c1);
                if vmaxvq_u32(vreinterpretq_u32_u64(any)) != 0 {
                    if vgetq_lane_u64::<0>(c0) != 0 {
                        return i as i32;
                    }
                    if vgetq_lane_u64::<1>(c0) != 0 {
                        return (i + 1) as i32;
                    }
                    if vgetq_lane_u64::<0>(c1) != 0 {
                        return (i + 2) as i32;
                    }
                    return (i + 3) as i32;
                }
            }
            i += 4;
        }
        while i < len {
            // SAFETY: `i < len`.
            if unsafe { *p.add(i) } == needle as u64 {
                return i as i32;
            }
            i += 1;
        }
        -1
    }

    #[cfg(not(all(target_arch = "aarch64", target_pointer_width = "64")))]
    {
        let mut i = 0usize;
        while i < len {
            // SAFETY: `i < len`.
            if unsafe { *ptrs.add(i) } == needle {
                return i as i32;
            }
            i += 1;
        }
        -1
    }
}
