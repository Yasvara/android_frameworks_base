/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.packageinstaller.v2.model

import android.content.Context
import android.content.pm.ComponentInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.PermissionInfo
import android.content.pm.Signature
import android.text.Html
import android.text.format.Formatter
import android.util.Log
import java.io.ByteArrayInputStream
import java.io.File
import java.security.MessageDigest
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate

/**
 * Computes an AppManager-inspired, UX-friendly diff between an installed package and an incoming
 * APK archive (or a structured package inspection summary for fresh installs).
 *
 * Covers:
 * - Version & APK size delta
 * - targetSdkVersion / minSdkVersion delta
 * - Signing certificate subject (CN/O) & SHA-256
 * - Requested & declared permissions (+ / -) with Dangerous and Signature badges
 * - Components (Activities, Services, Receivers, Providers) highlighting exported changes
 * - Hardware features & OpenGL ES version (+ / -)
 */
object YasvaraApkDiff {
    private const val TAG = "YasvaraApkDiff"

    data class ApkChangeSummary(
        val isUpdate: Boolean,
        val compactLine: String,
        val detailsHtml: String,
        val addedDangerousCount: Int,
        val addedSignaturePermCount: Int,
        val addedTotalPermCount: Int,
        val removedPermCount: Int,
        val addedExportedComponentCount: Int,
        val hasAnyChanges: Boolean,
    ) {
        fun formattedDetails(): CharSequence =
            Html.fromHtml(detailsHtml, Html.FROM_HTML_MODE_LEGACY)
    }

