// SPDX-FileCopyrightText: The Yasvara Project
// SPDX-License-Identifier: Apache-2.0

#pragma once

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

// Input property flags describing existing & incoming package state.
#define YASVARA_SIG_FLAG_FEATURE_ENABLED        (1u << 0)
#define YASVARA_SIG_FLAG_HAS_VALID_INCOMING_SIG (1u << 1)
#define YASVARA_SIG_FLAG_SIGNATURES_COMPATIBLE  (1u << 2)
#define YASVARA_SIG_FLAG_IS_SYSTEM              (1u << 3)
#define YASVARA_SIG_FLAG_IS_PRIVILEGED          (1u << 4)
#define YASVARA_SIG_FLAG_IS_UPDATED_SYSTEM      (1u << 5)
#define YASVARA_SIG_FLAG_IS_PERSISTENT          (1u << 6)
#define YASVARA_SIG_FLAG_IS_APEX                (1u << 7)
#define YASVARA_SIG_FLAG_IS_SHARED_LIB          (1u << 8)
#define YASVARA_SIG_FLAG_HAS_SHARED_UID         (1u << 9)
#define YASVARA_SIG_FLAG_EXISTING_PLATFORM_SIG  (1u << 10)
#define YASVARA_SIG_FLAG_INCOMING_PLATFORM_SIG  (1u << 11)
#define YASVARA_SIG_FLAG_IS_DOWNGRADE           (1u << 12)
#define YASVARA_SIG_FLAG_ALLOW_DOWNGRADE        (1u << 13)

// Verdict codes.
#define YASVARA_SIG_VERDICT_ALLOW_NORMAL        0u
#define YASVARA_SIG_VERDICT_ALLOW_MIGRATE       1u
#define YASVARA_SIG_VERDICT_REQUIRE_REINSTALL   2u
#define YASVARA_SIG_VERDICT_REJECT_HARD         3u

// Block / diagnostic reason bits.
#define YASVARA_SIG_REASON_NONE                 0u
#define YASVARA_SIG_REASON_FEATURE_DISABLED     (1u << 0)
#define YASVARA_SIG_REASON_INVALID_SIGNATURE    (1u << 1)
#define YASVARA_SIG_REASON_SHARED_UID           (1u << 2)
#define YASVARA_SIG_REASON_SYSTEM_OR_PRIVILEGED (1u << 3)
#define YASVARA_SIG_REASON_PLATFORM_SIGNER      (1u << 4)
#define YASVARA_SIG_REASON_PERSISTENT_OR_APEX   (1u << 5)
#define YASVARA_SIG_REASON_SHARED_LIB           (1u << 6)
#define YASVARA_SIG_REASON_DOWNGRADE_BLOCKED    (1u << 7)

// Mandatory post-migration hardening action bits.
#define YASVARA_SIG_ACTION_NONE                 0u
#define YASVARA_SIG_ACTION_CLEAR_KEYSTORE       (1u << 0)
#define YASVARA_SIG_ACTION_REVOKE_SIG_PERMS     (1u << 1)
#define YASVARA_SIG_ACTION_CLEAR_KEYSET_DATA    (1u << 2)
#define YASVARA_SIG_ACTION_AUDIT_LOG            (1u << 3)

typedef struct {
    uint32_t verdict;
    uint32_t reason_mask;
    uint32_t hardening_mask;
} YasvaraSigMigrationDecision;

/// Evaluates whether an incoming APK with a different signing certificate may
/// be installed over an existing package, and which hardening actions are mandatory.
void yasvara_sig_evaluate_migration(
    uint32_t input_flags,
    YasvaraSigMigrationDecision* out_decision);

/// Computes SHA-256 of DER-encoded X.509 certificate bytes and formats it as
/// 95-byte colon-delimited uppercase hex ("AA:BB:...:FF") + NUL terminator.
/// `out_hex_cap` must be >= 96. Returns true on success.
bool yasvara_sig_cert_sha256_hex(
    const uint8_t* cert_der,
    size_t cert_len,
    uint8_t* out_hex,
    size_t out_hex_cap);

/// Constant-time comparison of two 32-byte SHA-256 digests.
bool yasvara_sig_digest_eq_ct(const uint8_t* a, const uint8_t* b, size_t len);

#ifdef __cplusplus
}
#endif
