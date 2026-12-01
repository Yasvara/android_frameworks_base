/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.yasvara.skins.coloros

import androidx.compose.animation.core.spring
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.android.systemui.yasvara.skin.YasActiveSurfaceStyle
import com.android.systemui.yasvara.skin.YasSkinTokens

/**
 * Clean-room ColorOS 16.1 (`COS_CPH2841`) Aquamorphic Liquid Glass design tokens
 * extracted from `lab/qs-coloros-research/tokens.json` and verified 1:1 against real COS16 UI.
 */
val COLOROS_TOKENS =
    YasSkinTokens(
        id = "coloros",
        horizontalMargin = 18.dp,
        horizontalGutter = 12.dp,
        verticalGutter = 12.dp,
        cardCornerRadius = 32.dp, // Full pill hero connectivity cards (`heroBadgeStyle = true`)
        mediaCornerRadius = 26.dp,
        tileCornerRadius = 32.dp, // Crisp circular glass tiles (active = white circle + colored icon)
        detailSheetCornerRadius = 36.dp, // qs_detail_bg_corner_radius = 36dp
        heroCardHeight = 64.dp,
        tallModuleHeight = 148.dp,
        tileSize = 62.dp,
        tileIconSize = 26.dp,
        cardIconSize = 24.dp,
        sliderIconSize = 24.dp,
        activeStyle = YasActiveSurfaceStyle.LIGHT_PILL_COLORED_ICON,
        activeLightSurface = Color(0xF5FFFFFF),
        activeLightGlassSurface = Color(0xF2FFFFFF),
        inactiveSurface = Color(0xA61C222D),
        inactiveGlassSurface = Color(0x26FFFFFF),
        unavailableSurface = Color(0x22FFFFFF),
        sliderTrack = Color(0x5C1C222D),
        sliderTrackGlass = Color(0x26FFFFFF),
        sliderFill = Color(0xF5FFFFFF),
        sliderFillGlass = Color(0xF2FFFFFF),
        luminousBorder = Color(0x59FFFFFF),
        activeBorder = Color(0x8CFFFFFF),
        accentBlue = Color(0xFF1A8CFF),
        accentGreen = Color(0xFF24B232),
        accentAmber = Color(0xFFF08222),
        accentRed = Color(0xFFEB493D),
        accentPurple = Color(0xFF952AF4),
        brightnessIconTint = Color(0xFFF08222),
        volumeIconTint = Color(0xFF1A8CFF),
        inactiveIconTint = Color(0xFF8E96A4),
        pressScale = 0.90f, // COUI COUIPressAnimatorUnit [0.88..0.97]
        heroPressScale = 0.94f,
        pressDownSpring = spring(dampingRatio = 0.82f, stiffness = 1800.0f), // COUI (b=0.18, r=0.13)
        pressSpring = spring(dampingRatio = 0.45f, stiffness = 322.2f), // COUI bouncy Aquamorphic release
        stateColorSpring = spring(dampingRatio = 1.00f, stiffness = 438.6f), // COUI (b=0, r=0.30)
        revealSpring = spring(dampingRatio = 0.85f, stiffness = 246.7f), // COUI (b=0.15, r=0.40)
        overDragSpring = spring(dampingRatio = 0.72f, stiffness = 380.0f),
        pullStartScale = 0.76f, // COUI first/second tier 0.72..0.80 -> 1.0
        pullPivotX = 0.50f, // Center-top Aquamorphic cascade
    )
