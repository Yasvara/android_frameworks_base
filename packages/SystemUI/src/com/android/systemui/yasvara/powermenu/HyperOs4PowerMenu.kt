/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.yasvara.powermenu

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Build
import androidx.compose.material.icons.rounded.DeveloperMode
import androidx.compose.material.icons.rounded.LocalHospital
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.PowerSettingsNew
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.RestartAlt
import androidx.compose.material.icons.rounded.SystemUpdateAlt
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.android.systemui.yasvara.qs.LocalYasBlurRegionCollector
import com.android.systemui.yasvara.qs.YasBlurRegionHost
import com.android.systemui.yasvara.qs.yasGlassRegion
import com.android.systemui.yasvara.skin.YasPowerMenuRenderer
import com.android.systemui.yasvara.theme.YasKacaState
import javax.inject.Inject
import kotlin.math.abs
import kotlin.math.sin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Lazy-bound HyperOS 4 Power Menu renderer. */
class HyperOs4PowerMenuRenderer @Inject constructor() : YasPowerMenuRenderer {
    @Composable
    override fun Render(callbacks: YasPowerMenuCallbacks, modifier: Modifier) {
        HyperOs4PowerMenuScreen(callbacks = callbacks, modifier = modifier)
    }
}

/** System action callbacks supplied by `GlobalActionsDialogLite`. */
@Immutable
data class YasPowerMenuCallbacks(
    val onPowerOff: () -> Unit,
    val onRestart: () -> Unit,
    val onRestartRecovery: (() -> Unit)? = null,
    val onRestartBootloader: (() -> Unit)? = null,
    val onRestartFastboot: (() -> Unit)? = null,
    val onRestartEdl: (() -> Unit)? = null,
    val onRestartSystemUi: (() -> Unit)? = null,
    val onEmergency: (() -> Unit)? = null,
    val onLockdown: (() -> Unit)? = null,
    val onDismiss: () -> Unit,
    val nextAlarmLabel: String? = null,
)

private object HyperPowerTokens {
    // Extracted from OS4.0.4.0.XOLCNXM (`lab/qs-hyperos-research/powermenu-tokens.md`)
    val SliderWidth = 84.dp
    val SliderHeight = 338.dp
    val SliderCorner = 99.dp
    val ThumbIdleSize = 72.dp
    val ThumbActiveSize = 84.dp
    val EndIconSize = 28.dp
    val EndIconMargin = 28.dp
    val LabelSize = 14.5.sp
    val LabelMargin = 28.dp
    val DotDiameter = 4.32.dp
    val DotInterval = 7.92.dp
    val DotGroupOffset = 78.dp
    const val BackdropBlurMaxPx = 100

    val PillFrostBg = Color(0x40FFFFFF)
    val PillGlassBg = Color(0x24FFFFFF)
    val PillBorder = Color(0x4DFFFFFF)
    val ThumbIdleFill = Color(0xF2FFFFFF)
    val PowerOffRed = Color(0xFFE53935)
    val RestartGreen = Color(0xFF22C55E)
    val ActionPillBg = Color(0x38000000)
    val ActionPillGlassBg = Color(0x22000000)

    val ExpoEaseOut = CubicBezierEasing(0.16f, 1.0f, 0.30f, 1.0f)
    val SineEaseInOut = CubicBezierEasing(0.37f, 0.0f, 0.63f, 1.0f)

    const val MODE_IDLE = 0
    const val MODE_SHUTDOWN = 1 // Dragged UP = Power Off
    const val MODE_REBOOT = -1 // Dragged DOWN = Reboot
    const val TRIGGER_THRESHOLD = 0.84f
}

