/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.yasvara.skins.coloros

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.SpringSpec
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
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
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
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
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.android.systemui.yasvara.powermenu.YasPowerMenuCallbacks
import com.android.systemui.yasvara.qs.LocalYasBlurRegionCollector
import com.android.systemui.yasvara.qs.YasBlurRegionHost
import com.android.systemui.yasvara.qs.yasGlassRegion
import com.android.systemui.yasvara.skin.YasPowerMenuRenderer
import com.android.systemui.yasvara.theme.YasKacaState
import javax.inject.Inject
import kotlin.math.PI
import kotlin.math.abs
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Clean-room ColorOS 16 (`COS_CPH2841`) Aquamorphic Power Menu:
 * - Exact ColorOS 16 vertical slider geometry: `78dp × 300dp` (`45dp` pill radius), `48dp`
 *   circular thumb with zero-recomposition `graphicsLayer` drag tracking and interruptible
 *   velocity-preserving spring return.
 * - Exact ColorOS 16 drag directions: **UP = Reboot** (`#24B232` Aquamorphic Green),
 *   **DOWN = Power Off** (`#EB493D` Aquamorphic Red).
 * - Bottom `46dp` circular Emergency SOS + Lockdown glass pills with COUI Jelly press feedback,
 *   plus optional advanced reboot chips.
 */
class ColorOsPowerMenuRenderer @Inject constructor() : YasPowerMenuRenderer {

    @Composable
    override fun Render(callbacks: YasPowerMenuCallbacks, modifier: Modifier) {
        ColorOsPowerMenuScreen(callbacks = callbacks, modifier = modifier)
    }
}

private fun couiPowerSpring(dampingRatio: Float, response: Float): SpringSpec<Float> {
    val omega = (2.0 * PI / response.toDouble()).toFloat()
    return spring(dampingRatio = dampingRatio, stiffness = omega * omega)
}

