// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

//! Zero-allocation Rust policy engine and cryptographic certificate fingerprinting
//! for per-installation "Install with Different Signature" in Yasvara OS 17.
//!
//! Security invariants enforced unconditionally:
//! 1. Malformed APKs or invalid cryptographic signatures (v1/v2/v3/v4) are ALWAYS rejected.
//! 2. Normal installs (feature disabled) follow stock Android verification with zero bypass.
//! 3. System, privileged, updated-system, persistent, APEX, shared-library, platform-signed,
//!    and shared-UID packages NEVER permit in-place cross-signer replacement.
//! 4. Permitted third-party in-place migrations ALWAYS mandate Keystore2 namespace wipe,
//!    KeySet data wipe, signature-level permission re-evaluation, and audit logging.

use core::slice;

pub const FLAG_FEATURE_ENABLED: u32 = 1 << 0;
pub const FLAG_HAS_VALID_INCOMING_SIG: u32 = 1 << 1;
pub const FLAG_SIGNATURES_COMPATIBLE: u32 = 1 << 2;
pub const FLAG_IS_SYSTEM: u32 = 1 << 3;
pub const FLAG_IS_PRIVILEGED: u32 = 1 << 4;
pub const FLAG_IS_UPDATED_SYSTEM: u32 = 1 << 5;
pub const FLAG_IS_PERSISTENT: u32 = 1 << 6;
pub const FLAG_IS_APEX: u32 = 1 << 7;
pub const FLAG_IS_SHARED_LIB: u32 = 1 << 8;
pub const FLAG_HAS_SHARED_UID: u32 = 1 << 9;
pub const FLAG_EXISTING_PLATFORM_SIG: u32 = 1 << 10;
pub const FLAG_INCOMING_PLATFORM_SIG: u32 = 1 << 11;
pub const FLAG_IS_DOWNGRADE: u32 = 1 << 12;
pub const FLAG_ALLOW_DOWNGRADE: u32 = 1 << 13;

pub const VERDICT_ALLOW_NORMAL: u32 = 0;
pub const VERDICT_ALLOW_MIGRATE: u32 = 1;
pub const VERDICT_REQUIRE_REINSTALL: u32 = 2;
pub const VERDICT_REJECT_HARD: u32 = 3;

pub const REASON_NONE: u32 = 0;
pub const REASON_FEATURE_DISABLED: u32 = 1 << 0;
pub const REASON_INVALID_SIGNATURE: u32 = 1 << 1;
pub const REASON_SHARED_UID: u32 = 1 << 2;
pub const REASON_SYSTEM_OR_PRIVILEGED: u32 = 1 << 3;
pub const REASON_PLATFORM_SIGNER: u32 = 1 << 4;
pub const REASON_PERSISTENT_OR_APEX: u32 = 1 << 5;
pub const REASON_SHARED_LIB: u32 = 1 << 6;
pub const REASON_DOWNGRADE_BLOCKED: u32 = 1 << 7;

pub const ACTION_NONE: u32 = 0;
pub const ACTION_CLEAR_KEYSTORE: u32 = 1 << 0;
pub const ACTION_REVOKE_SIG_PERMS: u32 = 1 << 1;
pub const ACTION_CLEAR_KEYSET_DATA: u32 = 1 << 2;
pub const ACTION_AUDIT_LOG: u32 = 1 << 3;

#[repr(C)]
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct YasvaraSigMigrationDecision {
    pub verdict: u32,
    pub reason_mask: u32,
    pub hardening_mask: u32,
}

