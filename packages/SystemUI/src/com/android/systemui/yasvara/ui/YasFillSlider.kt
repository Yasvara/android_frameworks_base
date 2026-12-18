/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.yasvara.ui

import android.graphics.RectF
import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.systemGestureExclusion
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.PointerEventTimeoutCancellationException
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.android.systemui.yasvara.qs.LocalYasBlurRegionCollector
import com.android.systemui.yasvara.qs.YasGestureArbiter
import com.android.systemui.yasvara.qs.yasGlassRegion
import com.android.systemui.yasvara.skin.LocalYasSkinTokens
import com.android.systemui.yasvara.theme.YasKacaState
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlinx.coroutines.launch

private enum class SliderSlopOutcome {
    TAP,
    DRAG,
    YIELD,
}

private suspend fun AwaitPointerEventScope.awaitDirectionalSlopOrTap(
    pointerId: PointerId,
    startPos: Offset,
    touchSlop: Float,
    isVertical: Boolean,
): SliderSlopOutcome {
    while (true) {
        val event = awaitPointerEvent()
        val change = event.changes.firstOrNull { it.id == pointerId }
        if (change == null || change.isConsumed) {
            return SliderSlopOutcome.YIELD
        }
        if (!change.pressed) {
            return SliderSlopOutcome.TAP
        }
        val dx = abs(change.position.x - startPos.x)
        val dy = abs(change.position.y - startPos.y)
        if (isVertical) {
            if (dx > touchSlop && dx > dy) {
                return SliderSlopOutcome.YIELD
            }
            if (dy > touchSlop && dy >= dx) {
                change.consume()
                return SliderSlopOutcome.DRAG
            }
        } else {
            if (dy > touchSlop && dy > dx) {
                return SliderSlopOutcome.YIELD
            }
            if (dx > touchSlop && dx >= dy) {
                change.consume()
                return SliderSlopOutcome.DRAG
            }
        }
    }
}

