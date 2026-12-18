/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.yasvara.qs.hyperos4

import android.graphics.RectF
import android.media.AudioManager
import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitVerticalTouchSlopOrCancellation
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.systemGestureExclusion
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.VolumeDown
import androidx.compose.material.icons.automirrored.rounded.VolumeOff
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.BrightnessAuto
import androidx.compose.material.icons.rounded.BrightnessHigh
import androidx.compose.material.icons.rounded.BrightnessLow
import androidx.compose.material.icons.rounded.BrightnessMedium
import androidx.compose.material.icons.rounded.NotificationsActive
import androidx.compose.material.icons.rounded.NotificationsOff
import androidx.compose.material.icons.rounded.Vibration
import androidx.compose.material3.Icon
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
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
import androidx.compose.ui.input.pointer.PointerEventTimeoutCancellationException
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.android.systemui.yasvara.qs.LocalYasBlurRegionCollector
import com.android.systemui.yasvara.qs.YasGestureArbiter
import com.android.systemui.yasvara.qs.yasGlassRegion
import com.android.systemui.yasvara.theme.YasKacaState
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.launch

/**
 * 1x2 (`157.dp`, `r=24.dp`) HyperOS 4 vertical bottom-to-top frosted fill slider.
 *
 * - Drag scrubbing updates a `MutableFloatState` read in the `Canvas` draw phase and `graphicsLayer`
 *   press/over-drag transform for zero recompositions per frame at 120 Hz.
 * - Registers its window bounds with [YasGestureArbiter.registerSlider] (never calls
 *   `requestDisallowInterceptTouchEvent` on `ACTION_DOWN`).
 * - Bottom `34.dp` icon (`17.dp` margin) flips tint at `>= 0.12f` to `#FF9F05` (brightness) or
 *   `#3482FF` (volume), with `0.94f` Folme press scale.
 */
