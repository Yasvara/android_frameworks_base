/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.yasvara.ui

import android.graphics.RuntimeShader
import android.service.quicksettings.Tile
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.SpringSpec
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsBottomHeight
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Remove
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.android.compose.animation.Expandable
import com.android.systemui.qs.panels.ui.compose.infinitegrid.SmallTileContent
import com.android.systemui.qs.panels.ui.viewmodel.AvailableEditActions
import com.android.systemui.qs.panels.ui.viewmodel.EditModeViewModel
import com.android.systemui.qs.panels.ui.viewmodel.EditTileViewModel
import com.android.systemui.qs.panels.ui.viewmodel.TileViewModel
import com.android.systemui.qs.panels.ui.viewmodel.toIconProvider
import com.android.systemui.qs.panels.ui.viewmodel.toUiState
import com.android.systemui.qs.pipeline.shared.TileSpec
import com.android.systemui.yasvara.qs.LocalYasBlurRegionCollector
import com.android.systemui.yasvara.qs.hyperos4.resolveTileIcon
import com.android.systemui.yasvara.qs.yasGlassRegion
import com.android.systemui.yasvara.skin.LocalYasSkinTokens
import com.android.systemui.yasvara.skin.YasActiveSurfaceStyle
import com.android.systemui.yasvara.theme.YasHyperColorModes
import kotlin.math.PI
import kotlinx.coroutines.launch

/**
 * Exact decompiled pull-down & horizontal-switch per-row morph modifier operating purely in
 * `graphicsLayer` (0 recompositions per frame at 120 Hz):
 * - HyperOS 4 (`MainPanelItemViewHolder`): scales `0.65 -> 1.0` from top-right (`pivotX=0.92`) with
 *   radial distance stagger + subtle inward pull; horizontal switch adds per-row lateral stagger.
 * - ColorOS 16 (`QsElementsChain`): scales `0.76 -> 1.0` from center-top (`pivotX=0.50`) with
 *   per-row vertical cascade (`destTy ~ 34dp + k*12dp`).
 */
fun Modifier.yasStaggeredReveal(
    rowIndex: Int,
    progressProvider: () -> Float,
    startScale: Float = 0.65f,
    pivotX: Float = 0.92f,
    horizontalSwitchProgressProvider: (() -> Float)? = null,
    horizontalDir: Float = 1f,
): Modifier =
    this.graphicsLayer {
        val raw = progressProvider().coerceIn(0f, 1f)
        // Responsive HyperOS 4 (`expandThresh=200px`) / ColorOS 16 curve: completes reveal
        // smoothly over the first 52% of drag with tight per-row stagger -> instant silky response
        // on small pulls AND zero micro-jitter as drag settles to 1.0!
        val fastP = (raw / 0.52f).coerceIn(0f, 1f)
        val delay = (rowIndex * 0.032f).coerceAtMost(0.16f)
        val local = ((fastP - delay) / (1f - delay).coerceAtLeast(0.2f)).coerceIn(0f, 1f)
        val inv = 1f - local
        val eased = 1f - inv * inv * inv
        alpha = eased
        val shiftYDp = (18f + rowIndex * 11f).coerceAtMost(64f)
        translationY = (1f - eased) * (-shiftYDp.dp.toPx())
        // Horizontal component: subtle top-right inward morph on pull-down + per-row liquid stagger
        // ONLY during active horizontal Notif <-> CC switch (`ShadeSwitchControllerImpl`).
        val pullShiftX =
            if (pivotX > 0.7f) (1f - eased) * (12f + rowIndex * 5f).dp.toPx() * horizontalDir else 0f
        val switchStaggerX =
            horizontalSwitchProgressProvider?.invoke()?.let { sw ->
                val rem = (1f - sw.coerceIn(0f, 1f))
                rem * (rowIndex * 34f).dp.toPx() * horizontalDir
            } ?: 0f
        translationX = pullShiftX + switchStaggerX
        transformOrigin = androidx.compose.ui.graphics.TransformOrigin(pivotX, 0f)
        val rowStart = (startScale - rowIndex * 0.02f).coerceAtLeast(0.58f)
        val scale = rowStart + (1f - rowStart) * eased
        scaleX = scale
        scaleY = scale
    }

/**
 * Shared 2×1 Connectivity / Hero Card Row parameterized by [LocalYasSkinTokens].
 * - [heroBadgeStyle] = `false`: HyperOS 4 (active = bright frosted white pill + colored icon + dark ink).
 * - [heroBadgeStyle] = `true`: ColorOS 16 (glass pill `r=36dp` + white circular icon badge on left + white text).
 *
 * Interaction contract (matching both HyperOS 4 & AOSP 17):
 * - Tap left icon -> instant toggle (`tile.toggleClick()` if dual-target else `tile.mainClick()`).
 * - Tap right text body OR long-press card -> opens Tile Detail Dialog (`tile.mainClick(expandable)`
 *   for dual-target Wi-Fi / Mobile Data / Bluetooth, or `tile.settingsClick()` otherwise)!
 */
