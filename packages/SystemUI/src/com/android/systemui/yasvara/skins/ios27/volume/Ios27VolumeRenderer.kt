/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.yasvara.skins.ios27.volume

import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Display
import android.view.Surface
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.android.systemui.plugins.VolumeDialogController
import com.android.systemui.res.R
import com.android.systemui.yasvara.skin.YasVolumeRenderer
import com.android.systemui.yasvara.skins.ios27.Ios27Fonts
import com.android.systemui.yasvara.skins.ios27.Ios27Haptics
import com.android.systemui.yasvara.skins.ios27.Ios27Symbol
import com.android.systemui.yasvara.skins.ios27.Ios27Tokens
import com.android.systemui.yasvara.skins.ios27.core.Ios27AgslShaderPool
import com.android.systemui.yasvara.skins.ios27.core.Ios27LiveBackdropCapture
import com.android.systemui.yasvara.skins.ios27.core.Ios27SpringSpec
import com.android.systemui.yasvara.skins.ios27.core.Ios27SpringValue
import com.android.systemui.yasvara.skins.ios27.core.rememberIos27LiveBackdropSnapshot
import com.android.systemui.yasvara.skins.ios27.drawIos27Symbol
import javax.inject.Inject
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.yasvara.clocks.Ios27ClockBackdrop

private enum class Ios27VolumeState {
    DEFAULT_EXPANDED,
    ULTRA_SLIM,
    TOUCH_WIDE,
}

// Exact baked `SBElasticHUDSettings` Landscape dimensions (`EXACT_LAYOUTS_AND_METRICS.md §3.1`)
private const val LANDSCAPE_EXPANDED_WIDTH_DP = 217.8f
private const val LANDSCAPE_EXPANDED_HEIGHT_DP = 33.4f
private const val LANDSCAPE_SLIM_WIDTH_DP = 248.1f
private const val LANDSCAPE_SLIM_HEIGHT_DP = 5.2f
private const val LANDSCAPE_TOUCH_WIDE_WIDTH_DP = 271.0f
private const val LANDSCAPE_TOUCH_WIDE_HEIGHT_DP = 38.6f

// Exact baked `SBElasticHUDSettings` timing, elasticity & glyph scaling (§3.2-3.3)
private const val IDLE_COLLAPSE_DELAY_MS = 1000L
private const val COMPACT_STRETCH_AMOUNT = 0.182f
private const val INTERACTING_STRETCH_AMOUNT = 0.105f
private const val RUBBER_BAND_COEFF = 0.55f
private const val PORTRAIT_TOUCH_WIDE_GLYPH_SCALE = 1.234f
private const val LANDSCAPE_TOUCH_WIDE_GLYPH_SCALE = 1.156f
private const val PORTRAIT_INK_FLIP_THRESHOLD = 0.135f
private const val LANDSCAPE_INK_FLIP_THRESHOLD = 0.085f
private val VOLUME_GLYPH_ON_DARK_GLASS = Color(0xD9FFFFFF)

/** Exact Apple `UIScrollView` rubber-band damping formula: `1 - 1 / (|x| * 0.55 + 1)`. */
private fun iosRubberBand(x: Float): Float {
    val ax = abs(x)
    if (ax <= 0f) return 0f
    val damped = 1f - 1f / (ax * RUBBER_BAND_COEFF + 1f)
    return if (x >= 0f) damped else -damped
}

/**
 * 100%-AGSL Zero-Lag 120 FPS Apple iOS 27.2.1 (`24B156`) 3-State Liquid Glass Volume HUD
 * (`@StringKey("ios27")`) backed by `SpringBoard::SBElasticHUDSettings`:
 * - **ZERO Compose recompositions, ZERO relayouts, ZERO `BackgroundBlurDrawable` lag/flicker:**
 *   - Fixed outer bounds (`64×182 dp` portrait / `276×44 dp` landscape); all 3-state morphing
 *     (`width`, `height`, `inset`, `appear`, `fill`, `overstretch`, `headerAlpha`, `iconAlpha`,
 *     `iconScale`, `inkFlip`) runs exclusively on pre-allocated zero-GC [Ios27SpringValue]
 *     (`Choreographer` RK4) read strictly inside `graphicsLayer` & `drawBehind`!
 *   - Touchable bounds IPC (`onTouchableBoundsChanged`) updates ONLY on discrete `hudState`/show
 *     transitions — NEVER at 120 Hz!
 * - **100% Standalone Full-AGSL `ControlSliderRecipe` (`maxLuminance = 0.80`):**
 *   - Draws exact continuous squircle (`k = 1.528665`), convex bevel refraction (`-0.30`), 9-tap
 *     creamy color bleed over [Ios27LiveBackdropCapture], `ringShadow = 0.40`, `darkSpecular = -0.30`,
 *     waterline meniscus shimmer, and dual-pole Fresnel specular rim directly in HWUI AGSL!
 * - **Hardware-aligned** to physical Volume Rocker in both Portrait & Landscape (`ROTATION_90` TOP,
 *   `ROTATION_270` BOTTOM).
 */