@Composable
fun HyperOs4VerticalSlider(
    fraction: Float,
    icon: ImageVector,
    activeIconTint: Color,
    contentDescription: String,
    isMutedOrInactive: Boolean = false,
    badgeText: String? = null,
    onValueChange: (Float) -> Unit,
    onValueChangeFinished: (Float) -> Unit = {},
    onIconClick: (() -> Unit)? = null,
    onLongPress: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
    sliderId: String = contentDescription,
    onDragActiveChanged: ((Boolean) -> Unit)? = null,
) {
    val hasGlass = LocalYasBlurRegionCollector.current != null
    val haptics = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()

    val currentOnValueChange by rememberUpdatedState(onValueChange)
    val currentOnValueChangeFinished by rememberUpdatedState(onValueChangeFinished)
    val currentOnIconClick by rememberUpdatedState(onIconClick)
    val currentOnLongPress by rememberUpdatedState(onLongPress)
    val currentOnDragActiveChanged by rememberUpdatedState(onDragActiveChanged)

    var isDragging by remember { mutableStateOf(false) }
    var dragFraction by remember { mutableFloatStateOf(fraction.coerceIn(0f, 1f)) }
    val overDrag = remember { Animatable(0f) }
    val pressScale = remember { Animatable(1f) }

    LaunchedEffect(fraction, isDragging) {
        if (!isDragging) {
            dragFraction = fraction.coerceIn(0f, 1f)
        }
    }

    DisposableEffect(sliderId) {
        onDispose {
            YasGestureArbiter.unregisterSlider(sliderId)
        }
    }

    val trackColor =
        if (hasGlass) HyperOs4Tokens.SliderTrackGlassBg else HyperOs4Tokens.SliderTrackBg
    val fillColor = if (hasGlass) HyperOs4Tokens.SliderFillGlass else HyperOs4Tokens.SliderFill
    val shape = RoundedCornerShape(HyperOs4Tokens.CardCornerRadius)

    val isAboveTintFlip by remember {
        derivedStateOf { dragFraction >= HyperOs4Tokens.SliderTintFlipThreshold }
    }
    val isBadgeOverFill by remember {
        derivedStateOf { dragFraction > 0.82f }
    }
    val resolvedIconTint =
        when {
            isMutedOrInactive -> HyperOs4Tokens.SliderIconInactive
            isAboveTintFlip -> activeIconTint
            else -> Color.White.copy(alpha = 0.88f)
        }

    Box(
        modifier =
            modifier
                .height(HyperOs4Tokens.TallModuleHeight)
                .systemGestureExclusion()
                .onGloballyPositioned { coords ->
                    val b = coords.boundsInWindow()
                    if (b.width > 0f && b.height > 0f) {
                        YasGestureArbiter.registerSlider(
                            sliderId,
                            RectF(b.left, b.top, b.right, b.bottom),
                        )
                    }
                }
                .graphicsLayer {
                    val ps = pressScale.value.coerceIn(0.90f, 1.04f)
                    val stretch = abs(overDrag.value).coerceAtMost(1f)
                    scaleY = ps * (1f + stretch * 0.045f)
                    scaleX = ps * (1f - stretch * 0.030f)
                    translationY = overDrag.value * 4.dp.toPx()
                }
                .yasGlassRegion(cornerRadius = HyperOs4Tokens.CardCornerRadius)
                .clip(shape)
                .background(trackColor)
                .border(0.75.dp, HyperOs4Tokens.LuminousBorder, shape)
                .pointerInput(sliderId) {
                    val longPressTimeoutMs = viewConfiguration.longPressTimeoutMillis
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        val startY = down.position.y
                        val heightPx = size.height.toFloat().coerceAtLeast(1f)

                        scope.launch {
                            pressScale.animateTo(
                                HyperOs4Tokens.SliderPressScale,
                                HyperOs4Tokens.ToggleSpring,
                            )
                        }

                        var dragClaimed = false
                        try {
                            var longPressFired = false
                            val lpCallback = currentOnLongPress
                            val dragStart =
                                if (lpCallback != null) {
                                    try {
                                        withTimeout(longPressTimeoutMs) {
                                            awaitVerticalTouchSlopOrCancellation(down.id) { c, _ ->
                                                c.consume()
                                            }
                                        }
                                    } catch (_: PointerEventTimeoutCancellationException) {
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
                                    awaitVerticalTouchSlopOrCancellation(down.id) { c, _ ->
                                        c.consume()
                                    }
                                }

                            if (longPressFired) {
                                return@awaitEachGesture
                            }

                            if (dragStart == null) {
                                val iconCb = currentOnIconClick
                                val tappedBottomIcon =
                                    iconCb != null && startY >= heightPx * 0.72f
                                if (tappedBottomIcon) {
                                    iconCb?.invoke()
                                } else {
                                    val target = (1f - (startY / heightPx)).coerceIn(0f, 1f)
                                    dragFraction = target
                                    currentOnValueChange(target)
                                    currentOnValueChangeFinished(target)
                                }
                                return@awaitEachGesture
                            }

                            dragClaimed = true
                            isDragging = true
                            YasKacaState.isSliderDragging = true
                            YasGestureArbiter.state = YasGestureArbiter.State.SLIDER_OWNED
                            currentOnDragActiveChanged?.invoke(true)
                            scope.launch {
                                pressScale.animateTo(1f, HyperOs4Tokens.ReleaseSpring)
                            }

                            var rawFraction = dragFraction
                            while (true) {
                                val event = awaitPointerEvent()
                                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                if (!change.pressed) break
                                val dy = change.positionChange().y
                                change.consume()
                                if (dy != 0f) {
                                    rawFraction -= dy / heightPx
                                    val clamped = rawFraction.coerceIn(0f, 1f)
                                    if (clamped != dragFraction) {
                                        if ((clamped == 0f || clamped == 1f) &&
                                            (dragFraction > 0f && dragFraction < 1f)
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
                                            rawFraction > 1f ->
                                                -(rawFraction - 1f).coerceAtMost(0.35f) / 0.35f
                                            rawFraction < 0f ->
                                                (-rawFraction).coerceAtMost(0.35f) / 0.35f
                                            else -> 0f
                                        }
                                    if (excess != 0f || overDrag.value != 0f) {
                                        scope.launch { overDrag.snapTo(excess) }
                                    }
                                }
                            }
                            currentOnValueChangeFinished(dragFraction)
                        } finally {
                            if (dragClaimed) {
                                isDragging = false
                                YasKacaState.isSliderDragging = false
                                if (YasGestureArbiter.state == YasGestureArbiter.State.SLIDER_OWNED) {
                                    YasGestureArbiter.reset()
                                }
                                currentOnDragActiveChanged?.invoke(false)
                            }
                            scope.launch {
                                pressScale.animateTo(1f, HyperOs4Tokens.ReleaseSpring)
                            }
                            if (overDrag.value != 0f) {
                                scope.launch {
                                    overDrag.animateTo(0f, HyperOs4Tokens.ElasticOverDragSpring)
                                }
                            }
                        }
                    }
                },
    ) {
        // Bottom-to-top luminous progress fill drawn purely in Draw phase (0 recompositions).
        Canvas(modifier = Modifier.fillMaxSize()) {
            val fillH = size.height * dragFraction.coerceIn(0f, 1f)
            if (fillH > 0.5f) {
                drawRect(
                    color = fillColor,
                    topLeft = Offset(0f, size.height - fillH),
                    size = Size(size.width, fillH),
                )
            }
        }

        if (badgeText != null) {
            Text(
                text = badgeText,
                color =
                    if (isBadgeOverFill) {
                        HyperOs4Tokens.TitleOnActive.copy(alpha = 0.72f)
                    } else {
                        Color(0xB8FFFFFF)
                    },
                fontSize = HyperOs4Tokens.SliderTopTextSize,
                fontWeight = FontWeight.Medium,
                modifier = Modifier.align(Alignment.TopCenter).padding(top = 12.dp),
            )
        }

        // Bottom semantic icon (`34.dp` inside `17.dp` bottom margin), tint flips at >= 0.12f.
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = resolvedIconTint,
            modifier =
                Modifier.align(Alignment.BottomCenter)
                    .padding(bottom = HyperOs4Tokens.SliderIconBottomMargin)
                    .size(HyperOs4Tokens.SliderIconSize),
        )
    }
}