    @JvmStatic
    fun inspect(
        context: Context,
        incomingPkg: PackageInfo?,
        incomingFile: File?,
        isUpdate: Boolean,
    ): ApkChangeSummary? {
        if (incomingPkg == null) return null
        val pkgName = incomingPkg.packageName ?: return null
        val pm = context.packageManager

        val fullFlags = PackageManager.GET_PERMISSIONS or
            PackageManager.GET_SIGNING_CERTIFICATES or
            PackageManager.GET_ACTIVITIES or
            PackageManager.GET_SERVICES or
            PackageManager.GET_RECEIVERS or
            PackageManager.GET_PROVIDERS or
            PackageManager.GET_CONFIGURATIONS

        val fullIncoming: PackageInfo = if (incomingFile != null && incomingFile.exists()) {
            try {
                pm.getPackageArchiveInfo(incomingFile.absolutePath, fullFlags) ?: incomingPkg
            } catch (t: Throwable) {
                Log.w(TAG, "Full archive parse failed, falling back to basic PackageInfo", t)
                incomingPkg
            }
        } else {
            incomingPkg
        }

        val existingPkg: PackageInfo? = if (isUpdate) {
            try {
                pm.getPackageInfo(
                    pkgName,
                    fullFlags or PackageManager.MATCH_UNINSTALLED_PACKAGES
                )
            } catch (e: PackageManager.NameNotFoundException) {
                null
            }
        } else {
            null
        }

        val incomingSize = incomingFile?.takeIf { it.exists() }?.length() ?: -1L
        val existingSize = existingPkg?.applicationInfo?.sourceDir
            ?.let { File(it) }?.takeIf { it.exists() }?.length() ?: -1L

        val incomingPerms = collectPermissions(fullIncoming)
        val existingPerms = if (existingPkg != null) collectPermissions(existingPkg) else emptySet()
        val addedPerms = (incomingPerms - existingPerms).sorted()
        val removedPerms = (existingPerms - incomingPerms).sorted()

        val addedDangerous = mutableListOf<String>()
        val addedSignature = mutableListOf<String>()
        val addedNormal = mutableListOf<String>()
        for (perm in addedPerms) {
            when (classifyPermission(pm, perm)) {
                PermClass.DANGEROUS -> addedDangerous += perm
                PermClass.SIGNATURE -> addedSignature += perm
                PermClass.NORMAL -> addedNormal += perm
            }
        }

        val incomingComps = collectComponents(fullIncoming)
        val existingComps = if (existingPkg != null) collectComponents(existingPkg) else emptyMap()
        val addedComps = (incomingComps.keys - existingComps.keys).sorted()
        val removedComps = (existingComps.keys - incomingComps.keys).sorted()
        val addedExported = addedComps.filter { incomingComps[it]?.exported == true }

        val incomingFeatures = collectFeatures(fullIncoming)
        val existingFeatures = if (existingPkg != null) collectFeatures(existingPkg) else emptySet()
        val addedFeatures = (incomingFeatures - existingFeatures).sorted()
        val removedFeatures = (existingFeatures - incomingFeatures).sorted()

        // Build compact 1-line summary (UX-friendly at-a-glance chips)
        val chips = mutableListOf<String>()
        val inVer = fullIncoming.versionName ?: fullIncoming.longVersionCode.toString()
        if (existingPkg != null) {
            val exVer = existingPkg.versionName ?: existingPkg.longVersionCode.toString()
            if (exVer != inVer || existingPkg.longVersionCode != fullIncoming.longVersionCode) {
                chips += "$exVer → $inVer"
            } else {
                chips += "v$inVer"
            }
        } else {
            chips += "v$inVer"
        }

        val inTarget = fullIncoming.applicationInfo?.targetSdkVersion ?: 0
        val exTarget = existingPkg?.applicationInfo?.targetSdkVersion ?: 0
        if (existingPkg != null && exTarget > 0 && inTarget > 0 && exTarget != inTarget) {
            chips += "API $exTarget → $inTarget"
        } else if (inTarget > 0) {
            chips += "API $inTarget"
        }

        if (incomingSize > 0) {
            chips += Formatter.formatShortFileSize(context, incomingSize)
        }

        if (addedPerms.isNotEmpty()) {
            val warnPart = if (addedDangerous.isNotEmpty()) " (${addedDangerous.size} ⚠)" else ""
            chips += "+${addedPerms.size} perm$warnPart"
        } else if (removedPerms.isNotEmpty()) {
            chips += "-${removedPerms.size} perm"
        }

        if (addedExported.isNotEmpty()) {
            chips += "+${addedExported.size} exported"
        } else if (addedComps.isNotEmpty()) {
            chips += "+${addedComps.size} comp"
        }

        // Build rich HTML details with + (green) / - (red) AppManager-style diff
        val html = StringBuilder()
        val addColor = "#4CAF50"
        val remColor = "#EF5350"
        val warnColor = "#FFA726"

        // 1. Version, SDK & Size
        html.append("<b>Package &amp; SDK</b><br>")
        html.append("• ID: <tt>").append(esc(pkgName)).append("</tt><br>")
        if (existingPkg != null) {
            val exVer = "${existingPkg.versionName ?: "?"} (${existingPkg.longVersionCode})"
            val inVerFull = "${fullIncoming.versionName ?: "?"} (${fullIncoming.longVersionCode})"
            if (exVer != inVerFull) {
                html.append("<font color=\"$remColor\">- ").append(esc(exVer)).append("</font><br>")
                html.append("<font color=\"$addColor\">+ ").append(esc(inVerFull)).append("</font><br>")
            } else {
                html.append("• Version: ").append(esc(inVerFull)).append("<br>")
            }
            val exMin = existingPkg.applicationInfo?.minSdkVersion ?: 0
            val inMin = fullIncoming.applicationInfo?.minSdkVersion ?: 0
            if (exTarget != inTarget || exMin != inMin) {
                html.append("<font color=\"$remColor\">- targetSdk $exTarget, minSdk $exMin</font><br>")
                html.append("<font color=\"$addColor\">+ targetSdk $inTarget, minSdk $inMin</font><br>")
            } else {
                html.append("• targetSdk $inTarget, minSdk $inMin<br>")
            }
            if (existingSize > 0 && incomingSize > 0) {
                html.append("• Size: ")
                    .append(esc(Formatter.formatShortFileSize(context, existingSize)))
                    .append(" → ")
                    .append(esc(Formatter.formatShortFileSize(context, incomingSize)))
                    .append("<br>")
            }
        } else {
            val inMin = fullIncoming.applicationInfo?.minSdkVersion ?: 0
            html.append("• Version: ")
                .append(esc("${fullIncoming.versionName ?: "?"} (${fullIncoming.longVersionCode})"))
                .append("<br>")
            html.append("• targetSdk $inTarget, minSdk $inMin<br>")
            if (incomingSize > 0) {
                html.append("• Size: ")
                    .append(esc(Formatter.formatShortFileSize(context, incomingSize)))
                    .append("<br>")
            }
        }

        // 2. Signing Certificate
        val inSig = fullIncoming.signingInfo?.apkContentsSigners?.firstOrNull()
        val exSig = existingPkg?.signingInfo?.apkContentsSigners?.firstOrNull()
        if (inSig != null) {
            html.append("<br><b>Signing Certificate</b><br>")
            val inSubj = readableCertSubject(inSig)
            val inShaShort = shortSha256(inSig)
            if (exSig != null && !exSig.toByteArray().contentEquals(inSig.toByteArray())) {
                html.append("<font color=\"$remColor\">- ")
                    .append(esc("${readableCertSubject(exSig)} (${shortSha256(exSig)})"))
                    .append("</font><br>")
                html.append("<font color=\"$addColor\">+ ")
                    .append(esc("$inSubj ($inShaShort)"))
                    .append("</font><br>")
            } else {
                html.append("• ").append(esc("$inSubj ($inShaShort)")).append("<br>")
            }
        }

        // 3. Permissions
        html.append("<br><b>Permissions</b><br>")
        if (addedPerms.isEmpty() && removedPerms.isEmpty()) {
            html.append("• No permission changes<br>")
        } else {
            for (p in addedDangerous) {
                html.append("<font color=\"$warnColor\"><b>+ ⚠ ")
                    .append(esc(friendlyPerm(pm, p)))
                    .append("</b></font> <small>(dangerous)</small><br>")
            }
            for (p in addedSignature) {
                html.append("<font color=\"$addColor\">+ 🔒 ")
                    .append(esc(friendlyPerm(pm, p)))
                    .append("</font> <small>(signature)</small><br>")
            }
            for (p in addedNormal.take(12)) {
                html.append("<font color=\"$addColor\">+ ")
                    .append(esc(friendlyPerm(pm, p)))
                    .append("</font><br>")
            }
            if (addedNormal.size > 12) {
                html.append("<font color=\"$addColor\">+ …and ${addedNormal.size - 12} more</font><br>")
            }
            for (p in removedPerms.take(8)) {
                html.append("<font color=\"$remColor\">- ")
                    .append(esc(friendlyPerm(pm, p)))
                    .append("</font><br>")
            }
            if (removedPerms.size > 8) {
                html.append("<font color=\"$remColor\">- …and ${removedPerms.size - 8} more removed</font><br>")
            }
        }

        // 4. Components (Activities, Services, Receivers, Providers)
        if (addedComps.isNotEmpty() || removedComps.isNotEmpty()) {
            html.append("<br><b>Components (+${addedComps.size} / -${removedComps.size})</b><br>")
            val prioritizedAdded = (addedExported + (addedComps - addedExported.toSet())).take(10)
            for (name in prioritizedAdded) {
                val meta = incomingComps[name]
                val expTag = if (meta?.exported == true) " [exported]" else ""
                val kind = meta?.kind ?: "Comp"
                html.append("<font color=\"$addColor\">+ ")
                    .append(esc("$kind: ${shortName(pkgName, name)}$expTag"))
                    .append("</font><br>")
            }
            if (addedComps.size > prioritizedAdded.size) {
                html.append("<font color=\"$addColor\">+ …and ${addedComps.size - prioritizedAdded.size} more components</font><br>")
            }
            for (name in removedComps.take(6)) {
                val kind = existingComps[name]?.kind ?: "Comp"
                html.append("<font color=\"$remColor\">- ")
                    .append(esc("$kind: ${shortName(pkgName, name)}"))
                    .append("</font><br>")
            }
            if (removedComps.size > 6) {
                html.append("<font color=\"$remColor\">- …and ${removedComps.size - 6} more removed</font><br>")
            }
        }

        // 5. Hardware Features
        if (addedFeatures.isNotEmpty() || removedFeatures.isNotEmpty()) {
            html.append("<br><b>Features</b><br>")
            for (f in addedFeatures.take(8)) {
                html.append("<font color=\"$addColor\">+ ").append(esc(f)).append("</font><br>")
            }
            for (f in removedFeatures.take(6)) {
                html.append("<font color=\"$remColor\">- ").append(esc(f)).append("</font><br>")
            }
        }

        val hasAnyChanges = addedPerms.isNotEmpty() || removedPerms.isNotEmpty() ||
            addedComps.isNotEmpty() || removedComps.isNotEmpty() ||
            addedFeatures.isNotEmpty() || removedFeatures.isNotEmpty() ||
            (existingPkg != null && existingPkg.longVersionCode != fullIncoming.longVersionCode)

        return ApkChangeSummary(
            isUpdate = existingPkg != null,
            compactLine = chips.joinToString(" • "),
            detailsHtml = html.toString().trimEnd(),
            addedDangerousCount = addedDangerous.size,
            addedSignaturePermCount = addedSignature.size,
            addedTotalPermCount = addedPerms.size,
            removedPermCount = removedPerms.size,
            addedExportedComponentCount = addedExported.size,
            hasAnyChanges = hasAnyChanges,
        )
    }

