/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.yasvara.skins.ios27.qs

import android.service.quicksettings.Tile
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.windowInsetsBottomHeight
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.android.systemui.qs.panels.ui.compose.infinitegrid.SmallTileContent
import com.android.systemui.qs.panels.ui.viewmodel.TileViewModel
import com.android.systemui.qs.panels.ui.viewmodel.toIconProvider
import com.android.systemui.qs.panels.ui.viewmodel.toUiState
import com.android.systemui.yasvara.qs.LocalYasBlurRegionCollector
import com.android.systemui.yasvara.qs.hyperos4.resolveTileIcon
import com.android.systemui.yasvara.qs.yasGlassRegion
import com.android.systemui.yasvara.skins.ios27.Ios27Fonts
import com.android.systemui.yasvara.skins.ios27.Ios27GlassSurface
import com.android.systemui.yasvara.skins.ios27.Ios27Symbol
import com.android.systemui.yasvara.skins.ios27.Ios27SymbolIcon
import com.android.systemui.yasvara.skins.ios27.Ios27Tokens
import com.android.systemui.yasvara.skins.ios27.core.ios27AgslControlCenterTile
import com.android.systemui.yasvara.skins.ios27.ios27SymbolForTileSpec
import com.android.systemui.yasvara.ui.yasSpringScaleLayer

/**
 * 1:1 Apple iOS 27.2.1 (`24B156`) Control Center Edit Mode badge & resize chrome
 * (calibrated against `05_cc_edit_mode.png` / `EXACT_LAYOUTS_AND_METRICS.md §1.7`):
 * - Baked `±1.5°` continuous rotational jiggle inside `graphicsLayer` (0 recompositions) when
 *   [visible] is `true`.
 * - Top-left circular `27.3 dp` (`Ios27Tokens.CcEditBadgeSize`) translucent Liquid Glass `"-"`
 *   delete badge (`Ios27Symbol.MINUS`) with subtle dual-pole specular rim.
 * - Bottom-right curved white/glass quarter-arc **resize handle** drawn on `Canvas` wrapping the
 *   module's bottom-right corner when [showResizeHandle] is `true`.
 * - Optional [content] wrapper so the tile + badges jiggle as one unified module, or overlays
 *   cleanly over any sibling box when called without trailing content.
 */
