/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.packageinstaller.v2.model

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.content.pm.SigningInfo
import android.util.Log
import java.security.MessageDigest

/**
 * Inspects signing certificates, version metadata, and migration eligibility when an incoming
 * APK updates an already-installed package.
 *
 * Correctly accounts for APK signing schemes v1/v2/v3/v4 and v3 certificate rotation lineage:
 * if the incoming and installed packages share a current signer or a valid signing history
 * ancestor, returns {@code null} (normal update, zero UI overhead).
 */
object YasvaraSignatureDiff {
    private const val TAG = "YasvaraSignatureDiff"

    data class SignatureMismatchInfo(
        val packageName: String,
        val installedVersionName: String,
        val installedVersionCode: Long,
        val incomingVersionName: String,
        val incomingVersionCode: Long,
        val isDowngrade: Boolean,
        val installedFingerprintSha256: String,
        val incomingFingerprintSha256: String,
        val installedSubject: String,
        val incomingSubject: String,
        val hasSharedUserId: Boolean,
        val isSystemOrPrivileged: Boolean,
        val canMigrateInPlace: Boolean,
        val blockReason: String?,
    )

    @JvmStatic
    fun inspect(context: Context, incomingPkg: PackageInfo?): SignatureMismatchInfo? {
        if (incomingPkg == null) return null
        val pkgName = incomingPkg.packageName ?: return null
        val incomingSigning = incomingPkg.signingInfo ?: return null
        val incomingCurrent = incomingSigning.apkContentsSigners
        if (incomingCurrent == null || incomingCurrent.isEmpty()) return null

        val pm = context.packageManager
        val existingPkg = try {
            pm.getPackageInfo(
                pkgName,
                PackageManager.GET_SIGNING_CERTIFICATES
                    or PackageManager.MATCH_UNINSTALLED_PACKAGES
            )
        } catch (e: PackageManager.NameNotFoundException) {
            return null
        }

        val existingSigning = existingPkg.signingInfo ?: return null
        val existingCurrent = existingSigning.apkContentsSigners
        if (existingCurrent == null || existingCurrent.isEmpty()) return null

        // Same current signer(s) or valid v3 certificate rotation lineage -> normal update.
        if (isCompatibleSigning(existingSigning, incomingSigning)) {
            return null
        }

        val existingFlags = existingPkg.applicationInfo?.flags ?: 0
        val isSystemOrPrivileged =
            (existingFlags and (ApplicationInfo.FLAG_SYSTEM
                or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) != 0
        val hasSharedUserId =
            !existingPkg.sharedUserId.isNullOrEmpty() || !incomingPkg.sharedUserId.isNullOrEmpty()
        val installedVc = existingPkg.longVersionCode
        val incomingVc = incomingPkg.longVersionCode
        val isDowngrade = incomingVc < installedVc

        val canMigrateInPlace = !isSystemOrPrivileged && !hasSharedUserId && !isDowngrade
        val blockReason = when {
            isSystemOrPrivileged ->
                "System or privileged apps cannot change signing certificates in-place."
            hasSharedUserId ->
                "This app uses a shared UID (${existingPkg.sharedUserId ?: incomingPkg.sharedUserId}). " +
                    "In-place migration is blocked to protect shared-UID isolation; uninstall and reinstall instead."
            isDowngrade ->
                "Incoming version ($incomingVc) is older than installed version ($installedVc)."
            else -> null
        }

        return SignatureMismatchInfo(
            packageName = pkgName,
            installedVersionName = existingPkg.versionName ?: installedVc.toString(),
            installedVersionCode = installedVc,
            incomingVersionName = incomingPkg.versionName ?: incomingVc.toString(),
            incomingVersionCode = incomingVc,
            isDowngrade = isDowngrade,
            installedFingerprintSha256 = sha256ColonHex(existingCurrent[0]),
            incomingFingerprintSha256 = sha256ColonHex(incomingCurrent[0]),
            installedSubject = YasvaraApkDiff.readableCertSubject(existingCurrent[0]),
            incomingSubject = YasvaraApkDiff.readableCertSubject(incomingCurrent[0]),
            hasSharedUserId = hasSharedUserId,
            isSystemOrPrivileged = isSystemOrPrivileged,
            canMigrateInPlace = canMigrateInPlace,
            blockReason = blockReason,
        )
    }

    /**
     * Enables or disables per-installation different-signature migration on an unsealed session.
     * PackageInstaller builds against system_current, so this invokes the hidden platform method
     * {@code PackageInstaller.Session#setAllowDifferentSignature(boolean)}.
     */
    @JvmStatic
    fun setAllowDifferentSignature(session: PackageInstaller.Session, allow: Boolean): Boolean {
        return try {
            val method = PackageInstaller.Session::class.java.getMethod(
                "setAllowDifferentSignature",
                Boolean::class.javaPrimitiveType
            )
            method.invoke(session, allow)
            true
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to set allowDifferentSignature=$allow on session", t)
            false
        }
    }

    private fun isCompatibleSigning(existing: SigningInfo, incoming: SigningInfo): Boolean {
        val existingCurrent = existing.apkContentsSigners ?: return false
        val incomingCurrent = incoming.apkContentsSigners ?: return false

        // Exact signer set match (v1/v2/v3/v4).
        if (existingCurrent.size == incomingCurrent.size) {
            val existingSet = existingCurrent.map { it.toByteArray().contentHashCode() to it }.toSet()
            if (incomingCurrent.all { inc ->
                    existingCurrent.any { ex -> ex.toByteArray().contentEquals(inc.toByteArray()) }
                } && existingSet.size == existingCurrent.size) {
                return true
            }
        }

        // Valid v3 certificate rotation lineage: existing signer is in incoming history (forward
        // rotation) or incoming signer is in existing history (rollback with lineage).
        if (incoming.hasPastSigningCertificates()) {
            val incomingHistory = incoming.signingCertificateHistory
            if (incomingHistory != null && existingCurrent.size == 1) {
                val target = existingCurrent[0].toByteArray()
                if (incomingHistory.any { it.toByteArray().contentEquals(target) }) {
                    return true
                }
            }
        }
        if (existing.hasPastSigningCertificates()) {
            val existingHistory = existing.signingCertificateHistory
            if (existingHistory != null && incomingCurrent.size == 1) {
                val target = incomingCurrent[0].toByteArray()
                if (existingHistory.any { it.toByteArray().contentEquals(target) }) {
                    return true
                }
            }
        }
        return false
    }

    private fun sha256ColonHex(sig: Signature): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(sig.toByteArray())
        val sb = StringBuilder(digest.size * 3 - 1)
        for (i in digest.indices) {
            if (i > 0) sb.append(':')
            val b = digest[i].toInt() and 0xFF
            sb.append(HEX_CHARS[b ushr 4])
            sb.append(HEX_CHARS[b and 0x0F])
        }
        return sb.toString()
    }

    private val HEX_CHARS = "0123456789ABCDEF".toCharArray()
}