private fun Modifier.powerMixColorGlass(
    cornerRadius: Dp,
    hasGlass: Boolean,
): Modifier =
    this.drawWithContent {
        val radiusPx = cornerRadius.toPx().coerceAtMost(size.minDimension * 0.5f)
        val cr = CornerRadius(radiusPx, radiusPx)
        drawRoundRect(
            color = if (hasGlass) Color(0x28FFFFFF) else Color(0x46FFFFFF),
            cornerRadius = cr,
        )
        drawRoundRect(
            brush =
                Brush.verticalGradient(
                    0.0f to Color(0x26FFFFFF),
                    0.5f to Color(0x0CFFFFFF),
                    1.0f to Color(0x18FFFFFF),
                ),
            cornerRadius = cr,
        )
        drawContent()
        val strokePx = 1.dp.toPx()
        val halfStroke = strokePx * 0.5f
        drawRoundRect(
            brush =
                Brush.linearGradient(
                    0.0f to Color(0xD8FFFFFF),
                    0.5f to Color(0x3DFFFFFF),
                    1.0f to Color(0xC4FFFFFF),
                    start = Offset.Zero,
                    end = Offset(size.width, size.height),
                ),
            topLeft = Offset(halfStroke, halfStroke),
            size = Size((size.width - strokePx).coerceAtLeast(0f), (size.height - strokePx).coerceAtLeast(0f)),
            cornerRadius = CornerRadius((radiusPx - halfStroke).coerceAtLeast(0f)),
            style = Stroke(width = strokePx),
        )
    }

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ColorOsPowerMenuScreen(
    callbacks: YasPowerMenuCallbacks,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    val haptics = LocalHapticFeedback.current

    val enter = remember { Animatable(0f) }
    // +1f = TOP (UP = Reboot), -1f = BOTTOM (DOWN = Power Off)
    val dragProgress = remember { Animatable(0f) }
    val bounce = remember { Animatable(1f) }
    var triggerMode by remember { mutableIntStateOf(0) } // 1 = reboot, -1 = power off
    var isDismissing by remember { mutableStateOf(false) }
    var returnSpringJob by remember { mutableStateOf<Job?>(null) }

    val rebootGreen = Color(0xFF24B232)
    val powerOffRed = Color(0xFFEB493D)
    val returnSpring = remember { couiPowerSpring(dampingRatio = 0.76f, response = 0.30f) }

    LaunchedEffect(Unit) {
        enter.animateTo(1f, tween(280, easing = CubicBezierEasing(0.18f, 0.92f, 0.28f, 1.0f)))
    }

    LaunchedEffect(triggerMode) {
        if (triggerMode != 0) {
            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
            bounce.snapTo(1.14f)
            bounce.animateTo(1f, spring(Spring.DampingRatioMediumBouncy, 440f))
        } else {
            bounce.animateTo(1f, tween(120))
        }
    }

    fun closeSmoothly(after: (() -> Unit)? = null) {
        if (isDismissing) return
        isDismissing = true
        scope.launch {
            enter.animateTo(0f, tween(190))
            after?.invoke()
            callbacks.onDismiss()
        }
    }

    val standaloneRadiusPx = with(density) { 48.dp.roundToPx() }

    YasBlurRegionHost(
        enabled = YasKacaState.isGlassSurface,
        visible = { enter.value > 0.02f },
        hostAlpha = { enter.value },
        standaloneRadiusPx = standaloneRadiusPx,
    ) {
        val hasGlass = LocalYasBlurRegionCollector.current != null

        BoxWithConstraints(
            modifier =
                modifier
                    .fillMaxSize()
                    .drawBehind {
                        val e = enter.value
                        val d = abs(dragProgress.value).coerceIn(0f, 1f)
                        drawRect(Color.Black.copy(alpha = (0.42f + d * 0.40f) * e))
                    }
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = { closeSmoothly() },
                    )
                    .windowInsetsPadding(WindowInsets.systemBars)
        ) {
            val isLandscape = maxWidth > maxHeight || maxHeight < 520.dp
            val sliderWidthDp = 78.dp
            val sliderHeightDp =
                if (isLandscape) (maxHeight - 104.dp).coerceIn(206.dp, 276.dp) else 300.dp
            val pillRadiusDp = 45.dp
            val thumbSizeDp = 48.dp
            val trackInsetDp = (sliderWidthDp - thumbSizeDp) * 0.5f // 15.dp concentric end margin
            val labelPadDp = if (isLandscape) 12.dp else 22.dp
            val endPadDp = if (isLandscape) 16.dp else 22.dp
            val maxTravelPx =
                with(density) {
                    (((sliderHeightDp - thumbSizeDp) * 0.5f) - trackInsetDp)
                        .toPx()
                        .coerceAtLeast(1f)
                }
            val collapsedRatio = (sliderWidthDp / sliderHeightDp).coerceIn(0.2f, 1f)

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
                    // TOP (UP = Reboot)
                    Text(
                        text = "Reboot",
                        color = if (triggerMode == 1) Color(0xFF86EFAC) else Color.White,
                        fontSize = 15.sp,
                        fontWeight = if (triggerMode == 1) FontWeight.SemiBold else FontWeight.Medium,
                        modifier = Modifier.padding(bottom = labelPadDp).graphicsLayer { alpha = enter.value },
                    )

                    val pillShape = RoundedCornerShape(pillRadiusDp)

                    Box(
                        modifier =
                            Modifier.width(sliderWidthDp)
                                .height(sliderHeightDp)
                                .graphicsLayer {
                                    val e = enter.value.coerceIn(0f, 1f)
                                    alpha = e
                                    scaleY = collapsedRatio + (1f - collapsedRatio) * e
                                }
                                .yasGlassRegion(cornerRadius = pillRadiusDp)
                                .clip(pillShape)
                                .powerMixColorGlass(cornerRadius = pillRadiusDp, hasGlass = hasGlass)
                                .pointerInput(maxTravelPx) {
                                    awaitEachGesture {
                                        val down = awaitFirstDown(requireUnconsumed = true)
                                        // Smoothly interrupt any in-flight spring return without jumping
                                        returnSpringJob?.cancel()
                                        scope.launch { dragProgress.stop() }
                                        var dyAcc = -dragProgress.value * maxTravelPx
                                        var mode =
                                            when {
                                                dragProgress.value >= 0.82f -> 1
                                                dragProgress.value <= -0.82f -> -1
                                                else -> 0
                                            }
                                        var lastUptimeMs = down.uptimeMillis
                                        var normVelocity = 0f

                                        while (true) {
                                            val ev = awaitPointerEvent()
                                            val ch = ev.changes.firstOrNull { it.id == down.id } ?: break
                                            if (!ch.pressed) break
                                            val dy = ch.positionChange().y
                                            if (dy != 0f) {
                                                ch.consume()
                                                dyAcc += dy
                                                val norm = (-dyAcc / maxTravelPx).coerceIn(-1f, 1f)
                                                val dtSec =
                                                    ((ch.uptimeMillis - lastUptimeMs).coerceAtLeast(1L)) / 1000f
                                                normVelocity = ((-dy / maxTravelPx) / dtSec).coerceIn(-12f, 12f)
                                                lastUptimeMs = ch.uptimeMillis
                                                scope.launch { dragProgress.snapTo(norm) }

                                                val next =
                                                    when {
                                                        norm >= 0.82f -> 1
                                                        norm <= -0.82f -> -1
                                                        else -> 0
                                                    }
                                                if (next != mode) {
                                                    mode = next
                                                    triggerMode = next
                                                }
                                            }
                                        }

                                        when (mode) {
                                            1 -> closeSmoothly(callbacks.onRestart)
                                            -1 -> closeSmoothly(callbacks.onPowerOff)
                                            else -> {
                                                triggerMode = 0
                                                returnSpringJob?.cancel()
                                                returnSpringJob =
                                                    scope.launch {
                                                        dragProgress.animateTo(
                                                            targetValue = 0f,
                                                            animationSpec = returnSpring,
                                                            initialVelocity = normVelocity,
                                                        )
                                                    }
                                            }
                                        }
                                    }
                                },
                        contentAlignment = Alignment.Center,
                    ) {
                        // Top Reboot icon + Up chevron (graphicsLayer-only fade, zero recomposition)
                        Column(
                            modifier =
                                Modifier.align(Alignment.TopCenter)
                                    .padding(top = endPadDp)
                                    .graphicsLayer {
                                        val d = abs(dragProgress.value).coerceIn(0f, 1f)
                                        alpha =
                                            ((enter.value - 0.35f) / 0.65f).coerceIn(0f, 1f) *
                                                (1f - d * 1.4f).coerceIn(0f, 1f)
                                    },
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Refresh,
                                contentDescription = "Reboot",
                                tint = Color(0xFF86EFAC),
                                modifier = Modifier.size(24.dp),
                            )
                            if (!isLandscape) {
                                Icon(
                                    imageVector = Icons.Rounded.KeyboardArrowUp,
                                    contentDescription = null,
                                    tint = Color(0x88FFFFFF),
                                    modifier = Modifier.padding(top = 14.dp).size(20.dp),
                                )
                            }
                        }

                        // Bottom Power Off icon + Down chevron (graphicsLayer-only fade, zero recomposition)
                        Column(
                            modifier =
                                Modifier.align(Alignment.BottomCenter)
                                    .padding(bottom = endPadDp)
                                    .graphicsLayer {
                                        val d = abs(dragProgress.value).coerceIn(0f, 1f)
                                        alpha =
                                            ((enter.value - 0.35f) / 0.65f).coerceIn(0f, 1f) *
                                                (1f - d * 1.4f).coerceIn(0f, 1f)
                                    },
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            if (!isLandscape) {
                                Icon(
                                    imageVector = Icons.Rounded.KeyboardArrowDown,
                                    contentDescription = null,
                                    tint = Color(0x88FFFFFF),
                                    modifier = Modifier.padding(bottom = 14.dp).size(20.dp),
                                )
                            }
                            Icon(
                                imageVector = Icons.Rounded.PowerSettingsNew,
                                contentDescription = "Power Off",
                                tint = Color(0xFFFF8A80),
                                modifier = Modifier.size(24.dp),
                            )
                        }

                        // 48dp circular thumb driven purely in graphicsLayer + drawBehind (zero recomposition)
                        Box(
                            modifier =
                                Modifier.size(thumbSizeDp)
                                    .graphicsLayer {
                                        val p = dragProgress.value
                                        scaleX = bounce.value
                                        scaleY = bounce.value
                                        translationY = -p * maxTravelPx
                                    }
                                    .clip(CircleShape)
                                    .drawBehind {
                                        val p = dragProgress.value
                                        val thumbColor =
                                            when {
                                                p > 0.20f ->
                                                    lerp(
                                                        Color.White,
                                                        rebootGreen,
                                                        ((p - 0.20f) / 0.62f).coerceIn(0f, 1f),
                                                    )
                                                p < -0.20f ->
                                                    lerp(
                                                        Color.White,
                                                        powerOffRed,
                                                        ((abs(p) - 0.20f) / 0.62f).coerceIn(0f, 1f),
                                                    )
                                                else -> Color.White
                                            }
                                        drawCircle(color = thumbColor)
                                    },
                            contentAlignment = Alignment.Center,
                        ) {
                            // Neutral center dot
                            Box(
                                modifier =
                                    Modifier.size(14.dp)
                                        .graphicsLayer {
                                            val d = abs(dragProgress.value)
                                            alpha = (1f - (d / 0.32f)).coerceIn(0f, 1f)
                                        }
                                        .clip(CircleShape)
                                        .background(Color(0x26000000))
                            )
                            // UP = Reboot glyph
                            Icon(
                                imageVector = Icons.Rounded.Refresh,
                                contentDescription = null,
                                tint = Color.White,
                                modifier =
                                    Modifier.size(24.dp).graphicsLayer {
                                        val p = dragProgress.value
                                        alpha = ((p - 0.28f) / 0.22f).coerceIn(0f, 1f)
                                    },
                            )
                            // DOWN = Power Off glyph
                            Icon(
                                imageVector = Icons.Rounded.PowerSettingsNew,
                                contentDescription = null,
                                tint = Color.White,
                                modifier =
                                    Modifier.size(24.dp).graphicsLayer {
                                        val p = dragProgress.value
                                        alpha = ((-p - 0.28f) / 0.22f).coerceIn(0f, 1f)
                                    },
                            )
                        }
                    }

                    // BOTTOM (DOWN = Power Off)
                    Text(
                        text = "Power Off",
                        color = if (triggerMode == -1) Color(0xFFFF8A80) else Color.White,
                        fontSize = 15.sp,
                        fontWeight = if (triggerMode == -1) FontWeight.SemiBold else FontWeight.Medium,
                        modifier = Modifier.padding(top = labelPadDp).graphicsLayer { alpha = enter.value },
                    )
                }
            }

            val utilityPills: @Composable (Modifier) -> Unit = { mod ->
                Column(
                    modifier =
                        mod.graphicsLayer {
                            val d = abs(dragProgress.value).coerceIn(0f, 1f)
                            alpha = (enter.value * (1f - d * 2.2f).coerceIn(0f, 1f)).coerceIn(0f, 1f)
                        },
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    // Primary ColorOS 16 bottom circular pills: 46dp Emergency SOS + Lockdown with COUI Jelly press
                    if (callbacks.onEmergency != null || callbacks.onLockdown != null) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(32.dp, Alignment.CenterHorizontally),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            callbacks.onEmergency?.let { fn ->
                                CosCircularActionPill(
                                    label = "Emergency SOS",
                                    icon = Icons.Rounded.LocalHospital,
                                    tint = Color(0xFFFF6B6B),
                                    hasGlass = hasGlass,
                                    onClick = { closeSmoothly(fn) },
                                )
                            }
                            callbacks.onLockdown?.let { fn ->
                                CosCircularActionPill(
                                    label = "Lockdown",
                                    icon = Icons.Rounded.Lock,
                                    tint = Color.White,
                                    hasGlass = hasGlass,
                                    onClick = { closeSmoothly(fn) },
                                )
                            }
                        }
                    }

                    // Optional advanced reboot actions
                    val hasAdvanced =
                        callbacks.onRestartRecovery != null ||
                            callbacks.onRestartBootloader != null ||
                            callbacks.onRestartFastboot != null ||
                            callbacks.onRestartSystemUi != null ||
                            callbacks.onRestartEdl != null
                    if (hasAdvanced) {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterHorizontally),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            callbacks.onRestartRecovery?.let { fn ->
                                CosPowerChip("Recovery", Icons.Rounded.Build, Color(0xFF60A5FA), hasGlass) {
                                    closeSmoothly(fn)
                                }
                            }
                            callbacks.onRestartBootloader?.let { fn ->
                                CosPowerChip("Bootloader", Icons.Rounded.Terminal, Color(0xFFFBBF24), hasGlass) {
                                    closeSmoothly(fn)
                                }
                            }
                            callbacks.onRestartFastboot?.let { fn ->
                                CosPowerChip("Fastboot", Icons.Rounded.SystemUpdateAlt, Color(0xFFA78BFA), hasGlass) {
                                    closeSmoothly(fn)
                                }
                            }
                            callbacks.onRestartSystemUi?.let { fn ->
                                CosPowerChip("SystemUI", Icons.Rounded.RestartAlt, Color(0xFF34D399), hasGlass) {
                                    closeSmoothly(fn)
                                }
                            }
                            callbacks.onRestartEdl?.let { fn ->
                                CosPowerChip("EDL", Icons.Rounded.DeveloperMode, Color(0xFFFB7185), hasGlass) {
                                    closeSmoothly(fn)
                                }
                            }
                        }
                    }

                    Text(
                        text = callbacks.nextAlarmLabel ?: "Slide up to reboot • Slide down to power off",
                        color = Color(0x99FFFFFF),
                        fontSize = 12.5.sp,
                        textAlign = TextAlign.Center,
                    )
                }
            }

            if (isLandscape) {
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

/**
 * 46dp circular ColorOS 16 bottom action button (Emergency SOS / Lockdown) with zero-recomposition
 * COUI Jelly press feedback (squash on press, elastic rebound on release).
 */
@Composable
private fun CosCircularActionPill(
    label: String,
    icon: ImageVector,
    tint: Color,
    hasGlass: Boolean,
    onClick: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val jellyScaleX = remember { Animatable(1f) }
    val jellyScaleY = remember { Animatable(1f) }
    val pressSpring = remember { couiPowerSpring(dampingRatio = 0.82f, response = 0.13f) }
    val releaseJellySpring = remember { couiPowerSpring(dampingRatio = 0.45f, response = 0.30f) }

    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(
            modifier =
                Modifier.size(46.dp)
                    .graphicsLayer {
                        scaleX = jellyScaleX.value
                        scaleY = jellyScaleY.value
                    }
                    .then(if (hasGlass) Modifier.yasGlassRegion(cornerRadius = 23.dp) else Modifier)
                    .clip(CircleShape)
                    .powerMixColorGlass(cornerRadius = 23.dp, hasGlass = hasGlass)
                    .pointerInput(onClick) {
                        awaitEachGesture {
                            awaitFirstDown(requireUnconsumed = false)
                            scope.launch {
                                launch { jellyScaleX.animateTo(0.92f, pressSpring) }
                                launch { jellyScaleY.animateTo(0.86f, pressSpring) }
                            }
                            val up = waitForUpOrCancellation()
                            scope.launch {
                                launch { jellyScaleX.animateTo(1f, releaseJellySpring) }
                                launch { jellyScaleY.animateTo(1f, releaseJellySpring) }
                            }
                            if (up != null) {
                                onClick()
                            }
                        }
                    },
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = label,
                tint = tint,
                modifier = Modifier.size(20.dp),
            )
        }
        Text(
            text = label,
            color = Color(0xE6FFFFFF),
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium,
        )
    }
}

