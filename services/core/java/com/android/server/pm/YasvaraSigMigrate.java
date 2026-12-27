/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.server.pm;

import android.annotation.NonNull;
import android.annotation.Nullable;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.content.pm.SigningDetails;
import android.util.Slog;

import com.android.internal.pm.parsing.pkg.ParsedPackage;

import dalvik.annotation.optimization.CriticalNative;

/**
 * Policy evaluator and cryptographic fingerprinting bridge backed by native Rust
 * {@code libyasvara_sig_migrate} for per-installation "Install with Different Signature".
 *
 * <p>Zero overhead on normal installs: only invoked when a session explicitly carries
 * {@link PackageManager#INSTALL_ALLOW_DIFFERENT_SIGNATURE} and standard signature verification
 * did not match.
 */
final class YasvaraSigMigrate {
    private static final String TAG = "YasvaraSigMigrate";

    // Input flags — must stay in sync with yasvara_sig_migrate.h.
    static final int FLAG_FEATURE_ENABLED = 1 << 0;
    static final int FLAG_HAS_VALID_INCOMING_SIG = 1 << 1;
    static final int FLAG_SIGNATURES_COMPATIBLE = 1 << 2;
    static final int FLAG_IS_SYSTEM = 1 << 3;
    static final int FLAG_IS_PRIVILEGED = 1 << 4;
    static final int FLAG_IS_UPDATED_SYSTEM = 1 << 5;
    static final int FLAG_IS_PERSISTENT = 1 << 6;
    static final int FLAG_IS_APEX = 1 << 7;
    static final int FLAG_IS_SHARED_LIB = 1 << 8;
    static final int FLAG_HAS_SHARED_UID = 1 << 9;
    static final int FLAG_EXISTING_PLATFORM_SIG = 1 << 10;
    static final int FLAG_INCOMING_PLATFORM_SIG = 1 << 11;
    static final int FLAG_IS_DOWNGRADE = 1 << 12;
    static final int FLAG_ALLOW_DOWNGRADE = 1 << 13;

    // Verdicts.
    static final int VERDICT_ALLOW_NORMAL = 0;
    static final int VERDICT_ALLOW_MIGRATE = 1;
    static final int VERDICT_REQUIRE_REINSTALL = 2;
    static final int VERDICT_REJECT_HARD = 3;

    // Reasons.
    static final int REASON_FEATURE_DISABLED = 1 << 0;
    static final int REASON_INVALID_SIGNATURE = 1 << 1;
    static final int REASON_SHARED_UID = 1 << 2;
    static final int REASON_SYSTEM_OR_PRIVILEGED = 1 << 3;
    static final int REASON_PLATFORM_SIGNER = 1 << 4;
    static final int REASON_PERSISTENT_OR_APEX = 1 << 5;
    static final int REASON_SHARED_LIB = 1 << 6;
    static final int REASON_DOWNGRADE_BLOCKED = 1 << 7;

    // Mandatory hardening actions.
    static final int ACTION_CLEAR_KEYSTORE = 1 << 0;
    static final int ACTION_REVOKE_SIG_PERMS = 1 << 1;
    static final int ACTION_CLEAR_KEYSET_DATA = 1 << 2;
    static final int ACTION_AUDIT_LOG = 1 << 3;

    static final class Decision {
        final int verdict;
        final int reasonMask;
        final int hardeningMask;

        Decision(long packed) {
            this.verdict = (int) (packed & 0xFL);
            this.reasonMask = (int) ((packed >>> 4) & 0xFFFFL);
            this.hardeningMask = (int) ((packed >>> 20) & 0xFFFL);
        }

        boolean allowsInPlaceMigration() {
            return verdict == VERDICT_ALLOW_MIGRATE;
        }

        boolean requiresCleanReinstall() {
            return verdict == VERDICT_REQUIRE_REINSTALL;
        }

