/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.yasvara.ui

import android.service.quicksettings.Tile
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.SpringSpec
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.android.compose.animation.Expandable
import com.android.systemui.qs.panels.ui.compose.infinitegrid.SmallTileContent
import com.android.systemui.qs.panels.ui.viewmodel.TileViewModel
import com.android.systemui.qs.panels.ui.viewmodel.toIconProvider
import com.android.systemui.qs.panels.ui.viewmodel.toUiState
import com.android.systemui.yasvara.qs.LocalYasBlurRegionCollector
import com.android.systemui.yasvara.qs.hyperos4.resolveTileIcon
import com.android.systemui.yasvara.qs.yasGlassRegion
import com.android.systemui.yasvara.skin.LocalYasSkinTokens
import com.android.systemui.yasvara.skin.YasActiveSurfaceStyle
import com.android.systemui.yasvara.theme.YasHyperColorModes

/**
 * Shared 120 Hz zero-recomposition press-scale modifier reading [scaleProvider] strictly inside
 * `graphicsLayer` (reusable across HyperOS 4, ColorOS 16, and iOS 27 controls).
 */
fun Modifier.yasSpringScaleLayer(scaleProvider: () -> Float): Modifier =
    this.graphicsLayer {
        val s = scaleProvider()
        scaleX = s
        scaleY = s
    }

