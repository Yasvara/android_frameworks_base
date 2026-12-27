/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.yasvara.skins.ios27

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.android.systemui.yasvara.qs.yasGlassRegion
import com.android.systemui.yasvara.skins.ios27.core.Ios27SpringSpec
import com.android.systemui.yasvara.skins.ios27.core.Ios27SpringValue
import com.android.systemui.yasvara.skins.ios27.core.ios27AgslControlCenterTile
import com.android.systemui.yasvara.skins.ios27.core.ios27AgslPowerScrim
import com.android.systemui.yasvara.ui.yasSpringScaleLayer

/**
 * Shared 100%-AGSL iOS 27 Liquid Glass container coherently paired with `SkiaRenderEngine` Kaca
 * (`yasGlassRegion` / `ARCH_IOS27_GLASS = 9`).
 *
 * - **ZERO Compose `.border(...)` or flat gray fallback:**
 *   - When `yasGlassRegion` is active (`kacaPaired = 1`), SurfaceFlinger renders live blurred
 *     refractive `ARCH_IOS27_GLASS`, and [ios27AgslControlCenterTile] adds ONLY active pearl fill,
 *     press sheen, and `CCUIEditingSettings` pulsing rim with zero double-blur.
 *   - When standalone (`kacaPaired = 0`), [ios27AgslControlCenterTile] executes the full Apple
 *     `ControlCenterRecipe` (`k = 1.528665` continuous squircle, `normInnerAmt = -1.0`,
 *     `sat = 1.60`, `darkSpecular.colorBias = -0.35`, BT.709 `face_cm`) directly over
 *     `Ios27LiveBackdropCapture`.
 */
@Composable
fun Ios27GlassSurface(
    cornerRadius: Dp,
    modifier: Modifier = Modifier,
    useLightGlass: Boolean = false,
    active: Boolean = false,
    borderWidth: Dp = 0.9.dp,
    contentAlignment: Alignment = Alignment.Center,
    forceRimBorder: Boolean = false,
    tint: Color = Color.Transparent,
    content: @Composable BoxScope.() -> Unit,
) {
    val shape = RoundedCornerShape(cornerRadius)
    Box(
        modifier =
            modifier
                .yasGlassRegion(cornerRadius = cornerRadius)
                .ios27AgslControlCenterTile(
                    cornerRadius = cornerRadius,
                    useLightGlass = useLightGlass,
                    activeMixProvider = { if (active) 1f else 0f },
                    tint = tint,
                    rimGain = if (forceRimBorder) 1.15f else 0.95f,
                    forceStandalone = forceRimBorder,
                )
                .clip(shape),
        contentAlignment = contentAlignment,
        content = content,
    )
}

/**
 * Circular 100%-AGSL iOS 27 Liquid Glass button (Control Center header `+`/Power, Connectivity
 * toggles, Power Menu cancel disc) with zero-GC [Ios27SpringValue] interruptible press scale and
 * ZERO Compose `.border(...)` fallback.
 */
@Composable
fun Ios27GlassCircleButton(
    size: Dp,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    useLightGlass: Boolean = false,
    active: Boolean = false,
    pressScaleTarget: Float = 1.045f,
    forceRimBorder: Boolean = false,
    tint: Color = Color.Transparent,
    content: @Composable BoxScope.() -> Unit,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val drawTick = remember { mutableIntStateOf(0) }
    val bumpTick: (Float) -> Unit = remember { { drawTick.intValue = drawTick.intValue + 1 } }
    val scaleSpring = remember { Ios27SpringValue(1f, Ios27SpringSpec.PressDown, bumpTick) }
    val pressSpring = remember { Ios27SpringValue(0f, Ios27SpringSpec.PressDown, bumpTick) }

    DisposableEffect(Unit) {
        onDispose {
            scaleSpring.cancel()
            pressSpring.cancel()
        }
    }
    LaunchedEffect(pressed, pressScaleTarget) {
        scaleSpring.animateTo(
            if (pressed) pressScaleTarget else 1f,
            if (pressed) Ios27SpringSpec.PressDown else Ios27SpringSpec.PressRelease,
        )
        pressSpring.animateTo(
            if (pressed) 1f else 0f,
            if (pressed) Ios27SpringSpec.PressDown else Ios27SpringSpec.PressRelease,
        )
    }

    val radius = size / 2
    Box(
        modifier =
            modifier
                .size(size)
                .yasSpringScaleLayer {
                    drawTick.intValue
                    scaleSpring.value.coerceIn(0.75f, 1.12f)
                }
                .yasGlassRegion(cornerRadius = radius)
                .ios27AgslControlCenterTile(
                    cornerRadius = radius,
                    useLightGlass = useLightGlass,
                    activeMixProvider = { if (active) 1f else 0f },
                    pressMixProvider = {
                        drawTick.intValue
                        pressSpring.value.coerceIn(0f, 1f)
                    },
                    tint = tint,
                    rimGain = if (forceRimBorder) 1.15f else 0.95f,
                    forceStandalone = forceRimBorder,
                )
                .clip(CircleShape)
                .clickable(
                    interactionSource = interactionSource,
                    indication = null,
                    onClick = onClick,
                ),
        contentAlignment = Alignment.Center,
        content = content,
    )
}