#[inline]
pub fn evaluate_migration_policy(flags: u32) -> YasvaraSigMigrationDecision {
    // Rule 1: Never bypass cryptographic signature validation (v1/v2/v3/v4).
    if (flags & FLAG_HAS_VALID_INCOMING_SIG) == 0 {
        return YasvaraSigMigrationDecision {
            verdict: VERDICT_REJECT_HARD,
            reason_mask: REASON_INVALID_SIGNATURE,
            hardening_mask: ACTION_NONE,
        };
    }

    // Rule 2: Downgrade protection remains independent and strictly enforced.
    if (flags & FLAG_IS_DOWNGRADE) != 0 && (flags & FLAG_ALLOW_DOWNGRADE) == 0 {
        return YasvaraSigMigrationDecision {
            verdict: VERDICT_REJECT_HARD,
            reason_mask: REASON_DOWNGRADE_BLOCKED,
            hardening_mask: ACTION_NONE,
        };
    }

    // Rule 3: Same-signature or valid v3 signing certificate rotation needs no override.
    if (flags & FLAG_SIGNATURES_COMPATIBLE) != 0 {
        return YasvaraSigMigrationDecision {
            verdict: VERDICT_ALLOW_NORMAL,
            reason_mask: REASON_NONE,
            hardening_mask: ACTION_NONE,
        };
    }

    // Rule 4: Default-disabled per-installation gate.
    if (flags & FLAG_FEATURE_ENABLED) == 0 {
        return YasvaraSigMigrationDecision {
            verdict: VERDICT_REJECT_HARD,
            reason_mask: REASON_FEATURE_DISABLED,
            hardening_mask: ACTION_NONE,
        };
    }

    // Rule 5: Accumulate all privilege/isolation blockers so diagnostics are complete.
    let mut reasons = REASON_NONE;
    if (flags & FLAG_HAS_SHARED_UID) != 0 {
        reasons |= REASON_SHARED_UID;
    }
    if (flags & (FLAG_IS_SYSTEM | FLAG_IS_PRIVILEGED | FLAG_IS_UPDATED_SYSTEM)) != 0 {
        reasons |= REASON_SYSTEM_OR_PRIVILEGED;
    }
    if (flags & (FLAG_EXISTING_PLATFORM_SIG | FLAG_INCOMING_PLATFORM_SIG)) != 0 {
        reasons |= REASON_PLATFORM_SIGNER;
    }
    if (flags & (FLAG_IS_PERSISTENT | FLAG_IS_APEX)) != 0 {
        reasons |= REASON_PERSISTENT_OR_APEX;
    }
    if (flags & FLAG_IS_SHARED_LIB) != 0 {
        reasons |= REASON_SHARED_LIB;
    }

    if reasons != REASON_NONE {
        // System/privileged/platform/APEX/persistent packages cannot even be cleanly
        // uninstalled-and-reinstalled by a normal user; shared-UID 3P apps can be
        // cleanly uninstalled/reinstalled (with data loss) if the user chooses.
        let hard_mask = REASON_SYSTEM_OR_PRIVILEGED
            | REASON_PLATFORM_SIGNER
            | REASON_PERSISTENT_OR_APEX
            | REASON_SHARED_LIB;
        let verdict = if (reasons & hard_mask) != 0 {
            VERDICT_REJECT_HARD
        } else {
            VERDICT_REQUIRE_REINSTALL
        };
        return YasvaraSigMigrationDecision {
            verdict,
            reason_mask: reasons,
            hardening_mask: ACTION_NONE,
        };
    }

    // Rule 6: Safe third-party non-shared-UID in-place migration with mandatory hardening.
    YasvaraSigMigrationDecision {
        verdict: VERDICT_ALLOW_MIGRATE,
        reason_mask: REASON_NONE,
        hardening_mask: ACTION_CLEAR_KEYSTORE
            | ACTION_REVOKE_SIG_PERMS
            | ACTION_CLEAR_KEYSET_DATA
            | ACTION_AUDIT_LOG,
    }
}

