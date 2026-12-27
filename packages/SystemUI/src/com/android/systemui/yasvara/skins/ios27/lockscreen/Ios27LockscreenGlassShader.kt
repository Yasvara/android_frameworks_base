/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.yasvara.skins.ios27.lockscreen

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.android.systemui.yasvara.skins.ios27.core.Ios27AgslShaderPool
import com.android.systemui.yasvara.skins.ios27.core.Ios27LiveBackdropCapture
import com.android.systemui.yasvara.skins.ios27.core.rememberIos27LiveBackdropSnapshot
import org.yasvara.clocks.Ios27ClockBackdrop

/**
 * Observes [Ios27ClockBackdrop.snapshot] via a Compose [State] without forcing recomposition when
 * callers read [State.value] strictly inside `Modifier.drawBehind`.
 */
@Composable
internal fun rememberIos27BackdropSnapshot(): State<Ios27ClockBackdrop.Snapshot?> {
    val state = remember { mutableStateOf(Ios27ClockBackdrop.snapshot) }
    DisposableEffect(Unit) {
        val listener: () -> Unit = { state.value = Ios27ClockBackdrop.snapshot }
        Ios27ClockBackdrop.addListener(listener)
        state.value = Ios27ClockBackdrop.snapshot
        onDispose { Ios27ClockBackdrop.removeListener(listener) }
    }
    return state
}

/**
 * 100% HWUI AGSL zero-GC renderer for Apple iOS 27.2.1 (`24B156`) `LockScreenControlsRecipe`
 * circular refractive glass discs (`02_lockscreen_coversheet.png`, `cs_pull/f_014.jpg`,
 * `ls_inter/f_016.jpg`, `EXACT_GLASS_RECIPES.md §2.7`).
 *
 * Receives BOTH [Ios27LiveBackdropCapture] (captured 1-shot on `ACTION_DOWN` so discs refract the
 * live Home Screen / App from `p = 0.00`) AND [Ios27ClockBackdrop] (Lock Screen wallpaper +
 * depth subject), cross-fading smoothly inside AGSL via `wallpaperMix` with **ZERO 2D fallback**.
 */
internal class Ios27DiscGlassRenderer {
    private val discHandle =
        Ios27AgslShaderPool.createHandle(Ios27AgslShaderPool.ShaderKind.LOCK_DISC)

    fun draw(
        drawScope: DrawScope,
        winX: Float,
        winY: Float,
        wallpaperSnapshot: Ios27ClockBackdrop.Snapshot?,
        liveSnapshot: Ios27LiveBackdropCapture.Snapshot?,
        useLightGlass: Boolean,
        activeMix: Float,
        torchGlowMix: Float = 0f,
        pressBloom: Float = 0f,
        scale: Float = 1f,
        alpha: Float = 1f,
        wallpaperMix: Float = 1f,
    ) {
        val w = drawScope.size.width
        val h = drawScope.size.height
        if (w <= 1f || h <= 1f || alpha <= 0.002f) return

        val radiusPx = minOf(w, h) * 0.5f
        val clampedScale = scale.coerceAtLeast(0.1f)
        val clampedAlpha = alpha.coerceIn(0f, 1f)
        val clampedWallMix = wallpaperMix.coerceIn(0f, 1f)
        val bevelPx = (radiusPx * 0.44f).coerceAtLeast(6f)
        val rimGain = (wallpaperSnapshot?.specularRimGain ?: 0.92f).coerceIn(0.65f, 1.15f)

        val liveB =
            Ios27LiveBackdropCapture.resolveBackdrop(
                out = discHandle.liveBinding,
                preferLiveDisplay = true,
                wallpaperSnapshot = wallpaperSnapshot,
                liveSnapshot = liveSnapshot,
            )
        val wallB =
            Ios27LiveBackdropCapture.resolveBackdrop(
                out = discHandle.wallBinding,
                preferLiveDisplay = false,
                wallpaperSnapshot = wallpaperSnapshot,
                liveSnapshot = liveSnapshot,
            )

        // Keep refracted pixels locked 1:1 to display/wallpaper coordinates during 1.0x -> 1.58x bloom
        val liveScaleX = liveB.scaleX * clampedScale
        val liveScaleY = liveB.scaleY * clampedScale
        val liveOffX = (winX + w * 0.5f * (1f - clampedScale)) * liveB.scaleX
        val liveOffY = (winY + h * 0.5f * (1f - clampedScale)) * liveB.scaleY

        val wallScaleX = wallB.scaleX * clampedScale
        val wallScaleY = wallB.scaleY * clampedScale
        val wallOffX = (winX + w * 0.5f * (1f - clampedScale)) * wallB.scaleX
        val wallOffY = (winY + h * 0.5f * (1f - clampedScale)) * wallB.scaleY

        discHandle.setShader("uLiveBackdrop", liveB.shader)
        discHandle.setShader("uWallpaper", wallB.shader)
        discHandle.setFloat4("uBounds", w, h, radiusPx, bevelPx)
        discHandle.setFloat4("uLiveMap", liveOffX, liveOffY, liveScaleX, liveScaleY)
        discHandle.setFloat4("uWallMap", wallOffX, wallOffY, wallScaleX, wallScaleY)
        discHandle.setFloat4(
            "uParams",
            if (useLightGlass) 1f else 0f,
            activeMix.coerceIn(0f, 1f),
            clampedAlpha,
            rimGain,
        )
        discHandle.setFloat4(
            "uExtra",
            clampedWallMix,
            torchGlowMix.coerceIn(0f, 1f),
            pressBloom.coerceIn(0f, 1f),
            0f,
        )

        drawScope.drawIntoCanvas { canvas ->
            canvas.nativeCanvas.drawRect(0f, 0f, w, h, discHandle.paint)
        }
    }
}