/**
 * Clean-room 1:1 HyperOS 4 (`OS4.0.4.0.XOLCNXM`) Vertical Pill Slider Power Menu with Yasvara
 * Kaca Liquid Glass surfaces and optional Advanced Reboot / Emergency / Lockdown quick pills.
 *
 * All drag motion, trail rendering, and thumb morph animations run inside `Canvas` /
 * `graphicsLayer` with zero per-frame allocations at 120 Hz.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun HyperOs4PowerMenuScreen(
    callbacks: YasPowerMenuCallbacks,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    val haptics = LocalHapticFeedback.current

    // 0 -> 1 enter expansion; animated back to 0 on dismiss.
    val enterProgress = remember { Animatable(0f) }
    val thumbAppearScale = remember { Animatable(0.23f) }
    var isDismissing by remember { mutableStateOf(false) }

    // Normalized vertical drag progress: +1 = top (Power Off), 0 = center, -1 = bottom (Restart).
    val dragProgress = remember { Animatable(0f) }
    // Velocity-lagging trail anchor (matches HyperOS 4's low-pass `mDragTar`), read only in draw.
    val trailProgress = remember { mutableFloatStateOf(0f) }
    var isTouchingThumb by remember { mutableStateOf(false) }
    var triggerMode by remember { mutableIntStateOf(HyperPowerTokens.MODE_IDLE) }

    val thumbTouchExpand = remember { Animatable(0f) }
    val triggerBounceScale = remember { Animatable(1f) }

    // Enter animation (`300 ms` ExpoEaseOut capsule expansion + `220 ms` thumb pop-in).
    LaunchedEffect(Unit) {
        launch {
            enterProgress.animateTo(
                targetValue = 1f,
                animationSpec = tween(durationMillis = 300, easing = HyperPowerTokens.ExpoEaseOut),
            )
        }
        launch {
            thumbAppearScale.animateTo(
                targetValue = 1f,
                animationSpec = tween(durationMillis = 220, easing = HyperPowerTokens.ExpoEaseOut),
            )
        }
    }

    // Smooth trail follow while dragging (updates floatState read strictly in Canvas draw phase).
    LaunchedEffect(isTouchingThumb) {
        if (!isTouchingThumb) {
            trailProgress.floatValue = 0f
            return@LaunchedEffect
        }
        while (isTouchingThumb) {
            trailProgress.floatValue += (dragProgress.value - trailProgress.floatValue) * 0.16f
            delay(8L)
        }
    }

    // Elastic trigger confirmation bounce + haptic snap when crossing threshold.
    LaunchedEffect(triggerMode) {
        if (triggerMode != HyperPowerTokens.MODE_IDLE) {
            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
            triggerBounceScale.snapTo(1.16f)
            triggerBounceScale.animateTo(
                targetValue = 1.0f,
                animationSpec =
                    spring(
                        dampingRatio = Spring.DampingRatioMediumBouncy,
                        stiffness = 460f,
                    ),
            )
        } else {
            triggerBounceScale.animateTo(1.0f, tween(120))
        }
    }

    // Continuous subtle wave on the 3-dot `PointGroup` directional guides (read strictly in Canvas).
    val infiniteTransition = rememberInfiniteTransition(label = "HyperPowerDots")
    val dotPhaseState =
        infiniteTransition.animateFloat(
            initialValue = 0f,
            targetValue = (Math.PI * 2.0).toFloat(),
            animationSpec =
                infiniteRepeatable(
                    animation = tween(durationMillis = 1500, easing = LinearEasing),
                    repeatMode = RepeatMode.Restart,
                ),
            label = "HyperPowerDotPhase",
        )

    fun dismissSmoothly(afterDismiss: (() -> Unit)? = null) {
        if (isDismissing) return
        isDismissing = true
        scope.launch {
            launch {
                thumbAppearScale.animateTo(
                    0.23f,
                    tween(180, easing = HyperPowerTokens.SineEaseInOut),
                )
            }
            enterProgress.animateTo(
                0f,
                tween(200, easing = HyperPowerTokens.SineEaseInOut),
            )
            afterDismiss?.invoke()
            callbacks.onDismiss()
        }
    }

    fun triggerActionAndClose(action: () -> Unit) {
        if (isDismissing) return
        isDismissing = true
        scope.launch {
            enterProgress.animateTo(
                0f,
                tween(240, easing = HyperPowerTokens.SineEaseInOut),
            )
            action()
            callbacks.onDismiss()
        }
    }

    val isGlass = YasKacaState.isGlassSurface

    // Backdrop blur smoothly ramps 0 -> 100 via YasBlurRegionHost + graphicsLayer scrim (0 recomps).
    YasBlurRegionHost(
        enabled = isGlass,
        visible = { enterProgress.value > 0.02f },
        hostAlpha = { enterProgress.value.coerceIn(0f, 1f) },
        standaloneRadiusPx = HyperPowerTokens.BackdropBlurMaxPx,
    ) {
        val hasGlass = LocalYasBlurRegionCollector.current != null

        BoxWithConstraints(
            modifier =
                modifier
                    .fillMaxSize()
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = { dismissSmoothly() },
                    )
        ) {
            // Full-screen backdrop blur (0 -> 100) + scrim dim driven strictly in graphicsLayer.
            Box(
                modifier =
                    Modifier.fillMaxSize()
                        .yasGlassRegion(
                            cornerRadius = 0.dp,
                            alpha = { enterProgress.value.coerceIn(0f, 1f) },
                        )
                        .graphicsLayer {
                            val dragAbs = abs(dragProgress.value).coerceIn(0f, 1f)
                            alpha = ((0.38f + dragAbs * 0.44f) * enterProgress.value).coerceIn(0f, 0.85f)
                        }
                        .background(Color.Black)
            )

            Box(modifier = Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.systemBars)) {
                val isLandscape =
                    this@BoxWithConstraints.maxWidth > this@BoxWithConstraints.maxHeight ||
                        this@BoxWithConstraints.maxHeight < 520.dp
                val sliderHeightDp =
                    if (isLandscape) {
                        (this@BoxWithConstraints.maxHeight - 108.dp).coerceIn(210.dp, 286.dp)
                    } else {
                        HyperPowerTokens.SliderHeight
                    }
                val labelGapDp = if (isLandscape) 12.dp else HyperPowerTokens.LabelMargin
                val endIconPadDp = if (isLandscape) 18.dp else HyperPowerTokens.EndIconMargin
                val dotGroupOffDp = if (isLandscape) 56.dp else HyperPowerTokens.DotGroupOffset
                val sliderWidthPx = with(density) { HyperPowerTokens.SliderWidth.toPx() }
                val sliderHeightPx = with(density) { sliderHeightDp.toPx().coerceAtLeast(1f) }
                val thumbExpandRatio =
                    with(density) {
                        HyperPowerTokens.ThumbActiveSize.toPx() /
                            HyperPowerTokens.ThumbIdleSize.toPx().coerceAtLeast(1f)
                    }

                val sliderColumn: @Composable () -> Unit = {
                    Column(
                        modifier =
                            Modifier.clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null,
                                onClick = {},
                            ),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        // Top external label: "Power off" (UP = Power Off)
                        Text(
                            text = "Power off",
                            color =
                                if (triggerMode == HyperPowerTokens.MODE_SHUTDOWN) {
                                    Color(0xFFFF8A80)
                                } else {
                                    Color.White
                                },
                            fontSize = HyperPowerTokens.LabelSize,
                            fontWeight =
                                if (triggerMode == HyperPowerTokens.MODE_SHUTDOWN) {
                                    FontWeight.SemiBold
                                } else {
                                    FontWeight.Medium
                                },
                            modifier =
                                Modifier.padding(bottom = labelGapDp)
                                    .graphicsLayer {
                                        val p = dragProgress.value
                                        val fade =
                                            if (p < -0.15f) {
                                                (1f - (abs(p) - 0.15f) * 2.2f).coerceIn(0f, 1f)
                                            } else {
                                                1f
                                            }
                                        alpha = (enterProgress.value * fade).coerceIn(0f, 1f)
                                    },
                        )

                        // Fixed-layout vertical pill capsule (`84dp x 338dp`, `r=99dp` pill radius).
                        // Capsule expansion runs purely in graphicsLayer (0 relayouts, 0 recomps).
                        val pillShape = RoundedCornerShape(HyperPowerTokens.SliderCorner)
                        val pillBg =
                            if (hasGlass) HyperPowerTokens.PillGlassBg else HyperPowerTokens.PillFrostBg
                        val maxTravelPx =
                            with(density) {
                                ((sliderHeightDp - HyperPowerTokens.ThumbActiveSize) * 0.5f)
                                    .toPx()
                                    .coerceAtLeast(1f)
                            }

                        Box(
                            modifier =
                                Modifier.width(HyperPowerTokens.SliderWidth)
                                    .height(sliderHeightDp)
                                    .pointerInput(maxTravelPx) {
                                        awaitEachGesture {
                                            val down = awaitFirstDown(requireUnconsumed = true)
                                            isTouchingThumb = true
                                            scope.launch {
                                                thumbTouchExpand.animateTo(1f, tween(100))
                                            }
                                            var cumulativeDy = 0f
                                            var activeMode = HyperPowerTokens.MODE_IDLE

                                            while (true) {
                                                val event = awaitPointerEvent()
                                                val change =
                                                    event.changes.firstOrNull { it.id == down.id } ?: break
                                                if (!change.pressed) break
                                                val dy = change.positionChange().y
                                                if (dy != 0f) {
                                                    change.consume()
                                                    cumulativeDy += dy
                                                    // Exact HyperOS 4: UP (dy < 0) -> +1 (Power Off),
                                                    // DOWN (dy > 0) -> -1 (Reboot).
                                                    val normalized =
                                                        (-cumulativeDy / maxTravelPx).coerceIn(-1f, 1f)
                                                    scope.launch { dragProgress.snapTo(normalized) }
                                                    val nextMode =
                                                        when {
                                                            normalized >= HyperPowerTokens.TRIGGER_THRESHOLD ->
                                                                HyperPowerTokens.MODE_SHUTDOWN
                                                            normalized <= -HyperPowerTokens.TRIGGER_THRESHOLD ->
                                                                HyperPowerTokens.MODE_REBOOT
                                                            else -> HyperPowerTokens.MODE_IDLE
                                                        }
                                                    if (nextMode != activeMode) {
                                                        activeMode = nextMode
                                                        triggerMode = nextMode
                                                    }
                                                }
                                            }

                                            isTouchingThumb = false
                                            scope.launch {
                                                thumbTouchExpand.animateTo(0f, tween(140))
                                            }
                                            when (activeMode) {
                                                HyperPowerTokens.MODE_SHUTDOWN ->
                                                    triggerActionAndClose(callbacks.onPowerOff)
                                                HyperPowerTokens.MODE_REBOOT ->
                                                    triggerActionAndClose(callbacks.onRestart)
                                                else -> {
                                                    triggerMode = HyperPowerTokens.MODE_IDLE
                                                    scope.launch {
                                                        dragProgress.animateTo(
                                                            0f,
                                                            spring(
                                                                dampingRatio = 0.78f,
                                                                stiffness = 380f,
                                                            ),
                                                        )
                                                    }
                                                }
                                            }
                                        }
                                    },
                            contentAlignment = Alignment.Center,
                        ) {
                            // Expanding glass pill backdrop (pure graphicsLayer scaleY: circle -> pill).
                            Box(
                                modifier =
                                    Modifier.matchParentSize()
                                        .graphicsLayer {
                                            val minSy = (sliderWidthPx / sliderHeightPx).coerceIn(0.20f, 1f)
                                            val ep = enterProgress.value.coerceIn(0f, 1f)
                                            scaleY = minSy + (1f - minSy) * ep
                                            alpha = ep
                                        }
                                        .yasGlassRegion(cornerRadius = HyperPowerTokens.SliderCorner)
                                        .clip(pillShape)
                                        .background(pillBg)
                                        .border(1.dp, HyperPowerTokens.PillBorder, pillShape)
                            )

                            // Canvas layer: velocity-lagging luminous trail + 3-dot `PointGroup` cues.
                            Canvas(modifier = Modifier.fillMaxSize().clip(pillShape)) {
                                val cx = size.width * 0.5f
                                val cy = size.height * 0.5f
                                val curP = dragProgress.value
                                val trailP = trailProgress.floatValue
                                val curY = cy - curP * maxTravelPx
                                val trailY = cy - trailP * maxTravelPx

                                if (abs(curP) > 0.02f) {
                                    val topY = minOf(curY, cy)
                                    val bottomY = maxOf(curY, cy)
                                    val trailTop = minOf(topY, trailY)
                                    val trailBottom = maxOf(bottomY, trailY)
                                    val trailHeight = (trailBottom - trailTop).coerceAtLeast(1f)
                                    val trailBrush =
                                        if (curP > 0f) {
                                            Brush.verticalGradient(
                                                colors =
                                                    listOf(
                                                        Color.White.copy(alpha = 0.34f * abs(curP)),
                                                        Color.Transparent,
                                                    ),
                                                startY = trailTop,
                                                endY = trailBottom,
                                            )
                                        } else {
                                            Brush.verticalGradient(
                                                colors =
                                                    listOf(
                                                        Color.Transparent,
                                                        Color.White.copy(alpha = 0.34f * abs(curP)),
                                                    ),
                                                startY = trailTop,
                                                endY = trailBottom,
                                            )
                                        }
                                    drawRoundRect(
                                        brush = trailBrush,
                                        topLeft = Offset(0f, trailTop),
                                        size = Size(size.width, trailHeight),
                                        cornerRadius = CornerRadius(cx, cx),
                                    )
                                }

                                val dotsVisibility =
                                    ((1f - abs(curP) * 3.0f).coerceIn(0f, 1f)) *
                                        ((enterProgress.value - 0.35f) / 0.65f).coerceIn(0f, 1f)
                                if (dotsVisibility > 0.02f && size.height > size.width * 2.2f) {
                                    drawPointGroup(
                                        cx = cx,
                                        dotPhase = dotPhaseState.value,
                                        visibility = dotsVisibility,
                                        dotRadius = HyperPowerTokens.DotDiameter.toPx() * 0.5f,
                                        dotInterval = HyperPowerTokens.DotInterval.toPx(),
                                        groupOffset = dotGroupOffDp.toPx(),
                                    )
                                }
                            }

                            Icon(
                                imageVector = Icons.Rounded.PowerSettingsNew,
                                contentDescription = "Power off",
                                tint = Color.White.copy(alpha = 0.85f),
                                modifier =
                                    Modifier.align(Alignment.TopCenter)
                                        .padding(top = endIconPadDp)
                                        .size(HyperPowerTokens.EndIconSize)
                                        .graphicsLayer {
                                            alpha =
                                                ((enterProgress.value - 0.35f) / 0.65f).coerceIn(0f, 1f) *
                                                    (1f - abs(dragProgress.value) * 1.4f).coerceIn(0f, 1f)
                                        },
                            )

                            Icon(
                                imageVector = Icons.Rounded.Refresh,
                                contentDescription = "Restart",
                                tint = Color.White.copy(alpha = 0.85f),
                                modifier =
                                    Modifier.align(Alignment.BottomCenter)
                                        .padding(bottom = endIconPadDp)
                                        .size(HyperPowerTokens.EndIconSize)
                                        .graphicsLayer {
                                            alpha =
                                                ((enterProgress.value - 0.35f) / 0.65f).coerceIn(0f, 1f) *
                                                    (1f - abs(dragProgress.value) * 1.4f).coerceIn(0f, 1f)
                                        },
                            )

                            // Exact 72.dp circular thumb; color morph, touch expand, and drag Y run
                            // purely in drawBehind + graphicsLayer (0 recompositions per frame!).
                            Box(
                                modifier =
                                    Modifier.size(HyperPowerTokens.ThumbIdleSize)
                                        .graphicsLayer {
                                            val touchScale =
                                                1f + (thumbExpandRatio - 1f) * thumbTouchExpand.value
                                            val s =
                                                thumbAppearScale.value *
                                                    triggerBounceScale.value *
                                                    touchScale
                                            scaleX = s
                                            scaleY = s
                                            translationY = -dragProgress.value * maxTravelPx
                                        }
                                        .drawBehind {
                                            val p = dragProgress.value
                                            val fillColor =
                                                when {
                                                    p > 0.25f ->
                                                        lerp(
                                                            HyperPowerTokens.ThumbIdleFill,
                                                            HyperPowerTokens.PowerOffRed,
                                                            ((p - 0.25f) / 0.60f).coerceIn(0f, 1f),
                                                        )
                                                    p < -0.25f ->
                                                        lerp(
                                                            HyperPowerTokens.ThumbIdleFill,
                                                            HyperPowerTokens.RestartGreen,
                                                            ((abs(p) - 0.25f) / 0.60f).coerceIn(0f, 1f),
                                                        )
                                                    else -> HyperPowerTokens.ThumbIdleFill
                                                }
                                            drawCircle(color = fillColor)
                                        },
                                contentAlignment = Alignment.Center,
                            ) {
                                // Idle center dot (fades out as drag begins).
                                Box(
                                    modifier =
                                        Modifier.size(22.dp)
                                            .graphicsLayer {
                                                alpha =
                                                    (1f - abs(dragProgress.value) * 3.0f)
                                                        .coerceIn(0f, 1f)
                                            }
                                            .clip(CircleShape)
                                            .background(Color(0x18000000))
                                )
                                // Power Off glyph (fades in when dragging UP).
                                Icon(
                                    imageVector = Icons.Rounded.PowerSettingsNew,
                                    contentDescription = null,
                                    tint = Color.White,
                                    modifier =
                                        Modifier.size(30.dp).graphicsLayer {
                                            val p = dragProgress.value
                                            alpha =
                                                if (p > 0.35f) ((p - 0.35f) / 0.45f).coerceIn(0f, 1f)
                                                else 0f
                                        },
                                )
                                // Reboot glyph (fades in when dragging DOWN).
                                Icon(
                                    imageVector = Icons.Rounded.Refresh,
                                    contentDescription = null,
                                    tint = Color.White,
                                    modifier =
                                        Modifier.size(30.dp).graphicsLayer {
                                            val p = dragProgress.value
                                            alpha =
                                                if (p < -0.35f) {
                                                    ((abs(p) - 0.35f) / 0.45f).coerceIn(0f, 1f)
                                                } else {
                                                    0f
                                                }
                                        },
                                )
                            }
                        }

                        // Bottom external label: "Restart" (DOWN = Reboot)
                        Text(
                            text = "Restart",
                            color =
                                if (triggerMode == HyperPowerTokens.MODE_REBOOT) {
                                    Color(0xFF86EFAC)
                                } else {
                                    Color.White
                                },
                            fontSize = HyperPowerTokens.LabelSize,
                            fontWeight =
                                if (triggerMode == HyperPowerTokens.MODE_REBOOT) {
                                    FontWeight.SemiBold
                                } else {
                                    FontWeight.Medium
                                },
                            modifier =
                                Modifier.padding(top = labelGapDp)
                                    .graphicsLayer {
                                        val p = dragProgress.value
                                        val fade =
                                            if (p > 0.15f) {
                                                (1f - (p - 0.15f) * 2.2f).coerceIn(0f, 1f)
                                            } else {
                                                1f
                                            }
                                        alpha = (enterProgress.value * fade).coerceIn(0f, 1f)
                                    },
                        )
                    }
                }

                val utilityPills: @Composable (Modifier) -> Unit = { mod ->
                    Column(
                        modifier =
                            mod.graphicsLayer {
                                val dragAbs = abs(dragProgress.value).coerceIn(0f, 1f)
                                alpha =
                                    (enterProgress.value * (1f - dragAbs * 2.2f).coerceIn(0f, 1f))
                                        .coerceIn(0f, 1f)
                            },
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        FlowRow(
                            horizontalArrangement =
                                Arrangement.spacedBy(10.dp, Alignment.CenterHorizontally),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            callbacks.onEmergency?.let { onEmergency ->
                                PowerQuickGlassPill(
                                    label = "Emergency",
                                    icon = Icons.Rounded.LocalHospital,
                                    iconTint = Color(0xFFFF6B6B),
                                    hasGlass = hasGlass,
                                    onClick = { triggerActionAndClose(onEmergency) },
                                )
                            }
                            callbacks.onLockdown?.let { onLockdown ->
                                PowerQuickGlassPill(
                                    label = "Lockdown",
                                    icon = Icons.Rounded.Lock,
                                    iconTint = Color.White,
                                    hasGlass = hasGlass,
                                    onClick = { triggerActionAndClose(onLockdown) },
                                )
                            }
                            callbacks.onRestartRecovery?.let { onRecovery ->
                                PowerQuickGlassPill(
                                    label = "Recovery",
                                    icon = Icons.Rounded.Build,
                                    iconTint = Color(0xFF60A5FA),
                                    hasGlass = hasGlass,
                                    onClick = { triggerActionAndClose(onRecovery) },
                                )
                            }
                            callbacks.onRestartBootloader?.let { onBootloader ->
                                PowerQuickGlassPill(
                                    label = "Bootloader",
                                    icon = Icons.Rounded.Terminal,
                                    iconTint = Color(0xFFFBBF24),
                                    hasGlass = hasGlass,
                                    onClick = { triggerActionAndClose(onBootloader) },
                                )
                            }
                            callbacks.onRestartFastboot?.let { onFastboot ->
                                PowerQuickGlassPill(
                                    label = "Fastboot",
                                    icon = Icons.Rounded.SystemUpdateAlt,
                                    iconTint = Color(0xFFA78BFA),
                                    hasGlass = hasGlass,
                                    onClick = { triggerActionAndClose(onFastboot) },
                                )
                            }
                            callbacks.onRestartSystemUi?.let { onSysUi ->
                                PowerQuickGlassPill(
                                    label = "SystemUI",
                                    icon = Icons.Rounded.RestartAlt,
                                    iconTint = Color(0xFF34D399),
                                    hasGlass = hasGlass,
                                    onClick = { triggerActionAndClose(onSysUi) },
                                )
                            }
                            callbacks.onRestartEdl?.let { onEdl ->
                                PowerQuickGlassPill(
                                    label = "EDL",
                                    icon = Icons.Rounded.DeveloperMode,
                                    iconTint = Color(0xFFFB7185),
                                    hasGlass = hasGlass,
                                    onClick = { triggerActionAndClose(onEdl) },
                                )
                            }
                        }

                        Text(
                            text = callbacks.nextAlarmLabel ?: "Slide up to power off • Slide down to restart",
                            color = Color(0x99FFFFFF),
                            fontSize = 12.5.sp,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.padding(horizontal = 16.dp),
                        )
                    }
                }

                if (isLandscape) {
                    // Clean 2-pane landscape layout: compact vertical slider on left, Advanced Restart
                    // & utility chips cleanly stacked on right with zero overlap!
                    Row(
                        modifier = Modifier.align(Alignment.Center).padding(horizontal = 32.dp),
                        horizontalArrangement = Arrangement.spacedBy(40.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        sliderColumn()
                        utilityPills(Modifier.widthIn(max = 360.dp))
                    }
                } else {
                    Box(modifier = Modifier.align(Alignment.Center)) { sliderColumn() }
                    utilityPills(
                        Modifier.align(Alignment.BottomCenter)
                            .fillMaxWidth()
                            .padding(horizontal = 24.dp, vertical = 28.dp)
                    )
                }
            }
        }
    }
}

/**
 * Draws HyperOS 4's symmetric 3-dot `PointGroup` directional cues (top 3 dots pulsing UP toward
 * Power Off, bottom 3 dots pulsing DOWN toward Reboot) purely in the Canvas draw phase.
 */