@Composable
fun Ios27CcEditBadgeOverlay(
    visible: Boolean,
    showResizeHandle: Boolean,
    onRemove: () -> Unit,
    modifier: Modifier = Modifier,
    jigglePhaseOffset: Float = 0f,
    content: @Composable BoxScope.() -> Unit = {},
) {
    val haptic = LocalHapticFeedback.current
    val jiggleAngle: Float =
        if (visible) {
            val transition = rememberInfiniteTransition(label = "Ios27CcJiggle")
            val raw by
                transition.animateFloat(
                    initialValue = -1.5f,
                    targetValue = 1.5f,
                    animationSpec =
                        infiniteRepeatable(
                            animation = tween(durationMillis = 155, easing = LinearEasing),
                            repeatMode = RepeatMode.Reverse,
                        ),
                    label = "Ios27CcJiggleAngle",
                )
            if (jigglePhaseOffset >= 0.5f) -raw else raw
        } else {
            0f
        }

    Box(
        modifier =
            modifier.graphicsLayer {
                rotationZ = jiggleAngle
            },
    ) {
        content()

        // Top-left circular 27.3 dp frosted "-" delete badge (`05_cc_edit_mode.png`)
        AnimatedVisibility(
            visible = visible,
            enter =
                fadeIn(tween(150)) +
                    scaleIn(initialScale = 0.45f, animationSpec = Ios27Tokens.PosterSpring),
            exit = fadeOut(tween(120)) + scaleOut(targetScale = 0.45f, animationSpec = tween(120)),
            modifier = Modifier.align(Alignment.TopStart).offset(x = (-6).dp, y = (-6).dp),
        ) {
            val removeInteraction = remember { MutableInteractionSource() }
            val removePressed by removeInteraction.collectIsPressedAsState()
            val removeScale by
                animateFloatAsState(
                    targetValue = if (removePressed) 0.84f else 1f,
                    animationSpec =
                        if (removePressed) Ios27Tokens.PressDownSpring
                        else Ios27Tokens.PressReleaseSpring,
                    label = "Ios27RemoveBadgeScale",
                )
            Box(
                modifier =
                    Modifier.size(Ios27Tokens.CcEditBadgeSize)
                        .yasSpringScaleLayer { removeScale }
                        .ios27AgslControlCenterTile(
                            cornerRadius = Ios27Tokens.CcEditBadgeSize / 2,
                            tint = Color(0x887C808A),
                            forceStandalone = true,
                        )
                        .clip(CircleShape)
                        .clickable(
                            interactionSource = removeInteraction,
                            indication = null,
                            onClick = {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                onRemove()
                            },
                        ),
                contentAlignment = Alignment.Center,
            ) {
                Ios27SymbolIcon(
                    symbol = Ios27Symbol.MINUS,
                    tint = Color.White,
                    contentDescription = "Remove control",
                    modifier = Modifier.size(13.dp),
                )
            }
        }

        // Bottom-right curved Liquid Glass quarter-arc resize handle (`05_cc_edit_mode.png`)
        AnimatedVisibility(
            visible = visible && showResizeHandle,
            enter =
                fadeIn(tween(160)) +
                    scaleIn(initialScale = 0.55f, animationSpec = Ios27Tokens.PosterSpring),
            exit = fadeOut(tween(120)) + scaleOut(targetScale = 0.55f, animationSpec = tween(120)),
            modifier = Modifier.align(Alignment.BottomEnd).offset(x = 3.dp, y = 3.dp),
        ) {
            Canvas(modifier = Modifier.size(28.dp)) {
                val outerStrokePx = 6.2.dp.toPx()
                val innerHighlightPx = 1.6.dp.toPx()
                val inset = outerStrokePx / 2f + 1.dp.toPx()
                val arcSize = Size(
                    width = (size.width - inset) * 1.45f,
                    height = (size.height - inset) * 1.45f,
                )
                val topLeft = Offset(
                    x = size.width - inset - arcSize.width,
                    y = size.height - inset - arcSize.height,
                )

                // Soft dark glass shadow under the curved crescent
                drawArc(
                    color = Color(0x52000000),
                    startAngle = 12f,
                    sweepAngle = 66f,
                    useCenter = false,
                    topLeft = topLeft + Offset(0f, 1.dp.toPx()),
                    size = arcSize,
                    style = Stroke(width = outerStrokePx + 1.5.dp.toPx(), cap = StrokeCap.Round),
                )

                // Translucent frosted glass body of the resize arc
                drawArc(
                    brush =
                        Brush.linearGradient(
                            colors = listOf(Color(0xCCFFFFFF), Color(0xA6D2D4DC)),
                            start = Offset(size.width, 0f),
                            end = Offset(0f, size.height),
                        ),
                    startAngle = 12f,
                    sweepAngle = 66f,
                    useCenter = false,
                    topLeft = topLeft,
                    size = arcSize,
                    style = Stroke(width = outerStrokePx, cap = StrokeCap.Round),
                )

                // Crisp specular white inner rim along the curved handle
                drawArc(
                    color = Color(0xE6FFFFFF),
                    startAngle = 14f,
                    sweepAngle = 62f,
                    useCenter = false,
                    topLeft = topLeft,
                    size = arcSize,
                    style = Stroke(width = innerHighlightPx, cap = StrokeCap.Round),
                )
            }
        }
    }
}

/**
 * 1:1 iOS 27.2.1 bottom-centered floating Liquid Glass `"+ Add a Control"` capsule pill
 * (`05_cc_edit_mode.png`, `VISUAL_AUDIT.md §3.3`: height `~48 dp`, `cornerRadius = 24.dp`).
 */