/// FIPS 180-4 SHA-256 constants.
const SHA256_K: [u32; 64] = [
    0x428a2f98, 0x71374491, 0xb5c0fbcf, 0xe9b5dba5, 0x3956c25b, 0x59f111f1, 0x923f82a4, 0xab1c5ed5,
    0xd807aa98, 0x12835b01, 0x243185be, 0x550c7dc3, 0x72be5d74, 0x80deb1fe, 0x9bdc06a7, 0xc19bf174,
    0xe49b69c1, 0xefbe4786, 0x0fc19dc6, 0x240ca1cc, 0x2de92c6f, 0x4a7484aa, 0x5cb0a9dc, 0x76f988da,
    0x983e5152, 0xa831c66d, 0xb00327c8, 0xbf597fc7, 0xc6e00bf3, 0xd5a79147, 0x06ca6351, 0x14292967,
    0x27b70a85, 0x2e1b2138, 0x4d2c6dfc, 0x53380d13, 0x650a7354, 0x766a0abb, 0x81c2c92e, 0x92722c85,
    0xa2bfe8a1, 0xa81a664b, 0xc24b8b70, 0xc76c51a3, 0xd192e819, 0xd6990624, 0xf40e3585, 0x106aa070,
    0x19a4c116, 0x1e376c08, 0x2748774c, 0x34b0bcb5, 0x391c0cb3, 0x4ed8aa4a, 0x5b9cca4f, 0x682e6ff3,
    0x748f82ee, 0x78a5636f, 0x84c87814, 0x8cc70208, 0x90befffa, 0xa4506ceb, 0xbef9a3f7, 0xc67178f2,
];

#[cfg(all(target_arch = "aarch64", target_feature = "sha2"))]
#[inline]
fn sha256_compress(state: &mut [u32; 8], block: &[u8; 64]) {
    use std::arch::aarch64::*;
    // SAFETY: `target_feature = "sha2"` is statically enabled on android_arm64 (SM8735 / Cortex-A720);
    // `state` has 8 u32s, `block` has 64 bytes, and `SHA256_K` has 64 u32s.
    unsafe {
        let abcd_init = vld1q_u32(state.as_ptr());
        let efgh_init = vld1q_u32(state.as_ptr().add(4));
        let mut abcd = abcd_init;
        let mut efgh = efgh_init;

        let mut s0 = vreinterpretq_u32_u8(vrev32q_u8(vld1q_u8(block.as_ptr())));
        let mut s1 = vreinterpretq_u32_u8(vrev32q_u8(vld1q_u8(block.as_ptr().add(16))));
        let mut s2 = vreinterpretq_u32_u8(vrev32q_u8(vld1q_u8(block.as_ptr().add(32))));
        let mut s3 = vreinterpretq_u32_u8(vrev32q_u8(vld1q_u8(block.as_ptr().add(48))));

        let k_ptr = SHA256_K.as_ptr();
        macro_rules! sha256_round {
            ($s:expr, $k_off:expr) => {{
                let tmp = vaddq_u32($s, vld1q_u32(k_ptr.add($k_off)));
                let prev_abcd = abcd;
                abcd = vsha256hq_u32(abcd, efgh, tmp);
                efgh = vsha256h2q_u32(efgh, prev_abcd, tmp);
            }};
        }
        macro_rules! sha256_sched {
            ($w0:expr, $w1:expr, $w2:expr, $w3:expr) => {{
                $w0 = vsha256su1q_u32(vsha256su0q_u32($w0, $w1), $w2, $w3);
            }};
        }

        sha256_round!(s0, 0);
        sha256_sched!(s0, s1, s2, s3);
        sha256_round!(s1, 4);
        sha256_sched!(s1, s2, s3, s0);
        sha256_round!(s2, 8);
        sha256_sched!(s2, s3, s0, s1);
        sha256_round!(s3, 12);
        sha256_sched!(s3, s0, s1, s2);

        sha256_round!(s0, 16);
        sha256_sched!(s0, s1, s2, s3);
        sha256_round!(s1, 20);
        sha256_sched!(s1, s2, s3, s0);
        sha256_round!(s2, 24);
        sha256_sched!(s2, s3, s0, s1);
        sha256_round!(s3, 28);
        sha256_sched!(s3, s0, s1, s2);

        sha256_round!(s0, 32);
        sha256_sched!(s0, s1, s2, s3);
        sha256_round!(s1, 36);
        sha256_sched!(s1, s2, s3, s0);
        sha256_round!(s2, 40);
        sha256_sched!(s2, s3, s0, s1);
        sha256_round!(s3, 44);
        sha256_sched!(s3, s0, s1, s2);

        sha256_round!(s0, 48);
        sha256_round!(s1, 52);
        sha256_round!(s2, 56);
        sha256_round!(s3, 60);

        vst1q_u32(state.as_mut_ptr(), vaddq_u32(abcd, abcd_init));
        vst1q_u32(state.as_mut_ptr().add(4), vaddq_u32(efgh, efgh_init));
    }
}

