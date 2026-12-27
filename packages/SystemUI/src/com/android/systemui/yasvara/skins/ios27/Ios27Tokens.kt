/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.yasvara.skins.ios27

import androidx.compose.animation.core.SpringSpec
import androidx.compose.animation.core.spring
import androidx.compose.runtime.Immutable
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.android.systemui.yasvara.skin.YasActiveSurfaceStyle
import com.android.systemui.yasvara.skin.YasSkinTokens
import com.android.systemui.yasvara.theme.YasQsStyles

/**
 * Canonical iOS 27.2.1 (`24B156`) visual, geometry, color & spring tokens calibrated 1:1 from
 * baked Apple binaries (`ControlCenterUIKit`, `CoverSheet`, `CoverSheetKit`, `MaterialKit`,
 * `SpringBoard`, `SpringBoardUIServices`, `TelephonyUI`, `UserNotificationsUIKit`, `CoreMaterial`,
 * and `DesignLibrary` Calistoga V2).
 */
@Immutable
object Ios27Tokens {
    // ── Exact Baked iOS 27.2.1 .ca/main.caml CASpringAnimation Physics ─────────
    // Converted 1:1 via ca_spring_to_compose(k, c, m): zeta = c/(2*sqrt(k*m)), k_eff = k/m.
    /** PosterKit/Compact Time Toggle.ca (k=300, c=24, m=1): bloom & poster/sheet morphs. */
    val PosterSpring: SpringSpec<Float> = spring(dampingRatio = 0.69282f, stiffness = 300.0f)
    /** SpringBoardUIServices/lock@3x-d73.ca & Flashlight-Dynamic.ca (k=300, c=50, m=2): zero-overshoot state. */
    val StateSpring: SpringSpec<Float> = spring(dampingRatio = 1.0f, stiffness = 150.0f)
    /** MediaControls/Volume.ca & BrightnessHUD-Display.ca (k=300, c=36, m=2): HUD & slider morphs. */
    val HudSpring: SpringSpec<Float> = spring(dampingRatio = 0.73485f, stiffness = 150.0f)
    /** MediaControls/Volume.ca position settle (k=300, c=40, m=2). */
    val HudPosSpring: SpringSpec<Float> = spring(dampingRatio = 0.8165f, stiffness = 150.0f)
    /** SpringBoardUIServices/lock@3x-896h.ca (k=2200, c=40, m=3): crisp wrong-PIN shackle shake. */
    val LockShakeSpring: SpringSpec<Float> = spring(dampingRatio = 0.24618f, stiffness = 733.33f)
    /** MediaControls/PlayPauseStop.ca fast morph (k=845.74, c=58.1632, m=1). */
    val MediaSnapSpring: SpringSpec<Float> = spring(dampingRatio = 1.0f, stiffness = 845.74f)
    /** MediaControls/PlayPauseStop.ca & ActivityArtwork.ca bouncy morph (k=300, c=30, m=2). */
    val MediaMorphSpring: SpringSpec<Float> = spring(dampingRatio = 0.61237f, stiffness = 150.0f)
    /** MediaControls/Skip.ca overshoot kick (k=209.146, c=13.7851, m=1). */
    val SkipKickSpring: SpringSpec<Float> = spring(dampingRatio = 0.4766f, stiffness = 209.15f)
    val PressDownSpring: SpringSpec<Float> = spring(dampingRatio = 1.0f, stiffness = 480.0f)
    val PressReleaseSpring: SpringSpec<Float> = spring(dampingRatio = 0.73485f, stiffness = 300.0f)
    val RevealSpring: SpringSpec<Float> = spring(dampingRatio = 0.8165f, stiffness = 260.0f)
    val OverDragSpring: SpringSpec<Float> = spring(dampingRatio = 0.73485f, stiffness = 280.0f)
    val ColorSpring: SpringSpec<Color> = spring(dampingRatio = 1.0f, stiffness = 150.0f)

    // ── Lock Screen Geometry (CoverSheetKit, MaterialKit, UserNotificationsUIKit) ──
    val BottomActionSize: Dp = 60.5.dp // 58.0 pt (190.5 px @ 3.15x)
    val BottomActionIconSize: Dp = 26.dp
    val BottomActionHorizontalInset: Dp = 47.9.dp // 46.0 pt (151 px)
    val BottomActionBottomInset: Dp = 52.1.dp // 50.0 pt (164 px)
    val BottomActionBloomScale: Float = 1.58f // Hold bloom swell (~1.6x)
    val CcGrabberWidth: Dp = 57.1.dp // 55.0 pt (180 px)
    val CcGrabberHeight: Dp = 2.5.dp // 2.5 pt (8 px)
    val CcGrabberTopInset: Dp = 40.6.dp // 39.0 pt (128 px)
    val HomeIndicatorWidth: Dp = 144.8.dp // 139.4 pt (456 px)
    val HomeIndicatorHeight: Dp = 5.4.dp // 5.0 pt (17 px)
    val HomeIndicatorBottomInset: Dp = 8.3.dp // 8.0 pt (26 px)
    val NotificationCardCorner: Dp = 24.5.dp // 23.5 pt (NCNotificationShortLookView)
    val MediaPlatterCorner: Dp = 28.dp
    val PasscodeKeySize: Dp = 76.dp
    val PasscodeKeySpacingX: Dp = 24.dp
    val PasscodeKeySpacingY: Dp = 16.dp

