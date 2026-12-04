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
import kotlin.math.roundToInt

/**
 * The typefaces faces draw with. Only fonts that ship in the system image under an open licence
 * are used: Google Sans Flex and Roboto Flex (both variable) and the system monospace.
 */
object ClockFonts {
    private val flexFont: Font? by lazy { findSystemFont("GoogleSansFlex") ?: robotoFont }
    private val robotoFont: Font? by lazy { findSystemFont("RobotoFlex") }

    /** Google Sans Flex, variable in weight, width, roundness and optical size. */
    val flex: Typeface by lazy { flexFont?.let(::buildTypeface) ?: roboto }

    /** Roboto Flex, variable in weight, width and optical size. */
    val roboto: Typeface by lazy { robotoFont?.let(::buildTypeface) ?: Typeface.DEFAULT }

    val mono: Typeface by lazy { Typeface.MONOSPACE }

    private val variedCache = LruCache<String, Typeface>(32)

    /** Finds a font file by name among the installed fonts, so no path is hard-coded. */
    private fun findSystemFont(fileName: String): Font? =
        SystemFonts.getAvailableFonts().firstOrNull {
            it.file?.name?.startsWith(fileName) == true
        }

    private fun buildTypeface(font: Font): Typeface? =
        runCatching {
            Typeface.CustomFallbackBuilder(FontFamily.Builder(font).build())
                .setSystemFallback("sans-serif")
                .build()
        }.getOrNull()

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