#[cfg(not(all(target_arch = "aarch64", target_feature = "sha2")))]
#[inline]
fn sha256_compress(state: &mut [u32; 8], block: &[u8; 64]) {
    let mut w = [0u32; 64];
    for (slot, chunk) in w[..16].iter_mut().zip(block.chunks_exact(4)) {
        *slot = u32::from_be_bytes([chunk[0], chunk[1], chunk[2], chunk[3]]);
    }
    for i in 16..64 {
        let s0 = w[i - 15].rotate_right(7) ^ w[i - 15].rotate_right(18) ^ (w[i - 15] >> 3);
        let s1 = w[i - 2].rotate_right(17) ^ w[i - 2].rotate_right(19) ^ (w[i - 2] >> 10);
        w[i] = w[i - 16]
            .wrapping_add(s0)
            .wrapping_add(w[i - 7])
            .wrapping_add(s1);
    }

    let [mut a, mut b, mut c, mut d, mut e, mut f, mut g, mut h] = *state;
    for i in 0..64 {
        let s1 = e.rotate_right(6) ^ e.rotate_right(11) ^ e.rotate_right(25);
        let ch = (e & f) ^ ((!e) & g);
        let temp1 = h
            .wrapping_add(s1)
            .wrapping_add(ch)
            .wrapping_add(SHA256_K[i])
            .wrapping_add(w[i]);
        let s0 = a.rotate_right(2) ^ a.rotate_right(13) ^ a.rotate_right(22);
        let maj = (a & b) ^ (a & c) ^ (b & c);
        let temp2 = s0.wrapping_add(maj);

        h = g;
        g = f;
        f = e;
        e = d.wrapping_add(temp1);
        d = c;
        c = b;
        b = a;
        a = temp1.wrapping_add(temp2);
    }

    state[0] = state[0].wrapping_add(a);
    state[1] = state[1].wrapping_add(b);
    state[2] = state[2].wrapping_add(c);
    state[3] = state[3].wrapping_add(d);
    state[4] = state[4].wrapping_add(e);
    state[5] = state[5].wrapping_add(f);
    state[6] = state[6].wrapping_add(g);
    state[7] = state[7].wrapping_add(h);
}

/// Zero-allocation SHA-256 computation over arbitrary byte slices.
pub fn sha256(data: &[u8]) -> [u8; 32] {
    let mut state: [u32; 8] = [
        0x6a09e667, 0xbb67ae85, 0x3c6ef372, 0xa54ff53a,
        0x510e527f, 0x9b05688c, 0x1f83d9ab, 0x5be0cd19,
    ];

    let mut chunks = data.chunks_exact(64);
    for chunk in &mut chunks {
        let mut block = [0u8; 64];
        block.copy_from_slice(chunk);
        sha256_compress(&mut state, &block);
    }

    let rem = chunks.remainder();
    let mut pad = [0u8; 64];
    pad[..rem.len()].copy_from_slice(rem);
    pad[rem.len()] = 0x80;

    if rem.len() >= 56 {
        sha256_compress(&mut state, &pad);
        pad = [0u8; 64];
    }

    let bit_len = (data.len() as u64).wrapping_mul(8);
    pad[56..64].copy_from_slice(&bit_len.to_be_bytes());
    sha256_compress(&mut state, &pad);

    let mut out = [0u8; 32];
    for (i, word) in state.iter().enumerate() {
        out[i * 4..i * 4 + 4].copy_from_slice(&word.to_be_bytes());
    }
    out
}

/// Formats a 32-byte digest into 95 ASCII bytes ("AA:BB:...:FF") + NUL terminator.
pub fn format_digest_colon_hex(digest: &[u8; 32], out: &mut [u8; 96]) {
    const HEX: &[u8; 16] = b"0123456789ABCDEF";
    let mut pos = 0usize;
    for (idx, &byte) in digest.iter().enumerate() {
        if idx > 0 {
            out[pos] = b':';
            pos += 1;
        }
        out[pos] = HEX[(byte >> 4) as usize];
        out[pos + 1] = HEX[(byte & 0x0f) as usize];
        pos += 2;
    }
    out[95] = 0;
}

