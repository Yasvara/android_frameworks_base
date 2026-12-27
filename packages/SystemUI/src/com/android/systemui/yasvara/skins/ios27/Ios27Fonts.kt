/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.yasvara.skins.ios27

import android.graphics.Typeface
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import java.io.File

/**
 * Shared lazy loader for baked iOS 27.2.1 (`24B156`) variable system fonts prebuilt into
 * `/system_ext/fonts/`:
 * - `SFUI.ttf` (`wght` 1..1000, `opsz` 17..96 [default 28], `wdth` 30..150, `GRAD` 400..1000)
 * - `SFUIRounded.ttf` (`wght` 1..1000, `GRAD` 400..1000)
 * - `NewYork.ttf` (`wght` 400..1000, `opsz` 12..256, `GRAD` 0..1)
 *
 * Exposes both multi-weight Compose variable [FontFamily] instances (`sfui`, `sfuiRounded`,
 * `newYork`) AND pre-baked single-weight [FontFamily] instances created via
 * `Typeface.Builder(file).setFontVariationSettings("'wght' ...").build()` (`sfuiRegular`,
 * `sfuiMedium`, `sfuiSemiBold`, `sfuiBold`, etc.) to guarantee exact Apple optical weights across
 * every text surface with safe [FontFamily.SansSerif] / [FontFamily.Serif] fallback if any font
 * file is absent.
 */
object Ios27Fonts {
    private const val SFUI_PATH = "/system_ext/fonts/SFUI.ttf"
    private const val SFUI_ROUNDED_PATH = "/system_ext/fonts/SFUIRounded.ttf"
    private const val NEW_YORK_PATH = "/system_ext/fonts/NewYork.ttf"

    private val SF_VARIABLE_WEIGHTS =
        listOf(
            FontWeight.Light,
            FontWeight.Normal,
            FontWeight.Medium,
            FontWeight.SemiBold,
            FontWeight.Bold,
            FontWeight.ExtraBold,
        )

    private val NEW_YORK_VARIABLE_WEIGHTS =
        listOf(
            FontWeight.Normal,
            FontWeight.Medium,
            FontWeight.SemiBold,
            FontWeight.Bold,
            FontWeight.ExtraBold,
        )

    // ── Multi-Weight Variable Compose FontFamilies (honors Text fontWeight) ──

    /** Full variable `SFUI.ttf` family supporting `Light` through `ExtraBold`. */
    val sfui: FontFamily by lazy {
        loadVariableFontFamily(
            path = SFUI_PATH,
            weights = SF_VARIABLE_WEIGHTS,
            fallback = FontFamily.SansSerif,
        )
    }

    /** Full variable `SFUIRounded.ttf` family supporting `Light` through `ExtraBold`. */
    val sfuiRounded: FontFamily by lazy {
        loadVariableFontFamily(
            path = SFUI_ROUNDED_PATH,
            weights = SF_VARIABLE_WEIGHTS,
            fallback = FontFamily.SansSerif,
        )
    }

    /** Full variable `NewYork.ttf` serif family supporting `Normal` (400) through `ExtraBold`. */
    val newYork: FontFamily by lazy {
        loadVariableFontFamily(
            path = NEW_YORK_PATH,
            weights = NEW_YORK_VARIABLE_WEIGHTS,
            fallback = FontFamily.Serif,
        )
    }

    // ── Guaranteed Exact-Weight Single-Axis Typeface.Builder FontFamilies ────

    /** `SFUI.ttf` Regular (`wght=400`): `"slide to power off"`, status toasts, body labels. */
    val sfuiRegular: FontFamily by lazy {
        loadWeightedFontFamily(SFUI_PATH, weight = 400, fallback = FontFamily.SansSerif)
    }

    /** `SFUI.ttf` Medium (`wght=500`): Focus pill label, secondary subtitles, slider labels. */
    val sfuiMedium: FontFamily by lazy {
        loadWeightedFontFamily(SFUI_PATH, weight = 500, fallback = FontFamily.SansSerif)
    }

    /** `SFUI.ttf` SemiBold (`wght=600`): `"Not Playing"`, Lock Screen date, CC headings. */
    val sfuiSemiBold: FontFamily by lazy {
        loadWeightedFontFamily(SFUI_PATH, weight = 600, fallback = FontFamily.SansSerif)
    }

    /** `SFUI.ttf` Bold (`wght=700`): emphasized badges and prominent controls. */
    val sfuiBold: FontFamily by lazy {
        loadWeightedFontFamily(SFUI_PATH, weight = 700, fallback = FontFamily.SansSerif)
    }