    // ── Control Center Geometry (CCUIGeometryProvider & CCUIGeometryUtilities) ─
    val CcHorizontalMargin: Dp = 39.4.dp // 38.0 pt L/R (124 px; centers right page rail)
    val CcGutter: Dp = 15.6.dp // 14.89 pt (r = 15/68, 49 px)
    val CcVerticalGutter: Dp = 16.3.dp // 51-52 px V-gap
    val CcModuleCorner: Dp = 35.1.dp // 33.67 pt = 0.5 * unit (1x1, 1x2, 2x1 full circle/capsule)
    val CcMediumModuleCorner: Dp = 31.1.dp // 29.93 pt = 0.2 * (2u + s) (2x2 Connectivity & Media)
    val CcHeaderButtonSize: Dp = 30.2.dp // 29-30 pt (95 px top '+' & power discs)
    val CcTileSize: Dp = 70.2.dp // 67.33 pt (221 px 1x1 cell)
    val CcSliderWidth: Dp = 70.2.dp // 67.33 pt (221 px)
    val CcSliderHeight: Dp = 155.9.dp // 149.67 pt (491 px = 2u + s)
    val CcConnDiscSize: Dp = 56.2.dp // 54.0 pt (177 px primary Connectivity circles)
    val CcConnMiniDiscSize: Dp = 26.0.dp // 25.0 pt (82 px 2x2 mini-cluster circles)
    val CcConnPadding: Dp = 14.6.dp // 14.0 pt (46 px platter inner inset)
    val CcExpandedCorner: Dp = 39.5.dp // 38.0 pt (expanded detail platter continuous corner)
    val CcExpandedSliderWidth: Dp = 140.7.dp // 135.0 pt (sliderExpandedContentModuleWidth)
    val CcExpandedSliderHeight: Dp = 375.0.dp // 360.0 pt (sliderExpandedContentModuleHeight)
    val CcRailPitch: Dp = 57.1.dp // 55.0 pt (180 px vertical pitch on right page rail)
    val CcEditBadgeSize: Dp = 27.3.dp // 26.0 pt (86 px Edit Mode '-' remove disc)

    // ── Volume HUD Geometry (SpringBoard::SBElasticHUDSettings) ──────────────
    val VolumeCollapsedWidth: Dp = 7.6.dp // 7.0 pt (24 px State 2 ultra-slim)
    val VolumeCollapsedHeight: Dp = 140.0.dp // 134.0 pt (441 px State 2 height)
    val VolumeExpandedWidth: Dp = 49.8.dp // 47.0 pt (157 px State 1 default expanded)
    val VolumeHeight: Dp = 153.0.dp // 148.0 pt (482 px State 1 height)
    val VolumeTouchWideWidth: Dp = 60.3.dp // 58.0 pt (190 px State 3 touch-wide)
    val VolumeTouchWideHeight: Dp = 177.1.dp // 170.0 pt (558 px State 3 height)
    val VolumeLeadingMargin: Dp = 10.4.dp // 10.0 pt (onscreenLeadingMargin)
    val VolumeSlimLeadingMargin: Dp = 5.5.dp // 5.3 pt (17-19 px State 2 inset)
    val VolumeLabelPadding: Dp = 15.6.dp // 15.0 pt (floating label gap above State 3 capsule)

    // ── Power Menu Geometry (TPGlassActionSlider & SBUIPowerDownView) ────────
    val PowerTrackWidth: Dp = 339.0.dp // 325.26 pt (1068 px = 0.834 * screenWidth)
    val PowerTrackHeight: Dp = 93.0.dp // 92.0 pt (293 px capsule track)
    val PowerTrackWidthMultiplier: Float = 0.834f // +[TPGlassActionSlider trackWidthMultiplier]
    val PowerThumbSize: Dp = 83.5.dp // 80.0 pt (263 px clearGlass circular power thumb)
    val PowerThumbInset: Dp = 4.8.dp // ~4.6-6.0 pt concentric inset inside track
    val PowerCancelSize: Dp = 83.5.dp // 80.0 pt (263 px clearGlass bottom X disc)
    val PowerCancelBottomInset: Dp = 116.5.dp // 112.0 pt (367 px above bottom edge)

