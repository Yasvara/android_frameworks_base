/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.yasvara.skins.ios27.qs

import android.service.quicksettings.Tile
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoStories
import androidx.compose.material.icons.rounded.Badge
import androidx.compose.material.icons.rounded.Bed
import androidx.compose.material.icons.rounded.DirectionsRun
import androidx.compose.material.icons.rounded.MoreHoriz
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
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
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.android.systemui.qs.panels.ui.viewmodel.TileViewModel
import com.android.systemui.qs.panels.ui.viewmodel.toUiState
import com.android.systemui.yasvara.qs.engine.YasQsKeyguardGuard
import com.android.systemui.yasvara.skins.ios27.Ios27Fonts
import com.android.systemui.yasvara.skins.ios27.Ios27GlassSurface
import com.android.systemui.yasvara.skins.ios27.Ios27Symbol
import com.android.systemui.yasvara.skins.ios27.Ios27SymbolIcon
import com.android.systemui.yasvara.skins.ios27.Ios27Tokens
import com.android.systemui.yasvara.skins.ios27.core.ios27AgslDetailBackdrop
import com.android.systemui.yasvara.ui.yasSpringScaleLayer
import kotlinx.coroutines.launch

/** Persists dismissal of the "Find Focus in the Day" intro card across overlay re-opens. */
private object Ios27FocusMenuSessionState {
    var introBannerDismissed: Boolean = false
}

internal enum class Ios27FocusMode(
    val title: String,
    val compactLabel: String,
    val subtitle: String,
    val accent: Color,
    val symbol: Ios27Symbol?,
    val fallbackVector: ImageVector?,
) {
    DO_NOT_DISTURB(
        title = "Do Not Disturb",
        compactLabel = "Do Not\nDisturb",
        subtitle = "Silence all notifications",
        accent = Ios27Tokens.SystemIndigo,
        symbol = Ios27Symbol.MOON_FILL,
        fallbackVector = null,
    ),
    PERSONAL(
        title = "Personal",
        compactLabel = "Personal",
        subtitle = "Turn off work, focus on you",
        accent = Color(0xFF9F6BFF),
        symbol = null,
        fallbackVector = Icons.Rounded.Person,
    ),
    WORK(
        title = "Work",
        compactLabel = "Work",
        subtitle = "Get things done",
        accent = Ios27Tokens.SystemTeal,
        symbol = null,
        fallbackVector = Icons.Rounded.Badge,
    ),
    SLEEP(
        title = "Sleep",
        compactLabel = "Sleep",
        subtitle = "Relax and get some rest",
        accent = Color(0xFF34C7C4),
        symbol = null,
        fallbackVector = Icons.Rounded.Bed,
    ),
}

/**
 * 1:1 Apple iOS 27.2.1 (`24B156`) Focus Control Center Detail Overlay:
 * - Morphs spatially from the `Focus` pill's [sourceRect] in root coordinates via
 *   [Ios27Tokens.PosterSpring] (zero recompositions inside `graphicsLayer`).
 * - Top dismissible frosted light intro banner (`"Find Focus in the Day"`, 4 overlapping Focus
 *   emblems, top-right `×` close button).
 * - 4 stacked full-width Liquid Glass capsules (`Do Not Disturb`, `Personal`, `Work`, `Sleep`)
 *   wired to the live Android DND / Bedtime [TileViewModel], with `•••` settings shortcut.
 */