/** Chooses the crisp brightness icon matching current percentage + auto-brightness state. */
fun brightnessIconFor(fraction: Float, autoMode: Boolean): ImageVector =
    when {
        autoMode -> Icons.Rounded.BrightnessAuto
        fraction < 0.30f -> Icons.Rounded.BrightnessLow
        fraction < 0.72f -> Icons.Rounded.BrightnessMedium
        else -> Icons.Rounded.BrightnessHigh
    }

/** Chooses the crisp speaker icon matching current media volume fraction & mute state. */
fun volumeIconFor(fraction: Float, muted: Boolean): ImageVector =
    when {
        muted || fraction <= 0.01f -> Icons.AutoMirrored.Rounded.VolumeOff
        fraction < 0.50f -> Icons.AutoMirrored.Rounded.VolumeDown
        else -> Icons.AutoMirrored.Rounded.VolumeUp
    }

/**
 * Inline expandable Volume multi-stream detail panel (triggered on long-press of Volume slider).
 */
@Composable
fun HyperOs4VolumeDetailCard(
    volumeState: YasVolumeUiState,
    volumeInteractor: YasControlCenterVolumeInteractor,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val hasGlass = LocalYasBlurRegionCollector.current != null
    val shape = RoundedCornerShape(HyperOs4Tokens.CardCornerRadius)
    val bg = if (hasGlass) Color(0x52000000) else Color(0xCC16181D)

    Column(
        modifier =
            modifier
                .fillMaxWidth()
                .yasGlassRegion(cornerRadius = HyperOs4Tokens.CardCornerRadius)
                .clip(shape)
                .background(bg)
                .border(0.75.dp, HyperOs4Tokens.LuminousBorder, shape)
                .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "Sound & Volume",
                color = Color.White,
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                val ringerIcon =
                    when (volumeState.ringerMode) {
                        AudioManager.RINGER_MODE_SILENT -> Icons.Rounded.NotificationsOff
                        AudioManager.RINGER_MODE_VIBRATE -> Icons.Rounded.Vibration
                        else -> Icons.Rounded.NotificationsActive
                    }
                Box(
                    modifier =
                        Modifier.size(32.dp)
                            .clip(CircleShape)
                            .background(Color(0x28FFFFFF))
                            .clickable { volumeInteractor.cycleRingerMode(volumeState.ringerMode) },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = ringerIcon,
                        contentDescription = "Ringer mode",
                        tint = Color.White,
                        modifier = Modifier.size(18.dp),
                    )
                }
                Text(
                    text = "Done",
                    color = HyperOs4Tokens.AccentDefaultBlue,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier =
                        Modifier.clip(RoundedCornerShape(12.dp))
                            .clickable(onClick = onDismiss)
                            .padding(horizontal = 8.dp, vertical = 6.dp),
                )
            }
        }

        DetailStreamSliderRow(
            label = "Media",
            fraction = volumeState.musicFraction,
            accent = HyperOs4Tokens.AccentDefaultBlue,
            onChange = {
                volumeInteractor.setStreamFraction(
                    AudioManager.STREAM_MUSIC,
                    it,
                    volumeState.musicMin,
                    volumeState.musicMax,
                )
            },
        )
        DetailStreamSliderRow(
            label = "Ring",
            fraction = volumeState.ringFraction,
            accent = HyperOs4Tokens.AccentCellularGreen,
            onChange = {
                volumeInteractor.setStreamFraction(
                    AudioManager.STREAM_RING,
                    it,
                    0,
                    volumeState.ringMax,
                )
            },
        )
        DetailStreamSliderRow(
            label = "Alarm",
            fraction = volumeState.alarmFraction,
            accent = HyperOs4Tokens.AccentAmber,
            onChange = {
                volumeInteractor.setStreamFraction(
                    AudioManager.STREAM_ALARM,
                    it,
                    0,
                    volumeState.alarmMax,
                )
            },
        )
    }
}

@Composable
private fun DetailStreamSliderRow(
    label: String,
    fraction: Float,
    accent: Color,
    onChange: (Float) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(text = label, color = Color(0xCCFFFFFF), fontSize = 12.sp)
            Text(
                text = "${(fraction * 100f).roundToInt()}%",
                color = Color(0x99FFFFFF),
                fontSize = 12.sp,
            )
        }
        Slider(
            value = fraction.coerceIn(0f, 1f),
            onValueChange = onChange,
            colors =
                SliderDefaults.colors(
                    thumbColor = Color.White,
                    activeTrackColor = accent,
                    inactiveTrackColor = Color(0x33FFFFFF),
                ),
            modifier = Modifier.fillMaxWidth().height(28.dp),
        )
    }
}
