/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.yasvara.clocks

import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.fonts.Font
import android.graphics.fonts.FontFamily
import android.graphics.fonts.SystemFonts
import android.util.LruCache
import java.io.File
import kotlin.math.roundToInt

/**
 * Cached variable typefaces used by Yasvara clock faces.
 *
 * Supports system variable fonts (Google Sans Flex, Roboto Flex) plus prebuilt iOS 27.2.1
 * variable fonts (`SFUI.ttf`, `SFUIRounded.ttf`, `NewYork.ttf`) from `/system_ext/fonts/` with
 * automatic fallback to Google Sans Flex when not installed.
 */
object ClockFonts {
    private val flexFont: Font? by lazy { findSystemFont("GoogleSansFlex") ?: robotoFont }
    private val robotoFont: Font? by lazy { findSystemFont("RobotoFlex") }
    private val sfuiFile: File? by lazy { findFontFile("SFUI.ttf") }
    private val sfuiRoundedFile: File? by lazy { findFontFile("SFUIRounded.ttf") }
    private val newYorkFile: File? by lazy { findFontFile("NewYork.ttf") }

    /** Google Sans Flex, variable in weight, width, roundness and optical size. */
    val flex: Typeface by lazy { flexFont?.let(::buildTypeface) ?: roboto }

    /** Roboto Flex, variable in weight, width and optical size. */
    val roboto: Typeface by lazy { robotoFont?.let(::buildTypeface) ?: Typeface.DEFAULT }

    /** iOS 27.2.1 `SFUI.ttf` (`wdth[30..150]`, `wght[1..1000]`, `opsz[17..96]`). */
    val sfui: Typeface by lazy { sfuiFile?.let(::buildTypefaceFromFile) ?: flex }

    /** iOS 27.2.1 `SFUIRounded.ttf` (`wght[1..1000]`, `GRAD[400..1000]`). */
    val sfuiRounded: Typeface by lazy { sfuiRoundedFile?.let(::buildTypefaceFromFile) ?: sfui }

    /** iOS 27.2.1 `NewYork.ttf` (`opsz[12..256]`, `wght[400..1000]`). */
    val newYork: Typeface by lazy { newYorkFile?.let(::buildTypefaceFromFile) ?: flex }

    val mono: Typeface by lazy { Typeface.MONOSPACE }

    private val variedCache = LruCache<String, Typeface>(48)

    private fun findSystemFont(fileName: String): Font? =
        SystemFonts.getAvailableFonts().firstOrNull {
            it.file?.name?.startsWith(fileName) == true
        }

    private fun findFontFile(exactName: String): File? {
        SystemFonts.getAvailableFonts()
            .firstOrNull { it.file?.name.equals(exactName, ignoreCase = true) }
            ?.file
            ?.takeIf { it.isFile && it.canRead() }
            ?.let { return it }
        for (dir in arrayOf("/system_ext/fonts", "/product/fonts", "/system/fonts")) {
            val f = File(dir, exactName)
            if (f.isFile && f.canRead()) return f
        }
        return null
    }

    private fun buildTypeface(font: Font): Typeface? =
        runCatching {
            Typeface.CustomFallbackBuilder(FontFamily.Builder(font).build())
                .setSystemFallback("sans-serif")
                .build()
        }.getOrNull()

    private fun buildTypefaceFromFile(file: File): Typeface? =
        runCatching {
            val font = Font.Builder(file).build()
            Typeface.CustomFallbackBuilder(FontFamily.Builder(font).build())
                .setSystemFallback("sans-serif")
                .build()
        }.getOrNull()

