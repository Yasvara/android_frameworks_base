/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.yasvara.skins.coloros

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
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
import androidx.compose.ui.graphics.Color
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
import com.android.systemui.yasvara.powermenu.YasPowerMenuCallbacks
import com.android.systemui.yasvara.qs.LocalYasBlurRegionCollector
import com.android.systemui.yasvara.qs.YasBlurRegionHost
import com.android.systemui.yasvara.qs.yasGlassRegion
import com.android.systemui.yasvara.skin.YasPowerMenuRenderer
import com.android.systemui.yasvara.theme.YasKacaState
import javax.inject.Inject
import kotlin.math.abs
import kotlinx.coroutines.launch

/**
 * Clean-room ColorOS 16.1 (`COS_CPH2841`) Aquamorphic Power Menu:
 * - Signature OPPO/OnePlus orientation: **Restart on TOP** (`#24B232` Aquamorphic Green),
 *   **Power off on BOTTOM** (`#EB493D` Aquamorphic Red).
 * - Sleek `78dp × 324dp` Kaca Liquid Glass capsule with directional chevrons, smooth white handle
 *   morphing into green/red on snap + haptic confirm, and bottom Emergency / Lockdown / Advanced
 *   Reboot glass chips.
 */
class ColorOsPowerMenuRenderer @Inject constructor() : YasPowerMenuRenderer {

    @Composable
    override fun Render(callbacks: YasPowerMenuCallbacks, modifier: Modifier) {
        ColorOsPowerMenuScreen(callbacks = callbacks, modifier = modifier)
    }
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
    val dragProgress = remember { Animatable(0f) } // +1 = top (Restart), -1 = bottom (Power off)
    val bounce = remember { Animatable(1f) }
    var triggerMode by remember { mutableIntStateOf(0) } // 1 = restart, -1 = shutdown
    var isDismissing by remember { mutableStateOf(false) }

    val restartGreen = Color(0xFF24B232)
    val powerRed = Color(0xFFEB493D)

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