/**
 * 100% HWUI AGSL zero-GC volumetric Torch Beam ("garis-garis" sinar + cone glow) renderer
 * grounded in `SpringBoard.framework/Flashlight-Dynamic.ca/main.caml`.
 */
internal class Ios27TorchBeamRenderer {
    private val beamHandle =
        Ios27AgslShaderPool.createHandle(Ios27AgslShaderPool.ShaderKind.TORCH_BEAM)

    fun draw(
        drawScope: DrawScope,
        originX: Float,
        originY: Float,
        intensity: Float,
        coneWidth: Float,
        glowPop: Float,
        timeSec: Float,
        showArcGuide: Boolean,
        alpha: Float,
        discMode: Boolean,
    ) {
        val w = drawScope.size.width
        val h = drawScope.size.height
        if (w <= 1f || h <= 1f || alpha <= 0.002f) return
        if (intensity <= 0.003f && glowPop <= 0.003f && !showArcGuide) return

        beamHandle.setFloat4("uSize", w, h, originX, originY)
        beamHandle.setFloat4(
            "uBeam",
            intensity.coerceIn(0f, 1f),
            coneWidth.coerceIn(0f, 1f),
            glowPop.coerceIn(0f, 1f),
            timeSec,
        )
        beamHandle.setFloat4(
            "uStyle",
            if (showArcGuide) 1f else 0f,
            0f,
            alpha.coerceIn(0f, 1f),
            if (discMode) 1f else 0f,
        )

        drawScope.drawIntoCanvas { canvas ->
            canvas.nativeCanvas.drawRect(0f, 0f, w, h, beamHandle.paint)
        }
    }
}

/**
 * 100% HWUI AGSL zero-GC renderer for Apple iOS 27.2.1 (`24B156`) Cover Sheet Liquid Glass
 * Curtain (`CSCoverSheetSDFEdgeBackdropView` + QuartzCore `supercircle_sdf(1.528665)` + 7-tap
 * spectral `aberrate_texture`, matching `cs_pull/f_014.jpg` & `02_coversheet_motion.mp4`).
 *
 * Receives live `HardwareBuffer` display capture from `p = 0.00` AND Lock Screen wallpaper for
 * `CrossFadeOnTouchUp` — **ZERO 2D fallback**.
 */
internal class Ios27CurtainGlassRenderer {
    private val curtainHandle =
        Ios27AgslShaderPool.createHandle(Ios27AgslShaderPool.ShaderKind.CURTAIN_EDGE)

