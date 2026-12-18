/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.yasvara.skins.coloros

import androidx.compose.animation.core.SpringSpec
import androidx.compose.animation.core.spring
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.android.systemui.yasvara.skin.YasActiveSurfaceStyle
import com.android.systemui.yasvara.skin.YasSkinTokens

/**
 * Exact ColorOS 16 (`COS_CPH2841`) Aquamorphic Liquid Glass geometry, color, and physics tokens.
 */
object ColorOsTokens {
    val HorizontalMargin: Dp = 32.dp
    val CellSize: Dp = 76.dp
    val CapsuleSize: Dp = 64.dp
    val Gutter: Dp = 14.dp
    val SectionGap: Dp = 20.dp
    val MultiCellRadius: Dp = 20.dp
    val MediaRadius: Dp = 28.dp
    val HeroHeight: Dp = 62.dp
    val HeroRadius: Dp = 31.dp
    val HeroBadgeSize: Dp = 42.dp
    val HeaderHeight: Dp = 34.dp
    val HeaderTopPadding: Dp = 0.dp
    val HeaderRowGap: Dp = 22.dp
    val HeaderBottomGap: Dp = 16.dp

    val ActiveBlue: Color = Color(0xFF1875F5)
    val InactiveGlass: Color = Color(0x3B121622)
    val FrostedGlassFallback: Color = Color(0x4A141824)
    val HeroActiveBadge: Color = Color(0xEBFFFFFF)
    val HeroInactiveBadge: Color = Color(0x2E000000)
    val ActiveMilkSurface: Color = Color(0xE8FFFFFF)
    val SliderFillMilk: Color = Color(0xEBFFFFFF)
    val AutoSunGold: Color = Color(0xFFF2A900)

    val PagerSpring: SpringSpec<Float> = spring(dampingRatio = 0.9f, stiffness = 195f)

    // Module geometry & stroke metrics
    val MediaHeight: Dp = 156.dp
    val MediaCoverSize: Dp = 42.dp
    val MediaCoverRadius: Dp = 13.dp
    val MediaIconSize: Dp = 24.dp
    val SliderWidth: Dp = 66.dp
    val SliderRadius: Dp = 33.dp
    val SliderStrokeWidth: Dp = 0.9.dp
    val SliderStrokeColor: Color = Color(0x52FFFFFF)
    val SunIconSize: Dp = 24.dp
    val SliderRubberBandMax: Dp = 4.dp

    // Ringer 3-stage capsule (bounce=0.25 -> dampingRatio=0.75, response=0.30 -> stiffness=438.65)
    val RingerIndicatorSize: Dp = 42.dp
    val RingerSelectedIconScale: Float = 1.2f
    val RingerSpring: SpringSpec<Float> = spring(dampingRatio = 0.75f, stiffness = 438.65f)

    // Zone B pager indicator
    val PagerDotSize: Dp = 6.dp
    val PagerDotSpacing: Dp = 4.dp

    // Secondary detail sheets
    val DetailSliderWidth: Dp = 130.dp
    val DetailSliderHeight: Dp = 320.dp
    val DetailSubTileWidth: Dp = 76.dp
    val DetailSubTileHeight: Dp = 104.dp
    val ConnectivitySheetWidth: Dp = 312.dp
    val ConnectivitySheetMaxHeight: Dp = 396.dp
    val ConnectivitySheetRadius: Dp = 36.dp

    // In-place edit mode & staggered entrance
    val EditResizeHandleSize: Dp = 24.dp
    const val RowStaggerStepMs: Int = 16
    const val RowRevealDurationMs: Int = 260
}

/**
 * Shared [YasSkinTokens] table for ColorOS 16 (`COS_CPH2841`) consumed by `ColorOsQsRenderer`,
 * `ColorOsVolumeRenderer`, and shared `yasvara.ui` primitives.
 */
val COLOROS_TOKENS =
    YasSkinTokens(
        id = "coloros",
        horizontalMargin = ColorOsTokens.HorizontalMargin,
        horizontalGutter = ColorOsTokens.Gutter,
        verticalGutter = ColorOsTokens.Gutter,
        cardCornerRadius = ColorOsTokens.HeroRadius,
        mediaCornerRadius = ColorOsTokens.MediaRadius,
        tileCornerRadius = ColorOsTokens.CapsuleSize / 2,
        detailSheetCornerRadius = ColorOsTokens.ConnectivitySheetRadius,
        heroCardHeight = ColorOsTokens.HeroHeight,
        tallModuleHeight = ColorOsTokens.MediaHeight,
        tileSize = ColorOsTokens.CapsuleSize,
        tileIconSize = 28.dp,
        cardIconSize = 24.dp,
        sliderIconSize = 24.dp,
        activeStyle = YasActiveSurfaceStyle.LIGHT_PILL_COLORED_ICON,
        activeLightSurface = ColorOsTokens.ActiveMilkSurface,
        activeLightGlassSurface = ColorOsTokens.ActiveMilkSurface,
        inactiveSurface = ColorOsTokens.FrostedGlassFallback,
        inactiveGlassSurface = ColorOsTokens.InactiveGlass,
        unavailableSurface = Color(0x26121622),
        sliderTrack = ColorOsTokens.FrostedGlassFallback,
        sliderTrackGlass = ColorOsTokens.InactiveGlass,
        sliderFill = ColorOsTokens.SliderFillMilk,
        sliderFillGlass = ColorOsTokens.SliderFillMilk,
        luminousBorder = Color(0x52FFFFFF),
        activeBorder = Color(0x78FFFFFF),
        accentBlue = ColorOsTokens.ActiveBlue,
        accentGreen = Color(0xFF24B232),
        accentAmber = ColorOsTokens.AutoSunGold,
        accentRed = Color(0xFFEB493D),
        accentPurple = Color(0xFF952AF4),
        brightnessIconTint = ColorOsTokens.AutoSunGold,
        volumeIconTint = ColorOsTokens.ActiveBlue,
        inactiveIconTint = Color(0xFF8E96A4),
        pressScale = 0.90f,
        heroPressScale = 0.94f,
        pressDownSpring = spring(dampingRatio = 0.82f, stiffness = 1800.0f),
        pressSpring = spring(dampingRatio = 0.45f, stiffness = 322.2f),
        stateColorSpring = spring(dampingRatio = 1.00f, stiffness = 438.6f),
        revealSpring = spring(dampingRatio = 0.85f, stiffness = 246.7f),
        overDragSpring = spring(dampingRatio = 0.72f, stiffness = 380.0f),
        pullStartScale = 0.80f,
        pullPivotX = 0.50f,
    )
