/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.yasvara.skins.ios27.lockscreen

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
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
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.android.systemui.yasvara.skin.YasLockscreenCallbacks
import com.android.systemui.yasvara.skin.YasLockscreenChromeState
import com.android.systemui.yasvara.skins.ios27.Ios27Haptics
import com.android.systemui.yasvara.skins.ios27.Ios27Symbol
import com.android.systemui.yasvara.skins.ios27.Ios27Tokens
import com.android.systemui.yasvara.skins.ios27.core.Ios27SpringSpec
import com.android.systemui.yasvara.skins.ios27.core.Ios27SpringValue
import com.android.systemui.yasvara.skins.ios27.core.rememberIos27LiveBackdropSnapshot
import com.android.systemui.yasvara.skins.ios27.drawIos27Symbol
import com.android.systemui.yasvara.ui.yasSpringScaleLayer

/**
 * 1:1 iOS 27.2.1 Lock Screen bottom action bar (`EXACT_LAYOUTS_AND_METRICS.md §2.2`,
 * `ls_inter/f_016.jpg`, `cs_pull/f_014.jpg`):
 * - `60.5 dp` (`58 pt`) 100% HWUI AGSL `LockScreenControlsRecipe` refractive glass discs
 *   ([Ios27DiscGlassRenderer]) receiving live `HardwareBuffer` display capture from `p = 0.00`
 *   AND Lock Screen wallpaper + depth cutout on `CrossFadeOnTouchUp` (**0 fallbacks**).
 * - Zero-GC [Ios27SpringValue] (`Choreographer` RK4) interruptible press-bloom (`1.0x -> 1.58x`,
 *   [Ios27SpringSpec.PosterBloom]) + active Torch AGSL volumetric beam & directional "garis-garis"
 *   sinar ([Ios27TorchBeamRenderer], `Flashlight-Dynamic.ca` springs `k=300,c=37,m=2` pop +
 *   `k=5.3285,c=4.6167,m=1` slow glow) with **0 Compose recompositions per animation frame**.
 * - Baked `CSDashBoardQuickActionsButtonSettings`: `18 pt` (`18.8 dp`) touch outset, hold-to-toggle
 *   with tactile detent (`Ios27Haptics.thud`), brief tap produces anti-accidental `1.12x` nudge.
 */
@Composable
fun Ios27BottomActions(
    state: YasLockscreenChromeState,
    callbacks: YasLockscreenCallbacks,
    modifier: Modifier = Modifier,
    liftPxProvider: () -> Float = { 0f },
    wallpaperMixProvider: () -> Float = { 1f },
) {
    Column(
        modifier = modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Row(
            modifier =
                Modifier.fillMaxWidth()
                    .padding(horizontal = Ios27Tokens.BottomActionHorizontalInset),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            LockActionGlassDisc(
                symbol =
                    if (state.flashlightActive) {
                        Ios27Symbol.FLASHLIGHT_ON_FILL
                    } else {
                        Ios27Symbol.FLASHLIGHT_OFF_FILL
                    },
                iconSize = FLASHLIGHT_SYMBOL_SIZE,
                active = state.flashlightActive,
                isTorch = true,
                activeGlyphTint = Ios27Tokens.SystemIndigo,
                useLightGlass = state.useLightGlass,
                liftPxProvider = liftPxProvider,
                wallpaperMixProvider = wallpaperMixProvider,
                onActivate = callbacks.onToggleFlashlight,
            )

            LockActionGlassDisc(
                symbol = Ios27Symbol.CAMERA_FILL,
                iconSize = CAMERA_SYMBOL_SIZE,
                active = false,
                isTorch = false,
                activeGlyphTint = Color(0xFF141414),
                useLightGlass = state.useLightGlass,
                liftPxProvider = liftPxProvider,
                wallpaperMixProvider = wallpaperMixProvider,
                onActivate = callbacks.onLaunchCamera,
            )
        }

        if (state.config.homeIndicator) {
            val gapAboveIndicator =
                (Ios27Tokens.BottomActionBottomInset -
                        Ios27Tokens.HomeIndicatorHeight -
                        Ios27Tokens.HomeIndicatorBottomInset)
                    .coerceAtLeast(0.dp)
            Spacer(modifier = Modifier.height(gapAboveIndicator))
            Box(
                modifier = Modifier.padding(bottom = Ios27Tokens.HomeIndicatorBottomInset),
                contentAlignment = Alignment.Center,
            ) {
                AdaptiveIos27HomeIndicator(useLightGlass = state.useLightGlass)
            }
        } else {
            Spacer(modifier = Modifier.height(Ios27Tokens.BottomActionBottomInset))
        }
    }
}