/** Shared PosterKit-calibrated iOS 27 spring (`stiffness=300, damping=24, mass=1`). */
val IOS27_POSTER_SPRING: SpringSpec<Float> =
    spring(dampingRatio = 0.69282f, stiffness = 300.0f)

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun YasSkinTileCell(
    tile: TileViewModel,
    cellSize: Dp,
    wordless: Boolean,
    colorMode: String,
    onLongPressOverride: ((TileViewModel, Rect?) -> Boolean)? = null,
    modifier: Modifier = Modifier,
) {
    val tokens = LocalYasSkinTokens.current
    val resources = LocalResources.current
    val hasGlass = LocalYasBlurRegionCollector.current != null
    val uiState by
        produceState(tile.currentState.toUiState(resources), tile, resources) {
            tile.state.collect { value = it.toUiState(resources) }
        }
    val iconProvider by
        produceState(tile.currentState.toIconProvider(), tile) {
            tile.state.collect { value = it.toIconProvider() }
        }

    val isActive = uiState.visualState == Tile.STATE_ACTIVE
    val isUnavailable = uiState.visualState == Tile.STATE_UNAVAILABLE
    val colors =
        tokens.resolveTileColors(
            spec = tile.spec.spec,
            active = isActive,
            unavailable = isUnavailable,
            colorMode = colorMode,
            hasGlass = hasGlass,
            monet = MaterialTheme.colorScheme,
        )
    val isColorOs = tokens.id == "coloros"
    val tileBgTarget =
        if (isColorOs) {
            when {
                isUnavailable -> Color(0x26121622)
                !isActive -> if (hasGlass) Color(0x3B121622) else Color(0x4A141824)
                colorMode != YasHyperColorModes.YASVARA_MONET &&
                    colorMode != YasHyperColorModes.HYPEROS_CLASSIC &&
                    tokens.activeStyle == YasActiveSurfaceStyle.LIGHT_PILL_COLORED_ICON ->
                    Color.White.copy(alpha = 0.88f)
                else -> colors.container
            }
        } else {
            colors.container
        }
    val animatedBg by
        animateColorAsState(
            targetValue = tileBgTarget,
            animationSpec = tokens.stateColorSpring,
            label = "YasTileBg",
        )
    val animatedIconTint by
        animateColorAsState(
            targetValue = colors.icon,
            animationSpec = tokens.stateColorSpring,
            label = "YasTileIconTint",
        )
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val pressScale by
        animateFloatAsState(
            targetValue = if (pressed) tokens.pressScale else 1f,
            animationSpec = if (pressed) tokens.pressDownSpring else tokens.pressSpring,
            label = "YasTileScale",
        )
    val iconStateScale = remember { Animatable(1f) }
    var lastActiveState by remember { mutableStateOf(isActive) }
    LaunchedEffect(isActive) {
        if (lastActiveState != isActive) {
            lastActiveState = isActive
            iconStateScale.snapTo(0.82f)
            iconStateScale.animateTo(1f, tokens.pressSpring)
        }
    }
    val tileHeight = cellSize * tokens.tileHeightRatio
    val corner = tokens.tileCornerRadius.coerceAtMost(minOf(cellSize, tileHeight) / 2)
    val shape = RoundedCornerShape(corner)
    var tileBounds by remember { mutableStateOf<Rect?>(null) }

    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(if (isColorOs) 4.dp else 6.dp),
    ) {
        Expandable(
            color = Color.Transparent,
            shape = shape,
            modifier =
                Modifier.size(width = cellSize, height = tileHeight)
                    .then(
                        if (onLongPressOverride != null) {
                            Modifier.onGloballyPositioned { tileBounds = it.boundsInRoot() }
                        } else {
                            Modifier
                        }
                    )
                    .yasSpringScaleLayer { pressScale },
        ) { expandable ->
            Box(
                modifier =
                    Modifier.fillMaxSize()
                        .yasGlassRegion(cornerRadius = corner)
                        .clip(shape)
                        .background(animatedBg)
                        .then(
                            if (isColorOs && !isActive) {
                                Modifier.drawBehind {
                                    drawRect(
                                        color = Color.White.copy(alpha = 0.14f),
                                        blendMode = BlendMode.Overlay,
                                    )
                                }
                            } else {
                                Modifier
                            }
                        )
                        .border(
                            width = if (isColorOs) 0.95.dp else if (isActive) 0.9.dp else 0.75.dp,
                            brush =
                                if (isColorOs) {
                                    ColorOsMixColorTokens.specularRimBrush(isActive)
                                } else {
                                    Brush.verticalGradient(
                                        colors =
                                            if (isActive) {
                                                listOf(
                                                    tokens.activeBorder,
                                                    tokens.activeBorder.copy(alpha = 0.35f),
                                                    tokens.activeBorder.copy(alpha = 0.65f),
                                                )
                                            } else {
                                                listOf(
                                                    tokens.luminousBorder,
                                                    tokens.luminousBorder.copy(alpha = 0.22f),
                                                    tokens.luminousBorder.copy(alpha = 0.45f),
                                                )
                                            }
                                    )
                                },
                            shape = shape,
                        )
                        .combinedClickable(
                            interactionSource = interactionSource,
                            indication = null,
                            enabled = !isUnavailable,
                            onClick = {
                                if (uiState.handlesToggleClick) {
                                    tile.toggleClick()
                                } else {
                                    tile.mainClick(null)
                                }
                            },
                            onLongClick = {
                                if (onLongPressOverride?.invoke(tile, tileBounds) == true) {
                                    return@combinedClickable
                                }
                                if (uiState.handlesToggleClick) {
                                    tile.mainClick(null)
                                } else {
                                    tile.settingsClick(expandable)
                                }
                            },
                        ),
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    modifier = Modifier.yasSpringScaleLayer { iconStateScale.value },
                    contentAlignment = Alignment.Center,
                ) {
                    SmallTileContent(
                        iconProvider = { resolveTileIcon(iconProvider) },
                        color = animatedIconTint,
                        size = { tokens.tileIconSize },
                    )
                }
            }
        }

        if (!wordless) {
            Text(
                text = uiState.label,
                color = Color(0xEBFFFFFF),
                fontSize = 11.5.sp,
                lineHeight = 13.5.sp,
                fontWeight = FontWeight.Normal,
                textAlign = TextAlign.Center,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.height(28.dp).fillMaxWidth(),
            )
        }
    }
}