    /**
     * Returns a cached variable `SFUI.ttf` [Typeface] with exact quantized `'wght'`, `'wdth'`
     * (`30..150`), and `'opsz'` (`17..96`) axes baked in, eliminating per-frame Minikin churn.
     */
    fun variedSfuiTypeface(
        weight: Float,
        width: Float = 100f,
        opsz: Float = 96f,
    ): Typeface {
        val srcFile = sfuiFile ?: return variedTypeface(flex, weight, width, 16f)
        val qw = ((weight / 10f).roundToInt() * 10).coerceIn(100, 1000)
        val qx = ((width / 2f).roundToInt() * 2).coerceIn(30, 150)
        val qo = ((opsz / 4f).roundToInt() * 4).coerceIn(17, 96)
        val key = "SFUI:$qw:$qx:$qo"
        synchronized(variedCache) {
            variedCache.get(key)?.let { return it }
        }
        val varStr = "'wght' $qw, 'wdth' $qx, 'opsz' $qo"
        val built =
            runCatching {
                val varied = Font.Builder(srcFile).setFontVariationSettings(varStr).build()
                Typeface.CustomFallbackBuilder(FontFamily.Builder(varied).build())
                    .setSystemFallback("sans-serif")
                    .build()
            }.getOrNull() ?: return sfui
        synchronized(variedCache) {
            variedCache.put(key, built)
        }
        return built
    }

    /** Applies cached variable `SFUI.ttf` axes onto [paint] with zero per-frame native churn. */
    fun applySfuiVariation(
        paint: Paint,
        weight: Float,
        width: Float = 100f,
        opsz: Float = 96f,
    ) {
        paint.typeface = variedSfuiTypeface(weight, width, opsz)
    }

    /**
     * Returns a cached variable [Typeface] with quantized axes baked in, eliminating per-frame
     * `Paint.setFontVariationSettings()` native Minikin/SkTypeface churn & heap fragmentation.
     */
    fun variedTypeface(
        base: Typeface,
        weight: Float,
        width: Float = 100f,
        roundness: Float = 0f,
    ): Typeface {
        if (base === mono) return mono
        if (base === sfui) return variedSfuiTypeface(weight, width, 96f)
        val srcFont =
            when {
                base === flex -> flexFont
                base === roboto -> robotoFont
                else -> return base
            } ?: return base
        val srcFile = srcFont.file ?: return base
        val qw = ((weight / 10f).roundToInt() * 10).coerceIn(100, 1000)
        val qx = ((width / 2f).roundToInt() * 2).coerceIn(24, 152)
        val qr = ((roundness / 5f).roundToInt() * 5).coerceIn(0, 100)
        val tag = if (base === flex) "F" else "R"
        val key = "$tag:$qw:$qx:$qr"
        synchronized(variedCache) {
            variedCache.get(key)?.let { return it }
        }
        val varStr = "'wght' $qw, 'wdth' $qx, 'ROND' $qr"
        val built =
            runCatching {
                val varied = Font.Builder(srcFile).setFontVariationSettings(varStr).build()
                Typeface.CustomFallbackBuilder(FontFamily.Builder(varied).build())
                    .setSystemFallback("sans-serif")
                    .build()
            }.getOrNull() ?: return base
        synchronized(variedCache) {
            variedCache.put(key, built)
        }
        return built
    }

    /** Applies [base] with cached variation axes onto [paint] without per-frame native churn. */
    fun applyVariation(
        paint: Paint,
        base: Typeface,
        weight: Float,
        width: Float = 100f,
        roundness: Float = 0f,
    ) {
        if (base === mono) {
            paint.typeface = mono
            return
        }
        if (base === sfui) {
            applySfuiVariation(paint, weight, width, 96f)
            return
        }
        val varied = variedTypeface(base, weight, width, roundness)
        paint.typeface = varied
        if (varied === base) {
            paint.fontVariationSettings = variation(weight, width, roundness)
        }
    }

    /** Font variation settings for [weight], [width] and [roundness] (Google Sans Flex axes). */
    fun variation(weight: Float, width: Float = 100f, roundness: Float = 0f) =
        "'wght' ${weight.toInt()}, 'wdth' ${width.toInt()}, 'ROND' ${roundness.toInt()}"
}
