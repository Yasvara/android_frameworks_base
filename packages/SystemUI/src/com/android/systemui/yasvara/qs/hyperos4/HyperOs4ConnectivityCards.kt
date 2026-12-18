/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.yasvara.qs.hyperos4

import android.content.Context
import android.service.quicksettings.Tile
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.android.compose.animation.Expandable
import com.android.systemui.common.shared.model.Icon
import com.android.systemui.qs.panels.ui.compose.infinitegrid.SmallTileContent
import com.android.systemui.qs.panels.ui.viewmodel.IconProvider
import com.android.systemui.qs.panels.ui.viewmodel.TileViewModel
import com.android.systemui.qs.panels.ui.viewmodel.toIconProvider
import com.android.systemui.qs.panels.ui.viewmodel.toUiState
import com.android.systemui.qs.tileimpl.QSTileImpl
import com.android.systemui.res.R
import com.android.systemui.yasvara.qs.LocalYasBlurRegionCollector
import com.android.systemui.yasvara.qs.engine.YasQsKeyguardGuard
import com.android.systemui.yasvara.qs.yasGlassRegion

/**
 * Selects the 2 top Connectivity Hero cards for HyperOS 4 Control Center from the live AOSP
 * [TileViewModel] list (`wifi`+`cell` preferred, with intelligent fallback to `internet`+`bt`
 * or the first two available tiles so the row is never blank).
 */
fun resolveHeroConnectivityTiles(
    allTiles: List<TileViewModel>,
    configuredSpecs: List<String>,
): List<TileViewModel> {
    if (allTiles.isEmpty()) return emptyList()
    val bySpec = allTiles.associateBy { it.spec.spec.lowercase() }
    val selected = ArrayList<TileViewModel>(2)
    val usedSpecs = HashSet<String>(4)

    fun tryAdd(vararg candidates: String) {
        if (selected.size >= 2) return
        for (c in candidates) {
            val key = c.lowercase()
            val match = bySpec[key]
            if (match != null && usedSpecs.add(key)) {
                selected.add(match)
                return
            }
        }
    }

    val firstPref = configuredSpecs.getOrNull(0)?.lowercase() ?: "wifi"
    val secondPref = configuredSpecs.getOrNull(1)?.lowercase() ?: "cell"

    when (firstPref) {
        "wifi" -> tryAdd("wifi", "internet", "cell", "bt")
        "cell", "mobile" -> tryAdd("cell", "mobiledata", "internet", "wifi")
        else -> tryAdd(firstPref, "wifi", "internet", "cell")
    }
    when (secondPref) {
        "cell", "mobile" -> tryAdd("cell", "mobiledata", "bt", "hotspot", "internet")
        "wifi" -> tryAdd("wifi", "bt", "internet", "hotspot")
        "bt", "bluetooth" -> tryAdd("bt", "cell", "wifi", "hotspot")
        else -> tryAdd(secondPref, "cell", "bt", "wifi", "hotspot")
    }

    for (tile in allTiles) {
        if (selected.size >= 2) break
        if (usedSpecs.add(tile.spec.spec.lowercase())) {
            selected.add(tile)
        }
    }
    return selected
}

/**
 * Row of two 2x1 (`71.5.dp`, `r=24.dp`) HyperOS 4 Connectivity Hero Cards.
 */
@Composable
fun HyperOs4ConnectivityRow(
    tiles: List<TileViewModel>,
    colorMode: String,
    modifier: Modifier = Modifier,
    onOpenDetailSheet: ((TileViewModel, Rect?) -> Unit)? = null,
) {
    if (tiles.isEmpty()) return
    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(HyperOs4Tokens.Gutter),
    ) {
        tiles.forEach { tile ->
            HyperOs4ConnectivityCard(
                tile = tile,
                colorMode = colorMode,
                onOpenDetailSheet = onOpenDetailSheet,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun HyperOs4ConnectivityCard(
    tile: TileViewModel,
    colorMode: String,
    onOpenDetailSheet: ((TileViewModel, Rect?) -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val resources = LocalResources.current
    val haptics = LocalHapticFeedback.current
    val hasGlass = LocalYasBlurRegionCollector.current != null
    val uiState by
        produceState(tile.currentState.toUiState(resources), tile, resources) {
            tile.state.collect { value = it.toUiState(resources) }
        }
    val iconProvider by
        produceState(tile.currentState.toIconProvider(), tile) {
            tile.state.collect { value = it.toIconProvider() }
        }

    var cardBounds by remember { mutableStateOf<Rect?>(null) }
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
    val animatedBg by animateColorAsState(visuals.container, label = "HyperCardBg")
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val pressScale by
        animateFloatAsState(
            targetValue = if (pressed) 0.94f else 1f,
            animationSpec =
                if (pressed) HyperOs4Tokens.ToggleSpring else HyperOs4Tokens.ReleaseSpring,
            label = "HyperCardScale",
        )
    val shape = RoundedCornerShape(HyperOs4Tokens.CardCornerRadius)

    Expandable(
        color = Color.Transparent,
        shape = shape,
        modifier =
            modifier
                .height(HyperOs4Tokens.ConnectivityCardHeight)
                .onGloballyPositioned { cardBounds = it.boundsInRoot() }
                .graphicsLayer {
                    scaleX = pressScale
                    scaleY = pressScale
                },
    ) { expandable ->
        Box(
            modifier =
                Modifier.fillMaxSize()
                    .yasGlassRegion(cornerRadius = HyperOs4Tokens.CardCornerRadius)
                    .clip(shape)
                    .background(animatedBg)
                    .border(
                        width = 0.75.dp,
                        color = if (isActive) Color(0x45FFFFFF) else HyperOs4Tokens.LuminousBorder,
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
                                tile.mainClick(expandable)
                            }
                        },
                        onLongClick = {
                            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                            YasQsKeyguardGuard.setSecondarySheetOpen(true)
                            if (onOpenDetailSheet != null) {
                                onOpenDetailSheet(tile, cardBounds)
                            } else {
                                tile.settingsClick(expandable)
                            }
                        },
                    )
                    .padding(horizontal = 12.dp),
            contentAlignment = Alignment.CenterStart,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Box(modifier = Modifier.size(34.dp), contentAlignment = Alignment.Center) {
                    SmallTileContent(
                        iconProvider = { resolveTileIcon(iconProvider) },
                        color = visuals.icon,
                        size = { HyperOs4Tokens.CardIconSize },
                    )
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = uiState.label,
                        color = visuals.title,
                        fontSize = HyperOs4Tokens.CardTitleSize,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.basicMarquee(iterations = 1),
                    )
                    val subtitle =
                        uiState.secondaryLabel?.takeIf { it.isNotBlank() }
                            ?: if (isActive) "On" else "Off"
                    Text(
                        text = subtitle,
                        color = visuals.subtitle,
                        fontSize = HyperOs4Tokens.CardSubtitleSize,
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

internal fun Context.resolveTileIcon(icon: IconProvider): Icon {
    return icon.icon?.let {
        if (it is QSTileImpl.ResourceIcon) {
            Icon.Resource(it.resId, null)
        } else {
            Icon.Loaded(it.getDrawable(this), null)
        }
    } ?: Icon.Resource(R.drawable.ic_error_outline, null)
}