@Composable
internal fun Ios27CcFocusDetailOverlay(
    focusTile: TileViewModel?,
    selectedMode: Ios27FocusMode,
    onSelectMode: (Ios27FocusMode) -> Unit,
    onDismiss: () -> Unit,
    sourceRect: Rect? = null,
    modifier: Modifier = Modifier,
) {
    val resources = LocalResources.current
    val haptic = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current

    val uiState by
        produceState(focusTile?.currentState?.toUiState(resources), focusTile, resources) {
            val t = focusTile ?: return@produceState
            t.state.collect { value = it.toUiState(resources) }
        }
    val dndActive = uiState?.visualState == Tile.STATE_ACTIVE

    var showIntroBanner by remember { mutableStateOf(!Ios27FocusMenuSessionState.introBannerDismissed) }
    val reveal = remember { Animatable(0f) }
    var dismissing by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        reveal.animateTo(1f, Ios27Tokens.PosterSpring)
    }

    val openedAtMs = remember { android.os.SystemClock.uptimeMillis() }

    fun triggerDismiss() {
        if (dismissing) return
        if (android.os.SystemClock.uptimeMillis() - openedAtMs < 280L) return
        dismissing = true
        scope.launch {
            reveal.animateTo(0f, Ios27Tokens.PressDownSpring)
            onDismiss()
        }
    }

    DisposableEffect(Unit) {
        YasQsKeyguardGuard.setSecondarySheetOpen(true)
        onDispose { YasQsKeyguardGuard.setSecondarySheetOpen(false) }
    }
    BackHandler(enabled = true) { triggerDismiss() }

    BoxWithConstraints(
        modifier = modifier.fillMaxSize(),
        contentAlignment = Alignment.Center,
    ) {
        val rootCenterX = with(density) { (maxWidth * 0.5f).toPx() }
        val rootCenterY = with(density) { (maxHeight * 0.5f).toPx() }
        val targetW = with(density) { maxWidth.coerceAtMost(344.dp).toPx() }.coerceAtLeast(1f)
        val targetH = with(density) { (if (showIntroBanner) 520.dp else 360.dp).toPx() }.coerceAtLeast(1f)

        // Pure translucent dim veil (NEVER opaque PASSCODE_BACKDROP that would erase live Kaca
        // ARCH_IOS27_GLASS cards underneath!) — tap outside to morph back cleanly.
        Box(
            modifier =
                Modifier.fillMaxSize()
                    .graphicsLayer { alpha = (reveal.value.coerceIn(0f, 1f) * 0.24f) }
                    .background(Color.Black)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = { triggerDismiss() },
                    ),
        )

        Column(
            modifier =
                Modifier.padding(horizontal = 28.dp, vertical = 28.dp)
                    .widthIn(max = 344.dp)
                    .fillMaxWidth()
                    .graphicsLayer {
                        val p = reveal.value.coerceIn(0f, 1.06f)
                        val inv = 1f - p
                        val s = 0.88f + 0.12f * p
                        scaleX = s
                        scaleY = s
                        if (sourceRect != null && sourceRect.width > 1f && sourceRect.height > 1f) {
                            translationX = (sourceRect.center.x - rootCenterX) * inv * 0.45f
                            translationY = (sourceRect.center.y - rootCenterY) * inv * 0.45f
                        }
                        alpha = (p / 0.20f).coerceIn(0f, 1f)
                    }
                    .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(14.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            // Top dismissible frosted light intro banner ("Find Focus in the Day")
            AnimatedVisibility(
                visible = showIntroBanner,
                exit = fadeOut() + shrinkVertically(),
            ) {
                Ios27FocusIntroBannerCard(
                    onDismissBanner = {
                        Ios27FocusMenuSessionState.introBannerDismissed = true
                        showIntroBanner = false
                    },
                )
            }

            // 4 stacked full-width Liquid Glass Focus mode capsules
            Ios27FocusMode.entries.forEach { mode ->
                val isThisModeActive = dndActive && selectedMode == mode
                Ios27FocusModeCapsuleRow(
                    mode = mode,
                    active = isThisModeActive,
                    showMoreButton = mode == Ios27FocusMode.DO_NOT_DISTURB || isThisModeActive,
                    onToggle = {
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        if (dndActive && selectedMode == mode) {
                            // Turning off active Focus mode
                            if (uiState?.handlesToggleClick == true) {
                                focusTile?.toggleClick()
                            } else {
                                focusTile?.mainClick(null)
                            }
                        } else {
                            onSelectMode(mode)
                            if (!dndActive) {
                                if (uiState?.handlesToggleClick == true) {
                                    focusTile?.toggleClick()
                                } else {
                                    focusTile?.mainClick(null)
                                }
                            }
                        }
                    },
                    onOpenSettings = {
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        focusTile?.settingsClick(null)
                        triggerDismiss()
                    },
                )
            }
        }
    }
}

@Composable
private fun Ios27FocusIntroBannerCard(
    onDismissBanner: () -> Unit,
) {
    Box(
        modifier =
            Modifier.fillMaxWidth()
                .clip(RoundedCornerShape(32.dp))
                .background(Color(0xE0DCE1E6))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = {},
                )
                .padding(horizontal = 22.dp, vertical = 20.dp),
    ) {
        // Top-right dismiss × icon
        Box(
            modifier =
                Modifier.align(Alignment.TopEnd)
                    .size(28.dp)
                    .clip(CircleShape)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = onDismissBanner,
                    ),
            contentAlignment = Alignment.Center,
        ) {
            Ios27SymbolIcon(
                symbol = Ios27Symbol.XMARK,
                tint = Color(0xFF5A5E64),
                contentDescription = "Dismiss",
                modifier = Modifier.size(13.dp),
            )
        }

        Column(
            modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            // 4 overlapping circular Focus badges matching iOS 27 Focus onboarding card
            Row(
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                FocusIntroBadge(
                    tint = Ios27Tokens.SystemIndigo,
                    symbol = Ios27Symbol.MOON_FILL,
                    vector = null,
                    modifier = Modifier.offset(x = 9.dp),
                )
                FocusIntroBadge(
                    tint = Ios27Tokens.SystemOrange,
                    symbol = null,
                    vector = Icons.Rounded.AutoStories,
                    modifier = Modifier.offset(x = 3.dp),
                )
                FocusIntroBadge(
                    tint = Ios27Tokens.SystemGreen,
                    symbol = null,
                    vector = Icons.Rounded.DirectionsRun,
                    modifier = Modifier.offset(x = (-3).dp),
                )
                FocusIntroBadge(
                    tint = Ios27Tokens.SystemIndigo,
                    symbol = null,
                    vector = Icons.Rounded.Bed,
                    modifier = Modifier.offset(x = (-9).dp),
                )
            }

            Spacer(modifier = Modifier.height(14.dp))

            Text(
                text = "Find Focus in the Day",
                color = Color(0xFF111214),
                fontFamily = Ios27Fonts.sfuiBold,
                fontSize = 20.sp,
                textAlign = TextAlign.Center,
                maxLines = 1,
            )

            Spacer(modifier = Modifier.height(8.dp))

            Text(
                text =
                    "Filter notifications, signal to friends when you're not available, and hide distractions without missing what's important.",
                color = Color(0xFF4C5057),
                fontFamily = Ios27Fonts.sfuiRegular,
                fontSize = 14.sp,
                lineHeight = 19.sp,
                textAlign = TextAlign.Center,
            )
        }
    }
}

