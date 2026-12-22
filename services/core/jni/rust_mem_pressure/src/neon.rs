// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

//! Hand-written AArch64 NEON kernels for `LowMemDetector`, `Freezer`, and `OomConnection`.

const SYNC_RECEIVED_WHILE_FROZEN: u32 = 1;
const ASYNC_RECEIVED_WHILE_FROZEN: u32 = 2;
const TXNS_PENDING_WHILE_FROZEN: u32 = 4;

/// Evaluates `epoll_event` masks and pressure levels using AArch64 NEON 4-wide vectors.
/// Returns highest pressure level (`>= 0`), or `-1` if any event has `err_hup_mask` set.
#[inline]
pub fn eval_psi_events(event_masks: &[u32], levels: &[u32], err_hup_mask: u32) -> i32 {
    let n = event_masks.len().min(levels.len());
    let mut max_level = 0u32;
    let mut i = 0usize;

    #[cfg(target_arch = "aarch64")]
    {
        use core::arch::aarch64::*;
        // SAFETY: NEON is mandatory on AArch64; `i + 4 <= n` guarantees 16B loads.
        unsafe {
            let v_err = vdupq_n_u32(err_hup_mask);
            let m_ptr = event_masks.as_ptr();
            let l_ptr = levels.as_ptr();
            while i + 4 <= n {
                let vm = vld1q_u32(m_ptr.add(i));
                if vmaxvq_u32(vtstq_u32(vm, v_err)) != 0 {
                    return -1;
                }
                let vl = vld1q_u32(l_ptr.add(i));
                let chunk_max = vmaxvq_u32(vl);
                if chunk_max > max_level {
                    max_level = chunk_max;
                }
                i += 4;
            }
        }
    }

    while i < n {
        if (event_masks[i] & err_hup_mask) != 0 {
            return -1;
        }
        if levels[i] > max_level {
            max_level = levels[i];
        }
        i += 1;
    }

    max_level as i32
}

/// Exact parity with `com_android_server_am_Freezer.cpp::getBinderFreezeInfo`.
#[inline]
pub const fn pack_binder_freeze_info(sync_received: u32, async_received: u32) -> i32 {
    let mut ret = 0u32;
    ret |= sync_received & SYNC_RECEIVED_WHILE_FROZEN;
    ret |= (async_received << 1) & ASYNC_RECEIVED_WHILE_FROZEN;
    ret |= (sync_received << 1) & TXNS_PENDING_WHILE_FROZEN;
    ret as i32
}

#[inline]
pub const fn validate_freezer_state_byte(state_byte: u8) -> bool {
    state_byte == b'0' || state_byte == b'1'
}

/// AArch64 NEON 4-wide equality check confirming all `types` equal `expected_type`.
#[inline]
pub fn validate_oom_event_types(types: &[u32], expected_type: u32) -> bool {
    let n = types.len();
    let mut i = 0usize;

    #[cfg(target_arch = "aarch64")]
    {
        use core::arch::aarch64::*;
        // SAFETY: NEON is mandatory on AArch64; `i + 4 <= n` guarantees 16B loads.
        unsafe {
            let v_exp = vdupq_n_u32(expected_type);
            let ptr = types.as_ptr();
            while i + 4 <= n {
                let v = vld1q_u32(ptr.add(i));
                let eq = vceqq_u32(v, v_exp);
                if vminvq_u32(eq) == 0 {
                    return false;
                }
                i += 4;
            }
        }
    }

    while i < n {
        if types[i] != expected_type {
            return false;
        }
        i += 1;
    }
    true
}