    // ── Adaptive Liquid Glass Surface Palette (CoreMaterial & DesignLibrary V2) ─
    /** ZERO dark tint over live `ControlCenterRecipe` SurfaceFlinger glass shader. */
    val GlassLiveFillDark: Color = Color.Transparent
    val GlassLiveFillLight: Color = Color(0x14FFFFFF)
    /** Software fallback fills when hardware `yasGlassRegion` collector is unavailable. */
    val GlassFillDark: Color = Color(0x38282C34)
    val GlassFillLight: Color = Color(0x4DFFFFFF)
    /** Luminous frosted white active disc (`~88%` alpha). */
    val GlassActiveWhite: Color = Color(0xE0F5F5FA)
    val GlassFillActive: Color = Color(0xE0F5F5FA)
    /** Volume HUD speaker glyph tint on white fill (measured RGB 152, 153, 153). */
    val VolumeGlyphOnWhite: Color = Color(0xFF989999)
    /** Control Center Volume slider speaker glyph tint on white fill (measured RGB 0, 177, 214). */
    val CcVolumeGlyphOnWhite: Color = Color(0xFF00B1D6)
    /** Control Center Brightness slider sun glyph tint on white fill. */
    val CcBrightnessGlyphOnWhite: Color = Color(0xFFFF9500)
    val PasscodeBackdropTint: Color = Color(0x26000000) // dashBoardPasscodeBackground tintAlpha=0.15

    // ── Exact iOS 27.2.1 Semantic Accent Palette ─────────────────────────────
    val SystemBlue: Color = Color(0xFF1888EB)
    val SystemBlueLight: Color = Color(0xFF0088FF)
    val SystemGreen: Color = Color(0xFF30D158)
    val SystemOrange: Color = Color(0xFFFF9F0A)
    val SystemRed: Color = Color(0xFFFF453A)
    val SystemIndigo: Color = Color(0xFF5E5CE6) // Active Lock Flashlight & Focus glyph
    val SystemYellow: Color = Color(0xFFFFD600)
    val SystemPink: Color = Color(0xFFFF375F)
    val SystemPurple: Color = Color(0xFFDB34F2)
    val SystemTeal: Color = Color(0xFF00D2E0)
    val SystemCyan: Color = Color(0xFF3CD3FE)
    val IconBorderOuterDark: Color = Color(0x4CEBEBF5) // DarkStandard.car exact 30%
    val IconBorderOuterLight: Color = Color(0x19000000) // LightStandard.car exact 10%

    fun glassFill(
        useLightGlass: Boolean,
        active: Boolean = false,
        hasLiveGlass: Boolean = false,
    ): Color =
        when {
            active -> GlassFillActive
            hasLiveGlass && useLightGlass -> GlassLiveFillLight
            hasLiveGlass -> GlassLiveFillDark
            useLightGlass -> GlassFillLight
            else -> GlassFillDark
        }

    /** Shared [YasSkinTokens] table for shared `yasvara.ui` primitives when `ios27` is active. */
    val SkinTokens: YasSkinTokens =
        YasSkinTokens(
            id = YasQsStyles.IOS27,
            horizontalMargin = CcHorizontalMargin,
            horizontalGutter = CcGutter,
            verticalGutter = CcVerticalGutter,
            cardCornerRadius = CcModuleCorner,
            mediaCornerRadius = CcMediumModuleCorner,
            tileCornerRadius = CcTileSize / 2,
            detailSheetCornerRadius = CcExpandedCorner,
            heroCardHeight = 72.dp,
            tallModuleHeight = CcSliderHeight,
            tileSize = CcTileSize,
            tileIconSize = 28.dp,
            cardIconSize = 26.dp,
            sliderIconSize = 24.dp,
            activeStyle = YasActiveSurfaceStyle.COLORED_FILL_WHITE_ICON,
            activeLightSurface = GlassFillActive,
            activeLightGlassSurface = GlassFillActive,
            inactiveSurface = Color(0x5210141C),
            inactiveGlassSurface = GlassFillDark,
            unavailableSurface = Color(0x1F000000),
            sliderTrack = Color(0x4D10141C),
            sliderTrackGlass = GlassFillDark,
            sliderFill = GlassActiveWhite,
            sliderFillGlass = GlassActiveWhite,
            luminousBorder = Color(0x59FFFFFF),
            activeBorder = Color(0x8CFFFFFF),
            accentBlue = SystemBlue,
            accentGreen = SystemGreen,
            accentAmber = SystemOrange,
            accentRed = SystemRed,
            accentPurple = SystemIndigo,
            brightnessIconTint = CcBrightnessGlyphOnWhite,
            volumeIconTint = Color.White,
            inactiveIconTint = Color(0xD9FFFFFF),
            pressScale = 0.90f,
            heroPressScale = 0.94f,
            pressDownSpring = PressDownSpring,
            pressSpring = PressReleaseSpring,
            stateColorSpring = ColorSpring,
            revealSpring = RevealSpring,
            overDragSpring = OverDragSpring,
            pullStartScale = 0.86f,
            pullPivotX = 0.50f,
        )
}