@Composable
private fun FocusIntroBadge(
    tint: Color,
    symbol: Ios27Symbol?,
    vector: ImageVector?,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier.size(34.dp).clip(CircleShape).background(Color(0xFFF6F7F9)),
        contentAlignment = Alignment.Center,
    ) {
        if (symbol != null) {
            Ios27SymbolIcon(
                symbol = symbol,
                tint = tint,
                modifier = Modifier.size(18.dp),
            )
        } else if (vector != null) {
            Icon(
                imageVector = vector,
                contentDescription = null,
                tint = tint,
                modifier = Modifier.size(18.dp),
            )
        }
    }
}

@Composable
private fun Ios27FocusModeCapsuleRow(
    mode: Ios27FocusMode,
    active: Boolean,
    showMoreButton: Boolean,
    onToggle: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val scale by
        animateFloatAsState(
            targetValue = if (pressed) 0.965f else 1f,
            animationSpec =
                if (pressed) Ios27Tokens.PressDownSpring else Ios27Tokens.PressReleaseSpring,
            label = "Ios27FocusRowScale",
        )
    val activeFill by
        animateColorAsState(
            targetValue = if (active) Ios27Tokens.GlassActiveWhite else Color.Transparent,
            animationSpec = Ios27Tokens.ColorSpring,
            label = "Ios27FocusRowFill",
        )
    val titleColor by
        animateColorAsState(
            targetValue = if (active) Color(0xFF141416) else Color.White,
            animationSpec = Ios27Tokens.ColorSpring,
            label = "Ios27FocusRowTitle",
        )
    val subtitleColor by
        animateColorAsState(
            targetValue = if (active) Color(0x99141416) else Color(0xB8FFFFFF),
            animationSpec = Ios27Tokens.ColorSpring,
            label = "Ios27FocusRowSub",
        )
    val glyphTint by
        animateColorAsState(
            targetValue = if (active) mode.accent else Color.White,
            animationSpec = Ios27Tokens.ColorSpring,
            label = "Ios27FocusRowGlyph",
        )

    Ios27GlassSurface(
        cornerRadius = 38.dp,
        modifier =
            Modifier.fillMaxWidth()
                .height(76.dp)
                .yasSpringScaleLayer { scale }
                .clickable(
                    interactionSource = interactionSource,
                    indication = null,
                    onClick = onToggle,
                ),
        contentAlignment = Alignment.Center,
    ) {
        if (activeFill != Color.Transparent) {
            Box(modifier = Modifier.fillMaxSize().background(activeFill))
        }

        Row(
            modifier = Modifier.fillMaxSize().padding(horizontal = 22.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // Left icon (32 dp anchor)
            Box(modifier = Modifier.size(32.dp), contentAlignment = Alignment.Center) {
                if (mode.symbol != null) {
                    Ios27SymbolIcon(
                        symbol = mode.symbol,
                        tint = glyphTint,
                        contentDescription = mode.title,
                        modifier = Modifier.size(22.dp),
                    )
                } else if (mode.fallbackVector != null) {
                    Icon(
                        imageVector = mode.fallbackVector,
                        contentDescription = mode.title,
                        tint = glyphTint,
                        modifier = Modifier.size(22.dp),
                    )
                }
            }

            // Centered title + subtitle matching iOS 27 Focus stacked pills
            Column(
                modifier = Modifier.weight(1f).padding(horizontal = 8.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = mode.title,
                    color = titleColor,
                    fontFamily = Ios27Fonts.sfuiSemiBold,
                    fontSize = 16.5.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = if (active) "On" else mode.subtitle,
                    color = subtitleColor,
                    fontFamily = Ios27Fonts.sfuiRegular,
                    fontSize = 13.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            // Right `•••` settings trigger (or balanced 32 dp spacer so title stays dead-center)
            Box(
                modifier =
                    Modifier.size(32.dp)
                        .clip(CircleShape)
                        .then(
                            if (showMoreButton) {
                                Modifier.clickable(
                                    interactionSource = remember { MutableInteractionSource() },
                                    indication = null,
                                    onClick = onOpenSettings,
                                )
                            } else {
                                Modifier
                            }
                        ),
                contentAlignment = Alignment.Center,
            ) {
                if (showMoreButton) {
                    Icon(
                        imageVector = Icons.Rounded.MoreHoriz,
                        contentDescription = "Focus settings",
                        tint = if (active) Color(0x99141416) else Color(0xE6FFFFFF),
                        modifier = Modifier.size(22.dp),
                    )
                }
            }
        }
    }
}