@Composable
private fun AdaptiveIos27HomeIndicator(
    useLightGlass: Boolean,
    modifier: Modifier = Modifier,
) {
    val configuration = LocalConfiguration.current
    val screenWidthDp = configuration.screenWidthDp.coerceAtLeast(1)
    val screenHeightDp = configuration.screenHeightDp.coerceAtLeast(1)
    val isLandscape = screenWidthDp > screenHeightDp
    val widthRatio =
        if (isLandscape) HOME_INDICATOR_LANDSCAPE_RATIO else HOME_INDICATOR_PORTRAIT_RATIO
    val indicatorWidth = (screenWidthDp * widthRatio).dp
    val indicatorColor = if (useLightGlass) Color(0xCC141414) else Color(0xECFFFFFF)

    Box(
        modifier =
            modifier
                .size(width = indicatorWidth, height = Ios27Tokens.HomeIndicatorHeight)
                .clip(CircleShape)
                .background(indicatorColor),
    )
}

@Composable
private fun LockActionGlassDisc(
    symbol: Ios27Symbol,
    iconSize: Dp,
    active: Boolean,
    isTorch: Boolean,
    activeGlyphTint: Color,
    useLightGlass: Boolean,
    liftPxProvider: () -> Float,
    wallpaperMixProvider: () -> Float,
    onActivate: () -> Unit,
) {
    val discRenderer = remember { Ios27DiscGlassRenderer() }
    val beamRenderer = remember { if (isTorch) Ios27TorchBeamRenderer() else null }
    val wallpaperState = rememberIos27BackdropSnapshot()
    val liveState = rememberIos27LiveBackdropSnapshot()
    val view = LocalView.current

    // Single draw-invalidation tick read ONLY inside drawBehind / graphicsLayer -> 0 recompositions!
    val drawTick = remember { mutableIntStateOf(0) }
    val bumpTick: (Float) -> Unit = remember {
        { drawTick.intValue = drawTick.intValue + 1 }
    }

    // Zero-GC Choreographer interruptible springs (preserve live velocity on rapid re-press!)
    val scaleSpring = remember {
        Ios27SpringValue(1f, Ios27SpringSpec.PosterBloom, bumpTick)
    }
    val pressBloomSpring = remember {
        Ios27SpringValue(0f, Ios27SpringSpec.PressDown, bumpTick)
    }
    val activeMixSpring = remember {
        Ios27SpringValue(
            if (active) 1f else 0f,
            if (isTorch) Ios27SpringSpec.FlashlightBeamPop else Ios27SpringSpec.StateSettle,
            bumpTick,
        )
    }
    val torchGlowSpring = remember {
        Ios27SpringValue(
            if (isTorch && active) 1f else 0f,
            Ios27SpringSpec.FlashlightBeamGlow,
            bumpTick,
        )
    }

    DisposableEffect(Unit) {
        onDispose {
            scaleSpring.cancel()
            pressBloomSpring.cancel()
            activeMixSpring.cancel()
            torchGlowSpring.cancel()
        }
    }

    LaunchedEffect(active) {
        activeMixSpring.animateTo(
            if (active) 1f else 0f,
            if (isTorch) Ios27SpringSpec.FlashlightBeamPop else Ios27SpringSpec.StateSettle,
        )
        if (isTorch) {
            torchGlowSpring.animateTo(
                if (active) 1f else 0f,
                Ios27SpringSpec.FlashlightBeamGlow,
            )
        }
    }

    // Track window coordinates strictly for drawBehind (0 recompositions during scroll/pull)
    var winPos by remember { mutableStateOf(Offset.Zero) }
    var capturedLiftPx by remember { mutableFloatStateOf(0f) }

    val restingGlyphTint = if (useLightGlass) Color(0xFF141414) else Color(0xF5FFFFFF)

    // Baked CSDashBoardQuickActionsButtonSettings (0x226744338):
    // 18.0 pt (18.8 dp) outset hitbox around the 60.5 dp disc; hold-only activation at bloom.
    Box(
        modifier =
            Modifier.size(Ios27Tokens.BottomActionSize + 37.6.dp)
                .drawBehind {
                    if (!isTorch || beamRenderer == null) return@drawBehind
                    drawTick.intValue
                    val glow = torchGlowSpring.value.coerceIn(0f, 1f)
                    val pop = activeMixSpring.value.coerceIn(0f, 1f)
                    if (glow <= 0.003f && pop <= 0.003f) return@drawBehind
                    // Volumetric "garis-garis" beam cone radiating upward from the active Torch disc
                    beamRenderer.draw(
                        drawScope = this,
                        originX = size.width * 0.5f,
                        originY = size.height * 0.44f,
                        intensity = (pop * 0.65f + glow * 0.35f).coerceIn(0f, 1f),
                        coneWidth = 0.52f,
                        glowPop = pop,
                        timeSec = 0f,
                        showArcGuide = false,
                        alpha = (pop * 0.85f).coerceIn(0f, 0.85f),
                        discMode = true,
                    )
                }
                .pointerInput(onActivate) {
                    var firedByLongPress = false
                    detectTapGestures(
                        onPress = {
                            firedByLongPress = false
                            scaleSpring.animateTo(
                                Ios27Tokens.BottomActionBloomScale,
                                Ios27SpringSpec.PosterBloom,
                            )
                            pressBloomSpring.animateTo(1f, Ios27SpringSpec.PressDown)
                            val released = tryAwaitRelease()
                            pressBloomSpring.animateTo(0f, Ios27SpringSpec.PressRelease)
                            if (released && !firedByLongPress) {
                                // Brief tap anti-accidental 1.12x nudge — never triggers action!
                                Ios27Haptics.tick(view, scale = 0.35f)
                                scaleSpring.snapTo(1.12f, newVelocity = 1.4f)
                                scaleSpring.animateTo(1f, Ios27SpringSpec.PressRelease)
                            } else {
                                scaleSpring.animateTo(1f, Ios27SpringSpec.PressRelease)
                            }
                        },
                        onLongPress = {
                            firedByLongPress = true
                            Ios27Haptics.thud(view, scale = 0.92f)
                            scaleSpring.animateTo(1f, Ios27SpringSpec.PressRelease)
                            pressBloomSpring.animateTo(0f, Ios27SpringSpec.PressRelease)
                            onActivate()
                        },
                    )
                },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier =
                Modifier.size(Ios27Tokens.BottomActionSize)
                    .onGloballyPositioned { coords ->
                        if (coords.isAttached) {
                            val pos = coords.positionInWindow()
                            val lift = liftPxProvider()
                            if (pos != winPos || lift != capturedLiftPx) {
                                winPos = pos
                                capturedLiftPx = lift
                            }
                        }
                    }
                    .yasSpringScaleLayer {
                        drawTick.intValue
                        scaleSpring.value.coerceAtLeast(0.5f)
                    }
                    .drawBehind {
                        drawTick.intValue
                        val liveScale = scaleSpring.value.coerceAtLeast(0.5f)
                        val activeMix = activeMixSpring.value.coerceIn(0f, 1f)
                        val torchGlow = torchGlowSpring.value.coerceIn(0f, 1f)
                        val pressBloom = pressBloomSpring.value.coerceIn(0f, 1f)
                        val liveWinY = winPos.y + capturedLiftPx - liftPxProvider()

                        discRenderer.draw(
                            drawScope = this,
                            winX = winPos.x,
                            winY = liveWinY,
                            wallpaperSnapshot = wallpaperState.value,
                            liveSnapshot = liveState.value,
                            useLightGlass = useLightGlass,
                            activeMix = activeMix,
                            torchGlowMix = torchGlow,
                            pressBloom = pressBloom,
                            scale = liveScale,
                            wallpaperMix = wallpaperMixProvider(),
                        )

                        // Zero-recomposition SF Symbol glyph rendered directly into this draw pass
                        val glyphColor = lerp(restingGlyphTint, activeGlyphTint, activeMix)
                        val glyphPx = iconSize.toPx()
                        val left = (size.width - glyphPx) * 0.5f
                        val top = (size.height - glyphPx) * 0.5f
                        drawIos27Symbol(
                            symbol = symbol,
                            color = glyphColor,
                            topLeft = Offset(left, top),
                            glyphSize = glyphPx,
                        )
                    },
        )
    }
}

private val FLASHLIGHT_SYMBOL_SIZE: Dp = 32.dp
private val CAMERA_SYMBOL_SIZE: Dp = 28.dp
private const val HOME_INDICATOR_PORTRAIT_RATIO: Float = 0.3574f
private const val HOME_INDICATOR_LANDSCAPE_RATIO: Float = 0.2571f
