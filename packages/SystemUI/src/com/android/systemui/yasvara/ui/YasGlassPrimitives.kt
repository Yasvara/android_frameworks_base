/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.yasvara.ui

import android.service.quicksettings.Tile
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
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
    val cardBgTarget =
        if (heroBadgeStyle) {
            if (hasGlass) tokens.inactiveGlassSurface else tokens.inactiveSurface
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
    val semantic = tokens.semanticAccentFor(tile.spec.spec)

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
                    .border(
                        width = if (isActive && !heroBadgeStyle) 1.dp else 0.75.dp,
                        color = if (isActive && !heroBadgeStyle) tokens.activeBorder else tokens.luminousBorder,
                        shape = shape,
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
                val badgeBg =
                    when {
                        !heroBadgeStyle -> Color.Transparent
                        isActive -> Color(0xF5FFFFFF)
                        else -> Color(0x28FFFFFF)
                    }
                val iconTint =
                    when {
                        heroBadgeStyle && isActive -> semantic
                        heroBadgeStyle -> Color.White
                        else -> colors.icon
                    }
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
                        color = if (heroBadgeStyle) Color(0xB3FFFFFF) else colors.subtitle,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Normal,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.basicMarquee(iterations = 1),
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
    val animatedBg by
        animateColorAsState(
            targetValue = colors.container,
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
    // Tactile icon pop on active <-> inactive state morph (`COUI` & `HyperOS` tile toggle feedback)
    val iconStateScale = remember { androidx.compose.animation.core.Animatable(1f) }
    androidx.compose.runtime.LaunchedEffect(isActive) {
        iconStateScale.snapTo(0.84f)
        iconStateScale.animateTo(1f, tokens.pressSpring)
    }
    val tileHeight = cellSize * tokens.tileHeightRatio
    val corner = tokens.tileCornerRadius.coerceAtMost(minOf(cellSize, tileHeight) / 2)
    val shape = RoundedCornerShape(corner)
    var tileBounds by remember { mutableStateOf<Rect?>(null) }

    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp),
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
                        .border(
                            width = 0.75.dp,
                            color = if (isActive) tokens.activeBorder else tokens.luminousBorder,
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

    val safeCols = columns.coerceIn(3, 5)
    val sectionBg = if (hasGlass) Color(0x28000000) else Color(0x9912151B)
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
                    .border(0.75.dp, tokens.luminousBorder, wordlessShape)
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
                    .border(0.75.dp, tokens.luminousBorder, sectionShape)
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
                        .border(0.75.dp, tokens.luminousBorder, sectionShape)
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
                                                    Color(0x36FFFFFF)
                                                } else {
                                                    Color(0x1EFFFFFF)
                                                }
                                            )
                                            .border(
                                                width = if (isSelected) 2.dp else 0.75.dp,
                                                color =
                                                    if (isSelected) {
                                                        Color.White
                                                    } else {
                                                        tokens.luminousBorder
                                                    },
                                                shape = shape,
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