@Composable
fun Ios27CcFloatingAddPill(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val haptic = LocalHapticFeedback.current
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val scale by
        animateFloatAsState(
            targetValue = if (pressed) 0.92f else 1f,
            animationSpec =
                if (pressed) Ios27Tokens.PressDownSpring else Ios27Tokens.PressReleaseSpring,
            label = "Ios27AddPillScale",
        )

    Ios27GlassSurface(
        cornerRadius = 24.dp,
        useLightGlass = false,
        modifier =
            modifier
                .height(48.dp)
                .yasSpringScaleLayer { scale }
                .clickable(
                    interactionSource = interactionSource,
                    indication = null,
                    onClick = {
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onClick()
                    },
                ),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 20.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Ios27SymbolIcon(
                symbol = Ios27Symbol.PLUS_CIRCLE_FILL,
                tint = Color.White,
                modifier = Modifier.size(20.dp),
            )
            Text(
                text = "Add a Control",
                color = Color.White,
                fontSize = 16.sp,
                fontFamily = Ios27Fonts.sfuiSemiBold,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
            )
        }
    }
}

private enum class Ios27ControlCategory(val title: String) {
    CONNECTIVITY("Connectivity"),
    DISPLAY_AND_SOUND("Display & Sound"),
    UTILITIES("Utilities"),
}

private val CONNECTIVITY_SPECS =
    setOf(
        "wifi",
        "internet",
        "bt",
        "bluetooth",
        "cell",
        "mobile",
        "mobiledata",
        "airplane",
        "hotspot",
        "nfc",
        "vpn",
        "cast",
        "nearby_share",
        "data_saver",
    )

private val DISPLAY_AND_SOUND_SPECS =
    setOf(
        "dark",
        "night",
        "night_mode",
        "ui_mode_night",
        "rotation",
        "dnd",
        "bedtime",
        "sound",
        "mute",
        "ringer",
        "reduce_brightness",
        "color_correction",
        "inversion",
        "aod",
        "caffeine",
        "onehanded",
        "font_scaling",
        "hearing_devices",
        "captions",
    )

private fun categorizeTileSpec(spec: String): Ios27ControlCategory {
    val key = spec.lowercase()
    return when {
        key in CONNECTIVITY_SPECS -> Ios27ControlCategory.CONNECTIVITY
        key in DISPLAY_AND_SOUND_SPECS -> Ios27ControlCategory.DISPLAY_AND_SOUND
        else -> Ios27ControlCategory.UTILITIES
    }
}

/**
 * 1:1 Apple iOS 27.2.1 Controls Gallery Modal Sheet (`05_cc_add_control.png` / `VISUAL_AUDIT.md §3.3`):
 * - Near-fullscreen rounded sheet (`36 dp` top corners) rising over a dimmed backdrop.
 * - Top grabber capsule + floating Liquid Glass `"Search Controls"` pill bar with live filter.
 * - Categorized 4-column sections (`Connectivity`, `Display & Sound`, `Utilities`) rendering native
 *   [TileViewModel]s as circular Liquid Glass icons + labels; tapping adds/toggles cleanly.
 */
