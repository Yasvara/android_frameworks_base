/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.yasvara.qs.hyperos4

import android.service.quicksettings.Tile
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.PowerSettingsNew
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Subtitles
import androidx.compose.material.icons.rounded.SubtitlesOff
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.android.compose.animation.Expandable
import com.android.systemui.animation.Expandable as SysUiExpandable
import com.android.systemui.qs.panels.ui.compose.infinitegrid.SmallTileContent
import com.android.systemui.qs.panels.ui.viewmodel.TileViewModel
import com.android.systemui.qs.panels.ui.viewmodel.toIconProvider
import com.android.systemui.qs.panels.ui.viewmodel.toUiState
import com.android.systemui.yasvara.qs.LocalYasBlurRegionCollector
import com.android.systemui.yasvara.qs.yasGlassRegion

/**
 * 4-column HyperOS 4 circular tile grid (`68dp` circles, `30dp` icons).
 * Supports both HyperOS 4 Wordless Mode (default) and Labeled Mode (`12sp` two-line labels).
 */
@Composable
fun HyperOs4TileGrid(
    tiles: List<TileViewModel>,
    columns: Int,
    wordless: Boolean,
    colorMode: String,
    modifier: Modifier = Modifier,
) {
    if (tiles.isEmpty()) return
    val safeCols = columns.coerceIn(3, 5)
    val rows = remember(tiles, safeCols) { tiles.chunked(safeCols) }

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(HyperOs4Tokens.VerticalGutter),
    ) {
        rows.forEach { rowTiles ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(HyperOs4Tokens.HorizontalGutter),
            ) {
                rowTiles.forEach { tile ->
                    HyperOs4CircleTile(
                        tile = tile,
                        wordless = wordless,
                        colorMode = colorMode,
                        modifier = Modifier.weight(1f),
                    )
                }
                val remainder = safeCols - rowTiles.size
                repeat(remainder) {
                    Spacer(modifier = Modifier.weight(1f))
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun HyperOs4CircleTile(
    tile: TileViewModel,
    wordless: Boolean,
    colorMode: String,
    modifier: Modifier = Modifier,
) {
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
    val visuals =
        HyperOs4Tokens.resolveTileVisuals(
            spec = tile.spec.spec,
            active = isActive,
            unavailable = isUnavailable,
            colorMode = colorMode,
            hasGlass = hasGlass,
            monet = MaterialTheme.colorScheme,
        )
    val animatedBg by animateColorAsState(visuals.container, label = "HyperTileBg")
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val pressScale by
        animateFloatAsState(
            targetValue = if (pressed) 0.91f else 1f,
            animationSpec = HyperOs4Tokens.TilePressSpring,
            label = "HyperTileScale",
        )

    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Expandable(
            color = Color.Transparent,
            shape = CircleShape,
            modifier =
                Modifier.size(HyperOs4Tokens.TileCircleSize).graphicsLayer {
                    scaleX = pressScale
                    scaleY = pressScale
                },
        ) { expandable ->
            Box(
                modifier =
                    Modifier.size(HyperOs4Tokens.TileCircleSize)
                        .yasGlassRegion(cornerRadius = HyperOs4Tokens.TileCircleSize / 2)
                        .clip(CircleShape)
                        .background(animatedBg)
                        .border(
                            width = 0.75.dp,
                            color =
                                if (isActive) Color(0x45FFFFFF) else HyperOs4Tokens.LuminousBorder,
                            shape = CircleShape,
                        )
                        .combinedClickable(
                            interactionSource = interactionSource,
                            indication = null,
                            enabled = !isUnavailable,
                            onClick = {
                                if (uiState.handlesToggleClick) {
                                    tile.toggleClick()
                                } else {
                                    tile.mainClick(expandable)
                                }
                            },
                            onLongClick = { tile.settingsClick(expandable) },
                        ),
                contentAlignment = Alignment.Center,
            ) {
                SmallTileContent(
                    iconProvider = { resolveTileIcon(iconProvider) },
                    color = visuals.icon,
                    size = { HyperOs4Tokens.TileIconSize },
                )
            }
        }

        if (!wordless) {
            Text(
                text = uiState.label,
                color = Color(0xEBFFFFFF),
                fontSize = HyperOs4Tokens.TileLabelSize,
                lineHeight = 14.sp,
                fontWeight = FontWeight.Normal,
                textAlign = TextAlign.Center,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.height(HyperOs4Tokens.TileLabelHeight).fillMaxWidth(),
            )
        }
    }
}

/**
 * Bottom pill bar in HyperOS 4 Control Center: Edit, Labels/Compact toggle, Settings, and Power.
 */
@Composable
fun HyperOs4FooterPillRow(
    wordless: Boolean,
    onEditClick: () -> Unit,
    onToggleWordless: () -> Unit,
    onSettingsClick: ((SysUiExpandable) -> Unit)? = null,
    onPowerClick: ((SysUiExpandable) -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val hasGlass = LocalYasBlurRegionCollector.current != null
    val pillBg = if (hasGlass) HyperOs4Tokens.EditButtonGlassBg else HyperOs4Tokens.EditButtonBg
    val pillShape = RoundedCornerShape(20.dp)

    Row(
        modifier = modifier.fillMaxWidth().padding(top = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            modifier =
                Modifier.height(40.dp)
                    .yasGlassRegion(cornerRadius = 20.dp)
                    .clip(pillShape)
                    .background(pillBg)
                    .border(0.75.dp, HyperOs4Tokens.LuminousBorder, pillShape)
                    .clickable(onClick = onEditClick)
                    .padding(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = Icons.Rounded.Edit,
                contentDescription = "Edit",
                tint = HyperOs4Tokens.EditButtonText,
                modifier = Modifier.size(16.dp),
            )
            Text(
                text = "Edit",
                color = HyperOs4Tokens.EditButtonText,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
            )
        }

        Row(
            modifier =
                Modifier.height(40.dp)
                    .yasGlassRegion(cornerRadius = 20.dp)
                    .clip(pillShape)
                    .background(pillBg)
                    .border(0.75.dp, HyperOs4Tokens.LuminousBorder, pillShape)
                    .clickable(onClick = onToggleWordless)
                    .padding(horizontal = 14.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector =
                    if (wordless) Icons.Rounded.Subtitles else Icons.Rounded.SubtitlesOff,
                contentDescription = if (wordless) "Show labels" else "Hide labels",
                tint = HyperOs4Tokens.EditButtonText,
                modifier = Modifier.size(16.dp),
            )
            Text(
                text = if (wordless) "Labels" else "Compact",
                color = HyperOs4Tokens.EditButtonText,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
            )
        }

        if (onSettingsClick != null) {
            Expandable(
                color = Color.Transparent,
                shape = CircleShape,
                modifier = Modifier.size(40.dp),
            ) { expandable ->
                Box(
                    modifier =
                        Modifier.size(40.dp)
                            .yasGlassRegion(cornerRadius = 20.dp)
                            .clip(CircleShape)
                            .background(pillBg)
                            .border(0.75.dp, HyperOs4Tokens.LuminousBorder, CircleShape)
                            .clickable { onSettingsClick(expandable) },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Settings,
                        contentDescription = "Settings",
                        tint = HyperOs4Tokens.EditButtonText,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
        }

        if (onPowerClick != null) {
            Expandable(
                color = Color.Transparent,
                shape = CircleShape,
                modifier = Modifier.size(40.dp),
            ) { expandable ->
                Box(
                    modifier =
                        Modifier.size(40.dp)
                            .yasGlassRegion(cornerRadius = 20.dp)
                            .clip(CircleShape)
                            .background(pillBg)
                            .border(0.75.dp, HyperOs4Tokens.LuminousBorder, CircleShape)
                            .clickable { onPowerClick(expandable) },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.PowerSettingsNew,
                        contentDescription = "Power menu",
                        tint = HyperOs4Tokens.EditButtonText,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
        }
    }
}