    val dragAbs = abs(dragProgress.value).coerceIn(0f, 1f)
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
                    .background(Color.Black.copy(alpha = (0.42f + dragAbs * 0.40f) * enter.value))
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = { closeSmoothly() },
                    )
                    .windowInsetsPadding(WindowInsets.systemBars)
        ) {
            val isLandscape = maxWidth > maxHeight || maxHeight < 520.dp
            val sliderHeightDp =
                if (isLandscape) (maxHeight - 104.dp).coerceIn(206.dp, 276.dp) else 324.dp
            val labelPadDp = if (isLandscape) 12.dp else 24.dp
            val endPadDp = if (isLandscape) 16.dp else 22.dp
            val maxTravelPx = with(density) { ((sliderHeightDp - 78.dp) * 0.5f).toPx().coerceAtLeast(1f) }
            val bottomAlpha = (enter.value * (1f - dragAbs * 2.2f).coerceIn(0f, 1f)).coerceIn(0f, 1f)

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
                    // TOP: Restart (OPPO/ColorOS signature!)
                    Text(
                        text = "Restart",
                        color = if (triggerMode == 1) Color(0xFF86EFAC) else Color.White,
                        fontSize = 15.sp,
                        fontWeight = if (triggerMode == 1) FontWeight.SemiBold else FontWeight.Medium,
                        modifier = Modifier.padding(bottom = labelPadDp).graphicsLayer { alpha = enter.value },
                    )

                    val curH = 78.dp + (sliderHeightDp - 78.dp) * enter.value
                    val pillShape = RoundedCornerShape(39.dp)
                    val pillBg = if (hasGlass) Color(0x28FFFFFF) else Color(0x46FFFFFF)

                    Box(
                        modifier =
                            Modifier.width(78.dp)
                                .height(curH)
                                .graphicsLayer { alpha = enter.value }
                                .yasGlassRegion(cornerRadius = 39.dp)
                                .clip(pillShape)
                                .background(pillBg)
                                .border(1.dp, Color(0x4DFFFFFF), pillShape)
                                .pointerInput(maxTravelPx) {
                                    awaitEachGesture {
                                        val down = awaitFirstDown(requireUnconsumed = true)
                                        var dyAcc = 0f
                                        var mode = 0
                                        while (true) {
                                            val ev = awaitPointerEvent()
                                            val ch = ev.changes.firstOrNull { it.id == down.id } ?: break
                                            if (!ch.pressed) break
                                            val dy = ch.positionChange().y
                                            if (dy != 0f) {
                                                ch.consume()
                                                dyAcc += dy
                                                val norm = (-dyAcc / maxTravelPx).coerceIn(-1f, 1f)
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
                                                scope.launch {
                                                    dragProgress.animateTo(
                                                        0f,
                                                        spring(dampingRatio = 0.78f, stiffness = 400f),
                                                    )
                                                }
                                            }
                                        }
                                    }
                                },
                        contentAlignment = Alignment.Center,
                    ) {
                        val iconFade =
                            ((enter.value - 0.35f) / 0.65f).coerceIn(0f, 1f) *
                                (1f - dragAbs * 1.4f).coerceIn(0f, 1f)

                        Column(
                            modifier =
                                Modifier.align(Alignment.TopCenter)
                                    .padding(top = endPadDp)
                                    .graphicsLayer { alpha = iconFade },
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Refresh,
                                contentDescription = "Restart",
                                tint = Color(0xFF86EFAC),
                                modifier = Modifier.size(26.dp),
                            )
                            if (!isLandscape) {
                                Icon(
                                    imageVector = Icons.Rounded.KeyboardArrowUp,
                                    contentDescription = null,
                                    tint = Color(0x88FFFFFF),
                                    modifier = Modifier.padding(top = 18.dp).size(20.dp),
                                )
                            }
                        }

                        Column(
                            modifier =
                                Modifier.align(Alignment.BottomCenter)
                                    .padding(bottom = endPadDp)
                                    .graphicsLayer { alpha = iconFade },
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            if (!isLandscape) {
                                Icon(
                                    imageVector = Icons.Rounded.KeyboardArrowDown,
                                    contentDescription = null,
                                    tint = Color(0x88FFFFFF),
                                    modifier = Modifier.padding(bottom = 18.dp).size(20.dp),
                                )
                            }
                            Icon(
                                imageVector = Icons.Rounded.PowerSettingsNew,
                                contentDescription = "Power off",
                                tint = Color(0xFFFF8A80),
                                modifier = Modifier.size(26.dp),
                            )
                        }

                        val p = dragProgress.value
                        val thumbColor =
                            when {
                                p > 0.20f ->
                                    lerp(Color.White, restartGreen, ((p - 0.20f) / 0.62f).coerceIn(0f, 1f))
                                p < -0.20f ->
                                    lerp(Color.White, powerRed, ((abs(p) - 0.20f) / 0.62f).coerceIn(0f, 1f))
                                else -> Color.White
                            }
                        Box(
                            modifier =
                                Modifier.size(66.dp)
                                    .graphicsLayer {
                                        scaleX = bounce.value
                                        scaleY = bounce.value
                                        translationY = -p * maxTravelPx
                                    }
                                    .clip(CircleShape)
                                    .background(thumbColor),
                            contentAlignment = Alignment.Center,
                        ) {
                            if (abs(p) > 0.30f) {
                                Icon(
                                    imageVector =
                                        if (p > 0f) Icons.Rounded.Refresh else Icons.Rounded.PowerSettingsNew,
                                    contentDescription = null,
                                    tint = Color.White,
                                    modifier = Modifier.size(28.dp),
                                )
                            } else {
                                Box(
                                    modifier =
                                        Modifier.size(18.dp)
                                            .clip(CircleShape)
                                            .background(Color(0x22000000))
                                )
                            }
                        }
                    }

                    // BOTTOM: Power off
                    Text(
                        text = "Power off",
                        color = if (triggerMode == -1) Color(0xFFFF8A80) else Color.White,
                        fontSize = 15.sp,
                        fontWeight = if (triggerMode == -1) FontWeight.SemiBold else FontWeight.Medium,
                        modifier = Modifier.padding(top = labelPadDp).graphicsLayer { alpha = enter.value },
                    )
                }
            }

            val utilityPills: @Composable (Modifier) -> Unit = { mod ->
                Column(
                    modifier = mod.graphicsLayer { alpha = bottomAlpha },
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterHorizontally),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        callbacks.onEmergency?.let { fn ->
                            CosPowerChip("Emergency", Icons.Rounded.LocalHospital, Color(0xFFFF6B6B), hasGlass) {
                                closeSmoothly(fn)
                            }
                        }
                        callbacks.onLockdown?.let { fn ->
                            CosPowerChip("Lockdown", Icons.Rounded.Lock, Color.White, hasGlass) {
                                closeSmoothly(fn)
                            }
                        }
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

                    Text(
                        text = callbacks.nextAlarmLabel ?: "Slide up to restart • Slide down to power off",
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

@Composable
private fun CosPowerChip(
    label: String,
    icon: ImageVector,
    tint: Color,
    hasGlass: Boolean,
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(18.dp)
    Row(
        modifier =
            Modifier.height(36.dp)
                .then(if (hasGlass) Modifier.yasGlassRegion(cornerRadius = 18.dp) else Modifier)
                .clip(shape)
                .background(if (hasGlass) Color(0x24000000) else Color(0x3D000000))
                .border(0.75.dp, Color(0x38FFFFFF), shape)
                .clickable(onClick = onClick)
                .padding(horizontal = 14.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, contentDescription = label, tint = tint, modifier = Modifier.size(16.dp))
        Text(label, color = Color(0xF0FFFFFF), fontSize = 13.sp, fontWeight = FontWeight.Medium)
    }
}