/**
 * Single shared 0-recomposition fill slider used across ALL Yasvara skins (HyperOS 4 CC,
 * HyperOS 4 Volume Dialog, ColorOS 16 CC, ColorOS 16 Volume Dialog) in either [Orientation.Vertical]
 * or [Orientation.Horizontal].
 *
 * Dragging reads `animatedFraction.value` strictly in `Canvas` / `drawBehind` / `graphicsLayer`
 * draw phases — guaranteed 0 Compose recompositions per frame at 120 Hz.
 *
 * Horizontal drags starting over a vertical slider yield cleanly to [YasGestureArbiter] for
 * Notification <-> Control Center switching; vertical drags claim touch ownership once vertical
 * movement exceeds touch slop with `|dy| >= |dx|`.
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
    iconBottomPadding: Dp = 14.dp,
    tintFlipThreshold: Float = 0.20f,
    iconScaleProvider: (() -> Pair<Float, Float>)? = null,
    customIconContent: (@Composable (fractionProvider: () -> Float, fillColor: Color) -> Unit)? = null,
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
    rubberBandMaxDp: Dp = 4.dp,
    pressScale: Float = 0.94f,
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
    val currentPressScale by rememberUpdatedState(pressScale)

    val sliderArbiterId = remember {
        "YasFillSlider_${System.identityHashCode(Any())}_${System.nanoTime()}"
    }
    DisposableEffect(sliderArbiterId) {
        onDispose {
            YasGestureArbiter.unregisterSlider(sliderArbiterId)
        }
    }

    var isDragging by remember { mutableStateOf(false) }
    var lastDragEndMs by remember { mutableStateOf(0L) }
    val animatedFraction = remember { Animatable(fraction.coerceIn(0f, 1f)) }
    val overDrag = remember { Animatable(0f) }
    // Exact HyperOS 4 (`ViewTouchAnim`: 1.00 -> 0.94) & ColorOS 16 (`COUIPressAnimatorUnit`)
    // press-down scale feedback before drag or long-press morph triggers.
    val pressScaleAnim = remember { Animatable(1f) }

    LaunchedEffect(fraction, isDragging) {
        if (!isDragging && System.currentTimeMillis() - lastDragEndMs > 220L) {
            val target = fraction.coerceIn(0f, 1f)
            if (abs(animatedFraction.value - target) > 0.002f) {
                animatedFraction.animateTo(
                    targetValue = target,
                    animationSpec =
                        androidx.compose.animation.core.spring(
                            dampingRatio = 0.82f,
                            stiffness = 520f,
                        ),
                )
            } else {
                animatedFraction.snapTo(target)
            }
        }
    }

    val isColorOs = tokens.id == "coloros"
    val trackColor =
        trackColorOverride
            ?: if (isColorOs) {
                if (hasGlass) Color(0x3D121622) else Color(0x4A141824)
            } else if (hasGlass) {
                tokens.sliderTrackGlass
            } else {
                tokens.sliderTrack
            }
    val fillColor =
        fillColorOverride
            ?: if (isColorOs) {
                Color.White.copy(alpha = 0.89f)
            } else if (hasGlass) {
                tokens.sliderFillGlass
            } else {
                tokens.sliderFill
            }
    val shape = RoundedCornerShape(cornerRadius)
    val displayedTint = if (isMutedOrInactive) tokens.inactiveIconTint else activeIconTint
    val isVertical = orientation == Orientation.Vertical
    val iconPainter = rememberVectorPainter(icon)

    Box(
        modifier =
            modifier
                // Exclude right/left edge Back Gesture so Volume slider on right edge scrolls 1:1!
                .systemGestureExclusion()
                .onGloballyPositioned { coords ->
                    if (coords.isAttached) {
                        val bounds = coords.boundsInWindow()
                        if (bounds.width > 0f && bounds.height > 0f) {
                            YasGestureArbiter.registerSlider(
                                sliderArbiterId,
                                RectF(bounds.left, bounds.top, bounds.right, bounds.bottom),
                            )
                        } else {
                            YasGestureArbiter.unregisterSlider(sliderArbiterId)
                        }
                    } else {
                        YasGestureArbiter.unregisterSlider(sliderArbiterId)
                    }
                }
                .graphicsLayer {
                    val minScale = minOf(0.88f, currentPressScale)
                    val ps = pressScaleAnim.value.coerceIn(minScale, 1.04f)
                    val stretch = abs(overDrag.value).coerceAtMost(1f)
                    val maxRubberPx = rubberBandMaxDp.toPx()
                    if (isVertical) {
                        scaleY = ps * (1f + stretch * 0.045f)
                        scaleX = ps * (1f - stretch * 0.030f)
                        translationY = overDrag.value * maxRubberPx
                    } else {
                        scaleX = ps * (1f + stretch * 0.035f)
                        scaleY = ps * (1f - stretch * 0.040f)
                        translationX = overDrag.value * maxRubberPx
                    }
                }
                .yasGlassRegion(cornerRadius = cornerRadius)
                .clip(shape)
                .background(trackColor)
                .then(
                    if (isColorOs) {
                        Modifier.border(
                            width = 0.75.dp,
                            brush = ColorOsMixColorTokens.specularRimBrush(isActive = false),
                            shape = shape,
                        )
                    } else {
                        Modifier.border(0.75.dp, tokens.luminousBorder, shape)
                    }
                )
                .pointerInput(orientation) {
                    val longPressTimeoutMs = 340L
                    val touchSlop = viewConfiguration.touchSlop
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        var claimedDrag = false
                        var claimedLongPress = false
                        scope.launch {
                            pressScaleAnim.animateTo(
                                currentPressScale,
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
                            val slopOutcome =
                                if (lpCallback != null) {
                                    try {
                                        withTimeout(longPressTimeoutMs) {
                                            awaitDirectionalSlopOrTap(
                                                pointerId = down.id,
                                                startPos = startPos,
                                                touchSlop = touchSlop,
                                                isVertical = isVertical,
                                            )
                                        }
                                    } catch (_: PointerEventTimeoutCancellationException) {
                                        longPressFired = true
                                        claimedLongPress = true
                                        hostView.parent?.requestDisallowInterceptTouchEvent(true)
                                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                        currentOnLongPress?.invoke()
                                        while (true) {
                                            val ev = awaitPointerEvent()
                                            ev.changes.forEach { it.consume() }
                                            if (ev.changes.none { it.pressed }) break
                                        }
                                        SliderSlopOutcome.YIELD
                                    }
                                } else {
                                    awaitDirectionalSlopOrTap(
                                        pointerId = down.id,
                                        startPos = startPos,
                                        touchSlop = touchSlop,
                                        isVertical = isVertical,
                                    )
                                }

                            if (longPressFired || slopOutcome == SliderSlopOutcome.YIELD) {
                                return@awaitEachGesture
                            }

                            if (slopOutcome == SliderSlopOutcome.TAP) {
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
                                    scope.launch {
                                        animatedFraction.animateTo(
                                            target,
                                            androidx.compose.animation.core.spring(
                                                dampingRatio = 0.80f,
                                                stiffness = 480f,
                                            ),
                                        )
                                    }
                                    currentOnValueChange(target)
                                    currentOnValueChangeFinished(target)
                                }
                                return@awaitEachGesture
                            }

                            // Directional drag confirmed beyond touch slop: claim touch ownership
                            // so parent verticalScroll / horizontal switch won't intercept mid-drag.
                            claimedDrag = true
                            isDragging = true
                            YasKacaState.isSliderDragging = true
                            currentOnDragActiveChanged?.invoke(true)
                            hostView.parent?.requestDisallowInterceptTouchEvent(true)
                            scope.launch {
                                pressScaleAnim.animateTo(
                                    1f,
                                    androidx.compose.animation.core.spring(
                                        dampingRatio = 0.90f,
                                        stiffness = 438.6f,
                                    ),
                                )
                            }
                            var rawFraction = animatedFraction.value
                            var currentClamped = rawFraction.coerceIn(0f, 1f)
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
                                    if (clamped != currentClamped) {
                                        if ((clamped == 0f || clamped == 1f) &&
                                            currentClamped > 0f &&
                                            currentClamped < 1f
                                        ) {
                                            haptics.performHapticFeedback(
                                                HapticFeedbackType.TextHandleMove
                                            )
                                        }
                                        currentClamped = clamped
                                        scope.launch { animatedFraction.snapTo(clamped) }
                                        currentOnValueChange(clamped)
                                    }
                                    // ColorOS 16 vertical rubber-band engagement at <=25% / >=75%
                                    // blending continuously into over-drag beyond 0..1.
                                    val excess =
                                        when {
                                            rawFraction > 1f -> {
                                                val sign = if (isVertical) -1f else 1f
                                                val over = (rawFraction - 1f).coerceAtMost(0.35f) / 0.35f
                                                if (isVertical) {
                                                    sign * (0.35f + 0.65f * over)
                                                } else {
                                                    sign * over
                                                }
                                            }
                                            rawFraction < 0f -> {
                                                val sign = if (isVertical) 1f else -1f
                                                val over = (-rawFraction).coerceAtMost(0.35f) / 0.35f
                                                if (isVertical) {
                                                    sign * (0.35f + 0.65f * over)
                                                } else {
                                                    sign * over
                                                }
                                            }
                                            isVertical && clamped >= 0.75f -> {
                                                -((clamped - 0.75f) / 0.25f) * 0.35f
                                            }
                                            isVertical && clamped <= 0.25f -> {
                                                ((0.25f - clamped) / 0.25f) * 0.35f
                                            }
                                            else -> 0f
                                        }
                                    if (excess != 0f || overDrag.value != 0f) {
                                        scope.launch { overDrag.snapTo(excess) }
                                    }
                                }
                            }

                            currentOnValueChangeFinished(currentClamped)
                            lastDragEndMs = System.currentTimeMillis()
                            isDragging = false
                            if (overDrag.value != 0f) {
                                scope.launch { overDrag.animateTo(0f, tokens.overDragSpring) }
                            }
                        } finally {
                            if (claimedDrag) {
                                lastDragEndMs = System.currentTimeMillis()
                                isDragging = false
                                YasKacaState.isSliderDragging = false
                                currentOnDragActiveChanged?.invoke(false)
                                hostView.parent?.requestDisallowInterceptTouchEvent(false)
                                if (overDrag.value != 0f) {
                                    scope.launch { overDrag.animateTo(0f, tokens.overDragSpring) }
                                }
                            } else if (claimedLongPress) {
                                hostView.parent?.requestDisallowInterceptTouchEvent(false)
                            }
                            scope.launch {
                                pressScaleAnim.animateTo(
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
            val f = animatedFraction.value.coerceIn(0f, 1f)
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

        // Pure Draw/Layer-phase badge contrast switch (0 recompositions during drag).
        if (badgeText != null) {
            Box(
                modifier =
                    Modifier.align(if (isVertical) Alignment.TopCenter else Alignment.CenterEnd)
                        .padding(
                            top = if (isVertical) 11.dp else 0.dp,
                            end = if (isVertical) 0.dp else 14.dp,
                        ),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = badgeText,
                    color = Color(0xB8FFFFFF),
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                    modifier =
                        Modifier.graphicsLayer {
                            alpha = if (animatedFraction.value > 0.82f) 0f else 1f
                        },
                )
                Text(
                    text = badgeText,
                    color = Color(0xB80A0A0A),
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                    modifier =
                        Modifier.graphicsLayer {
                            alpha = if (animatedFraction.value > 0.82f) 1f else 0f
                        },
                )
            }
        }

        // Pure Draw-phase icon tint switch (0 recompositions during drag).
        val iconScaleMod =
            if (iconScaleProvider != null) {
                Modifier.graphicsLayer {
                    val (sx, sy) = iconScaleProvider()
                    scaleX = if (sx.isFinite()) sx.coerceIn(0.2f, 4f) else 1f
                    scaleY = if (sy.isFinite()) sy.coerceIn(0.2f, 4f) else 1f
                    transformOrigin = TransformOrigin(0.5f, 1f)
                }
            } else {
                Modifier
            }
        Box(
            modifier =
                Modifier.align(if (isVertical) Alignment.BottomCenter else Alignment.CenterStart)
                    .padding(
                        bottom = if (isVertical) iconBottomPadding else 0.dp,
                        start = if (isVertical) 0.dp else 14.dp,
                    )
                    .then(iconScaleMod)
                    .size(iconSize)
                    .semantics { this.contentDescription = contentDescription }
                    .then(
                        if (customIconContent == null) {
                            Modifier.drawBehind {
                                val tint =
                                    if (animatedFraction.value < tintFlipThreshold && !isMutedOrInactive) {
                                        Color.White.copy(alpha = 0.88f)
                                    } else {
                                        displayedTint
                                    }
                                with(iconPainter) {
                                    draw(size = size, colorFilter = ColorFilter.tint(tint))
                                }
                            }
                        } else {
                            Modifier
                        }
                    ),
            contentAlignment = Alignment.Center,
        ) {
            if (customIconContent != null) {
                customIconContent({ animatedFraction.value }, fillColor)
            }
        }
    }
}

/**
 * Shared ColorOS 16 rotating sun icon (`0..360°` rays driven in draw phase) with gold `"A"` cutout
 * when auto-brightness is active. Used by both the 1x2 Control Center brightness pill and the
 * expanded brightness morph slider for 1:1 glyph continuity.
 */