/// Constant-time equality comparison for cryptographic digests.
#[inline(never)]
pub fn digest_eq_ct(a: &[u8], b: &[u8]) -> bool {
    if a.len() != b.len() {
        return false;
    }
    let mut diff = 0u8;
    for (&x, &y) in a.iter().zip(b.iter()) {
        diff |= x ^ y;
    }
    diff == 0
}

/// Evaluates the different-signature migration policy for FFI callers.
///
/// # Safety
/// `out_decision` must be null or point to valid, aligned, writable memory for
/// `YasvaraSigMigrationDecision`.
#[no_mangle]
pub unsafe extern "C" fn yasvara_sig_evaluate_migration(
    input_flags: u32,
    out_decision: *mut YasvaraSigMigrationDecision,
) {
    if out_decision.is_null() {
        return;
    }
    let decision = evaluate_migration_policy(input_flags);
    // SAFETY: Caller guarantees `out_decision` is non-null, aligned, and writable.
    unsafe {
        *out_decision = decision;
    }
}

/// Computes the colon-separated uppercase SHA-256 hex digest of a DER certificate.
///
/// # Safety
/// `cert_der` must be valid for reads of `cert_len` bytes, and `out_hex` must be valid for writes
/// of at least `out_hex_cap` (>= 96) bytes.
#[no_mangle]
pub unsafe extern "C" fn yasvara_sig_cert_sha256_hex(
    cert_der: *const u8,
    cert_len: usize,
    out_hex: *mut u8,
    out_hex_cap: usize,
) -> bool {
    if cert_der.is_null() || cert_len == 0 || out_hex.is_null() || out_hex_cap < 96 {
        return false;
    }
    // SAFETY: Caller guarantees `cert_der` is valid for `cert_len` bytes.
    let data = unsafe { slice::from_raw_parts(cert_der, cert_len) };
    let digest = sha256(data);
    let mut buf = [0u8; 96];
    format_digest_colon_hex(&digest, &mut buf);
    // SAFETY: Caller guarantees `out_hex` has capacity for at least 96 bytes.
    let dst = unsafe { slice::from_raw_parts_mut(out_hex, 96) };
    dst.copy_from_slice(&buf);
    true
}