    /** `SFUIRounded.ttf` Regular (`wght=400`). */
    val sfuiRoundedRegular: FontFamily by lazy {
        loadWeightedFontFamily(SFUI_ROUNDED_PATH, weight = 400, fallback = FontFamily.SansSerif)
    }

    /** `SFUIRounded.ttf` Medium (`wght=500`). */
    val sfuiRoundedMedium: FontFamily by lazy {
        loadWeightedFontFamily(SFUI_ROUNDED_PATH, weight = 500, fallback = FontFamily.SansSerif)
    }

    /** `SFUIRounded.ttf` SemiBold (`wght=600`). */
    val sfuiRoundedSemiBold: FontFamily by lazy {
        loadWeightedFontFamily(SFUI_ROUNDED_PATH, weight = 600, fallback = FontFamily.SansSerif)
    }

    /** `SFUIRounded.ttf` Bold (`wght=700`). */
    val sfuiRoundedBold: FontFamily by lazy {
        loadWeightedFontFamily(SFUI_ROUNDED_PATH, weight = 700, fallback = FontFamily.SansSerif)
    }

    /** `NewYork.ttf` Regular (`wght=400`). */
    val newYorkRegular: FontFamily by lazy {
        loadWeightedFontFamily(NEW_YORK_PATH, weight = 400, fallback = FontFamily.Serif)
    }

    /** `NewYork.ttf` SemiBold (`wght=600`). */
    val newYorkSemiBold: FontFamily by lazy {
        loadWeightedFontFamily(NEW_YORK_PATH, weight = 600, fallback = FontFamily.Serif)
    }

    /** `NewYork.ttf` Bold (`wght=700`). */
    val newYorkBold: FontFamily by lazy {
        loadWeightedFontFamily(NEW_YORK_PATH, weight = 700, fallback = FontFamily.Serif)
    }

    // ── Raw Android Typefaces & Weight Resolver ──────────────────────────────

    private val sfuiTypefaceRegular: Typeface by lazy {
        loadWeightedTypeface(SFUI_PATH, weight = 400) ?: Typeface.SANS_SERIF
    }
    private val sfuiTypefaceMedium: Typeface by lazy {
        loadWeightedTypeface(SFUI_PATH, weight = 500) ?: Typeface.SANS_SERIF
    }
    private val sfuiTypefaceSemiBold: Typeface by lazy {
        loadWeightedTypeface(SFUI_PATH, weight = 600) ?: Typeface.SANS_SERIF
    }
    private val sfuiTypefaceBold: Typeface by lazy {
        loadWeightedTypeface(SFUI_PATH, weight = 700) ?: Typeface.SANS_SERIF
    }

    /** Maps a Compose [FontWeight] to the closest pre-baked single-weight `SFUI.ttf` family. */
    fun sfuiForWeight(weight: FontWeight): FontFamily =
        when {
            weight.weight >= FontWeight.Bold.weight -> sfuiBold
            weight.weight >= FontWeight.SemiBold.weight -> sfuiSemiBold
            weight.weight >= FontWeight.Medium.weight -> sfuiMedium
            else -> sfuiRegular
        }

    /** Returns a cached Android [Typeface] for `SFUI.ttf` at the closest standard weight. */
    fun sfuiTypeface(weight: Int = 400): Typeface =
        when {
            weight >= 700 -> sfuiTypefaceBold
            weight >= 600 -> sfuiTypefaceSemiBold
            weight >= 500 -> sfuiTypefaceMedium
            else -> sfuiTypefaceRegular
        }

    private fun loadVariableFontFamily(
        path: String,
        weights: List<FontWeight>,
        fallback: FontFamily,
    ): FontFamily {
        val file = File(path)
        if (!file.isFile) return fallback
        return runCatching {
                FontFamily(
                    weights.map { w ->
                        Font(
                            file = file,
                            weight = w,
                            variationSettings = FontVariation.Settings(FontVariation.weight(w.weight)),
                        )
                    }
                )
            }
            .getOrElse {
                runCatching { FontFamily(Typeface.createFromFile(file)) }.getOrDefault(fallback)
            }
    }

    private fun loadWeightedFontFamily(
        path: String,
        weight: Int,
        fallback: FontFamily,
    ): FontFamily = loadWeightedTypeface(path, weight)?.let(::FontFamily) ?: fallback

    private fun loadWeightedTypeface(path: String, weight: Int): Typeface? {
        val file = File(path)
        if (!file.isFile) return null
        return runCatching {
                Typeface.Builder(file)
                    .setFontVariationSettings("'wght' $weight")
                    .build()
            }
            .getOrNull()
            ?: runCatching { Typeface.createFromFile(file) }.getOrNull()
    }
}