class Ios27VolumeRenderer @Inject constructor() : YasVolumeRenderer {

    @Composable
    override fun Render(
        controller: VolumeDialogController,
        visible: Boolean,
        onLeft: Boolean,
        onUserInteraction: () -> Unit,
        onOpenSettingsAndDismiss: () -> Unit,
        onDismissRequest: () -> Unit,
        onTouchableBoundsChanged: (Rect?) -> Unit,
        modifier: Modifier,
    ) {
        val context = LocalContext.current
        val view = LocalView.current
        val configuration = LocalConfiguration.current
        val density = LocalDensity.current
        val layoutDirection = LocalLayoutDirection.current
        val scope = rememberCoroutineScope()
        val mainHandler = remember { Handler(Looper.getMainLooper()) }

        val currentOnUserInteraction by rememberUpdatedState(onUserInteraction)
        val currentOnDismissRequest by rememberUpdatedState(onDismissRequest)
        val currentOnTouchableBoundsChanged by rememberUpdatedState(onTouchableBoundsChanged)
        val currentVisible by rememberUpdatedState(visible)

        val powerButtonCenterYPx =
            remember(context) {
                runCatching {
                        context.resources
                            .getDimensionPixelSize(
                                R.dimen.physical_power_button_center_screen_location_y
                            )
                            .toFloat()
                    }
                    .getOrDefault(0f)
            }

        var activeStream by remember { mutableIntStateOf(AudioManager.STREAM_MUSIC) }
        var minLevel by remember { mutableIntStateOf(0) }
        var maxLevel by remember { mutableIntStateOf(15) }
        var currentLevel by remember { mutableIntStateOf(7) }
        var isMuted by remember { mutableStateOf(false) }
        var hasInitialState by remember { mutableStateOf(false) }
        var isDragging by remember { mutableStateOf(false) }
        var hudState by remember { mutableStateOf(Ios27VolumeState.DEFAULT_EXPANDED) }
        // Start pressCount at 1 when freshly mounted visible so the VERY NEXT 2nd volume key press
        // immediately morphs State 1 Expanded -> State 2 Ultra-Slim (`ref/06_volume_hud.mp4`).
        var pressCount by remember { mutableIntStateOf(if (visible) 1 else 0) }
        var lastPressMs by remember { mutableStateOf(if (visible) SystemClock.uptimeMillis() else 0L) }

        val sliderHandle = remember {
            Ios27AgslShaderPool.createHandle(Ios27AgslShaderPool.ShaderKind.CONTROL_SLIDER)
        }
        val liveState = rememberIos27LiveBackdropSnapshot()

        // 100% Zero-GC Choreographer RK4 spring channels (ZERO animateFloatAsState recompositions!)
        val hudTick = remember { mutableIntStateOf(0) }
        val bumpHudTick: (Float) -> Unit = remember { { hudTick.intValue = hudTick.intValue + 1 } }
        val appearSpring = remember { Ios27SpringValue(0f, Ios27SpringSpec.HudPosition, bumpHudTick) }
        val fillSpring = remember { Ios27SpringValue(0.5f, Ios27SpringSpec.HudMorph, bumpHudTick) }
        val overstretchSpring = remember { Ios27SpringValue(0f, Ios27SpringSpec.HudMorph, bumpHudTick) }
        val widthSpring = remember {
            Ios27SpringValue(Ios27Tokens.VolumeExpandedWidth.value, Ios27SpringSpec.HudMorph, bumpHudTick)
        }
        val heightSpring = remember {
            Ios27SpringValue(Ios27Tokens.VolumeHeight.value, Ios27SpringSpec.HudMorph, bumpHudTick)
        }
        val insetSpring = remember {
            Ios27SpringValue(Ios27Tokens.VolumeLeadingMargin.value, Ios27SpringSpec.HudPosition, bumpHudTick)
        }
        val headerAlphaSpring = remember { Ios27SpringValue(0f, Ios27SpringSpec.HudMorph, bumpHudTick) }
        val iconAlphaSpring = remember { Ios27SpringValue(1f, Ios27SpringSpec.HudMorph, bumpHudTick) }
        val iconScaleSpring = remember { Ios27SpringValue(1f, Ios27SpringSpec.HudMorph, bumpHudTick) }
        val stretchCoeffSpring = remember {
            Ios27SpringValue(INTERACTING_STRETCH_AMOUNT, Ios27SpringSpec.HudMorph, bumpHudTick)
        }
        val dragGlowSpring = remember { Ios27SpringValue(0f, Ios27SpringSpec.PressDown, bumpHudTick) }

        var boundaryBounceJob by remember { mutableStateOf<Job?>(null) }

        DisposableEffect(Unit) {
            onDispose {
                appearSpring.cancel()
                fillSpring.cancel()
                overstretchSpring.cancel()
                widthSpring.cancel()
                heightSpring.cancel()
                insetSpring.cancel()
                headerAlphaSpring.cancel()
                iconAlphaSpring.cancel()
                iconScaleSpring.cancel()
                stretchCoeffSpring.cancel()
                dragGlowSpring.cancel()
            }
        }

        DisposableEffect(controller) {
            val cb =
                object : VolumeDialogController.Callbacks {
                    private fun registerKeyPress() {
                        val now = SystemClock.uptimeMillis()
                        if (now - lastPressMs < 60L) return
                        lastPressMs = now
                        pressCount++
                        if (hudState != Ios27VolumeState.TOUCH_WIDE) {
                            hudState =
                                if (pressCount >= 2) Ios27VolumeState.ULTRA_SLIM
                                else Ios27VolumeState.DEFAULT_EXPANDED
                        }
                    }

                    override fun onShowRequested(
                        reason: Int,
                        keyguardLocked: Boolean,
                        lockTaskModeState: Int,
                    ) {
                        if (!currentVisible) {
                            pressCount = 0
                            lastPressMs = 0L
                            if (!isDragging) {
                                hudState = Ios27VolumeState.DEFAULT_EXPANDED
                            }
                            registerKeyPress()
                        } else {
                            registerKeyPress()
                        }
                    }

                    override fun onDismissRequested(reason: Int) {
                        currentOnDismissRequest()
                    }

                    override fun onScreenOff() {
                        currentOnDismissRequest()
                    }

                    override fun onStateChanged(state: VolumeDialogController.State?) {
                        val s = state ?: return
                        val stream =
                            if (s.activeStream >= 0) s.activeStream
                            else AudioManager.STREAM_MUSIC
                        val ss = s.states?.get(stream) ?: return
                        val min = ss.levelMin
                        val max = ss.levelMax.coerceAtLeast(min + 1)
                        activeStream = stream
                        minLevel = min
                        maxLevel = max
                        currentLevel = ss.level
                        val computed =
                            if (ss.muted) {
                                0f
                            } else {
                                ((ss.level - min).toFloat() / (max - min).toFloat())
                                    .coerceIn(0f, 1f)
                            }
                        if (!isDragging) {
                            isMuted = ss.muted || ss.level <= min
                            if (!hasInitialState) {
                                hasInitialState = true
                                fillSpring.snapTo(computed)
                            } else {
                                fillSpring.animateTo(computed, Ios27SpringSpec.HudMorph)
                            }
                        }
                    }

                    override fun onLayoutDirectionChanged(layoutDirection: Int) {}
                    override fun onConfigurationChanged() {}
                    override fun onShowVibrateHint() {}
                    override fun onShowSilentHint() {}
                    override fun onShowSafetyWarning(flags: Int) {}
                    override fun onAccessibilityModeChanged(showA11yStream: Boolean?) {}
                    override fun onCaptionComponentStateChanged(
                        isComponentEnabled: Boolean?,
                        fromTooltip: Boolean?,
                    ) {}
                    override fun onCaptionEnabledStateChanged(
                        isEnabled: Boolean?,
                        checkBeforeSwitch: Boolean?,
                    ) {}
                    override fun onShowCsdWarning(csdWarning: Int, durationMs: Int) {}

                    override fun onVolumeChangedFromKey() {
                        currentOnUserInteraction()
                        registerKeyPress()
                        val levelAtKey = currentLevel
                        boundaryBounceJob?.cancel()
                        boundaryBounceJob =
                            scope.launch {
                                delay(20L)
                                if (!isDragging && currentLevel == levelAtKey) {
                                    val dir =
                                        when {
                                            currentLevel >= maxLevel -> 1f
                                            currentLevel <= minLevel -> -1f
                                            else -> 0f
                                        }
                                    if (dir != 0f) {
                                        Ios27Haptics.thud(view, scale = 0.55f)
                                        overstretchSpring.snapTo(iosRubberBand(0.75f * dir))
                                        overstretchSpring.animateTo(0f, Ios27SpringSpec.HudMorph)
                                    }
                                }
                            }
                    }
                }
            controller.addCallback(cb, mainHandler)
            controller.getState()
            onDispose {
                controller.removeCallback(cb)
                currentOnTouchableBoundsChanged(null)
            }
        }

        LaunchedEffect(visible) {
            if (visible) {
                Ios27LiveBackdropCapture.captureOnGestureStart(view, force = true)
                appearSpring.animateTo(1f, Ios27SpringSpec.HudPosition)
            } else {
                currentOnTouchableBoundsChanged(null)
                appearSpring.animateTo(0f, Ios27SpringSpec.VolumeDismiss)
                pressCount = 0
                lastPressMs = 0L
                if (!isDragging) {
                    hudState = Ios27VolumeState.DEFAULT_EXPANDED
                }
            }
        }

        LaunchedEffect(visible, isDragging) {
            dragGlowSpring.animateTo(
                if (isDragging) 1f else 0f,
                if (isDragging) Ios27SpringSpec.PressDown else Ios27SpringSpec.PressRelease,
            )
            if (visible && isDragging) {
                while (true) {
                    delay(IDLE_COLLAPSE_DELAY_MS)
                    currentOnUserInteraction()
                }
            }
        }

        LaunchedEffect(visible, hudState, pressCount) {
            if (visible && hudState == Ios27VolumeState.DEFAULT_EXPANDED) {
                delay(IDLE_COLLAPSE_DELAY_MS)
                hudState = Ios27VolumeState.ULTRA_SLIM
            }
        }

        BoxWithConstraints(modifier = modifier.fillMaxSize()) {
            val isLandscape = maxWidth > maxHeight
            val screenWidthPx = constraints.maxWidth.toFloat().coerceAtLeast(1f)
            val screenHeightPx = constraints.maxHeight.toFloat().coerceAtLeast(1f)
            val portraitHeightPx = maxOf(screenWidthPx, screenHeightPx)

            val displayRotation =
                remember(view, context, configuration.orientation, maxWidth, maxHeight) {
                    view.display?.rotation
                        ?: runCatching { context.display?.rotation }.getOrNull()
                        ?: runCatching {
                                context
                                    .getSystemService(DisplayManager::class.java)
                                    ?.getDisplay(Display.DEFAULT_DISPLAY)
                                    ?.rotation
                            }
                            .getOrNull()
                        ?: Surface.ROTATION_0
                }

            val rockerOffsetFromPowerPx = with(density) { 106.dp.toPx() }
            val rawVolumeCenterPx =
                if (powerButtonCenterYPx > 0f) {
                    powerButtonCenterYPx - rockerOffsetFromPowerPx
                } else {
                    -1f
                }
            val volumeButtonCenterPx =
                if (
                    rawVolumeCenterPx >= portraitHeightPx * 0.18f &&
                        rawVolumeCenterPx <= portraitHeightPx * 0.55f
                ) {
                    rawVolumeCenterPx
                } else {
                    portraitHeightPx * 0.29f
                }

            // Target discrete dimensions driven into zero-GC Choreographer springs (0 recompositions!)
            val targetWidthDp =
                if (isLandscape) {
                    when (hudState) {
                        Ios27VolumeState.ULTRA_SLIM -> LANDSCAPE_SLIM_WIDTH_DP
                        Ios27VolumeState.DEFAULT_EXPANDED -> LANDSCAPE_EXPANDED_WIDTH_DP
                        Ios27VolumeState.TOUCH_WIDE -> LANDSCAPE_TOUCH_WIDE_WIDTH_DP
                    }
                } else {
                    when (hudState) {
                        Ios27VolumeState.ULTRA_SLIM -> Ios27Tokens.VolumeCollapsedWidth.value
                        Ios27VolumeState.DEFAULT_EXPANDED -> Ios27Tokens.VolumeExpandedWidth.value
                        Ios27VolumeState.TOUCH_WIDE -> Ios27Tokens.VolumeTouchWideWidth.value
                    }
                }
            val targetHeightDp =
                if (isLandscape) {
                    when (hudState) {
                        Ios27VolumeState.ULTRA_SLIM -> LANDSCAPE_SLIM_HEIGHT_DP
                        Ios27VolumeState.DEFAULT_EXPANDED -> LANDSCAPE_EXPANDED_HEIGHT_DP
                        Ios27VolumeState.TOUCH_WIDE -> LANDSCAPE_TOUCH_WIDE_HEIGHT_DP
                    }
                } else {
                    when (hudState) {
                        Ios27VolumeState.ULTRA_SLIM -> Ios27Tokens.VolumeCollapsedHeight.value
                        Ios27VolumeState.DEFAULT_EXPANDED -> Ios27Tokens.VolumeHeight.value
                        Ios27VolumeState.TOUCH_WIDE -> Ios27Tokens.VolumeTouchWideHeight.value
                    }
                }
            val targetInsetDp =
                if (hudState == Ios27VolumeState.ULTRA_SLIM) {
                    Ios27Tokens.VolumeSlimLeadingMargin.value
                } else {
                    Ios27Tokens.VolumeLeadingMargin.value
                }

            LaunchedEffect(hudState, isLandscape) {
                widthSpring.animateTo(targetWidthDp, Ios27SpringSpec.HudMorph)
                heightSpring.animateTo(targetHeightDp, Ios27SpringSpec.HudMorph)
                insetSpring.animateTo(targetInsetDp, Ios27SpringSpec.HudPosition)
                headerAlphaSpring.animateTo(
                    if (hudState == Ios27VolumeState.TOUCH_WIDE) 1f else 0f,
                    Ios27SpringSpec.HudMorph,
                )
                iconAlphaSpring.animateTo(
                    if (hudState != Ios27VolumeState.ULTRA_SLIM) 1f else 0f,
                    Ios27SpringSpec.HudMorph,
                )
                iconScaleSpring.animateTo(
                    when (hudState) {
                        Ios27VolumeState.ULTRA_SLIM -> 0.55f
                        Ios27VolumeState.DEFAULT_EXPANDED -> 1.0f
                        Ios27VolumeState.TOUCH_WIDE ->
                            if (isLandscape) LANDSCAPE_TOUCH_WIDE_GLYPH_SCALE
                            else PORTRAIT_TOUCH_WIDE_GLYPH_SCALE
                    },
                    Ios27SpringSpec.HudMorph,
                )
                stretchCoeffSpring.animateTo(
                    if (hudState == Ios27VolumeState.ULTRA_SLIM) COMPACT_STRETCH_AMOUNT
                    else INTERACTING_STRETCH_AMOUNT,
                    Ios27SpringSpec.HudMorph,
                )
            }

            // Fixed outer touch/draw container (ZERO relayouts at 120 Hz!)
            val fixedBoxWidthDp = if (isLandscape) (LANDSCAPE_TOUCH_WIDE_WIDTH_DP + 12f).dp else 74.dp
            val fixedBoxHeightDp = if (isLandscape) (LANDSCAPE_TOUCH_WIDE_HEIGHT_DP + 16f).dp else 190.dp
            val fixedBoxWidthPx = with(density) { fixedBoxWidthDp.toPx() }
            val fixedBoxHeightPx = with(density) { fixedBoxHeightDp.toPx() }

            val pullDriftPx = with(density) { 18.dp.toPx() }
            val labelGapPx = with(density) { Ios27Tokens.VolumeLabelPadding.toPx() }
            val labelRevealOffsetPx = with(density) { 6.dp.toPx() }
            val labelEdgeClampPx = with(density) { 8.dp.toPx() }
            val slideTravelPx = with(density) { 42.dp.toPx() }

            val statusBarTopPx = WindowInsets.statusBars.getTop(density).toFloat()
            val cutoutLeftPx = WindowInsets.displayCutout.getLeft(density, layoutDirection).toFloat()
            val cutoutRightPx = WindowInsets.displayCutout.getRight(density, layoutDirection).toFloat()

            val landscapeBottomEdge = isLandscape && displayRotation == Surface.ROTATION_270
            val landscapeTopEdge = isLandscape && displayRotation == Surface.ROTATION_90
            val landscapeTabletFallback = isLandscape && !landscapeTopEdge && !landscapeBottomEdge

            val anchorAlignment: Alignment
            val anchorOffsetX: Int
            val anchorOffsetY: Int
            val boxLeftPx: Float
            val boxTopPx: Float
            val slideOffsetXPx: Float
            val slideOffsetYPx: Float

            if (!isLandscape) {
                val minTopPx =
                    statusBarTopPx + with(density) { (Ios27Tokens.VolumeLabelPadding + 24.dp).toPx() }
                val maxTopPx =
                    (screenHeightPx - fixedBoxHeightPx - with(density) { 12.dp.toPx() })
                        .coerceAtLeast(minTopPx)
                val clampedTopPx =
                    (volumeButtonCenterPx - fixedBoxHeightPx * 0.5f).coerceIn(minTopPx, maxTopPx)
                anchorAlignment = if (onLeft) Alignment.TopStart else Alignment.TopEnd
                anchorOffsetX = 0
                anchorOffsetY = clampedTopPx.roundToInt()
                boxLeftPx = if (onLeft) 0f else (screenWidthPx - fixedBoxWidthPx)
                boxTopPx = clampedTopPx
                slideOffsetXPx = if (onLeft) -slideTravelPx else slideTravelPx
                slideOffsetYPx = 0f
            } else {
                val minEdgeX = maxOf(cutoutLeftPx, with(density) { 12.dp.toPx() })
                val maxEdgeX =
                    (screenWidthPx - fixedBoxWidthPx - maxOf(cutoutRightPx, with(density) { 12.dp.toPx() }))
                        .coerceAtLeast(minEdgeX)
                if (landscapeTabletFallback) {
                    anchorAlignment = Alignment.TopCenter
                    anchorOffsetX = 0
                    anchorOffsetY = 0
                    boxLeftPx = (screenWidthPx - fixedBoxWidthPx) * 0.5f
                    boxTopPx = 0f
                    slideOffsetXPx = 0f
                    slideOffsetYPx = -slideTravelPx
                } else if (landscapeTopEdge) {
                    val clampedLeftPx =
                        (volumeButtonCenterPx - fixedBoxWidthPx * 0.5f).coerceIn(minEdgeX, maxEdgeX)
                    anchorAlignment = Alignment.TopStart
                    anchorOffsetX = clampedLeftPx.roundToInt()
                    anchorOffsetY = 0
                    boxLeftPx = clampedLeftPx
                    boxTopPx = 0f
                    slideOffsetXPx = 0f
                    slideOffsetYPx = -slideTravelPx
                } else {
                    val mirroredCenterX = screenWidthPx - volumeButtonCenterPx
                    val clampedLeftPx =
                        (mirroredCenterX - fixedBoxWidthPx * 0.5f).coerceIn(minEdgeX, maxEdgeX)
                    anchorAlignment = Alignment.BottomStart
                    anchorOffsetX = clampedLeftPx.roundToInt()
                    anchorOffsetY = 0
                    boxLeftPx = clampedLeftPx
                    boxTopPx = screenHeightPx - fixedBoxHeightPx
                    slideOffsetXPx = 0f
                    slideOffsetYPx = slideTravelPx
                }
            }

            // Update touchable window rect ONLY on discrete state/visibility changes (0 IPC churn!)
            LaunchedEffect(visible, hudState, isLandscape, onLeft, boxLeftPx, boxTopPx) {
                if (!visible) {
                    currentOnTouchableBoundsChanged(null)
                    return@LaunchedEffect
                }
                val tW = with(density) { targetWidthDp.dp.toPx() }
                val tH = with(density) { targetHeightDp.dp.toPx() }
                val tIn = with(density) { targetInsetDp.dp.toPx() }
                val pad = with(density) { 12.dp.toPx() }
                val rect =
                    if (!isLandscape) {
                        val l = if (onLeft) tIn else (screenWidthPx - tIn - tW)
                        val t = boxTopPx + (fixedBoxHeightPx - tH) * 0.5f
                        Rect(
                            (l - pad).toInt().coerceAtLeast(0),
                            (t - pad).toInt().coerceAtLeast(0),
                            (l + tW + pad).toInt().coerceAtMost(screenWidthPx.toInt()),
                            (t + tH + pad).toInt().coerceAtMost(screenHeightPx.toInt()),
                        )
                    } else {
                        val l = boxLeftPx + (fixedBoxWidthPx - tW) * 0.5f
                        val t = if (landscapeBottomEdge) (screenHeightPx - tIn - tH) else tIn
                        Rect(
                            (l - pad).toInt().coerceAtLeast(0),
                            (t - pad).toInt().coerceAtLeast(0),
                            (l + tW + pad).toInt().coerceAtMost(screenWidthPx.toInt()),
                            (t + tH + pad).toInt().coerceAtMost(screenHeightPx.toInt()),
                        )
                    }
                currentOnTouchableBoundsChanged(rect)
            }

            // Floating "Volume" header (State 3 Touch-Wide) purely in graphicsLayer
            Text(
                text = "Volume",
                maxLines = 1,
                style =
                    TextStyle(
                        color = Color.White,
                        fontFamily = Ios27Fonts.sfuiSemiBold,
                        fontSize = 14.sp,
                        shadow =
                            Shadow(
                                color = Color(0x66000000),
                                offset = Offset(0f, 1f),
                                blurRadius = 6f,
                            ),
                    ),
                modifier =
                    Modifier.align(Alignment.TopStart)
                        .graphicsLayer {
                            hudTick.intValue
                            val appear = appearSpring.value.coerceIn(0f, 1f)
                            val hAlpha = headerAlphaSpring.value.coerceIn(0f, 1f)
                            val s = overstretchSpring.value
                            val mag = abs(s)
                            val stretchCoeff = stretchCoeffSpring.value
                            val curW = widthSpring.value.coerceAtLeast(4.5f) * density.density
                            val curH = heightSpring.value.coerceAtLeast(4.5f) * density.density
                            val curIn = insetSpring.value.coerceAtLeast(0f) * density.density
                            alpha = appear * hAlpha

                            if (!isLandscape) {
                                val pLeft = if (onLeft) curIn else (screenWidthPx - curIn - curW)
                                val pTop = boxTopPx + (fixedBoxHeightPx - curH) * 0.5f
                                val pCenterX = pLeft + curW * 0.5f
                                val topStretchDelta =
                                    if (s >= 0f) -(curH * mag * stretchCoeff + s * pullDriftPx)
                                    else -s * pullDriftPx
                                val maxX =
                                    (screenWidthPx - size.width - labelEdgeClampPx)
                                        .coerceAtLeast(labelEdgeClampPx)
                                translationX =
                                    (pCenterX - size.width * 0.5f)
                                        .coerceIn(labelEdgeClampPx, maxX) +
                                        (1f - appear) * slideOffsetXPx
                                translationY =
                                    (pTop - labelGapPx - size.height) +
                                        topStretchDelta +
                                        (1f - hAlpha) * labelRevealOffsetPx
                            } else {
                                val pLeft = boxLeftPx + (fixedBoxWidthPx - curW) * 0.5f
                                val pTop = if (landscapeBottomEdge) (screenHeightPx - curIn - curH) else curIn
                                val pCenterX = pLeft + curW * 0.5f
                                val stretchCenterDeltaX =
                                    if (s >= 0f) curW * mag * stretchCoeff * 0.5f + s * pullDriftPx
                                    else -(curW * mag * stretchCoeff * 0.5f) + s * pullDriftPx
                                val maxX =
                                    (screenWidthPx - size.width - labelEdgeClampPx)
                                        .coerceAtLeast(labelEdgeClampPx)
                                translationX =
                                    (pCenterX - size.width * 0.5f + stretchCenterDeltaX)
                                        .coerceIn(labelEdgeClampPx, maxX)
                                translationY =
                                    if (landscapeBottomEdge) {
                                        (pTop - labelGapPx - size.height) +
                                            (1f - appear) * slideOffsetYPx +
                                            (1f - hAlpha) * labelRevealOffsetPx
                                    } else {
                                        (pTop + curH + labelGapPx) +
                                            (1f - appear) * slideOffsetYPx -
                                            (1f - hAlpha) * labelRevealOffsetPx
                                    }
                            }
                        },
            )

            // Fixed-size zero-relayout 100% Standalone AGSL `ControlSliderRecipe` capsule
            var hostWinX = remember { 0f }
            var hostWinY = remember { 0f }
            val inkFlipThreshold =
                if (isLandscape) LANDSCAPE_INK_FLIP_THRESHOLD else PORTRAIT_INK_FLIP_THRESHOLD

            Box(
                modifier =
                    Modifier.align(anchorAlignment)
                        .offset { IntOffset(anchorOffsetX, anchorOffsetY) }
                        .size(width = fixedBoxWidthDp, height = fixedBoxHeightDp)
                        .onGloballyPositioned { coords ->
                            if (coords.isAttached) {
                                val p = coords.positionInWindow()
                                hostWinX = p.x
                                hostWinY = p.y
                            }
                        }
                        .pointerInput(controller, isLandscape) {
                            awaitEachGesture {
                                val down = awaitFirstDown(requireUnconsumed = false)
                                if (!currentVisible) return@awaitEachGesture
                                down.consume()
                                isDragging = true
                                hudState = Ios27VolumeState.TOUCH_WIDE
                                var dragVirtualFraction = fillSpring.value.coerceIn(0f, 1f)
                                var lastSentLevel = -1
                                boundaryBounceJob?.cancel()
                                currentOnUserInteraction()
                                try {
                                    var pointerId = down.id
                                    while (true) {
                                        val event = awaitPointerEvent()
                                        val change =
                                            event.changes.firstOrNull { it.id == pointerId }
                                                ?: event.changes.firstOrNull()
                                                ?: break
                                        pointerId = change.id
                                        if (!change.pressed) {
                                            change.consume()
                                            break
                                        }
                                        val deltaPx =
                                            if (isLandscape) change.positionChange().x
                                            else -change.positionChange().y
                                        if (deltaPx != 0f) {
                                            change.consume()
                                            val axisSpan =
                                                ((if (isLandscape) widthSpring.value else heightSpring.value) *
                                                        density.density)
                                                    .coerceAtLeast(48f)
                                            dragVirtualFraction =
                                                (dragVirtualFraction + deltaPx / axisSpan)
                                                    .coerceIn(-2.0f, 3.0f)
                                            val excess =
                                                when {
                                                    dragVirtualFraction > 1f -> dragVirtualFraction - 1f
                                                    dragVirtualFraction < 0f -> dragVirtualFraction
                                                    else -> 0f
                                                }
                                            val clamped = dragVirtualFraction.coerceIn(0f, 1f)
                                            val prevFill = fillSpring.value
                                            if ((clamped == 0f || clamped == 1f) &&
                                                prevFill > 0f &&
                                                prevFill < 1f
                                            ) {
                                                Ios27Haptics.thud(view, scale = 0.55f)
                                            }
                                            isMuted = clamped <= 0.005f
                                            fillSpring.snapTo(clamped)
                                            overstretchSpring.trackPointer(
                                                iosRubberBand(excess),
                                                SystemClock.elapsedRealtimeNanos(),
                                            )
                                            val level =
                                                (minLevel + (maxLevel - minLevel) * clamped)
                                                    .roundToInt()
                                                    .coerceIn(minLevel, maxLevel)
                                            if (level != lastSentLevel) {
                                                lastSentLevel = level
                                                controller.setStreamVolume(activeStream, level, false)
                                            }
                                            currentOnUserInteraction()
                                        }
                                    }
                                } finally {
                                    isDragging = false
                                    overstretchSpring.animateTo(0f, Ios27SpringSpec.HudMorph)
                                    hudState = Ios27VolumeState.DEFAULT_EXPANDED
                                    currentOnUserInteraction()
                                }
                            }
                        }
                        .graphicsLayer {
                            hudTick.intValue
                            val appear = appearSpring.value.coerceIn(0f, 1f)
                            val s = overstretchSpring.value
                            val mag = abs(s)
                            val stretchCoeff = stretchCoeffSpring.value
                            alpha = appear
                            if (!isLandscape) {
                                translationX = (1f - appear) * slideOffsetXPx
                                transformOrigin = TransformOrigin(0.5f, if (s >= 0f) 1f else 0f)
                                scaleY = 1f + mag * stretchCoeff
                                scaleX = 1f - mag * (stretchCoeff * 0.5f)
                                translationY = -s * pullDriftPx
                            } else {
                                translationY = (1f - appear) * slideOffsetYPx
                                transformOrigin = TransformOrigin(if (s >= 0f) 0f else 1f, 0.5f)
                                scaleX = 1f + mag * stretchCoeff
                                scaleY = 1f - mag * (stretchCoeff * 0.5f)
                                translationX = s * pullDriftPx
                            }
                        }
                        .drawBehind {
                            hudTick.intValue
                            val appear = appearSpring.value.coerceIn(0f, 1f)
                            if (appear <= 0.004f) return@drawBehind

                            val curW = (widthSpring.value.coerceAtLeast(4.5f) * density.density)
                                .coerceAtMost(size.width)
                            val curH = (heightSpring.value.coerceAtLeast(4.5f) * density.density)
                                .coerceAtMost(size.height)
                            val curInset = insetSpring.value.coerceAtLeast(0f) * density.density
                            val curR = minOf(curW, curH) * 0.5f
                            val bevelPx = (minOf(curW, curH) * 0.28f).coerceIn(4f, 52f)

                            // Local origin inside the fixed outer container hugging the exact bezel
                            val localX =
                                if (!isLandscape) {
                                    if (onLeft) curInset else (size.width - curInset - curW)
                                } else {
                                    (size.width - curW) * 0.5f
                                }
                            val localY =
                                if (!isLandscape) {
                                    (size.height - curH) * 0.5f
                                } else if (landscapeBottomEdge) {
                                    size.height - curInset - curH
                                } else {
                                    curInset
                                }

                            val frac = fillSpring.value.coerceIn(0f, 1f)
                            val wallSnap = Ios27ClockBackdrop.snapshot?.takeIf { !it.bitmap.isRecycled }
                            val liveSnap = liveState.value?.takeIf { it.isValid }
                            val binding =
                                Ios27LiveBackdropCapture.resolveBackdrop(
                                    out = sliderHandle.liveBinding,
                                    preferLiveDisplay = true,
                                    wallpaperSnapshot = wallSnap,
                                    liveSnapshot = liveSnap,
                                )

                            // 100% Standalone Full-AGSL `ControlSliderRecipe` (`kacaPaired = 0`!)
                            // -> full convex lens refraction, 9-tap color bleed, ringShadow 0.40,
                            // darkSpecular -0.30, maxLuminance 0.80, waterline gleam, Fresnel rim!
                            sliderHandle.setShader("uBackdrop", binding.shader)
                            sliderHandle.setFloat4("uBounds", curW, curH, curR, bevelPx)
                            sliderHandle.setFloat4(
                                "uMap",
                                (hostWinX + localX) * binding.scaleX,
                                (hostWinY + localY) * binding.scaleY,
                                binding.scaleX,
                                binding.scaleY,
                            )
                            sliderHandle.setFloat4(
                                "uSlider",
                                frac,
                                0.80f, // Exact baked DesignLibrary volumeSlider maxLuminance = 0.80
                                0f,
                                0f,    // Standalone = 0 -> FULL AGSL ControlSliderRecipe track + fill!
                            )
                            sliderHandle.setFloat4(
                                "uParams",
                                1f,
                                dragGlowSpring.value.coerceIn(0f, 1f),
                                overstretchSpring.value.coerceIn(-1f, 1f),
                                if (isLandscape) 1f else 0f,
                            )

                            drawIntoCanvas { canvas ->
                                val nc = canvas.nativeCanvas
                                nc.save()
                                nc.translate(localX, localY)
                                nc.drawRect(0f, 0f, curW, curH, sliderHandle.paint)
                                nc.restore()
                            }

                            // Baked Apple SF Symbol speaker glyph drawn in-place (0 recompositions!)
                            val glyphAlpha = iconAlphaSpring.value.coerceIn(0f, 1f)
                            if (glyphAlpha > 0.01f) {
                                val glyphBasePx = (if (isLandscape) 20f else 25f) * density.density
                                val gScale = iconScaleSpring.value.coerceAtLeast(0.01f)
                                val glyphPx = glyphBasePx * gScale
                                val gPad = 8f * density.density
                                val gx =
                                    if (isLandscape) localX + gPad
                                    else localX + (curW - glyphPx) * 0.5f
                                val gy =
                                    if (isLandscape) localY + (curH - glyphPx) * 0.5f
                                    else localY + curH - gPad - glyphPx
                                val inkT =
                                    ((frac - (inkFlipThreshold - 0.03f)) / 0.06f).coerceIn(0f, 1f)
                                val glyphColor =
                                    lerp(VOLUME_GLYPH_ON_DARK_GLASS, Ios27Tokens.VolumeGlyphOnWhite, inkT)
                                        .copy(alpha = glyphAlpha * (0.85f + 0.15f * inkT))
                                val symbol =
                                    when {
                                        isMuted || frac <= 0.005f -> Ios27Symbol.SPEAKER_SLASH_FILL
                                        frac <= 0.08f -> Ios27Symbol.SPEAKER_FILL
                                        frac <= 0.35f -> Ios27Symbol.SPEAKER_WAVE_1_FILL
                                        frac <= 0.68f -> Ios27Symbol.SPEAKER_WAVE_2_FILL
                                        else -> Ios27Symbol.SPEAKER_WAVE_3_FILL
                                    }
                                drawIos27Symbol(
                                    symbol = symbol,
                                    color = glyphColor,
                                    topLeft = Offset(gx, gy),
                                    glyphSize = glyphPx,
                                )
                            }
                        },
            )
        }
    }
}