/// Constant-time comparison of two equal-length digest buffers.
///
/// # Safety
/// `a` and `b` must each be valid for reads of `len` bytes.
#[no_mangle]
pub unsafe extern "C" fn yasvara_sig_digest_eq_ct(
    a: *const u8,
    b: *const u8,
    len: usize,
) -> bool {
    if a.is_null() || b.is_null() || len == 0 {
        return false;
    }
    // SAFETY: Caller guarantees `a` is valid for reads of `len` bytes.
    let sa = unsafe { slice::from_raw_parts(a, len) };
    // SAFETY: Caller guarantees `b` is valid for reads of `len` bytes.
    let sb = unsafe { slice::from_raw_parts(b, len) };
    digest_eq_ct(sa, sb)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_same_signature_or_rotation_normal_when_disabled() {
        let d = evaluate_migration_policy(FLAG_HAS_VALID_INCOMING_SIG | FLAG_SIGNATURES_COMPATIBLE);
        assert_eq!(d.verdict, VERDICT_ALLOW_NORMAL);
        assert_eq!(d.reason_mask, REASON_NONE);
        assert_eq!(d.hardening_mask, ACTION_NONE);
    }

    #[test]
    fn test_different_signature_blocked_by_default() {
        let d = evaluate_migration_policy(FLAG_HAS_VALID_INCOMING_SIG);
        assert_eq!(d.verdict, VERDICT_REJECT_HARD);
        assert_eq!(d.reason_mask, REASON_FEATURE_DISABLED);
        assert_eq!(d.hardening_mask, ACTION_NONE);
    }

    #[test]
    fn test_different_signature_allowed_for_regular_3p_app_with_hardening() {
        let d = evaluate_migration_policy(FLAG_FEATURE_ENABLED | FLAG_HAS_VALID_INCOMING_SIG);
        assert_eq!(d.verdict, VERDICT_ALLOW_MIGRATE);
        assert_eq!(d.reason_mask, REASON_NONE);
        assert_eq!(
            d.hardening_mask,
            ACTION_CLEAR_KEYSTORE
                | ACTION_REVOKE_SIG_PERMS
                | ACTION_CLEAR_KEYSET_DATA
                | ACTION_AUDIT_LOG
        );
    }

    #[test]
    fn test_invalid_signature_always_rejected_even_when_enabled() {
        let d = evaluate_migration_policy(FLAG_FEATURE_ENABLED | FLAG_SIGNATURES_COMPATIBLE);
        assert_eq!(d.verdict, VERDICT_REJECT_HARD);
        assert_eq!(d.reason_mask, REASON_INVALID_SIGNATURE);
    }

    #[test]
    fn test_shared_uid_requires_clean_reinstall() {
        let d = evaluate_migration_policy(
            FLAG_FEATURE_ENABLED | FLAG_HAS_VALID_INCOMING_SIG | FLAG_HAS_SHARED_UID,
        );
        assert_eq!(d.verdict, VERDICT_REQUIRE_REINSTALL);
        assert_eq!(d.reason_mask, REASON_SHARED_UID);
        assert_eq!(d.hardening_mask, ACTION_NONE);
    }

    #[test]
    fn test_system_privileged_platform_apex_hard_rejected() {
        for flag in [
            FLAG_IS_SYSTEM,
            FLAG_IS_PRIVILEGED,
            FLAG_IS_UPDATED_SYSTEM,
            FLAG_EXISTING_PLATFORM_SIG,
            FLAG_INCOMING_PLATFORM_SIG,
            FLAG_IS_PERSISTENT,
            FLAG_IS_APEX,
            FLAG_IS_SHARED_LIB,
        ] {
            let d = evaluate_migration_policy(
                FLAG_FEATURE_ENABLED | FLAG_HAS_VALID_INCOMING_SIG | flag,
            );
            assert_eq!(d.verdict, VERDICT_REJECT_HARD, "flag {flag:#x} must hard-reject");
            assert_ne!(d.reason_mask, REASON_NONE);
            assert_eq!(d.hardening_mask, ACTION_NONE);
        }
    }

    #[test]
    fn test_downgrade_blocked_unless_explicitly_allowed() {
        let blocked = evaluate_migration_policy(
            FLAG_FEATURE_ENABLED | FLAG_HAS_VALID_INCOMING_SIG | FLAG_IS_DOWNGRADE,
        );
        assert_eq!(blocked.verdict, VERDICT_REJECT_HARD);
        assert_eq!(blocked.reason_mask, REASON_DOWNGRADE_BLOCKED);

        let allowed = evaluate_migration_policy(
            FLAG_FEATURE_ENABLED
                | FLAG_HAS_VALID_INCOMING_SIG
                | FLAG_IS_DOWNGRADE
                | FLAG_ALLOW_DOWNGRADE,
        );
        assert_eq!(allowed.verdict, VERDICT_ALLOW_MIGRATE);
    }

    #[test]
    fn test_sha256_fips_vector_abc_and_empty() {
        let d_abc = sha256(b"abc");
        let mut hex = [0u8; 96];
        format_digest_colon_hex(&d_abc, &mut hex);
        let s = core::str::from_utf8(&hex[..95]).unwrap();
        assert_eq!(
            s,
            "BA:78:16:BF:8F:01:CF:EA:41:41:40:DE:5D:AE:22:23:B0:03:61:A3:96:17:7A:9C:B4:10:FF:61:F2:00:15:AD"
        );

        let d_empty = sha256(b"");
        assert_eq!(d_empty[0], 0xe3);
        assert_eq!(d_empty[1], 0xb0);
        assert_eq!(d_empty[31], 0x55);
    }

    #[test]
    fn test_digest_eq_ct() {
        let a = sha256(b"cert-A");
        let b = sha256(b"cert-A");
        let c = sha256(b"cert-B");
        assert!(digest_eq_ct(&a, &b));
        assert!(!digest_eq_ct(&a, &c));
    }
}