@Composable
private fun CosPowerChip(
    label: String,
    icon: ImageVector,
    tint: Color,
    hasGlass: Boolean,
    onClick: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val jellyScaleX = remember { Animatable(1f) }
    val jellyScaleY = remember { Animatable(1f) }
    val pressSpring = remember { couiPowerSpring(dampingRatio = 0.82f, response = 0.13f) }
    val releaseJellySpring = remember { couiPowerSpring(dampingRatio = 0.45f, response = 0.30f) }
    val shape = RoundedCornerShape(18.dp)

    Row(
        modifier =
            Modifier.height(36.dp)
                .graphicsLayer {
                    scaleX = jellyScaleX.value
                    scaleY = jellyScaleY.value
                }
                .then(if (hasGlass) Modifier.yasGlassRegion(cornerRadius = 18.dp) else Modifier)
                .clip(shape)
                .powerMixColorGlass(cornerRadius = 18.dp, hasGlass = hasGlass)
                .pointerInput(onClick) {
                    awaitEachGesture {
                        awaitFirstDown(requireUnconsumed = false)
                        scope.launch {
                            launch { jellyScaleX.animateTo(0.93f, pressSpring) }
                            launch { jellyScaleY.animateTo(0.88f, pressSpring) }
                        }
                        val up = waitForUpOrCancellation()
                        scope.launch {
                            launch { jellyScaleX.animateTo(1f, releaseJellySpring) }
                            launch { jellyScaleY.animateTo(1f, releaseJellySpring) }
                        }
                        if (up != null) {
                            onClick()
                        }
                    }
                }
                .padding(horizontal = 14.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, contentDescription = label, tint = tint, modifier = Modifier.size(16.dp))
        Text(label, color = Color(0xF0FFFFFF), fontSize = 13.sp, fontWeight = FontWeight.Medium)
    }
}