@Composable
fun Ios27CcAddControlGalleryOverlay(
    availableTiles: List<TileViewModel>,
    onAddTile: (TileViewModel) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val resources = LocalResources.current
    val haptic = LocalHapticFeedback.current
    val hasGlass = LocalYasBlurRegionCollector.current != null
    val statusTopDp = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    val scrollState = rememberScrollState()

    var query by remember { mutableStateOf("") }

    BackHandler(enabled = true) { onDismiss() }

    val filteredTiles =
        remember(availableTiles, query, resources) {
            val trimmed = query.trim()
            if (trimmed.isEmpty()) {
                availableTiles
            } else {
                availableTiles.filter { tile ->
                    val label = tile.currentState.label?.toString().orEmpty()
                    label.contains(trimmed, ignoreCase = true) ||
                        tile.spec.spec.contains(trimmed, ignoreCase = true)
                }
            }
        }

    val categorized =
        remember(filteredTiles) {
            val grouped = filteredTiles.groupBy { categorizeTileSpec(it.spec.spec) }
            Ios27ControlCategory.entries.mapNotNull { category ->
                val list = grouped[category].orEmpty()
                if (list.isEmpty()) null else category to list
            }
        }

    val sheetShape = RoundedCornerShape(topStart = 36.dp, topEnd = 36.dp)

    Box(
        modifier =
            modifier
                .fillMaxSize()
                .background(Color(0x99000000))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onDismiss,
                ),
        contentAlignment = Alignment.BottomCenter,
    ) {
        Column(
            modifier =
                Modifier.fillMaxSize()
                    .padding(top = statusTopDp + 18.dp)
                    .yasGlassRegion(cornerRadius = 36.dp)
                    .ios27AgslControlCenterTile(
                        cornerRadius = 36.dp,
                        tint = if (hasGlass) Color(0xC8181A1F) else Color(0xEB181A1F),
                    )
                    .clip(sheetShape)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = {},
                    ),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            // Top sheet grabber bar (`05_cc_add_control.png`)
            Spacer(modifier = Modifier.height(10.dp))
            Box(
                modifier =
                    Modifier.size(width = 40.dp, height = 4.5.dp)
                        .clip(CircleShape)
                        .background(Color(0x66FFFFFF))
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = onDismiss,
                        ),
            )

            Spacer(modifier = Modifier.height(14.dp))

            // Floating Liquid Glass "Search Controls" pill bar (`05_cc_add_control.png`)
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Ios27GlassSurface(
                    cornerRadius = 24.dp,
                    useLightGlass = false,
                    modifier = Modifier.weight(1f).height(46.dp),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Ios27SymbolIcon(
                            symbol = Ios27Symbol.MAGNIFYINGGLASS,
                            tint = Color(0x99FFFFFF),
                            contentDescription = "Search Controls",
                            modifier = Modifier.size(18.dp),
                        )
                        Box(
                            modifier = Modifier.weight(1f),
                            contentAlignment = Alignment.CenterStart,
                        ) {
                            if (query.isEmpty()) {
                                Text(
                                    text = "Search Controls",
                                    color = Color(0x8CFFFFFF),
                                    fontSize = 16.sp,
                                    fontFamily = Ios27Fonts.sfuiRegular,
                                    fontWeight = FontWeight.Normal,
                                    maxLines = 1,
                                )
                            }
                            BasicTextField(
                                value = query,
                                onValueChange = { query = it },
                                singleLine = true,
                                textStyle =
                                    TextStyle(
                                        color = Color.White,
                                        fontSize = 16.sp,
                                        fontFamily = Ios27Fonts.sfuiRegular,
                                        fontWeight = FontWeight.Normal,
                                    ),
                                cursorBrush = SolidColor(Ios27Tokens.SystemBlue),
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                        if (query.isNotEmpty()) {
                            Ios27SymbolIcon(
                                symbol = Ios27Symbol.XMARK,
                                tint = Color(0xB3FFFFFF),
                                contentDescription = "Clear search",
                                modifier =
                                    Modifier.size(14.dp).clickable {
                                        query = ""
                                    },
                            )
                        }
                    }
                }

                // Compact glass dismiss pill
                Ios27GlassSurface(
                    cornerRadius = 23.dp,
                    modifier =
                        Modifier.size(46.dp).clickable {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onDismiss()
                        },
                ) {
                    Ios27SymbolIcon(
                        symbol = Ios27Symbol.XMARK,
                        tint = Color.White,
                        contentDescription = "Close",
                        modifier = Modifier.size(16.dp),
                    )
                }
            }

            Spacer(modifier = Modifier.height(16.dp))

            // Scrollable categorized control gallery (`05_cc_add_control.png`)
            Column(
                modifier =
                    Modifier.weight(1f)
                        .fillMaxWidth()
                        .verticalScroll(scrollState)
                        .padding(horizontal = 24.dp),
                verticalArrangement = Arrangement.spacedBy(22.dp),
            ) {
                if (categorized.isEmpty()) {
                    Box(
                        modifier = Modifier.fillMaxWidth().padding(vertical = 48.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text =
                                if (query.isBlank()) "All available controls are shown"
                                else "No Controls Found",
                            color = Color(0x8CFFFFFF),
                            fontSize = 15.sp,
                            fontFamily = Ios27Fonts.sfuiMedium,
                            fontWeight = FontWeight.Medium,
                        )
                    }
                } else {
                    categorized.forEachIndexed { index, (category, categoryTiles) ->
                        if (index > 0) {
                            Box(
                                modifier =
                                    Modifier.fillMaxWidth()
                                        .height(0.6.dp)
                                        .background(Color(0x26FFFFFF)),
                            )
                        }

                        Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                            Text(
                                text = category.title,
                                color = Color.White,
                                fontSize = 18.sp,
                                fontFamily = Ios27Fonts.sfuiSemiBold,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )

                            categoryTiles.chunked(4).forEach { rowTiles ->
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                                    verticalAlignment = Alignment.Top,
                                ) {
                                    rowTiles.forEach { tile ->
                                        Ios27GalleryControlItem(
                                            tile = tile,
                                            onClick = {
                                                haptic.performHapticFeedback(
                                                    HapticFeedbackType.TextHandleMove
                                                )
                                                onAddTile(tile)
                                            },
                                            modifier = Modifier.weight(1f),
                                        )
                                    }
                                    repeat(4 - rowTiles.size) {
                                        Spacer(modifier = Modifier.weight(1f))
                                    }
                                }
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.height(24.dp))
                Spacer(modifier = Modifier.windowInsetsBottomHeight(WindowInsets.systemBars))
            }
        }
    }
}

