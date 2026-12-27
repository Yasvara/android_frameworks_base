/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.yasvara.theme

import com.android.systemui.Dumpable
import com.android.systemui.dagger.SysUISingleton
import com.android.systemui.dump.DumpManager
import java.io.PrintWriter
import javax.inject.Inject

/**
 * What the Yasvara colour and theme features have applied, for `dumpsys` and for Laras to check
 * against what it asked for.
 */
@SysUISingleton
class YasThemeState
@Inject
constructor(
    private val themeSafeMode: ThemeSafeMode,
    private val colorSafeMode: ColorSafeMode,
    dumpManager: DumpManager,
) : Dumpable {

    /** The fingerprint of the applied colour scheme, or null while stock colours are in use. */
    @Volatile var fingerprint: String? = null

    /** What the applied colour scheme was built from, for dumpsys. */
    @Volatile var summary: String? = null

    /** Active Yasvara QS style id (`aosp`, `hyperos4`, `coloros`). */
    @Volatile var qsStyle: String = YasQsStyles.AOSP

    /** Active Yasvara QS portrait column count. */
    @Volatile var qsColumnsPortrait: Int = YasQsConfig.DEFAULT.columnsPortrait

    /** Whether QS tiles hide text labels (wordless mode). */
    @Volatile var qsWordlessTiles: Boolean = YasQsConfig.DEFAULT.wordlessTiles

    /** Normalized skin style ids that currently have custom `qs.layouts` entries loaded. */
    @Volatile var qsLayoutStyles: Set<String> = emptySet()

    /** Active Yasvara Power Menu style id (`aosp`, `hyperos4`, `coloros`). */
    @Volatile var powerMenuStyle: String = YasPowerMenuStyles.AOSP

    /** Active Yasvara Volume Dialog style id (`aosp`, `hyperos4`, `coloros`, `ios27`). */
    @Volatile var volumeDialogStyle: String = YasVolumeDialogStyles.AOSP

    /** Active Yasvara Lock Screen skin style id (`aosp`, `ios27`). */
    @Volatile var lockscreenStyle: String = YasLockscreenStyles.AOSP

    /** Active Yasvara Kaca Engine blur configuration summary. */
    @Volatile var blurSummary: String = "stock"

    init {
        dumpManager.registerNormalDumpable(TAG, this)
    }

    /** Updates QS, Power Menu, Volume Dialog, Lock Screen, and custom QS layout summary state atomically. */
    fun updateThemeSurfaces(
        qs: YasQsConfig,
        powerMenu: YasPowerMenuConfig,
        volumeDialog: YasVolumeDialogConfig,
        layoutStyles: Set<String> = qsLayoutStyles,
        lockscreen: YasLockscreenConfig = YasLockscreenConfig.DEFAULT,
    ) {
        qsStyle = qs.style
        qsColumnsPortrait = qs.columnsPortrait
        qsWordlessTiles = qs.wordlessTiles
        qsLayoutStyles = layoutStyles
        powerMenuStyle = powerMenu.style
        volumeDialogStyle = volumeDialog.style
        lockscreenStyle = lockscreen.style
    }

    override fun dump(pw: PrintWriter, args: Array<out String>) {
        pw.println("YasThemeState:")
        pw.println("  colorFingerprint=$fingerprint")
        pw.println("  color=${summary ?: "stock"}")
        pw.println("  qsStyle=$qsStyle")
        pw.println("  qsColumnsPortrait=$qsColumnsPortrait")
        pw.println("  qsWordlessTiles=$qsWordlessTiles")
        pw.println(
            "  qsLayouts=${if (qsLayoutStyles.isEmpty()) "default" else qsLayoutStyles.sorted().joinToString(",")}"
        )
        pw.println("  powerMenuStyle=$powerMenuStyle")
        pw.println("  volumeDialogStyle=$volumeDialogStyle")
        pw.println("  lockscreenStyle=$lockscreenStyle")
        pw.println("  kaca=$blurSummary")
        themeSafeMode.dump(pw)
        colorSafeMode.dump(pw)
    }

    private companion object {
        const val TAG = "YasThemeState"
    }
}
