/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.yasvara.skins.ios27.lockscreen

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.android.systemui.yasvara.qs.hyperos4.YasControlCenterMediaInteractor
import com.android.systemui.yasvara.qs.hyperos4.YasMediaUiState
import com.android.systemui.yasvara.skin.YasLockscreenCallbacks
import com.android.systemui.yasvara.skin.YasLockscreenChromeState
import com.android.systemui.yasvara.skin.YasLockscreenSkin
import com.android.systemui.yasvara.skins.ios27.Ios27Tokens
import com.android.systemui.yasvara.skins.ios27.core.Ios27AgslShaderPool
import com.android.systemui.yasvara.skins.ios27.core.Ios27LiveBackdropCapture
import com.android.systemui.yasvara.skins.ios27.core.rememberIos27LiveBackdropSnapshot
import com.android.systemui.yasvara.theme.YasLockscreenStyles
import javax.inject.Inject

/**
 * Entry point for the pluggable iOS 27.2.1 Lock Screen chrome skin (`@StringKey("ios27")`).
 *
 * 100% HWUI AGSL + zero-GC RenderNode (`EXACT_TRANSITIONS_AND_PASSCODE.md §1`,
 * `EXACT_LAYOUTS_AND_METRICS.md §2`):
 * - Legibility top/bottom scrims + top-right Control Center grabber pill rendered in a single
 *   zero-allocation AGSL pass ([Ios27AgslShaderPool.ShaderKind.LOCK_CHROME_SCRIM]) with TPDF
 *   dither (eliminating Compose `Box` / `Brush` 2D scrims).
 * - Bouncer transition optical `20 pt` Gaussian backdrop blur (`BLUR_START = 0.20 -> BLUR_END = 0.40`)
 *   rendered via AGSL [Ios27AgslShaderPool.ShaderKind.PASSCODE_BACKDROP] over live/wallpaper
 *   `HardwareBuffer` — zero flat `drawRect` fallbacks.
 * - Lifting bottom `Ios27CoverSheetGlassCurtain` + Lock Screen Date/Padlock + Media Platter +
 *   Notification Stack + AGSL Flashlight/Camera discs + AGSL Torch Beam ("garis-garis") all run
 *   strictly in draw/layer phases with 0 Compose recompositions at 120 Hz.
 */