/**
 * Full-AGSL Apple iOS 27 `ScrimRecipe` borderless soft frosted capsule (`blurRadius = 4..6 pt`,
 * exact BT.709 `faceEffects.ycc`, `0 dp` wire border, NO refraction) — matches `TPGlassActionSlider`
 * outer track in `ref/05_power_menu.png` with ZERO flat `0x1CFFFFFF` fill!
 */
@Composable
fun Ios27ScrimSurface(
    cornerRadius: Dp,
    modifier: Modifier = Modifier,
    blurRadius: Dp = 18.dp,
    dimMix: Float = 0.42f,
    shimmerPosProvider: () -> Float = { -0.5f },
    shimmerStrengthProvider: () -> Float = { 0f },
    contentAlignment: Alignment = Alignment.Center,
    content: @Composable BoxScope.() -> Unit,
) {
    val shape = RoundedCornerShape(cornerRadius)
    Box(
        modifier =
            modifier
                .ios27AgslPowerScrim(
                    cornerRadius = cornerRadius,
                    blurRadius = blurRadius,
                    dimMix = dimMix,
                    shimmerPosProvider = shimmerPosProvider,
                    shimmerStrengthProvider = shimmerStrengthProvider,
                )
                .clip(shape),
        contentAlignment = contentAlignment,
        content = content,
    )
}

/** iOS 27 bottom Home Indicator capsule bar (`MTLumaDodgePillView`). */
@Composable
fun Ios27HomeIndicator(
    modifier: Modifier = Modifier,
    useLightGlass: Boolean = false,
) {
    val color = if (useLightGlass) Color(0xCC111111) else Color(0xE6FFFFFF)
    Box(
        modifier =
            modifier
                .size(
                    width = Ios27Tokens.HomeIndicatorWidth,
                    height = Ios27Tokens.HomeIndicatorHeight,
                )
                .clip(CircleShape)
                .background(color),
    )
}

/**
 * Baked Apple iOS 27.2.1 (`24B156`) haptic primitives mapped onto Android
 * [android.os.VibrationEffect.Composition] (`PRIMITIVE_CLICK`, `PRIMITIVE_THUD`, `PRIMITIVE_TICK`)
 * with fallback to [android.view.View.performHapticFeedback].
 */
object Ios27Haptics {
    private fun vibrator(context: android.content.Context): android.os.Vibrator? {
        val vm = context.getSystemService(android.os.VibratorManager::class.java)
        return vm?.defaultVibrator ?: context.getSystemService(android.os.Vibrator::class.java)
    }

    private fun vibrateComposition(
        view: android.view.View,
        fallbackFlag: Int,
        build: android.os.VibrationEffect.Composition.() -> Unit,
    ) {
        val vib = vibrator(view.context)
        if (vib != null && vib.hasVibrator()) {
            val played =
                runCatching {
                    val comp = android.os.VibrationEffect.startComposition()
                    comp.build()
                    vib.vibrate(comp.compose())
                    true
                }.getOrDefault(false)
            if (played) return
        }
        view.performHapticFeedback(fallbackFlag)
    }

    fun click(view: android.view.View, scale: Float = 0.55f) {
        vibrateComposition(view, android.view.HapticFeedbackConstants.KEYBOARD_TAP) {
            addPrimitive(android.os.VibrationEffect.Composition.PRIMITIVE_CLICK, scale.coerceIn(0.1f, 1f))
        }
    }

    fun tick(view: android.view.View, scale: Float = 0.40f) {
        vibrateComposition(view, android.view.HapticFeedbackConstants.CLOCK_TICK) {
            addPrimitive(android.os.VibrationEffect.Composition.PRIMITIVE_TICK, scale.coerceIn(0.1f, 1f))
        }
    }

    fun thud(view: android.view.View, scale: Float = 0.85f) {
        vibrateComposition(view, android.view.HapticFeedbackConstants.LONG_PRESS) {
            addPrimitive(android.os.VibrationEffect.Composition.PRIMITIVE_THUD, scale.coerceIn(0.1f, 1f))
        }
    }

    /** Baked `TouchIDFailed.ahap` 4-pulse wrong-passcode error burst. */
    fun passcodeError(view: android.view.View) {
        vibrateComposition(view, android.view.HapticFeedbackConstants.REJECT) {
            addPrimitive(android.os.VibrationEffect.Composition.PRIMITIVE_THUD, 0.85f, 0)
            addPrimitive(android.os.VibrationEffect.Composition.PRIMITIVE_CLICK, 0.72f, 55)
            addPrimitive(android.os.VibrationEffect.Composition.PRIMITIVE_THUD, 0.82f, 60)
            addPrimitive(android.os.VibrationEffect.Composition.PRIMITIVE_CLICK, 0.65f, 55)
        }
    }
}