    fun draw(
        drawScope: DrawScope,
        liftPx: Float,
        rootWinX: Float,
        rootWinY: Float,
        rootHeightPx: Float,
        glassHeightPx: Float,
        shadowHeightPx: Float,
        cornerRadiusPx: Float,
        bevelWidthPx: Float,
        rampPx: Float,
        wallpaperSnapshot: Ios27ClockBackdrop.Snapshot?,
        liveSnapshot: Ios27LiveBackdropCapture.Snapshot?,
        useLightGlass: Boolean,
        wallpaperMix: Float = 1f,
        liveBlurPx: Float = 0f,
        bodyGlassAlpha: Float = 0f,
        fullSheetRefract: Boolean = false,
    ) {
        if (liftPx <= 1f && bodyGlassAlpha <= 0.002f) return
        val w = drawScope.size.width
        val totalH = drawScope.size.height
        if (w <= 1f || totalH <= 1f || rootHeightPx <= 1f) return

        val rawRamp =
            if (bodyGlassAlpha > 0.002f && wallpaperMix <= 0.01f) 1f
            else (liftPx / rampPx.coerceAtLeast(1f)).coerceIn(0f, 1f)
        val edgeStrength = rawRamp * rawRamp * (3f - 2f * rawRamp)

        val liftFrac = (liftPx / rootHeightPx).coerceIn(0f, 1.2f)
        val dismissFade =
            if (bodyGlassAlpha > 0.002f) 1f
            else 1f - ((liftFrac - 0.72f) / 0.26f).coerceIn(0f, 1f)
        if (edgeStrength * dismissFade <= 0.002f) return

        val clampedWallMix = wallpaperMix.coerceIn(0f, 1f)
        val liveB =
            Ios27LiveBackdropCapture.resolveBackdrop(
                out = curtainHandle.liveBinding,
                preferLiveDisplay = true,
                wallpaperSnapshot = wallpaperSnapshot,
                liveSnapshot = liveSnapshot,
            )
        val wallB =
            Ios27LiveBackdropCapture.resolveBackdrop(
                out = curtainHandle.wallBinding,
                preferLiveDisplay = false,
                wallpaperSnapshot = wallpaperSnapshot,
                liveSnapshot = liveSnapshot,
            )

        // Screen Y of fragment y=0 (1:1 locked to stationary display/wallpaper coordinates!):
        //  - For full-sheet sliding curtain (`translationY = -liftPx`), frag y=0 sits at
        //    `rootWinY - liftPx` directly over the stationary wallpaper / live Home Screen!
        //  - For bottom skirt lift-up, frag y=0 sits at `rootWinY + rootHeightPx - liftPx - glassHeightPx`.
        val screenTopY =
            if (fullSheetRefract) {
                rootWinY - liftPx
            } else {
                rootWinY + rootHeightPx - liftPx - glassHeightPx
            }

        curtainHandle.setShader("uLiveBackdrop", liveB.shader)
        curtainHandle.setShader("uWallpaper", wallB.shader)
        curtainHandle.setFloat4("uCurtain", w, glassHeightPx, cornerRadiusPx, bevelWidthPx)
        curtainHandle.setFloat4(
            "uLiveMap",
            rootWinX * liveB.scaleX,
            screenTopY * liveB.scaleY,
            liveB.scaleX,
            liveB.scaleY,
        )
        curtainHandle.setFloat4(
            "uWallMap",
            rootWinX * wallB.scaleX,
            screenTopY * wallB.scaleY,
            wallB.scaleX,
            wallB.scaleY,
        )
        curtainHandle.setFloat4(
            "uParams",
            edgeStrength,
            shadowHeightPx,
            if (useLightGlass) 1f else 0f,
            dismissFade,
        )
        curtainHandle.setFloat4(
            "uMix",
            clampedWallMix,
            liveBlurPx.coerceAtLeast(0f),
            bodyGlassAlpha.coerceIn(0f, 1f),
            rootHeightPx,
        )

        drawScope.drawIntoCanvas { canvas ->
            canvas.nativeCanvas.drawRect(0f, 0f, w, totalH, curtainHandle.paint)
        }
    }
}

/**
 * Anchored Cover Sheet Liquid Glass Curtain (`CSCoverSheetSDFEdgeBackdropView`):
 * - When [fullSheetRefract] is `true` (pulling Cover Sheet down over Home/App), renders the full
 *   clear live-refractive glass sheet with continuous `48 dp` squircle bottom corners + progressive
 *   subtle glass frost + curved chromatic meniscus from `p = 0.00..1.00` (matching `cs_pull/f_014.jpg`).
 * - When [fullSheetRefract] is `false` (Lock Screen swipe-up unlock/bouncer), renders strictly the
 *   bottom `120 dp` curved meniscus + `12 dp` floating shadow skirt with **0% idle GPU cost**.
 *
 * Strictly zero-recomposition at 120 Hz.
 */
