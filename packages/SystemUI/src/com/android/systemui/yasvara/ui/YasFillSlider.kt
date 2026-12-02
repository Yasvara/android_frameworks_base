/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.yasvara.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitHorizontalTouchSlopOrCancellation
import androidx.compose.foundation.gestures.awaitVerticalTouchSlopOrCancellation
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.systemGestureExclusion
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.android.systemui.yasvara.qs.LocalYasBlurRegionCollector
import com.android.systemui.yasvara.qs.yasGlassRegion
import com.android.systemui.yasvara.skin.LocalYasSkinTokens
import com.android.systemui.yasvara.theme.YasKacaState
import kotlin.math.abs
import kotlinx.coroutines.launch

/**
 * Single shared 0-recomposition fill slider used across ALL Yasvara skins (HyperOS 4 CC,
 * HyperOS 4 Volume Dialog, ColorOS 16 CC, ColorOS 16 Volume Dialog) in either [Orientation.Vertical]
 * or [Orientation.Horizontal].
 *
 * Dragging mutates ONLY a `MutableFloatState` read in `Canvas` draw phase + `graphicsLayer`
 * elastic over-drag stretch — guaranteed 0 Compose recompositions per frame at 120 Hz.
 */
@Composable
fun YasFillSlider(
    fraction: Float,
    icon: ImageVector,
    activeIconTint: Color,
    contentDescription: String,
    orientation: Orientation = Orientation.Vertical,
    cornerRadius: Dp = LocalYasSkinTokens.current.cardCornerRadius,
    iconSize: Dp = LocalYasSkinTokens.current.sliderIconSize,
    isMutedOrInactive: Boolean = false,
    badgeText: String? = null,
    trackColorOverride: Color? = null,
    fillColorOverride: Color? = null,
    onValueChange: (Float) -> Unit,
    onValueChangeFinished: (Float) -> Unit = {},
    onIconClick: (() -> Unit)? = null,
    onLongPress: (() -> Unit)? = null,
    onInteraction: (() -> Unit)? = null,
    onDragActiveChanged: ((Boolean) -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val tokens = LocalYasSkinTokens.current
    val hasGlass = LocalYasBlurRegionCollector.current != null
    val haptics = LocalHapticFeedback.current
    val hostView = LocalView.current
    val scope = rememberCoroutineScope()

    // CRITICAL: Keep all callbacks behind rememberUpdatedState so pointerInput(orientation) NEVER
    // cancels mid-drag when Volume/Brightness state updates emit fresh lambda instances!
    val currentOnValueChange by rememberUpdatedState(onValueChange)
    val currentOnValueChangeFinished by rememberUpdatedState(onValueChangeFinished)
    val currentOnIconClick by rememberUpdatedState(onIconClick)
    val currentOnLongPress by rememberUpdatedState(onLongPress)
    val currentOnInteraction by rememberUpdatedState(onInteraction)
    val currentOnDragActiveChanged by rememberUpdatedState(onDragActiveChanged)

    var isDragging by remember { mutableStateOf(false) }
    var lastDragEndMs by remember { mutableStateOf(0L) }
    var dragFraction by remember { mutableFloatStateOf(fraction.coerceIn(0f, 1f)) }
    val overDrag = remember { Animatable(0f) }
    // Exact HyperOS 4 (`ViewTouchAnim`: 1.00 -> 0.94) & ColorOS 16 (`COUIPressAnimatorUnit`)
    // press-down scale feedback before drag or long-press morph triggers.
    val pressScale = remember { Animatable(1f) }

    LaunchedEffect(fraction, isDragging) {
        if (!isDragging && System.currentTimeMillis() - lastDragEndMs > 220L) {
            dragFraction = fraction.coerceIn(0f, 1f)
        }
    }

    val trackColor =
        trackColorOverride ?: if (hasGlass) tokens.sliderTrackGlass else tokens.sliderTrack
    val fillColor = fillColorOverride ?: if (hasGlass) tokens.sliderFillGlass else tokens.sliderFill
    val shape = RoundedCornerShape(cornerRadius)
    val displayedTint = if (isMutedOrInactive) tokens.inactiveIconTint else activeIconTint
    val isVertical = orientation == Orientation.Vertical

    Box(
        modifier =
            modifier
                // Exclude right/left edge Back Gesture so Volume slider on right edge scrolls 1:1!
                .systemGestureExclusion()
                .graphicsLayer {
                    val ps = pressScale.value.coerceIn(0.90f, 1.04f)
                    val stretch = abs(overDrag.value).coerceAtMost(1f)
                    if (isVertical) {
                        scaleY = ps * (1f + stretch * 0.045f)
                        scaleX = ps * (1f - stretch * 0.030f)
                        translationY = overDrag.value * 4.dp.toPx()
                    } else {
                        scaleX = ps * (1f + stretch * 0.035f)
                        scaleY = ps * (1f - stretch * 0.040f)
                        translationX = overDrag.value * 4.dp.toPx()
                    }
                }
                .yasGlassRegion(cornerRadius = cornerRadius)
                .clip(shape)
                .background(trackColor)
                .border(0.75.dp, tokens.luminousBorder, shape)
                .pointerInput(orientation) {
                    val longPressTimeoutMs = 340L
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        // Lock out parent verticalScroll & NotificationPanelViewController immediately
                        // on finger-down so Volume & Brightness drags NEVER scroll the CC page!
                        YasKacaState.isSliderDragging = true
                        currentOnDragActiveChanged?.invoke(true)
                        hostView.parent?.requestDisallowInterceptTouchEvent(true)
                        scope.launch {
                            pressScale.animateTo(
                                0.94f,
                                androidx.compose.animation.core.spring(
                                    dampingRatio = 0.85f,
                                    stiffness = 987f,
                                ),
                            )
                        }
                        try {
                            currentOnInteraction?.invoke()
                            val startPos = down.position
                            val spanPx =
                                (if (isVertical) size.height else size.width).toFloat().coerceAtLeast(1f)

                            var longPressFired = false
                            val lpCallback = currentOnLongPress
                            val dragStart =
                                if (lpCallback != null) {
                                    try {
                                        withTimeout(longPressTimeoutMs) {
                                            if (isVertical) {
                                                awaitVerticalTouchSlopOrCancellation(down.id) { c, _ ->
                                                    c.consume()
                                                }
                                            } else {
                                                awaitHorizontalTouchSlopOrCancellation(down.id) { c, _ ->
                                                    c.consume()
                                                }
                                            }
                                        }
                                    } catch (_: androidx.compose.ui.input.pointer.PointerEventTimeoutCancellationException) {
                                        longPressFired = true
                                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                        currentOnLongPress?.invoke()
                                        while (true) {
                                            val ev = awaitPointerEvent()
                                            ev.changes.forEach { it.consume() }
                                            if (ev.changes.none { it.pressed }) break
                                        }
                                        null
                                    }
                                } else {
                                    if (isVertical) {
                                        awaitVerticalTouchSlopOrCancellation(down.id) { c, _ ->
                                            c.consume()
                                        }
                                    } else {
                                        awaitHorizontalTouchSlopOrCancellation(down.id) { c, _ ->
                                            c.consume()
                                        }
                                    }
                                }

                            if (longPressFired) {
                                return@awaitEachGesture
                            }

                            if (dragStart == null) {
                                val iconCb = currentOnIconClick
                                val tappedIcon =
                                    iconCb != null &&
                                        if (isVertical) {
                                            startPos.y >= spanPx * 0.72f
                                        } else {
                                            startPos.x <= spanPx * 0.22f
                                        }
                                if (tappedIcon) {
                                    iconCb?.invoke()
                                } else {
                                    val target =
                                        if (isVertical) {
                                            (1f - (startPos.y / spanPx)).coerceIn(0f, 1f)
                                        } else {
                                            (startPos.x / spanPx).coerceIn(0f, 1f)
                                        }
                                    dragFraction = target
                                    currentOnValueChange(target)
                                    currentOnValueChangeFinished(target)
                                }
                                return@awaitEachGesture
                            }

                            isDragging = true
                            scope.launch {
                                pressScale.animateTo(
                                    1f,
                                    androidx.compose.animation.core.spring(
                                        dampingRatio = 0.90f,
                                        stiffness = 438.6f,
                                    ),
                                )
                            }
                            var rawFraction = dragFraction
                            while (true) {
                                val event = awaitPointerEvent()
                                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                if (!change.pressed) break
                                val delta =
                                    if (isVertical) {
                                        -change.positionChange().y
                                    } else {
                                        change.positionChange().x
                                    }
                                // Consume all pointer motion while slider owns the drag so parent
                                // verticalScroll / horizontal switch NEVER sees stray move deltas.
                                change.consume()
                                if (delta != 0f) {
                                    currentOnInteraction?.invoke()
                                    rawFraction += delta / spanPx
                                    val clamped = rawFraction.coerceIn(0f, 1f)
                                    if (clamped != dragFraction) {
                                        if ((clamped == 0f || clamped == 1f) &&
                                            dragFraction > 0f &&
                                            dragFraction < 1f
                                        ) {
                                            haptics.performHapticFeedback(
                                                HapticFeedbackType.TextHandleMove
                                            )
                                        }
                                        dragFraction = clamped
                                        currentOnValueChange(clamped)
                                    }
                                    val excess =
                                        when {
                                            rawFraction > 1f -> {
                                                val sign = if (isVertical) -1f else 1f
                                                sign * (rawFraction - 1f).coerceAtMost(0.35f) / 0.35f
                                            }
                                            rawFraction < 0f -> {
                                                val sign = if (isVertical) 1f else -1f
                                                sign * (-rawFraction).coerceAtMost(0.35f) / 0.35f
                                            }
                                            else -> 0f
                                        }
                                    if (excess != 0f || overDrag.value != 0f) {
                                        scope.launch { overDrag.snapTo(excess) }
                                    }
                                }
                            }

                            currentOnValueChangeFinished(dragFraction)
                            lastDragEndMs = System.currentTimeMillis()
                            isDragging = false
                            if (overDrag.value != 0f) {
                                scope.launch { overDrag.animateTo(0f, tokens.overDragSpring) }
                            }
                        } finally {
                            lastDragEndMs = System.currentTimeMillis()
                            isDragging = false
                            YasKacaState.isSliderDragging = false
                            currentOnDragActiveChanged?.invoke(false)
                            hostView.parent?.requestDisallowInterceptTouchEvent(false)
                            scope.launch {
                                pressScale.animateTo(
                                    1f,
                                    androidx.compose.animation.core.spring(
                                        dampingRatio = 0.95f,
                                        stiffness = 322f,
                                    ),
                                )
                            }
                        }
                    }
                }
    ) {
        // Pure Draw-phase fill (0 recompositions during drag).
        Canvas(modifier = Modifier.fillMaxSize()) {
            val f = dragFraction.coerceIn(0f, 1f)
            if (isVertical) {
                val fillH = size.height * f
                if (fillH > 0.5f) {
                    drawRect(
                        color = fillColor,
                        topLeft = Offset(0f, size.height - fillH),
                        size = Size(size.width, fillH),
                    )
                }
            } else {
                val fillW = size.width * f
                if (fillW > 0.5f) {
                    drawRect(
                        color = fillColor,
                        topLeft = Offset.Zero,
                        size = Size(fillW, size.height),
                    )
                }
            }
        }

        if (badgeText != null) {
            Text(
                text = badgeText,
                color =
                    if (dragFraction > 0.82f) {
                        Color(0xB80A0A0A)
                    } else {
                        Color(0xB8FFFFFF)
                    },
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                modifier =
                    Modifier.align(if (isVertical) Alignment.TopCenter else Alignment.CenterEnd)
                        .padding(
                            top = if (isVertical) 11.dp else 0.dp,
                            end = if (isVertical) 0.dp else 14.dp,
                        ),
            )
        }

        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint =
                if (dragFraction < 0.20f && !isMutedOrInactive) {
                    Color.White.copy(alpha = 0.88f)
                } else {
                    displayedTint
                },
            modifier =
                Modifier.align(if (isVertical) Alignment.BottomCenter else Alignment.CenterStart)
                    .padding(
                        bottom = if (isVertical) 14.dp else 0.dp,
                        start = if (isVertical) 0.dp else 14.dp,
                    )
                    .size(iconSize),
        )
    }
}