@Composable
fun ColorOsRotatingSunIcon(
    fractionProvider: () -> Float,
    brightnessAuto: Boolean,
    fillColor: Color,
    autoSunColor: Color = Color(0xFFFFA500),
    tintFlipThreshold: Float = 0.145f,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = modifier.fillMaxSize()) {
        val rawF = fractionProvider()
        val frac = if (rawF.isFinite()) rawF.coerceIn(0f, 1f) else 0f
        val iconCovered = frac >= tintFlipThreshold
        val sunColor =
            if (brightnessAuto) autoSunColor
            else if (iconCovered) Color(0xCC000000)
            else Color.White
        val cx = size.width / 2f
        val cy = size.height / 2f
        val coreRadius = size.minDimension * 0.22f
        val rayInner = size.minDimension * 0.31f
        val rayOuter = size.minDimension * 0.43f
        val rayStroke = size.minDimension * 0.075f

        rotate(degrees = frac * 360f, pivot = Offset(cx, cy)) {
            for (i in 0 until 8) {
                val angleRad = i * (PI / 4.0)
                val cosA = cos(angleRad).toFloat()
                val sinA = sin(angleRad).toFloat()
                drawLine(
                    color = sunColor,
                    start = Offset(cx + cosA * rayInner, cy + sinA * rayInner),
                    end = Offset(cx + cosA * rayOuter, cy + sinA * rayOuter),
                    strokeWidth = rayStroke,
                    cap = StrokeCap.Round,
                )
            }
        }

        drawCircle(
            color = sunColor,
            radius = coreRadius,
            center = Offset(cx, cy),
        )

        if (brightnessAuto) {
            val cutColor = if (iconCovered) fillColor else Color(0xFF1E222A)
            val aTop = cy - coreRadius * 0.56f
            val aBot = cy + coreRadius * 0.52f
            val aHalfW = coreRadius * 0.48f
            val aMidY = cy + coreRadius * 0.14f
            val aPath =
                Path().apply {
                    moveTo(cx - aHalfW, aBot)
                    lineTo(cx, aTop)
                    lineTo(cx + aHalfW, aBot)
                    moveTo(cx - aHalfW * 0.58f, aMidY)
                    lineTo(cx + aHalfW * 0.58f, aMidY)
                }
            drawPath(
                path = aPath,
                color = cutColor,
                style =
                    Stroke(
                        width = size.minDimension * 0.062f,
                        cap = StrokeCap.Round,
                        join = StrokeJoin.Round,
                    ),
            )
        }
    }
}
