/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.yasvara.qs.hyperos4

import androidx.compose.animation.core.SpringSpec
import androidx.compose.animation.core.spring
import androidx.compose.material3.ColorScheme
import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.android.systemui.yasvara.theme.YasHyperColorModes

/**
 * Clean-room design tokens for Yasvara's HyperOS 4 Control Center style
 * (`OS4.0.4.0.XOLCNXM` extracted metrics from `lab/qs-hyperos-research/tokens.json`).
 *
 * All dimensions, corner radii, semantic colors, and Folme-matched Compose spring physics live
 * here as zero-allocation constants.
 */
object HyperOs4Tokens {
    // ── Universal 4-Column Portrait Grid ─────────────────────────────────────
    const val COLUMNS_PORTRAIT = 4
    val HorizontalMargin = 20.dp
    val HorizontalGutter = 12.dp
    val VerticalGutter = 14.dp
    val UniversalCornerRadius = 24.dp

    val HeaderHeight = 112.dp
    val ConnectivityCardHeight = 71.5.dp
    val TallModuleHeight = 157.dp
    val SliderSecondaryHeight = 195.dp
    val TileCircleSize = 68.dp
    val TileIconSize = 30.dp
    val CardIconSize = 28.dp
    val SliderIconSize = 28.dp
    val SliderIconBottomMargin = 16.dp
    val TileLabelHeight = 30.dp
    val FooterBottomSpace = 28.dp

    // ── Typography ───────────────────────────────────────────────────────────
    val HeaderClockSize = 44.sp
    val HeaderDateSize = 14.sp
    val HeaderCarrierSize = 12.sp
    val CardTitleSize = 15.sp
    val CardSubtitleSize = 12.sp
    val TileLabelSize = 12.sp
    val SliderTopTextSize = 12.sp

    // ── Folme → Compose Physics Springs (k = (2*pi / response)^2) ────────────
    val BlurRampSpring: SpringSpec<Float> = spring(dampingRatio = 0.90f, stiffness = 322.2f)
    val TilePressSpring: SpringSpec<Float> = spring(dampingRatio = 0.95f, stiffness = 322.2f)
    val RowRevealTopSpring: SpringSpec<Float> = spring(dampingRatio = 1.00f, stiffness = 288.4f)
    val RowRevealBottomSpring: SpringSpec<Float> = spring(dampingRatio = 1.00f, stiffness = 140.0f)
    val ElasticOverDragSpring: SpringSpec<Float> = spring(dampingRatio = 0.65f, stiffness = 420.0f)

    // ── Semantic Accent Colors (HyperOS 4 Light-Pill + Vibrant Icon) ─────────
    val ActivePillSurface = Color(0xEBFFFFFF)
    val ActivePillGlassSurface = Color(0xCCFFFFFF)
    val InactiveSurface = Color(0x66000000)
    val InactiveGlassSurface = Color(0x28000000)
    val UnavailableSurface = Color(0x40000000)
    val RestrictedSurface = Color(0x99FFFFFF)

    val TitleOnActive = Color(0xFF0A0A0A)
    val SubtitleOnActive = Color(0x8A000000)
    val TitleOnInactive = Color(0xFFFFFFFF)
    val SubtitleOnInactive = Color(0x99FFFFFF)

    val AccentDefaultBlue = Color(0xFF3482FF)
    val AccentCellularGreen = Color(0xFF1DCD3A)
    val AccentAmber = Color(0xFFFF9F05)
    val AccentMuteRed = Color(0xFFFF4F3F)
    val AccentDndPurple = Color(0xFF7767F9)

    val SliderTrackBg = Color(0x66000000)
    val SliderTrackGlassBg = Color(0x26000000)
    val SliderFill = Color(0xEBFFFFFF)
    val SliderFillGlass = Color(0xD9FFFFFF)
    val SliderIconBrightness = AccentAmber
    val SliderIconVolume = AccentDefaultBlue
    val SliderIconInactive = Color(0xFF959595)

    val EditButtonBg = Color(0x38000000)
    val EditButtonGlassBg = Color(0x22000000)
    val EditButtonText = Color(0xF0FFFFFF)
    val LuminousBorder = Color(0x2EFFFFFF)

    /** Resolves active surface + icon tint for a tile spec under the selected [colorMode]. */
    fun resolveTileVisuals(
        spec: String,
        active: Boolean,
        unavailable: Boolean,
        colorMode: String,
        hasGlass: Boolean,
        monet: ColorScheme,
    ): HyperTileVisuals {
        if (unavailable) {
            return HyperTileVisuals(
                container = if (hasGlass) Color(0x14000000) else UnavailableSurface,
                icon = Color(0x70FFFFFF),
                title = Color(0x80FFFFFF),
                subtitle = Color(0x55FFFFFF),
            )
        }
        if (!active) {
            return HyperTileVisuals(
                container = if (hasGlass) InactiveGlassSurface else InactiveSurface,
                icon = TitleOnInactive,
                title = TitleOnInactive,
                subtitle = SubtitleOnInactive,
            )
        }
        val semantic = semanticAccentFor(spec)
        return when (colorMode) {
            YasHyperColorModes.YASVARA_MONET ->
                HyperTileVisuals(
                    container =
                        if (hasGlass) {
                            monet.primaryContainer.copy(alpha = 0.78f)
                        } else {
                            monet.primaryContainer
                        },
                    icon = monet.onPrimaryContainer,
                    title = monet.onPrimaryContainer,
                    subtitle = monet.onPrimaryContainer.copy(alpha = 0.72f),
                )
            YasHyperColorModes.HYPEROS_CLASSIC ->
                HyperTileVisuals(
                    container = if (hasGlass) semantic.copy(alpha = 0.82f) else semantic,
                    icon = Color.White,
                    title = Color.White,
                    subtitle = Color(0xCCFFFFFF),
                )
            else -> // HYPEROS4_SEMANTIC (1:1 HyperOS 4: luminous white pill + colored semantic icon)
                HyperTileVisuals(
                    container = if (hasGlass) ActivePillGlassSurface else ActivePillSurface,
                    icon = semantic,
                    title = TitleOnActive,
                    subtitle = SubtitleOnActive,
                )
        }
    }

    /** Maps standard AOSP/Yasvara tile specs to their HyperOS 4 semantic icon accent. */
    fun semanticAccentFor(spec: String): Color {
        val key = spec.lowercase()
        return when {
            key == "cell" || key == "internet" || key == "hotspot" || key == "battery" ||
                key == "saver" || key == "data_saver" -> AccentCellularGreen
            key == "flashlight" || key == "night" || key == "battery_share" ||
                key == "reduce_brightness" || key == "caffeine" || key == "aod" -> AccentAmber
            key == "mute" || key == "sound" || key == "ringer" || key == "screenrecord" ||
                key == "cameratoggle" || key == "mictoggle" -> AccentMuteRed
            key == "dnd" || key == "bedtime" || key == "dark" || key == "color_correction" ||
                key == "inversion" -> AccentDndPurple
            else -> AccentDefaultBlue
        }
    }
}

@Immutable
data class HyperTileVisuals(
    val container: Color,
    val icon: Color,
    val title: Color,
    val subtitle: Color,
)