@Composable
fun YasHeroCardRow(
    tiles: List<TileViewModel>,
    colorMode: String,
    heroBadgeStyle: Boolean = false,
    modifier: Modifier = Modifier,
) {
    if (tiles.isEmpty()) return
    val tokens = LocalYasSkinTokens.current
    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(tokens.horizontalGutter),
    ) {
        tiles.forEach { tile ->
            YasHeroCard(
                tile = tile,
                colorMode = colorMode,
                heroBadgeStyle = heroBadgeStyle,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun YasHeroCard(
    tile: TileViewModel,
    colorMode: String,
    heroBadgeStyle: Boolean,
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
    val semantic = tokens.semanticAccentFor(tile.spec.spec)
    val isColorOs = heroBadgeStyle || tokens.id == "coloros"
    val cardBgTarget =
        if (heroBadgeStyle) {
            when {
                isUnavailable -> Color.White.copy(alpha = 0.12f)
                isActive && hasGlass -> semantic.copy(alpha = 0.24f)
                isActive -> semantic.copy(alpha = 0.30f)
                hasGlass -> Color.White.copy(alpha = 0.18f)
                else -> Color.White.copy(alpha = 0.22f)
            }
        } else if (isColorOs) {
            when {
                isUnavailable -> Color.White.copy(alpha = 0.12f)
                !isActive -> Color.White.copy(alpha = if (hasGlass) 0.18f else 0.22f)
                colorMode != YasHyperColorModes.YASVARA_MONET &&
                    colorMode != YasHyperColorModes.HYPEROS_CLASSIC &&
                    tokens.activeStyle == YasActiveSurfaceStyle.LIGHT_PILL_COLORED_ICON ->
                    Color.White.copy(alpha = 0.92f)
                else -> colors.container
            }
        } else {
            colors.container
        }
    val animatedBg by
        animateColorAsState(
            targetValue = cardBgTarget,
            animationSpec = tokens.stateColorSpring,
            label = "YasHeroBg",
        )
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val pressScale by
        animateFloatAsState(
            targetValue = if (pressed) tokens.heroPressScale else 1f,
            animationSpec = if (pressed) tokens.pressDownSpring else tokens.pressSpring,
            label = "YasHeroScale",
        )
    val corner = tokens.cardCornerRadius.coerceAtMost(tokens.heroCardHeight / 2)
    val shape = RoundedCornerShape(corner)

    Expandable(
        color = Color.Transparent,
        shape = shape,
        modifier =
            modifier.height(tokens.heroCardHeight).graphicsLayer {
                scaleX = pressScale
                scaleY = pressScale
            },
    ) { expandable ->
        Box(
            modifier =
                Modifier.fillMaxSize()
                    .yasGlassRegion(cornerRadius = corner)
                    .clip(shape)
                    .background(animatedBg)
                    .then(
                        if (isColorOs) {
                            Modifier.border(
                                width = 0.85.dp,
                                brush = ColorOsMixColorTokens.specularRimBrush(isActive),
                                shape = shape,
                            )
                        } else {
                            Modifier.border(
                                width = if (isActive && !heroBadgeStyle) 1.dp else 0.75.dp,
                                color = if (isActive && !heroBadgeStyle) tokens.activeBorder else tokens.luminousBorder,
                                shape = shape,
                            )
                        }
                    )
                    .combinedClickable(
                        interactionSource = interactionSource,
                        indication = null,
                        enabled = !isUnavailable,
                        onClick = {
                            // Pass null expandable so AOSP DialogTransitionAnimator doesn't fly to
                            // bottom-right before snapping to our centered 36dp Kaca glass card!
                            tile.mainClick(null)
                        },
                        onLongClick = {
                            if (uiState.handlesToggleClick) {
                                tile.mainClick(null)
                            } else {
                                tile.settingsClick(expandable)
                            }
                        },
                    )
                    .padding(horizontal = if (heroBadgeStyle) 10.dp else 14.dp),
            contentAlignment = Alignment.CenterStart,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                // Left icon hit zone: instant ON/OFF toggle for dual-target connectivity cards!
                val badgeBg by
                    animateColorAsState(
                        targetValue =
                            when {
                                !heroBadgeStyle -> Color.Transparent
                                isActive -> Color.White.copy(alpha = 0.92f)
                                else -> Color.White.copy(alpha = 0.18f)
                            },
                        animationSpec = tokens.stateColorSpring,
                        label = "YasHeroBadgeBg",
                    )
                val iconTint by
                    animateColorAsState(
                        targetValue =
                            when {
                                heroBadgeStyle && isActive -> semantic
                                heroBadgeStyle -> Color.White
                                else -> colors.icon
                            },
                        animationSpec = tokens.stateColorSpring,
                        label = "YasHeroIconTint",
                    )
                Box(
                    modifier =
                        Modifier.size(if (heroBadgeStyle) 44.dp else 36.dp)
                            .clip(CircleShape)
                            .background(badgeBg)
                            .combinedClickable(
                                enabled = !isUnavailable,
                                onClick = {
                                    if (uiState.handlesToggleClick) {
                                        tile.toggleClick()
                                    } else {
                                        tile.mainClick(null)
                                    }
                                },
                                onLongClick = { tile.mainClick(null) },
                            ),
                    contentAlignment = Alignment.Center,
                ) {
                    SmallTileContent(
                        iconProvider = { resolveTileIcon(iconProvider) },
                        color = iconTint,
                        size = { if (heroBadgeStyle) 22.dp else tokens.cardIconSize },
                    )
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = uiState.label,
                        color = if (heroBadgeStyle) Color.White else colors.title,
                        fontSize = 14.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.basicMarquee(iterations = 1),
                    )
                    val subtitle =
                        uiState.secondaryLabel?.takeIf { it.isNotBlank() }
                            ?: if (isActive) "On" else "Off"
                    Text(
                        text = subtitle,
                        color = if (heroBadgeStyle) Color(0xCCFFFFFF) else colors.subtitle,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Normal,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.basicMarquee(iterations = 1),
                    )
                }
                if (uiState.handlesToggleClick) {
                    Icon(
                        imageVector = Icons.Rounded.ChevronRight,
                        contentDescription = null,
                        tint = if (heroBadgeStyle) Color(0x88FFFFFF) else colors.subtitle,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
        }
    }
}

/**
 * Responsive N-column tile grid driven by [LocalYasSkinTokens].
 * Uses [BoxWithConstraints] + `aspectRatio(1f)` so tiles NEVER squish into ovals in Landscape
 * Split-Shade!
 */
@Composable
fun YasResponsiveTileGrid(
    tiles: List<TileViewModel>,
    columns: Int,
    wordless: Boolean,
    colorMode: String,
    revealProgressProvider: () -> Float = { 1f },
    horizontalSwitchProgressProvider: (() -> Float)? = null,
    horizontalDir: Float = 1f,
    startRowIndex: Int = 3,
    onTileLongPressOverride: ((TileViewModel, Rect?) -> Boolean)? = null,
    modifier: Modifier = Modifier,
) {
    if (tiles.isEmpty()) return
    val tokens = LocalYasSkinTokens.current
    val safeCols = columns.coerceIn(3, 5)
    val rows = remember(tiles, safeCols) { tiles.chunked(safeCols) }

    BoxWithConstraints(modifier = modifier.fillMaxWidth()) {
        val totalGutter = tokens.horizontalGutter * (safeCols - 1)
        val cellMaxSize = ((maxWidth - totalGutter) / safeCols).coerceIn(48.dp, tokens.tileSize)

        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(tokens.verticalGutter),
        ) {
            rows.forEachIndexed { rIdx, rowTiles ->
                Row(
                    modifier =
                        Modifier.fillMaxWidth()
                            .yasStaggeredReveal(
                                rowIndex = startRowIndex + rIdx,
                                progressProvider = revealProgressProvider,
                                startScale = tokens.pullStartScale,
                                pivotX = tokens.pullPivotX,
                                horizontalSwitchProgressProvider = horizontalSwitchProgressProvider,
                                horizontalDir = horizontalDir,
                            ),
                    horizontalArrangement = Arrangement.spacedBy(tokens.horizontalGutter),
                ) {
                    rowTiles.forEach { tile ->
                        YasSkinTileCell(
                            tile = tile,
                            cellSize = cellMaxSize,
                            wordless = wordless,
                            colorMode = colorMode,
                            onLongPressOverride = onTileLongPressOverride,
                            modifier = Modifier.weight(1f),
                        )
                    }
                    repeat(safeCols - rowTiles.size) { Spacer(modifier = Modifier.weight(1f)) }
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun YasSkinTileCell(
    tile: TileViewModel,
    cellSize: androidx.compose.ui.unit.Dp,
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
    // Tactile icon pop ONLY on actual active <-> inactive toggle (never shrink on initial open)
    val iconStateScale = remember { androidx.compose.animation.core.Animatable(1f) }
    var lastActiveState by remember { mutableStateOf(isActive) }
    androidx.compose.runtime.LaunchedEffect(isActive) {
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
                    .graphicsLayer {
                        scaleX = pressScale
                        scaleY = pressScale
                    },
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
                                        blendMode = androidx.compose.ui.graphics.BlendMode.Overlay,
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
                                // Exact HyperOS 4 (`QSRecord$longClickAction$1`) & AOSP 17 `Tile.kt`:
                                // Long-pressing a dual-target tile (Bluetooth, Internet, Modes, etc.)
                                // opens its Tile Detail Dialog; non-dual tiles open Settings!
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
                    modifier =
                        Modifier.graphicsLayer {
                            val s = iconStateScale.value
                            scaleX = s
                            scaleY = s
                        },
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

/**
 * Full Skin-Matched QS Edit Tiles Screen (replaces stock AOSP `EditMode` inside HyperOS 4 &
 * ColorOS 16 skins!).
 *
 * Consumes AOSP's native [EditModeViewModel] directly (0 facade, 0 duplicated tile storage):
 * - Top glass bar: `"Edit tiles"` + Wordless/Labels toggle + `"Done"` pill.
 * - Active Tiles grid with skin-matched shape (HyperOS 4 circles / ColorOS 16 squircles),
 *   tap tile to select & tap another to reorder, tap red `−` badge to remove.
 * - Available Tiles grid with green/blue `+` badge (tap to add immediately).
 */
@Composable
fun YasSkinEditModeOverlay(
    editViewModel: EditModeViewModel,
    columns: Int,
    wordless: Boolean,
    onToggleWordless: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = LocalYasSkinTokens.current
    val hasGlass = LocalYasBlurRegionCollector.current != null
    val haptic = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    val allEditTiles by editViewModel.tiles.collectAsStateWithLifecycle(initialValue = emptyList())
    val activeTiles = remember(allEditTiles) { allEditTiles.filter { it.isCurrent } }
    val availableTiles = remember(allEditTiles) { allEditTiles.filterNot { it.isCurrent } }
    var selectedForMove by remember { mutableStateOf<TileSpec?>(null) }

    // 1:1 HOS4 / COS16 Edit Mode Folme/COUI entrance & badge pop animations
    val enterProgress = remember { androidx.compose.animation.core.Animatable(0f) }
    val badgePop = remember { androidx.compose.animation.core.Animatable(0f) }
    var exiting by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        launch {
            enterProgress.animateTo(
                1f,
                androidx.compose.animation.core.spring(dampingRatio = 0.86f, stiffness = 322f),
            )
        }
        launch {
            badgePop.animateTo(
                1f,
                androidx.compose.animation.core.spring(dampingRatio = 0.62f, stiffness = 480f),
            )
        }
    }

    fun finishEditing() {
        if (exiting) return
        exiting = true
        scope.launch {
            launch { badgePop.animateTo(0f, androidx.compose.animation.core.tween(100)) }
            enterProgress.animateTo(0f, androidx.compose.animation.core.tween(130))
            editViewModel.stopEditing()
        }
    }

    val isColorOs = tokens.id == "coloros"
    val safeCols = columns.coerceIn(3, 5)
    val sectionBg =
        when {
            isColorOs -> Color.White.copy(alpha = if (hasGlass) 0.16f else 0.22f)
            hasGlass -> Color(0x28000000)
            else -> Color(0x9912151B)
        }
    val sectionShape = RoundedCornerShape(tokens.detailSheetCornerRadius.coerceAtMost(28.dp))

    Column(
        modifier =
            modifier
                .fillMaxSize()
                .graphicsLayer {
                    val p = enterProgress.value.coerceIn(0f, 1.05f)
                    alpha = p.coerceIn(0f, 1f)
                    val s = 0.94f + 0.06f * p
                    scaleX = s
                    scaleY = s
                }
                .verticalScroll(rememberScrollState())
                .padding(
                    start = tokens.horizontalMargin,
                    end = tokens.horizontalMargin,
                    top = 42.dp, // Clears 40dp camera cutout cleanly!
                    bottom = 16.dp,
                ),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        // Top Edit Bar (weight(1f) on title column + softWrap=false on "Done" -> NEVER wraps!)
        Row(
            modifier =
                Modifier.fillMaxWidth().graphicsLayer {
                    translationY = (1f - enterProgress.value.coerceIn(0f, 1f)) * (-14.dp.toPx())
                },
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Edit tiles",
                    color = Color.White,
                    fontSize = 22.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text =
                        if (selectedForMove != null) {
                            "Tap another active tile to swap"
                        } else {
                            "Tap +/− to edit • Tap tile to reorder"
                        },
                    color = Color(0xB3FFFFFF),
                    fontSize = 12.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            Row(
                modifier =
                    Modifier.height(38.dp)
                        .yasGlassRegion(cornerRadius = 19.dp)
                        .clip(RoundedCornerShape(19.dp))
                        .background(tokens.accentBlue)
                        .clickable { finishEditing() }
                        .padding(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(5.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    imageVector = Icons.Rounded.Check,
                    contentDescription = "Done",
                    tint = Color.White,
                    modifier = Modifier.size(17.dp),
                )
                Text(
                    text = "Done",
                    color = Color.White,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    softWrap = false,
                )
            }
        }

        // 1:1 HyperOS 4 `qs_edit_wordless_mode.xml` inline toggle row (`54dp` glass pill)
        val wordlessShape = RoundedCornerShape(20.dp)
        Row(
            modifier =
                Modifier.fillMaxWidth()
                    .height(54.dp)
                    .graphicsLayer {
                        translationY = (1f - enterProgress.value.coerceIn(0f, 1f)) * 12.dp.toPx()
                    }
                    .yasGlassRegion(cornerRadius = 20.dp)
                    .clip(wordlessShape)
                    .background(sectionBg)
                    .then(
                        if (isColorOs) {
                            Modifier.border(
                                0.85.dp,
                                ColorOsMixColorTokens.specularRimBrush(isActive = false),
                                wordlessShape,
                            )
                        } else {
                            Modifier.border(0.75.dp, tokens.luminousBorder, wordlessShape)
                        }
                    )
                    .clickable {
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onToggleWordless()
                    }
                    .padding(horizontal = 16.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "Don't show icon labels",
                color = Color(0xF0FFFFFF),
                fontSize = 14.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f).padding(end = 12.dp),
            )
            Switch(
                checked = wordless,
                onCheckedChange = {
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    onToggleWordless()
                },
                colors =
                    SwitchDefaults.colors(
                        checkedThumbColor = Color.White,
                        checkedTrackColor = tokens.accentBlue,
                        uncheckedThumbColor = Color.White,
                        uncheckedTrackColor = Color(0x45FFFFFF),
                        uncheckedBorderColor = Color.Transparent,
                    ),
            )
        }

        // Active Tiles Section
        Column(
            modifier =
                Modifier.fillMaxWidth()
                    .graphicsLayer {
                        translationY = (1f - enterProgress.value.coerceIn(0f, 1f)) * 22.dp.toPx()
                    }
                    .yasGlassRegion(cornerRadius = 24.dp)
                    .clip(sectionShape)
                    .background(sectionBg)
                    .then(
                        if (isColorOs) {
                            Modifier.border(
                                0.85.dp,
                                ColorOsMixColorTokens.specularRimBrush(isActive = false),
                                sectionShape,
                            )
                        } else {
                            Modifier.border(0.75.dp, tokens.luminousBorder, sectionShape)
                        }
                    )
                    .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = "Active (${activeTiles.size})",
                color = Color(0xCCFFFFFF),
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
            )
            EditTileSectionGrid(
                tiles = activeTiles,
                columns = safeCols,
                isActiveSection = true,
                selectedSpec = selectedForMove,
                badgeScaleProvider = { badgePop.value },
                onTileTap = { tile ->
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    val cur = selectedForMove
                    if (cur == null) {
                        selectedForMove = tile.tileSpec
                    } else if (cur == tile.tileSpec) {
                        selectedForMove = null
                    } else {
                        val specs = activeTiles.map { it.tileSpec }.toMutableList()
                        val fromIdx = specs.indexOf(cur)
                        val toIdx = specs.indexOf(tile.tileSpec)
                        if (fromIdx >= 0 && toIdx >= 0) {
                            specs[fromIdx] = tile.tileSpec
                            specs[toIdx] = cur
                            editViewModel.setTiles(specs)
                        }
                        selectedForMove = null
                    }
                },
                onBadgeTap = { tile ->
                    if (AvailableEditActions.REMOVE in tile.availableEditActions) {
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        selectedForMove = null
                        editViewModel.removeTile(tile.tileSpec)
                    }
                },
            )
        }

        // Available Tiles Section
        if (availableTiles.isNotEmpty()) {
            Column(
                modifier =
                    Modifier.fillMaxWidth()
                        .graphicsLayer {
                            translationY =
                                (1f - enterProgress.value.coerceIn(0f, 1f)) * 32.dp.toPx()
                        }
                        .yasGlassRegion(cornerRadius = 24.dp)
                        .clip(sectionShape)
                        .background(sectionBg)
                        .then(
                        if (isColorOs) {
                            Modifier.border(
                                0.85.dp,
                                ColorOsMixColorTokens.specularRimBrush(isActive = false),
                                sectionShape,
                            )
                        } else {
                            Modifier.border(0.75.dp, tokens.luminousBorder, sectionShape)
                        }
                    )
                        .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = "Available (${availableTiles.size})",
                    color = Color(0xCCFFFFFF),
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                EditTileSectionGrid(
                    tiles = availableTiles,
                    columns = safeCols,
                    isActiveSection = false,
                    selectedSpec = null,
                    badgeScaleProvider = { badgePop.value },
                    onTileTap = { tile ->
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        editViewModel.addTile(tile.tileSpec)
                    },
                    onBadgeTap = { tile ->
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        editViewModel.addTile(tile.tileSpec)
                    },
                )
            }
        }

        Spacer(modifier = Modifier.height(16.dp))
        Spacer(modifier = Modifier.windowInsetsBottomHeight(WindowInsets.systemBars))
    }
}

@Composable
private fun EditTileSectionGrid(
    tiles: List<EditTileViewModel>,
    columns: Int,
    isActiveSection: Boolean,
    selectedSpec: TileSpec?,
    badgeScaleProvider: () -> Float,
    onTileTap: (EditTileViewModel) -> Unit,
    onBadgeTap: (EditTileViewModel) -> Unit,
) {
    val tokens = LocalYasSkinTokens.current
    val isColorOs = tokens.id == "coloros"
    val rows = remember(tiles, columns) { tiles.chunked(columns) }

    BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
        val totalGutter = tokens.horizontalGutter * (columns - 1)
        val cellSize = ((maxWidth - totalGutter) / columns).coerceIn(48.dp, tokens.tileSize)
        val tileHeight = cellSize * tokens.tileHeightRatio
        val corner = tokens.tileCornerRadius.coerceAtMost(minOf(cellSize, tileHeight) / 2)
        val shape = RoundedCornerShape(corner)

        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            rows.forEach { rowTiles ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(tokens.horizontalGutter),
                ) {
                    rowTiles.forEach { tile ->
                        val isSelected = selectedSpec == tile.tileSpec
                        val canRemove =
                            isActiveSection &&
                                AvailableEditActions.REMOVE in tile.availableEditActions
                        val liftScale by
                            animateFloatAsState(
                                targetValue = if (isSelected) 1.09f else 1f,
                                animationSpec =
                                    androidx.compose.animation.core.spring(
                                        dampingRatio = 0.55f,
                                        stiffness = 460f,
                                    ),
                                label = "EditTileLift",
                            )
                        val selRot by
                            animateFloatAsState(
                                targetValue = if (isSelected) -3f else 0f,
                                animationSpec =
                                    androidx.compose.animation.core.spring(
                                        dampingRatio = 0.50f,
                                        stiffness = 420f,
                                    ),
                                label = "EditTileTilt",
                            )
                        Column(
                            modifier = Modifier.weight(1f),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            Box(
                                modifier =
                                    Modifier.size(width = cellSize, height = tileHeight).graphicsLayer {
                                        scaleX = liftScale
                                        scaleY = liftScale
                                        rotationZ = selRot
                                    }
                            ) {
                                Box(
                                    modifier =
                                        Modifier.fillMaxSize()
                                            .clip(shape)
                                            .background(
                                                if (isSelected) {
                                                    tokens.accentBlue.copy(alpha = 0.60f)
                                                } else if (isActiveSection) {
                                                    if (isColorOs) Color.White.copy(alpha = 0.22f) else Color(0x36FFFFFF)
                                                } else {
                                                    if (isColorOs) Color.White.copy(alpha = 0.16f) else Color(0x1EFFFFFF)
                                                }
                                            )
                                            .then(
                                                if (isSelected) {
                                                    Modifier.border(
                                                        width = 2.dp,
                                                        color = Color.White,
                                                        shape = shape,
                                                    )
                                                } else if (isColorOs) {
                                                    Modifier.border(
                                                        width = 0.85.dp,
                                                        brush = ColorOsMixColorTokens.specularRimBrush(isActive = false),
                                                        shape = shape,
                                                    )
                                                } else {
                                                    Modifier.border(
                                                        width = 0.75.dp,
                                                        color = tokens.luminousBorder,
                                                        shape = shape,
                                                    )
                                                }
                                            )
                                            .clickable { onTileTap(tile) },
                                    contentAlignment = Alignment.Center,
                                ) {
                                    SmallTileContent(
                                        iconProvider = { tile.icon },
                                        color = Color.White,
                                        size = { tokens.tileIconSize },
                                    )
                                }

                                // Top-right +/- badge with spring pop-in animation
                                if (canRemove || !isActiveSection) {
                                    Box(
                                        modifier =
                                            Modifier.align(Alignment.TopEnd)
                                                .size(22.dp)
                                                .graphicsLayer {
                                                    val s =
                                                        (0.2f + 0.8f * badgeScaleProvider())
                                                            .coerceIn(0f, 1.15f)
                                                    scaleX = s
                                                    scaleY = s
                                                    alpha = badgeScaleProvider().coerceIn(0f, 1f)
                                                }
                                                .clip(CircleShape)
                                                .background(
                                                    if (isActiveSection) {
                                                        tokens.accentRed
                                                    } else {
                                                        tokens.accentGreen
                                                    }
                                                )
                                                .clickable { onBadgeTap(tile) },
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Icon(
                                            imageVector =
                                                if (isActiveSection) {
                                                    Icons.Rounded.Remove
                                                } else {
                                                    Icons.Rounded.Add
                                                },
                                            contentDescription =
                                                if (isActiveSection) "Remove" else "Add",
                                            tint = Color.White,
                                            modifier = Modifier.size(14.dp),
                                        )
                                    }
                                }
                            }
                            Text(
                                text = tile.label.text,
                                color = Color(0xD9FFFFFF),
                                fontSize = 11.sp,
                                lineHeight = 13.sp,
                                textAlign = TextAlign.Center,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.widthIn(max = cellSize + 8.dp).height(26.dp),
                            )
                        }
                    }
                    repeat(columns - rowTiles.size) { Spacer(modifier = Modifier.weight(1f)) }
                }
            }
        }
    }
}

/**
 * ColorOS 16 translucent frosted liquid-glass surface tint tokens for Active/Inactive Light and
 * Dark themes, diagonal top-left-to-bottom-right specular rim highlights (`GradientStrokeShader`),
 * and top-down inner glow sheen (`MixColorTileInnerShadowAdapter`).
 */
object ColorOsMixColorTokens {
    val ActiveLuminosityLight: Color = Color.White.copy(alpha = 0.88f)
    val ActiveColorDodgeDark: Color = Color.White.copy(alpha = 0.14f)

    val InactiveLuminosityDark: Color = Color(0x3B121622)
    val InactiveColorDodgeLight: Color = Color(0x2E181E2C)

    val SpecularRimActive: Color = Color(0x99FFFFFF)
    val SpecularRimInactive: Color = Color(0x80FFFFFF)

    internal val TopInnerGlowHeight: Dp = 13.dp
    internal const val TopInnerGlowAlphaDark: Float = 0.10f
    internal const val TopInnerGlowAlphaLight: Float = 0.16f

    private val SpecularRimBrushActive: Brush =
        Brush.linearGradient(
            0.00f to Color(0x99FFFFFF),
            0.30f to Color(0x24FFFFFF),
            0.50f to Color(0x08FFFFFF),
            0.70f to Color(0x24FFFFFF),
            1.00f to Color(0x99FFFFFF),
            start = Offset.Zero,
            end = Offset.Infinite,
        )

    private val SpecularRimBrushInactive: Brush =
        Brush.linearGradient(
            0.00f to Color(0x80FFFFFF),
            0.26f to Color(0x1EFFFFFF),
            0.50f to Color(0x05FFFFFF),
            0.76f to Color(0x22FFFFFF),
            1.00f to Color(0x73FFFFFF),
            start = Offset.Zero,
            end = Offset.Infinite,
        )

    internal val FrostedSheenBrush: Brush =
        Brush.linearGradient(
            colors =
                listOf(
                    Color.White.copy(alpha = 0.08f),
                    Color.Transparent,
                ),
            start = Offset.Zero,
            end = Offset.Infinite,
        )

    fun specularRimBrush(isActive: Boolean): Brush =
        if (isActive) SpecularRimBrushActive else SpecularRimBrushInactive

    internal fun topInnerGlowBrush(isDark: Boolean, endY: Float): Brush {
        val peakAlpha = if (isDark) TopInnerGlowAlphaDark else TopInnerGlowAlphaLight
        return Brush.verticalGradient(
            0.00f to Color.White.copy(alpha = peakAlpha),
            0.50f to Color.White.copy(alpha = peakAlpha * 0.35f),
            1.00f to Color.Transparent,
            startY = 0f,
            endY = endY.coerceAtLeast(1f),
        )
    }
}

/**
 * ColorOS 16 AGSL [RuntimeShader] rendering the 2-stage liquid-glass optical fill +
 * `GradientStrokeEffect` dual-pole 135°/315° (`powVal = 10`) specular rim in a single GPU pass.
 */
object ColorOsAgslLiquidGlass {
    internal val OverlayLiftColor: Color = Color(0x24FFFFFF)
    internal val FallbackInactiveDark: Color = Color(0x4A141824)
    internal val FallbackInactiveLight: Color = Color(0x42FFFFFF)

    internal val RimColorInactiveDark: Color = Color(0xA5FFFFFF)
    internal val RimColorInactiveLight: Color = Color(0xD8FFFFFF)
    internal val RimColorActive: Color = Color(0xC4FFFFFF)

    internal const val ALPHA_NEAR_INACTIVE_DARK: Float = 0.35f
    internal const val ALPHA_FAR_INACTIVE_DARK: Float = 0.40f
    internal const val ALPHA_NEAR_INACTIVE_LIGHT: Float = 0.25f
    internal const val ALPHA_FAR_INACTIVE_LIGHT: Float = 0.60f
    internal const val ALPHA_NEAR_ACTIVE: Float = 0.50f
    internal const val ALPHA_FAR_ACTIVE: Float = 0.50f

    internal const val SHADER_SOURCE: String = """
        uniform float2 uSize;
        uniform float uRadius;
        uniform float uStrokeWidth;
        uniform float4 uFillColor;
        uniform float4 uRimColor;
        uniform float uAlphaNear;
        uniform float uAlphaFar;
        uniform float uSheenStrength;

        float sdRoundedBox(float2 p, float2 b, float r) {
            float2 q = abs(p) - b + float2(r);
            return min(max(q.x, q.y), 0.0) + length(max(q, 0.0)) - r;
        }

        half4 main(float2 fragCoord) {
            float2 safeSize = max(uSize, float2(1.0));
            float2 halfSize = safeSize * 0.5;
            float r = min(uRadius, min(halfSize.x, halfSize.y));
            float2 p = fragCoord - halfSize;
            float d = sdRoundedBox(p, halfSize, r);

            float insideMask = 1.0 - smoothstep(-0.75, 0.75, d);
            if (insideMask <= 0.001) {
                return half4(0.0);
            }

            float2 uv = clamp(fragCoord / safeSize, 0.0, 1.0);

            // Stage 1: Frosted depth gradient + LUMINOSITY/DODGE_BG calibrated optical tint
            float topSheen = pow(clamp(1.0 - uv.y, 0.0, 1.0), 2.4);
            float diagSheen = pow(clamp(1.0 - (uv.x * 0.45 + uv.y * 0.55), 0.0, 1.0), 2.0);
            float sheen = (topSheen * 0.65 + diagSheen * 0.35) * uSheenStrength;
            float depthGrad = mix(1.04, 0.94, uv.y);

            float3 fillRgb = clamp(uFillColor.rgb * depthGrad + float3(sheen), 0.0, 1.0);
            float fillAlpha = clamp(uFillColor.a + sheen * 0.55, 0.0, 1.0);

            // Stage 2: ColorOS 16 GradientStrokeEffect dual-pole 135°/315° powVal=10 specular rim
            float strokeW = max(uStrokeWidth, 1.0);
            float borderBand = insideMask * smoothstep(-strokeW - 0.75, -strokeW + 0.5, d);

            float2 normPos = p / max(halfSize, float2(1.0));
            float2 dir = normPos / max(length(normPos), 0.0001);
            float2 lightDir135 = float2(-0.70710678, -0.70710678);
            float dDot = dot(dir, lightDir135);
            float poleFactor = pow(abs(dDot), 10.0);
            float poleAlpha = dDot >= 0.0 ? uAlphaNear : uAlphaFar;

            float rimIntensity = clamp(0.14 + poleFactor * 0.86, 0.0, 1.0);
            float rimAlpha = clamp(uRimColor.a * poleAlpha * rimIntensity * borderBand, 0.0, 1.0);

            float fillA = fillAlpha * insideMask;
            float3 fillPremul = fillRgb * fillA;
            float3 rimPremul = uRimColor.rgb * rimAlpha;

            float3 outRgb = rimPremul + fillPremul * (1.0 - rimAlpha);
            float outA = rimAlpha + fillA * (1.0 - rimAlpha);
            return half4(outRgb, outA);
        }
    """
}

/**
 * Zero-allocation AGSL liquid-glass surface modifier for ColorOS 16 cards, pills, and sub-tiles.
 * Caches [RuntimeShader] and [ShaderBrush] across frames, updating only scalar uniforms inside
 * `drawBehind`, with graceful fallback to [ColorOsMixColorTokens] in preview/software rendering.
 */
fun Modifier.colorOsAgslGlassSurface(
    cornerRadius: Dp,
    isActive: Boolean = false,
    isDarkTheme: Boolean = true,
    hasBackdropBlur: Boolean = true,
): Modifier =
    composed {
        val shader = remember {
            runCatching { RuntimeShader(ColorOsAgslLiquidGlass.SHADER_SOURCE) }.getOrNull()
        }
        val shaderBrush = remember(shader) { shader?.let { ShaderBrush(it) } }
        val fallbackStrokeWidthPx = with(LocalDensity.current) { 1.dp.toPx() }
        val fallbackStroke = remember(fallbackStrokeWidthPx) { Stroke(width = fallbackStrokeWidthPx) }

        val fillColor =
            when {
                isActive -> ColorOsMixColorTokens.ActiveLuminosityLight
                isDarkTheme ->
                    if (hasBackdropBlur) ColorOsMixColorTokens.InactiveLuminosityDark
                    else ColorOsAgslLiquidGlass.FallbackInactiveDark
                else ->
                    if (hasBackdropBlur) ColorOsMixColorTokens.InactiveColorDodgeLight
                    else ColorOsAgslLiquidGlass.FallbackInactiveLight
            }
        val rimColor =
            when {
                isActive -> ColorOsAgslLiquidGlass.RimColorActive
                isDarkTheme -> ColorOsAgslLiquidGlass.RimColorInactiveDark
                else -> ColorOsAgslLiquidGlass.RimColorInactiveLight
            }
        val alphaNear =
            when {
                isActive -> ColorOsAgslLiquidGlass.ALPHA_NEAR_ACTIVE
                isDarkTheme -> ColorOsAgslLiquidGlass.ALPHA_NEAR_INACTIVE_DARK
                else -> ColorOsAgslLiquidGlass.ALPHA_NEAR_INACTIVE_LIGHT
            }
        val alphaFar =
            when {
                isActive -> ColorOsAgslLiquidGlass.ALPHA_FAR_ACTIVE
                isDarkTheme -> ColorOsAgslLiquidGlass.ALPHA_FAR_INACTIVE_DARK
                else -> ColorOsAgslLiquidGlass.ALPHA_FAR_INACTIVE_LIGHT
            }
        val sheenStrength =
            when {
                isActive -> 0.06f
                isDarkTheme -> 0.10f
                else -> 0.16f
            }

        this.drawBehind {
            val w = size.width
            val h = size.height
            if (w <= 0f || h <= 0f) return@drawBehind
            val radiusPx = cornerRadius.toPx().coerceAtMost(minOf(w, h) * 0.5f)
            if (shader != null && shaderBrush != null) {
                if (hasBackdropBlur && !isActive) {
                    drawRoundRect(
                        color = Color.White.copy(alpha = 0.04f),
                        cornerRadius = CornerRadius(radiusPx, radiusPx),
                        blendMode = BlendMode.SrcOver,
                    )
                }
                val strokePx = 1.05.dp.toPx().coerceAtLeast(1f)
                shader.setFloatUniform("uSize", w, h)
                shader.setFloatUniform("uRadius", radiusPx)
                shader.setFloatUniform("uStrokeWidth", strokePx)
                shader.setFloatUniform(
                    "uFillColor",
                    fillColor.red,
                    fillColor.green,
                    fillColor.blue,
                    fillColor.alpha,
                )
                shader.setFloatUniform(
                    "uRimColor",
                    rimColor.red,
                    rimColor.green,
                    rimColor.blue,
                    rimColor.alpha,
                )
                shader.setFloatUniform("uAlphaNear", alphaNear)
                shader.setFloatUniform("uAlphaFar", alphaFar)
                shader.setFloatUniform("uSheenStrength", sheenStrength)
                drawRect(brush = shaderBrush)
            } else {
                drawRoundRect(
                    color =
                        if (isActive) ColorOsMixColorTokens.ActiveLuminosityLight
                        else ColorOsMixColorTokens.InactiveLuminosityDark,
                    cornerRadius = CornerRadius(radiusPx, radiusPx),
                )
                if (hasBackdropBlur && !isActive) {
                    drawRoundRect(
                        color = Color.White.copy(alpha = 0.04f),
                        cornerRadius = CornerRadius(radiusPx, radiusPx),
                        blendMode = BlendMode.SrcOver,
                    )
                }
                drawRoundRect(
                    brush = ColorOsMixColorTokens.specularRimBrush(isActive),
                    cornerRadius = CornerRadius(radiusPx, radiusPx),
                    style = fallbackStroke,
                )
            }
        }
    }

/**
 * ColorOS 16 translucent frosted liquid-glass surface combining luminous frosted glass tint,
 * subtle top-down white inner glow sheen, live blur region registration, and diagonal specular rim
 * border fading to 0% alpha along the mid-sides.
 */
@Composable
fun ColorOsMixColorSurface(
    isActive: Boolean,
    cornerRadius: Dp,
    modifier: Modifier = Modifier,
    isDark: Boolean = isSystemInDarkTheme(),
    enableGlassRegion: Boolean = true,
    borderWidth: Dp = 0.95.dp,
    contentAlignment: Alignment = Alignment.Center,
    content: @Composable BoxScope.() -> Unit,
) {
    val shape = RoundedCornerShape(cornerRadius)
    val baseLayerColor =
        when {
            isActive -> ColorOsMixColorTokens.ActiveLuminosityLight
            isDark -> ColorOsMixColorTokens.InactiveLuminosityDark
            else -> ColorOsMixColorTokens.InactiveColorDodgeLight
        }
    val rimBrush = ColorOsMixColorTokens.specularRimBrush(isActive)
    val topGlowHeightPx =
        with(LocalDensity.current) { ColorOsMixColorTokens.TopInnerGlowHeight.toPx() }
    val topGlowBrush =
        remember(isDark, topGlowHeightPx) {
            ColorOsMixColorTokens.topInnerGlowBrush(isDark = isDark, endY = topGlowHeightPx)
        }

    Box(
        modifier =
            modifier
                .then(
                    if (enableGlassRegion) {
                        Modifier.yasGlassRegion(cornerRadius = cornerRadius)
                    } else {
                        Modifier
                    }
                )
                .clip(shape)
                .drawBehind {
                    // Layer 1: translucent deep glass tint so colorful blurred wallpaper glows through.
                    drawRect(color = baseLayerColor)
                    if (!isActive) {
                        // Layer 1b: Subtle SrcOver luminous lift (avoids BlendMode.Overlay pop
                        // when ancestor graphicsLayer exits offscreen alpha buffer at alpha=1f).
                        drawRect(
                            color = Color.White.copy(alpha = if (isDark) 0.05f else 0.07f),
                            blendMode = androidx.compose.ui.graphics.BlendMode.SrcOver,
                        )
                    }
                    // Layer 2: subtle top-down white inner glow sheen over the top ~13dp.
                    drawRect(
                        brush = topGlowBrush,
                        size = Size(size.width, minOf(size.height, topGlowHeightPx)),
                    )
                }
                .border(width = borderWidth, brush = rimBrush, shape = shape),
        contentAlignment = contentAlignment,
        content = content,
    )
}

private fun couiSpring(response: Float, bounce: Float): SpringSpec<Float> {
    val omega = (2.0 * PI / response.coerceAtLeast(0.05f)).toFloat()
    return spring(
        dampingRatio = (1f - bounce).coerceIn(0.1f, 2f),
        stiffness = omega * omega,
    )
}

/**
 * ColorOS 16 COUI press feedback modifier operating strictly in `graphicsLayer` (0 recompositions
 * per frame):
 * - Jelly (`isWidePill = false`): press `(response=0.25, bounce=0.0)`, release `(response=0.5, bounce=0.6)`.
 * - Candy (`isWidePill = true`): press `(response=0.30, bounce=0.0)`, release `(response=0.5, bounce=0.5)`.
 */
fun Modifier.couiPressFeedback(
    isWidePill: Boolean = false,
    enabled: Boolean = true,
    scaleDown: Float = if (isWidePill) 0.96f else 0.92f,
): Modifier =
    composed {
        val scaleAnim = remember { Animatable(1f) }
        val scope = rememberCoroutineScope()
        val pressSpec =
            remember(isWidePill) {
                if (isWidePill) {
                    couiSpring(response = 0.3f, bounce = 0f)
                } else {
                    couiSpring(response = 0.25f, bounce = 0f)
                }
            }
        val releaseSpec =
            remember(isWidePill) {
                if (isWidePill) {
                    couiSpring(response = 0.5f, bounce = 0.5f)
                } else {
                    couiSpring(response = 0.5f, bounce = 0.6f)
                }
            }
        this.pointerInput(enabled, isWidePill, scaleDown) {
            if (!enabled) return@pointerInput
            awaitEachGesture {
                awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                scope.launch { scaleAnim.animateTo(scaleDown, pressSpec) }
                try {
                    do {
                        val event = awaitPointerEvent(pass = PointerEventPass.Initial)
                    } while (event.changes.any { it.pressed })
                } finally {
                    scope.launch { scaleAnim.animateTo(1f, releaseSpec) }
                }
            }
        }.graphicsLayer {
            val s = scaleAnim.value
            scaleX = s
            scaleY = s
        }
    }

/**
 * HyperOS 4 Bionics surface tokens: exact `3px` bloom rim highlight and Folme release spring.
 */
object HyperOs4BionicsTokens {
    const val BLOOM_RIM_WIDTH_PX: Float = 3f
    const val FOLME_PRESS_SCALE_DOWN: Float = 0.94f
    const val FOLME_RELEASE_DAMPING_RATIO: Float = 0.7f
    const val FOLME_RELEASE_STIFFNESS: Float = 247f

    val BloomRimTopHighlight: Color = Color(0xD8FFFFFF)
    val BloomRimMidHighlight: Color = Color(0x38FFFFFF)
    val BloomRimBottomGlow: Color = Color(0x66FFFFFF)

    fun bloomRimBrush(isActive: Boolean = false): Brush {
        val peakAlpha = if (isActive) 0.92f else 0.85f
        return Brush.verticalGradient(
            colors =
                listOf(
                    BloomRimTopHighlight.copy(alpha = peakAlpha),
                    BloomRimMidHighlight,
                    BloomRimBottomGlow,
                )
        )
    }
}

/**
 * HyperOS 4 Folme press feedback modifier (`scaleDown = 0.94f`, release spring
 * `dampingRatio = 0.7f, stiffness = 247f`) operating strictly in `graphicsLayer` with 0
 * recompositions per frame.
 */
fun Modifier.hyperOsFolmePress(
    scaleDown: Float = HyperOs4BionicsTokens.FOLME_PRESS_SCALE_DOWN,
    enabled: Boolean = true,
): Modifier =
    composed {
        val scaleAnim = remember { Animatable(1f) }
        val scope = rememberCoroutineScope()
        val pressSpec = remember { spring<Float>(dampingRatio = 0.85f, stiffness = 987f) }
        val releaseSpec =
            remember {
                spring<Float>(
                    dampingRatio = HyperOs4BionicsTokens.FOLME_RELEASE_DAMPING_RATIO,
                    stiffness = HyperOs4BionicsTokens.FOLME_RELEASE_STIFFNESS,
                )
            }
        this.pointerInput(enabled, scaleDown) {
            if (!enabled) return@pointerInput
            awaitEachGesture {
                awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                scope.launch { scaleAnim.animateTo(scaleDown, pressSpec) }
                try {
                    do {
                        val event = awaitPointerEvent(pass = PointerEventPass.Initial)
                    } while (event.changes.any { it.pressed })
                } finally {
                    scope.launch { scaleAnim.animateTo(1f, releaseSpec) }
                }
            }
        }.graphicsLayer {
            val s = scaleAnim.value
            scaleX = s
            scaleY = s
        }
    }

/**
 * HyperOS 4 Bionics `3px` specular bloom rim highlight drawn directly in pixel units on top of
 * content without adding layout or recomposition overhead.
 */
fun Modifier.hyperOsBionicsBloomRim(
    cornerRadius: Dp,
    isActive: Boolean = false,
): Modifier =
    this.drawWithContent {
        drawContent()
        val radiusPx = cornerRadius.toPx()
        val strokePx = HyperOs4BionicsTokens.BLOOM_RIM_WIDTH_PX
        drawRoundRect(
            brush = HyperOs4BionicsTokens.bloomRimBrush(isActive = isActive),
            cornerRadius = CornerRadius(radiusPx, radiusPx),
            style = Stroke(width = strokePx),
        )
    }