        @NonNull
        String describeBlockReason() {
            final StringBuilder sb = new StringBuilder();
            if ((reasonMask & REASON_INVALID_SIGNATURE) != 0) {
                appendReason(sb, "incoming APK signature is invalid or missing");
            }
            if ((reasonMask & REASON_SHARED_UID) != 0) {
                appendReason(sb, "package uses sharedUserId (clean uninstall & reinstall required)");
            }
            if ((reasonMask & REASON_SYSTEM_OR_PRIVILEGED) != 0) {
                appendReason(sb, "system or privileged package cannot change signer in-place");
            }
            if ((reasonMask & REASON_PLATFORM_SIGNER) != 0) {
                appendReason(sb, "platform-signed package cannot change signer");
            }
            if ((reasonMask & REASON_PERSISTENT_OR_APEX) != 0) {
                appendReason(sb, "persistent or APEX package cannot change signer");
            }
            if ((reasonMask & REASON_SHARED_LIB) != 0) {
                appendReason(sb, "shared library package cannot change signer in-place");
            }
            if ((reasonMask & REASON_DOWNGRADE_BLOCKED) != 0) {
                appendReason(sb, "version downgrade is not permitted");
            }
            if ((reasonMask & REASON_FEATURE_DISABLED) != 0) {
                appendReason(sb, "per-installation different-signature mode is disabled");
            }
            return sb.length() > 0 ? sb.toString() : "signature migration blocked by policy";
        }

        private static void appendReason(StringBuilder sb, String part) {
            if (sb.length() > 0) sb.append("; ");
            sb.append(part);
        }
    }

    private YasvaraSigMigrate() {}

    static boolean isSessionAllowed(int installFlags) {
        return (installFlags & PackageManager.INSTALL_ALLOW_DIFFERENT_SIGNATURE) != 0;
    }

    @NonNull
    static Decision evaluate(
            int installFlags,
            @NonNull PackageSetting existingPs,
            @Nullable SharedUserSetting existingSus,
            @NonNull ParsedPackage incomingPkg,
            @Nullable SigningDetails platformSigningDetails) {
        int flags = 0;
        if (isSessionAllowed(installFlags)) {
            flags |= FLAG_FEATURE_ENABLED;
        }
        final SigningDetails incomingSd = incomingPkg.getSigningDetails();
        if (incomingSd != null
                && incomingSd != SigningDetails.UNKNOWN
                && incomingSd.getSignatures() != null
                && incomingSd.getSignatures().length > 0) {
            flags |= FLAG_HAS_VALID_INCOMING_SIG;
        }
        if (existingPs.isSystem()) flags |= FLAG_IS_SYSTEM;
        if (existingPs.isPrivileged()) flags |= FLAG_IS_PRIVILEGED;
        if (existingPs.isUpdatedSystemApp()) flags |= FLAG_IS_UPDATED_SYSTEM;
        if (existingPs.isPersistent() || incomingPkg.isPersistent()) flags |= FLAG_IS_PERSISTENT;
        if (incomingPkg.isApex()) flags |= FLAG_IS_APEX;
        if (incomingPkg.isStaticSharedLibrary() || incomingPkg.isSdkLibrary()) {
            flags |= FLAG_IS_SHARED_LIB;
        }
        if (existingSus != null
                || existingPs.hasSharedUser()
                || incomingPkg.getSharedUserId() != null) {
            flags |= FLAG_HAS_SHARED_UID;
        }
        if (platformSigningDetails != null && platformSigningDetails != SigningDetails.UNKNOWN) {
            final SigningDetails existingSd = existingPs.getSigningDetails();
            if (existingSd != null
                    && existingSd != SigningDetails.UNKNOWN
                    && existingSd.signaturesMatchExactly(platformSigningDetails)) {
                flags |= FLAG_EXISTING_PLATFORM_SIG;
            }
            if (incomingSd != null
                    && incomingSd != SigningDetails.UNKNOWN
                    && incomingSd.signaturesMatchExactly(platformSigningDetails)) {
                flags |= FLAG_INCOMING_PLATFORM_SIG;
            }
        }
        return new Decision(nativeEvaluateMigration(flags));
    }

    @NonNull
    static String fingerprint(@Nullable SigningDetails details) {
        if (details == null || details == SigningDetails.UNKNOWN) {
            return "<unknown>";
        }
        final Signature[] sigs = details.getSignatures();
        if (sigs == null || sigs.length == 0 || sigs[0] == null) {
            return "<none>";
        }
        final String hex = nativeCertSha256Hex(sigs[0].toByteArray());
        return hex != null ? hex : "<error>";
    }

    static void logMigrationAudit(
            @NonNull String packageName,
            @Nullable SigningDetails oldDetails,
            @Nullable SigningDetails newDetails,
            int hardeningMask) {
        Slog.w(TAG, "Different-signature in-place migration APPROVED for " + packageName
                + " | oldSha256=" + fingerprint(oldDetails)
                + " | newSha256=" + fingerprint(newDetails)
                + " | hardening=0x" + Integer.toHexString(hardeningMask));
    }

    @CriticalNative
    private static native long nativeEvaluateMigration(int inputFlags);

    @Nullable
    private static native String nativeCertSha256Hex(@NonNull byte[] certDer);
}