@Composable
internal fun Ios27CoverSheetGlassCurtain(
    liftPxProvider: () -> Float,
    rootWinXProvider: () -> Float,
    rootWinYProvider: () -> Float,
    rootHeightPxProvider: () -> Float,
    useLightGlass: Boolean,
    modifier: Modifier = Modifier,
    wallpaperMixProvider: () -> Float = { 1f },
    applySelfTranslation: Boolean = true,
    fullSheetRefract: Boolean = false,
) {
    val density = LocalDensity.current
    val skirtGlassHeightPx = with(density) { CURTAIN_GLASS_HEIGHT.toPx() }
    val shadowHeightPx = with(density) { CURTAIN_SHADOW_HEIGHT.toPx() }
    val cornerRadiusPx = with(density) { CURTAIN_CORNER_RADIUS.toPx() }
    val bevelWidthPx = with(density) { CURTAIN_BEVEL_WIDTH.toPx() }
    val rampPx = with(density) { CURTAIN_LIFT_RAMP.toPx() }
    val maxLiveBlurPx = with(density) { 4.2.dp.toPx() }

    val renderer = remember { Ios27CurtainGlassRenderer() }
    val wallpaperState = rememberIos27BackdropSnapshot()
    val liveState = rememberIos27LiveBackdropSnapshot()

    val sizeModifier =
        if (fullSheetRefract) {
            modifier.fillMaxSize()
        } else {
            modifier.fillMaxWidth().height(CURTAIN_GLASS_HEIGHT + CURTAIN_SHADOW_HEIGHT)
        }

    Box(
        modifier =
            sizeModifier
                .graphicsLayer {
                    translationY =
                        if (fullSheetRefract) {
                            0f
                        } else if (applySelfTranslation) {
                            shadowHeightPx - liftPxProvider()
                        } else {
                            shadowHeightPx
                        }
                }
                .drawBehind {
                    val liftPx = liftPxProvider()
                    val rootH = rootHeightPxProvider().coerceAtLeast(size.height).coerceAtLeast(1f)
                    val wallMix = wallpaperMixProvider().coerceIn(0f, 1f)
                    if (!fullSheetRefract && liftPx <= 1f) return@drawBehind
                    if (fullSheetRefract && wallMix >= 0.995f && liftPx <= 1f) return@drawBehind

                    val glassH =
                        if (fullSheetRefract) (size.height - shadowHeightPx).coerceAtLeast(skirtGlassHeightPx)
                        else skirtGlassHeightPx
                    val pullProgress = (1f - (liftPx / rootH)).coerceIn(0f, 1f)
                    val liftRamp = (liftPx / rampPx.coerceAtLeast(1f)).coerceIn(0f, 1f)
                    // Pull-down (`wallMix = 0`): progressive clear-glass frost (`~4.2 dp`) over
                    // live Home/App. Swipe-up dismiss (`wallMix > 0`): gentle `1.8 dp` clear glass
                    // sheet sheen + vivid curved 48dp meniscus gliding UP over the STATIONARY
                    // Lock Screen wallpaper (`02_coversheet_motion.mp4`, `media_1798086697004_a13e6cce.png`).
                    val liveBlur =
                        if (fullSheetRefract) {
                            val pullBlur = maxLiveBlurPx * (0.28f + 0.72f * pullProgress)
                            val dismissBlur = maxLiveBlurPx * 0.42f * liftRamp
                            pullBlur * (1f - wallMix) + dismissBlur * wallMix
                        } else {
                            0f
                        }
                    val bodyAlpha =
                        if (fullSheetRefract) {
                            val pullBody = (1f - wallMix) * ((pullProgress / 0.12f).coerceIn(0f, 1f))
                            val dismissBody = wallMix * 0.18f * liftRamp
                            maxOf(pullBody, dismissBody)
                        } else {
                            0f
                        }

                    renderer.draw(
                        drawScope = this,
                        liftPx = liftPx,
                        rootWinX = rootWinXProvider(),
                        rootWinY = rootWinYProvider(),
                        rootHeightPx = rootH,
                        glassHeightPx = glassH,
                        shadowHeightPx = shadowHeightPx,
                        cornerRadiusPx = cornerRadiusPx,
                        bevelWidthPx = bevelWidthPx,
                        rampPx = rampPx,
                        wallpaperSnapshot = wallpaperState.value,
                        liveSnapshot = liveState.value,
                        useLightGlass = useLightGlass,
                        wallpaperMix = wallMix,
                        liveBlurPx = liveBlur,
                        bodyGlassAlpha = bodyAlpha,
                        fullSheetRefract = fullSheetRefract,
                    )
                },
    )
}

private val CURTAIN_GLASS_HEIGHT: Dp = 120.dp
private val CURTAIN_SHADOW_HEIGHT: Dp = 12.dp
private val CURTAIN_CORNER_RADIUS: Dp = 48.dp
private val CURTAIN_BEVEL_WIDTH: Dp = 32.dp
private val CURTAIN_LIFT_RAMP: Dp = 24.dp