    @JvmStatic
    fun readableCertSubject(sig: Signature): String {
        return try {
            val cf = CertificateFactory.getInstance("X.509")
            val cert = cf.generateCertificate(ByteArrayInputStream(sig.toByteArray())) as X509Certificate
            val dn = cert.subjectX500Principal?.name ?: return "Unknown signer"
            val cn = extractDnField(dn, "CN")
            val org = extractDnField(dn, "O")
            when {
                !cn.isNullOrEmpty() && !org.isNullOrEmpty() && cn != org -> "$cn ($org)"
                !cn.isNullOrEmpty() -> cn
                !org.isNullOrEmpty() -> org
                else -> dn.take(48)
            }
        } catch (t: Throwable) {
            "Unknown signer"
        }
    }

    private fun extractDnField(dn: String, key: String): String? {
        val prefix = "$key="
        for (part in dn.split(',')) {
            val trimmed = part.trim()
            if (trimmed.startsWith(prefix, ignoreCase = true)) {
                return trimmed.substring(prefix.length).trim().trim('"')
            }
        }
        return null
    }

    private fun shortSha256(sig: Signature): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(sig.toByteArray())
        val sb = StringBuilder(23)
        for (i in 0 until minOf(6, digest.size)) {
            if (i > 0) sb.append(':')
            val b = digest[i].toInt() and 0xFF
            sb.append(HEX[b ushr 4]).append(HEX[b and 0x0F])
        }
        sb.append(":…")
        return sb.toString()
    }

    private enum class PermClass { DANGEROUS, SIGNATURE, NORMAL }

    private fun classifyPermission(pm: PackageManager, perm: String): PermClass {
        return try {
            val info = pm.getPermissionInfo(perm, 0)
            when (info.protection) {
                PermissionInfo.PROTECTION_DANGEROUS -> PermClass.DANGEROUS
                PermissionInfo.PROTECTION_SIGNATURE -> PermClass.SIGNATURE
                else -> PermClass.NORMAL
            }
        } catch (e: PackageManager.NameNotFoundException) {
            PermClass.NORMAL
        }
    }

    private fun friendlyPerm(pm: PackageManager, perm: String): String {
        return try {
            val label = pm.getPermissionInfo(perm, 0).loadLabel(pm).toString()
            val shortPerm = perm.substringAfterLast('.')
            if (label.isNotBlank() && !label.equals(perm, ignoreCase = true)) {
                "$label ($shortPerm)"
            } else {
                shortPerm
            }
        } catch (e: PackageManager.NameNotFoundException) {
            perm.substringAfterLast('.')
        }
    }

    private fun collectPermissions(pkg: PackageInfo): Set<String> {
        val set = HashSet<String>()
        pkg.requestedPermissions?.forEach { if (!it.isNullOrEmpty()) set += it }
        pkg.permissions?.forEach { if (!it.name.isNullOrEmpty()) set += it.name }
        return set
    }

    private data class CompMeta(val kind: String, val exported: Boolean)

    private fun collectComponents(pkg: PackageInfo): Map<String, CompMeta> {
        val map = LinkedHashMap<String, CompMeta>()
        fun addAll(arr: Array<out ComponentInfo>?, kind: String) {
            arr?.forEach { c ->
                if (!c.name.isNullOrEmpty()) {
                    map[c.name] = CompMeta(kind, c.exported)
                }
            }
        }
        addAll(pkg.activities, "Activity")
        addAll(pkg.services, "Service")
        addAll(pkg.receivers, "Receiver")
        addAll(pkg.providers, "Provider")
        return map
    }

    private fun collectFeatures(pkg: PackageInfo): Set<String> {
        val set = HashSet<String>()
        pkg.reqFeatures?.forEach { f ->
            if (!f.name.isNullOrEmpty()) {
                set += f.name.removePrefix("android.hardware.")
            } else if (f.reqGlEsVersion != 0) {
                val major = (f.reqGlEsVersion and 0xFFFF0000.toInt()) ushr 16
                val minor = f.reqGlEsVersion and 0xFFFF
                set += "OpenGL ES $major.$minor"
            }
        }
        return set
    }

    private fun shortName(pkgName: String, compName: String): String =
        if (compName.startsWith(pkgName)) compName.removePrefix(pkgName) else compName

    private fun esc(s: String): String = Html.escapeHtml(s)

    private val HEX = "0123456789ABCDEF".toCharArray()
}