@Composable
private fun Ios27GalleryControlItem(
    tile: TileViewModel,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val resources = LocalResources.current
    val uiState by
        produceState(tile.currentState.toUiState(resources), tile, resources) {
            tile.state.collect { value = it.toUiState(resources) }
        }
    val iconProvider by
        produceState(tile.currentState.toIconProvider(), tile) {
            tile.state.collect { value = it.toIconProvider() }
        }

    val isActive = uiState.visualState == Tile.STATE_ACTIVE
    val sfSymbol =
        remember(tile.spec.spec, isActive) {
            ios27SymbolForTileSpec(tile.spec.spec, isActive)
        }
    val iconTint =
        if (isActive) Ios27Tokens.SkinTokens.semanticAccentFor(tile.spec.spec)
        else Color.White
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val scale by
        animateFloatAsState(
            targetValue = if (pressed) 1.045f else 1f,
            animationSpec =
                if (pressed) Ios27Tokens.PressDownSpring else Ios27Tokens.PressReleaseSpring,
            label = "Ios27GalleryItemScale",
        )

    Column(
        modifier =
            modifier
                .yasSpringScaleLayer { scale }
                .clickable(
                    interactionSource = interactionSource,
                    indication = null,
                    onClick = onClick,
                ),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        Ios27GlassSurface(
            cornerRadius = 31.dp,
            active = isActive,
            modifier = Modifier.size(62.dp),
        ) {
            if (sfSymbol != null) {
                Ios27SymbolIcon(
                    symbol = sfSymbol,
                    tint = iconTint,
                    contentDescription = uiState.label.ifBlank { tile.spec.spec },
                    modifier = Modifier.size(26.dp),
                )
            } else {
                SmallTileContent(
                    iconProvider = { resolveTileIcon(iconProvider) },
                    color = iconTint,
                    size = { 26.dp },
                )
            }
        }
        Text(
            text = uiState.label.ifBlank { tile.spec.spec },
            color = Color(0xCCFFFFFF),
            fontSize = 11.5.sp,
            lineHeight = 14.sp,
            fontFamily = Ios27Fonts.sfuiRegular,
            fontWeight = FontWeight.Normal,
            textAlign = TextAlign.Center,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