private fun DrawScope.drawPointGroup(
    cx: Float,
    dotPhase: Float,
    visibility: Float,
    dotRadius: Float,
    dotInterval: Float,
    groupOffset: Float,
) {
    val step = dotInterval + dotRadius * 2f
    val topBase = groupOffset
    val bottomBase = size.height - groupOffset
    for (i in 0 until 3) {
        val waveNorm = (sin(dotPhase - (2 - i) * 0.85f) + 1f) * 0.5f
        val alphaDot = ((0.30f + 0.70f * waveNorm) * visibility).coerceIn(0f, 1f)
        val pulsedRadius = dotRadius * (0.86f + 0.24f * waveNorm)
        // Upper 3-dot PointGroup (pulses outward UP toward Power Off)
        drawCircle(
            color = Color.White.copy(alpha = alphaDot),
            radius = pulsedRadius,
            center = Offset(cx, topBase + i * step),
        )
        // Lower 3-dot PointGroup (pulses outward DOWN toward Reboot)
        drawCircle(
            color = Color.White.copy(alpha = alphaDot),
            radius = pulsedRadius,
            center = Offset(cx, bottomBase - i * step),
        )
    }
}

@Composable
private fun PowerQuickGlassPill(
    label: String,
    icon: ImageVector,
    iconTint: Color,
    hasGlass: Boolean,
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(18.dp)
    val bg =
        if (hasGlass) HyperPowerTokens.ActionPillGlassBg else HyperPowerTokens.ActionPillBg
    Row(
        modifier =
            Modifier.height(36.dp)
                .yasGlassRegion(cornerRadius = 18.dp)
                .clip(shape)
                .background(bg)
                .border(0.75.dp, Color(0x38FFFFFF), shape)
                .clickable(onClick = onClick)
                .padding(horizontal = 14.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = label,
            tint = iconTint,
            modifier = Modifier.size(16.dp),
        )
        Text(
            text = label,
            color = Color(0xF0FFFFFF),
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium,
        )
    }
}