class Ios27LockscreenSkin
@Inject
constructor(
    private val mediaInteractor: YasControlCenterMediaInteractor,
) : YasLockscreenSkin {

    @Composable
    override fun RenderChrome(
        state: YasLockscreenChromeState,
        callbacks: YasLockscreenCallbacks,
        dozeProgress: () -> Float,
        modifier: Modifier,
        bouncerProgress: () -> Float,
    ) {
        val density = LocalDensity.current
        val mediaState by
            mediaInteractor.state.collectAsStateWithLifecycle(initialValue = YasMediaUiState())

        var rootWinX by remember { mutableFloatStateOf(0f) }
        var rootWinY by remember { mutableFloatStateOf(0f) }
        var rootHeightPx by remember { mutableFloatStateOf(0f) }

        val wallpaperState = rememberIos27BackdropSnapshot()
        val liveState = rememberIos27LiveBackdropSnapshot()
        val chromeHandle = remember {
            Ios27AgslShaderPool.createHandle(Ios27AgslShaderPool.ShaderKind.LOCK_CHROME_SCRIM)
        }
        val bouncerBlurHandle = remember {
            Ios27AgslShaderPool.createHandle(Ios27AgslShaderPool.ShaderKind.PASSCODE_BACKDROP)
        }

        val topScrimPx = with(density) { 128.dp.toPx() }
        val bottomScrimPx = with(density) { 188.dp.toPx() }
        val grabberHalfWPx = with(density) { (Ios27Tokens.CcGrabberWidth * 0.5f).toPx() }
        val grabberHalfHPx = with(density) { (Ios27Tokens.CcGrabberHeight * 0.5f).toPx() }
        val grabberTopPx = with(density) { Ios27Tokens.CcGrabberTopInset.toPx() }
        val grabberEndPx = with(density) { 28.dp.toPx() }
        val bouncerBlurPx = with(density) { 20.dp.toPx() }

        val curtainLiftPxProvider: () -> Float = {
            val bp = bouncerProgress().coerceIn(0f, 1f)
            if (bp <= 0.005f || rootHeightPx <= 1f) 0f
            else bp * rootHeightPx * 0.42f
        }

        // Exact baked CSCoverSheetTransitionSettings fade window: 0.30 -> 0.70
        val contentFadeAlpha: () -> Float = {
            val bp = bouncerProgress().coerceIn(0f, 1f)
            1f - ((bp - CONTENT_FADE_START) / (CONTENT_FADE_END - CONTENT_FADE_START)).coerceIn(0f, 1f)
        }

        Box(
            modifier =
                modifier
                    .fillMaxSize()
                    .onGloballyPositioned { coords ->
                        if (coords.isAttached) {
                            val pos = coords.positionInWindow()
                            val h = coords.size.height.toFloat()
                            if (pos.x != rootWinX) rootWinX = pos.x
                            if (pos.y != rootWinY) rootWinY = pos.y
                            if (h > 0f && h != rootHeightPx) rootHeightPx = h
                        }
                    }
                    .graphicsLayer {
                        val awake = (1f - dozeProgress()).coerceIn(0f, 1f)
                        alpha = awake
                        val s = 0.96f + 0.04f * awake
                        scaleX = s
                        scaleY = s
                    }
                    .drawBehind {
                        val w = size.width
                        val h = size.height
                        if (w <= 1f || h <= 1f) return@drawBehind
                        val fadeA = contentFadeAlpha()

                        // 1. Single-pass AGSL Lock Screen top/bottom legibility scrims + CC grabber
                        if (fadeA > 0.004f) {
                            chromeHandle.setFloat4("uSize", w, h, topScrimPx, bottomScrimPx)
                            chromeHandle.setFloat4(
                                "uParams",
                                if (state.useLightGlass) 0.08f * fadeA else 0.18f * fadeA,
                                if (state.useLightGlass) 0.10f * fadeA else 0.24f * fadeA,
                                fadeA,
                                if (state.useLightGlass) 1f else 0f,
                            )
                            chromeHandle.setFloat4(
                                "uGrabber",
                                w - grabberEndPx - grabberHalfWPx,
                                grabberTopPx + grabberHalfHPx,
                                grabberHalfWPx,
                                grabberHalfHPx,
                            )
                            drawIntoCanvas { canvas ->
                                canvas.nativeCanvas.drawRect(0f, 0f, w, h, chromeHandle.paint)
                            }
                        }

                        // 2. Exact baked CSCoverSheetTransitionSettings (0x22670a324) AGSL 20 pt
                        // optical Gaussian blur ramp over 0.20..0.40 into Passcode Bouncer
                        val bp = bouncerProgress().coerceIn(0f, 1f)
                        val blurFrac =
                            ((bp - BLUR_START) / (BLUR_END - BLUR_START)).coerceIn(0f, 1f)
                        if (blurFrac > 0.004f) {
                            val snap = wallpaperState.value?.takeIf { !it.bitmap.isRecycled }
                            val preBlurShader = snap?.passcodeBlurShader
                            if (
                                snap != null &&
                                    preBlurShader != null &&
                                    snap.passcodeBlurWidth > 0 &&
                                    snap.passcodeBlurHeight > 0
                            ) {
                                val sx = snap.passcodeBlurWidth.toFloat() / snap.displayWidth.coerceAtLeast(1)
                                val sy = snap.passcodeBlurHeight.toFloat() / snap.displayHeight.coerceAtLeast(1)
                                bouncerBlurHandle.setShader("uBackdrop", preBlurShader)
                                bouncerBlurHandle.setFloat4("uSize", w, h, bouncerBlurPx, 0.36f)
                                bouncerBlurHandle.setFloat4("uMap", rootWinX * sx, rootWinY * sy, sx, sy)
                                bouncerBlurHandle.setFloat4(
                                    "uParams",
                                    blurFrac,
                                    if (state.useLightGlass) 1f else 0f,
                                    blurFrac,
                                    1f,
                                )
                            } else {
                                val binding =
                                    Ios27LiveBackdropCapture.resolveBackdrop(
                                        out = bouncerBlurHandle.wallBinding,
                                        preferLiveDisplay = false,
                                        wallpaperSnapshot = snap,
                                        liveSnapshot = liveState.value,
                                    )
                                bouncerBlurHandle.setShader("uBackdrop", binding.shader)
                                bouncerBlurHandle.setFloat4("uSize", w, h, bouncerBlurPx, 0.36f)
                                bouncerBlurHandle.setFloat4(
                                    "uMap",
                                    rootWinX * binding.scaleX,
                                    rootWinY * binding.scaleY,
                                    binding.scaleX,
                                    binding.scaleY,
                                )
                                bouncerBlurHandle.setFloat4(
                                    "uParams",
                                    blurFrac,
                                    if (state.useLightGlass) 1f else 0f,
                                    blurFrac,
                                    0f,
                                )
                            }
                            drawIntoCanvas { canvas ->
                                canvas.nativeCanvas.drawRect(0f, 0f, w, h, bouncerBlurHandle.paint)
                            }
                        }
                    },
        ) {
            if (state.config.style == YasLockscreenStyles.IOS27) {
                Ios27DateHeader(
                    useLightGlass = state.useLightGlass,
                    isLocked = state.isLocked,
                    showPadlock = state.isLocked,
                    featherStrengthProvider = contentFadeAlpha,
                    modifier =
                        Modifier.align(Alignment.TopCenter).graphicsLayer {
                            alpha = contentFadeAlpha()
                        },
                )
            }

            // Lifting CoverSheet Liquid Glass Curtain edge (100% AGSL, 0% idle GPU cost)
            Ios27CoverSheetGlassCurtain(
                liftPxProvider = curtainLiftPxProvider,
                rootWinXProvider = { rootWinX },
                rootWinYProvider = { rootWinY },
                rootHeightPxProvider = { rootHeightPx },
                useLightGlass = state.useLightGlass,
                modifier = Modifier.align(Alignment.BottomCenter),
            )

            // Bottom Lock Screen chrome riding smoothly upward & fading over 0.30..0.70 into Passcode
            Column(
                modifier =
                    Modifier.align(Alignment.BottomCenter)
                        .graphicsLayer {
                            translationY = -curtainLiftPxProvider() * 0.38f
                            alpha = contentFadeAlpha()
                        }
                        .padding(bottom = state.udfpsBottomInsetDp.coerceAtLeast(0f).dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                if (mediaState.hasMedia || state.hasActiveMedia) {
                    Ios27MediaPlatter(
                        mediaState = mediaState,
                        mediaInteractor = mediaInteractor,
                        useLightGlass = state.useLightGlass,
                    )
                }
                Ios27NotificationStack(
                    state = state,
                    onExpand = callbacks.onExpandNotifications,
                )
                Ios27BottomActions(
                    state = state,
                    callbacks = callbacks,
                    liftPxProvider = { curtainLiftPxProvider() * 0.38f },
                )
            }
        }
    }

    private companion object {
        const val BLUR_START: Float = 0.20f
        const val BLUR_END: Float = 0.40f
        const val CONTENT_FADE_START: Float = 0.30f
        const val CONTENT_FADE_END: Float = 0.70f
    }
}
