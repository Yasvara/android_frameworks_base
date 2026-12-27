/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.yasvara.skins.ios27.qs

import android.graphics.RectF
import android.media.AudioManager
import android.service.quicksettings.Tile
import androidx.activity.compose.BackHandler
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitVerticalTouchSlopOrCancellation
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.systemGestureExclusion
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventTimeoutCancellationException
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.android.systemui.brightness.domain.model.GammaBrightness
import com.android.systemui.brightness.ui.viewmodel.BrightnessSliderViewModel
import com.android.systemui.brightness.ui.viewmodel.Drag
import com.android.systemui.qs.panels.ui.viewmodel.TileViewModel
import com.android.systemui.qs.panels.ui.viewmodel.toUiState
import com.android.systemui.yasvara.qs.YasGestureArbiter
import com.android.systemui.yasvara.qs.engine.YasQsKeyguardGuard
import com.android.systemui.yasvara.qs.hyperos4.YasControlCenterVolumeInteractor
import com.android.systemui.yasvara.qs.hyperos4.YasVolumeUiState
import com.android.systemui.yasvara.qs.yasGlassRegion
import com.android.systemui.yasvara.skins.ios27.Ios27Fonts
import com.android.systemui.yasvara.skins.ios27.Ios27GlassSurface
import com.android.systemui.yasvara.skins.ios27.Ios27Symbol
import com.android.systemui.yasvara.skins.ios27.Ios27SymbolIcon
import com.android.systemui.yasvara.skins.ios27.Ios27Tokens
import com.android.systemui.yasvara.skins.ios27.core.Ios27AgslShaderPool
import com.android.systemui.yasvara.skins.ios27.core.Ios27LiveBackdropCapture
import com.android.systemui.yasvara.skins.ios27.core.Ios27SpringEngine
import com.android.systemui.yasvara.skins.ios27.core.Ios27SpringSpec
import com.android.systemui.yasvara.skins.ios27.core.Ios27SpringValue
import com.android.systemui.yasvara.skins.ios27.core.ios27AgslControlCenterTile
import com.android.systemui.yasvara.skins.ios27.core.ios27AgslControlSlider
import com.android.systemui.yasvara.skins.ios27.core.ios27AgslDetailBackdrop
import com.android.systemui.yasvara.skins.ios27.core.rememberIos27LiveBackdropSnapshot
import com.android.systemui.yasvara.skins.ios27.drawIos27Symbol
import com.android.systemui.yasvara.skins.ios27.lockscreen.Ios27TorchBeamRenderer
import com.android.systemui.yasvara.theme.YasKacaState
import com.android.systemui.yasvara.ui.yasSpringScaleLayer
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sign
import kotlinx.coroutines.launch

private val Ios27SliderLightGlyphTint = Color(0xF2FFFFFF)
private val Ios27BrightnessYellowTint = Color(0xFFF5C000)
private val Ios27BrightnessDarkYellowTint = Color(0xFFFFD60A)
private val Ios27DetailCapsuleWidth = Ios27Tokens.CcExpandedSliderWidth // 140.7 dp (135 pt)
private val Ios27DetailCapsuleHeight = Ios27Tokens.CcExpandedSliderHeight // 375.0 dp (360 pt)
private val Ios27DetailCapsuleCorner = Ios27Tokens.CcExpandedSliderWidth / 2 // 70.35 dp full capsule
private val Ios27DetailActionSize = 60.dp
private val Ios27SliderGlyphBottomInset = 15.2.dp // 14.6 pt (EXACT_LAYOUTS_AND_METRICS.md §1.6)
private const val Ios27GlyphFlipThreshold = 0.16f // White on dark glass below 16%, vibrant tint when covered by white fill (05_cc_interactions.mp4)
private const val Ios27MaxOverstretchScale = 0.05f // ControlCenterUI 0x2265aabd4 (±5%)
private const val Ios27RubberBandConstant = 0.55f
private const val Ios27RubberBandMaxOver = 0.45f

/**
 * Apple iOS rubber-band damping (`CCUIStretchParameters` / `UIScrollView` formula):
 * maps unbounded over-drag `over` beyond `[0f, 1f]` into a smooth asymptotic stretch in `[-1f, 1f]`.
 */
private fun ios27RubberBand(over: Float): Float {
    if (over == 0f) return 0f
    val x = abs(over)
    val d = Ios27RubberBandMaxOver
    val c = Ios27RubberBandConstant
    val banded = (1f - (1f / ((x * c / d) + 1f))) * d
    return sign(over) * (banded / d).coerceIn(0f, 1f)
}

/**
 * 1:1 Apple iOS 27.2.1 (`24B156`) Control Center Vertical Brightness Capsule (`70.2 × 155.9 dp`,
 * `r = 35.1 dp`, `EXACT_LAYOUTS_AND_METRICS.md §1.6`):
 * - Drives native [BrightnessSliderViewModel] gamma drag (`Drag.Dragging` / `Drag.Stopped`).
 * - Borderless live Liquid Glass (`Ios27GlassSurface`) + frosted translucent white fill
 *   (`Ios27Tokens.SliderFillWhite`, ~87% alpha) + zero-recomposition baked `SUN_MAX_FILL` glyph
 *   positioned `15.2 dp` above capsule bottom (`28 dp` size) scaling `0.86f + 0.16f * frac` with
 *   gentle `±12°` rotation.
 * - Supports vertical scrub with exact `±5%` rubber-band overstretch at `0%` & `100%` and
 *   long-press to launch [Ios27CcBrightnessDetailOverlay].
 */
@Composable
fun Ios27CcBrightnessSlider(
    brightnessViewModel: BrightnessSliderViewModel,
    editMode: Boolean,
    onLongPressDetail: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()

    // Zero-recomposition provider: reads currentBrightness strictly inside snapshotFlow when idle,
    // NEVER in the Composable body, so dragging Brightness triggers 0 recompositions at 120 Hz!
    val externalFractionProvider: () -> Float = remember(brightnessViewModel) {
        {
            val minGamma = brightnessViewModel.minBrightness.value
            val maxGamma = brightnessViewModel.maxBrightness.value.coerceAtLeast(minGamma + 1)
            val currentGamma = brightnessViewModel.currentBrightness.value
            if (currentGamma < 0) {
                0.5f
            } else {
                ((currentGamma - minGamma).toFloat() / (maxGamma - minGamma).toFloat())
                    .coerceIn(0f, 1f)
            }
        }
    }

    fun dispatchBrightness(f: Float, stopped: Boolean) {
        val minGamma = brightnessViewModel.minBrightness.value
        val maxGamma = brightnessViewModel.maxBrightness.value.coerceAtLeast(minGamma + 1)
        val gamma =
            (minGamma + (maxGamma - minGamma) * f).roundToInt().coerceIn(minGamma, maxGamma)
        scope.launch {
            brightnessViewModel.onDrag(
                if (stopped) {
                    Drag.Stopped(GammaBrightness(gamma))
                } else {
                    Drag.Dragging(GammaBrightness(gamma))
                }
            )
        }
    }

    Ios27VerticalGlassCapsule(
        fraction = 0.5f,
        fractionProvider = externalFractionProvider,
        width = null,
        height = null,
        cornerRadius = Ios27Tokens.CcSliderWidth / 2,
        sliderId = "ios27_cc_brightness",
        contentDescription = "Display brightness",
        interactive = !editMode,
        onValueChange = { f -> dispatchBrightness(f, stopped = false) },
        onValueChangeFinished = { f -> dispatchBrightness(f, stopped = true) },
        onLongPressDetail = if (editMode) null else onLongPressDetail,
        modifier = modifier,
        glyphContent = { fracProvider ->
            Ios27BrightnessSunGlyph(
                fractionProvider = fracProvider,
                dynamicTint = true,
                modifier = Modifier.size(28.dp),
            )
        },
    )
}

/**
 * 1:1 Apple iOS 27.2.1 (`24B156`) Control Center Vertical Volume Capsule (`70.2 × 155.9 dp`,
 * `r = 35.1 dp`, `EXACT_LAYOUTS_AND_METRICS.md §1.6`):
 * - Drives [YasControlCenterVolumeInteractor] `STREAM_MUSIC` volume directly with **0 Compose
 *   recompositions during finger drag** (collects `volumeInteractor.state` into a draw-phase
 *   holder instead of recomposing the slider tree per volume step).
 */
@Composable
fun Ios27CcVolumeSlider(
    volumeInteractor: YasControlCenterVolumeInteractor,
    editMode: Boolean,
    onLongPressDetail: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val latestState = remember { mutableStateOf(YasVolumeUiState()) }
    LaunchedEffect(volumeInteractor) {
        volumeInteractor.state.collect { st -> latestState.value = st }
    }
    val externalFractionProvider: () -> Float = remember {
        {
            val st = latestState.value
            if (st.musicMuted) 0f else st.musicFraction
        }
    }

    Ios27VerticalGlassCapsule(
        fraction = 0.5f,
        fractionProvider = externalFractionProvider,
        width = null,
        height = null,
        cornerRadius = Ios27Tokens.CcSliderWidth / 2,
        sliderId = "ios27_cc_volume",
        contentDescription = "Media volume",
        interactive = !editMode,
        onValueChange = { f ->
            val st = latestState.value
            volumeInteractor.setStreamFraction(
                AudioManager.STREAM_MUSIC,
                f,
                st.musicMin,
                st.musicMax,
            )
        },
        onValueChangeFinished = { f ->
            val st = latestState.value
            volumeInteractor.setStreamFraction(
                AudioManager.STREAM_MUSIC,
                f,
                st.musicMin,
                st.musicMax,
            )
        },
        onLongPressDetail = if (editMode) null else onLongPressDetail,
        modifier = modifier,
        glyphContent = { fracProvider ->
            Ios27VolumeSpeakerGlyph(
                fractionProvider = fracProvider,
                muted = false,
                mutedProvider = { latestState.value.musicMuted },
                dynamicTint = true,
                modifier = Modifier.size(28.dp),
            )
        },
    )
}

/**
 * 1:1 Apple iOS 27.2.1 Brightness Long-Press Detail Platter (`ref/05_cc_brightness_detail.png`):
 * - Full-screen dimmed backdrop (`clickable { onDismiss() }`) with smooth spring entrance/exit.
 * - Top floating `Ios27Symbol.SUN_MAX_FILL` (`38 dp`) above a perfect full-capsule Liquid Glass
 *   slider (`140.7 × 375.0 dp`, `r = 70.35 dp`, scaling cleanly in landscape when
 *   `maxHeight < 520 dp`).
 * - Bottom row of 3 borderless `Ios27GlassSurface` toggles: **Dark Mode** (`APPEARANCE_DARKMODE`),
 *   **Night Shift** (`NIGHTSHIFT`), and **Auto Brightness** (`TRUETONE`), styled with
 *   `Ios27Fonts.sfuiSemiBold` / `sfuiRegular`.
 */
@Composable
fun Ios27CcBrightnessDetailOverlay(
    brightnessViewModel: BrightnessSliderViewModel,
    tiles: List<TileViewModel>,
    onDismiss: () -> Unit,
    sourceRect: Rect? = null,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    val resources = LocalResources.current
    val density = LocalDensity.current

    val minGamma = brightnessViewModel.minBrightness.value
    val maxGamma = brightnessViewModel.maxBrightness.value.coerceAtLeast(minGamma + 1)
    val currentGamma = brightnessViewModel.currentBrightness.value
    val brightnessFraction =
        if (currentGamma < 0) {
            0.5f
        } else {
            ((currentGamma - minGamma).toFloat() / (maxGamma - minGamma).toFloat()).coerceIn(0f, 1f)
        }
    val autoBrightnessOn = brightnessViewModel.autoMode

    var liveFraction by remember { mutableFloatStateOf(brightnessFraction) }
    LaunchedEffect(brightnessFraction) { liveFraction = brightnessFraction }

    val darkTile =
        remember(tiles) { tiles.firstOrNull { it.spec.spec.equals("dark", ignoreCase = true) } }
    val nightTile =
        remember(tiles) { tiles.firstOrNull { it.spec.spec.equals("night", ignoreCase = true) } }

    val darkActive by
        produceState(darkTile?.currentState?.state == Tile.STATE_ACTIVE, darkTile, resources) {
            val tile = darkTile ?: return@produceState
            tile.state.collect { value = it.toUiState(resources).visualState == Tile.STATE_ACTIVE }
        }
    val nightActive by
        produceState(nightTile?.currentState?.state == Tile.STATE_ACTIVE, nightTile, resources) {
            val tile = nightTile ?: return@produceState
            tile.state.collect { value = it.toUiState(resources).visualState == Tile.STATE_ACTIVE }
        }

    val reveal = remember { Animatable(0f) }
    var dismissing by remember { mutableStateOf(false) }
    val openedAtMs = remember { android.os.SystemClock.uptimeMillis() }

    LaunchedEffect(Unit) { reveal.animateTo(1f, Ios27Tokens.HudSpring) }

    fun triggerDismiss() {
        if (dismissing) return
        if (android.os.SystemClock.uptimeMillis() - openedAtMs < 280L) return
        dismissing = true
        scope.launch {
            reveal.animateTo(0f, Ios27Tokens.PressDownSpring)
            onDismiss()
        }
    }

    DisposableEffect(Unit) {
        YasQsKeyguardGuard.setSecondarySheetOpen(true)
        onDispose { YasQsKeyguardGuard.setSecondarySheetOpen(false) }
    }
    BackHandler(enabled = true) { triggerDismiss() }

    fun dispatchBrightness(f: Float, stopped: Boolean) {
        liveFraction = f
        val gamma =
            (minGamma + (maxGamma - minGamma) * f).roundToInt().coerceIn(minGamma, maxGamma)
        scope.launch {
            brightnessViewModel.onDrag(
                if (stopped) {
                    Drag.Stopped(GammaBrightness(gamma))
                } else {
                    Drag.Dragging(GammaBrightness(gamma))
                }
            )
        }
    }

    BoxWithConstraints(
        modifier = modifier.fillMaxSize(),
        contentAlignment = Alignment.Center,
    ) {
        val isCompactHeight = maxHeight < 520.dp
        val capsuleHeight =
            if (isCompactHeight) {
                minOf(Ios27DetailCapsuleHeight, (maxHeight - 170.dp).coerceAtLeast(140.dp))
            } else {
                Ios27DetailCapsuleHeight
            }
        val topIconSize = if (isCompactHeight) 32.dp else 38.dp
        val topSpacer = if (isCompactHeight) 14.dp else 34.dp
        val bottomSpacer = if (isCompactHeight) 16.dp else 44.dp
        val toggleCircleSize = if (isCompactHeight) 52.dp else Ios27DetailActionSize
        val rootCenterX = with(density) { (maxWidth * 0.5f).toPx() }
        val rootCenterY = with(density) { (maxHeight * 0.5f).toPx() }
        val targetW = with(density) { Ios27DetailCapsuleWidth.toPx() }.coerceAtLeast(1f)
        val targetH = with(density) { capsuleHeight.toPx() }.coerceAtLeast(1f)

        // Pure translucent dim veil (NEVER opaque PASSCODE_BACKDROP that would erase live Kaca
        // ARCH_IOS27_GLASS behind the Brightness/Volume capsule!)
        Box(
            modifier =
                Modifier.fillMaxSize()
                    .graphicsLayer { alpha = reveal.value.coerceIn(0f, 1f) * 0.22f }
                    .background(Color.Black)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = { triggerDismiss() },
                    ),
        )

        Column(
            modifier =
                Modifier.fillMaxWidth()
                    .padding(horizontal = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            // Floating baked SUN_MAX_FILL icon centered above the tall full-capsule slider
            Ios27BrightnessSunGlyph(
                fractionProvider = { liveFraction },
                dynamicTint = false,
                fixedTint = Ios27SliderLightGlyphTint,
                modifier =
                    Modifier.size(topIconSize)
                        .graphicsLayer {
                            val p = reveal.value.coerceIn(0f, 1f)
                            alpha = ((p - 0.25f) / 0.75f).coerceIn(0f, 1f)
                            translationY = (1f - p) * 24f
                        },
            )

            Spacer(modifier = Modifier.height(topSpacer))

            // Tall Liquid Glass Brightness Full Capsule (140.7 × 375.0 dp, r = 70.35 dp)
            // Morphs spatially from its exact Col 3 Control Center Rect into screen center!
            Box(
                modifier =
                    Modifier.graphicsLayer {
                            val p = reveal.value.coerceIn(0f, 1.06f)
                            val inv = 1f - p
                            if (sourceRect != null && sourceRect.width > 1f && sourceRect.height > 1f) {
                                val fromCx = sourceRect.center.x - rootCenterX
                                val fromCy = sourceRect.center.y - rootCenterY
                                val startSx = (sourceRect.width / targetW).coerceIn(0.35f, 0.95f)
                                val startSy = (sourceRect.height / targetH).coerceIn(0.30f, 0.95f)
                                translationX = fromCx * inv
                                translationY = fromCy * inv
                                scaleX = startSx + (1f - startSx) * p
                                scaleY = startSy + (1f - startSy) * p
                            } else {
                                val s = 0.86f + 0.14f * p
                                scaleX = s
                                scaleY = s
                            }
                            alpha = (p / 0.16f).coerceIn(0f, 1f)
                        }
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = {},
                        )
            ) {
                Ios27VerticalGlassCapsule(
                    fraction = brightnessFraction,
                    width = Ios27DetailCapsuleWidth,
                    height = capsuleHeight,
                    cornerRadius = Ios27DetailCapsuleCorner,
                    sliderId = "ios27_cc_brightness_detail",
                    contentDescription = "Display brightness detail",
                    interactive = true,
                    onValueChange = { f -> dispatchBrightness(f, stopped = false) },
                    onValueChangeFinished = { f -> dispatchBrightness(f, stopped = true) },
                    onLongPressDetail = null,
                    glyphContent = null,
                )
            }

            Spacer(modifier = Modifier.height(bottomSpacer))

            // Bottom row of 3 borderless circular Liquid Glass toggle buttons
            Row(
                modifier =
                    Modifier.widthIn(max = 360.dp)
                        .fillMaxWidth()
                        .graphicsLayer {
                            val p = reveal.value.coerceIn(0f, 1f)
                            alpha = ((p - 0.25f) / 0.75f).coerceIn(0f, 1f)
                            translationY = (1f - p) * 28f
                        }
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = {},
                        ),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.Top,
            ) {
                Ios27DetailCircleToggle(
                    symbol = Ios27Symbol.APPEARANCE_DARKMODE,
                    title = "Dark Mode",
                    status = if (darkActive) "On" else "Off",
                    active = darkActive,
                    activeBackground = Ios27Tokens.GlassActiveWhite,
                    activeGlyphTint = Color(0xFF111113),
                    enabled = darkTile != null,
                    circleSize = toggleCircleSize,
                    onClick = { darkTile?.mainClick(null) },
                    modifier = Modifier.weight(1f),
                )

                Ios27DetailCircleToggle(
                    symbol = Ios27Symbol.NIGHTSHIFT,
                    title = "Night Shift",
                    status = if (nightActive) "On" else "Off",
                    active = nightActive,
                    activeBackground = Ios27Tokens.SystemOrange,
                    activeGlyphTint = Color.White,
                    enabled = nightTile != null,
                    circleSize = toggleCircleSize,
                    onClick = { nightTile?.mainClick(null) },
                    modifier = Modifier.weight(1f),
                )

                Ios27DetailCircleToggle(
                    symbol = Ios27Symbol.TRUETONE,
                    title = "Auto Brightness",
                    status = if (autoBrightnessOn) "On" else "Off",
                    active = autoBrightnessOn,
                    activeBackground = Ios27Tokens.SystemBlue,
                    activeGlyphTint = Color.White,
                    enabled = true,
                    circleSize = toggleCircleSize,
                    onClick = { brightnessViewModel.onIconClick() },
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

/**
 * 1:1 Apple iOS 27.2.1 Volume Long-Press Detail Platter (`ref/05_cc_volume_detail.png`):
 * - Full-screen dimmed backdrop (`clickable { onDismiss() }`) with smooth spring entrance/exit.
 * - Top floating baked Speaker glyph (`38 dp`, `SPEAKER_WAVE_2_FILL` / live wave count) above the
 *   centered full-capsule Liquid Glass slider (`140.7 × 375.0 dp`, `r = 70.35 dp`, scaling cleanly
 *   in landscape when `maxHeight < 520 dp`).
 * - Bottom borderless circular Liquid Glass Mute toggle (`volumeInteractor.toggleMuteMusic`).
 */
@Composable
fun Ios27CcVolumeDetailOverlay(
    volumeState: YasVolumeUiState,
    volumeInteractor: YasControlCenterVolumeInteractor,
    onDismiss: () -> Unit,
    sourceRect: Rect? = null,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    val volumeFraction = if (volumeState.musicMuted) 0f else volumeState.musicFraction
    var liveFraction by remember { mutableFloatStateOf(volumeFraction) }
    LaunchedEffect(volumeFraction) { liveFraction = volumeFraction }

    val isMuted = volumeState.musicMuted || liveFraction <= 0.005f

    val reveal = remember { Animatable(0f) }
    var dismissing by remember { mutableStateOf(false) }
    val openedAtMs = remember { android.os.SystemClock.uptimeMillis() }

    LaunchedEffect(Unit) { reveal.animateTo(1f, Ios27Tokens.HudSpring) }

    fun triggerDismiss() {
        if (dismissing) return
        if (android.os.SystemClock.uptimeMillis() - openedAtMs < 280L) return
        dismissing = true
        scope.launch {
            reveal.animateTo(0f, Ios27Tokens.PressDownSpring)
            onDismiss()
        }
    }

    DisposableEffect(Unit) {
        YasQsKeyguardGuard.setSecondarySheetOpen(true)
        onDispose { YasQsKeyguardGuard.setSecondarySheetOpen(false) }
    }
    BackHandler(enabled = true) { triggerDismiss() }

    BoxWithConstraints(
        modifier = modifier.fillMaxSize(),
        contentAlignment = Alignment.Center,
    ) {
        val isCompactHeight = maxHeight < 520.dp
        val capsuleHeight =
            if (isCompactHeight) {
                minOf(Ios27DetailCapsuleHeight, (maxHeight - 170.dp).coerceAtLeast(140.dp))
            } else {
                Ios27DetailCapsuleHeight
            }
        val topIconSize = if (isCompactHeight) 32.dp else 38.dp
        val topSpacer = if (isCompactHeight) 14.dp else 34.dp
        val bottomSpacer = if (isCompactHeight) 16.dp else 44.dp
        val toggleCircleSize = if (isCompactHeight) 52.dp else Ios27DetailActionSize
        val rootCenterX = with(density) { (maxWidth * 0.5f).toPx() }
        val rootCenterY = with(density) { (maxHeight * 0.5f).toPx() }
        val targetW = with(density) { Ios27DetailCapsuleWidth.toPx() }.coerceAtLeast(1f)
        val targetH = with(density) { capsuleHeight.toPx() }.coerceAtLeast(1f)

        // Pure translucent dim veil (NEVER opaque PASSCODE_BACKDROP that would erase live Kaca
        // ARCH_IOS27_GLASS behind the Brightness/Volume capsule!)
        Box(
            modifier =
                Modifier.fillMaxSize()
                    .graphicsLayer { alpha = reveal.value.coerceIn(0f, 1f) * 0.22f }
                    .background(Color.Black)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = { triggerDismiss() },
                    ),
        )

        Column(
            modifier =
                Modifier.fillMaxWidth()
                    .padding(horizontal = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            // Floating baked Speaker glyph (`SPEAKER_WAVE_2_FILL` / live waves, ref/05_cc_volume_detail.png)
            Ios27VolumeSpeakerGlyph(
                fractionProvider = { liveFraction },
                muted = isMuted,
                dynamicTint = false,
                fixedTint = Ios27SliderLightGlyphTint,
                modifier =
                    Modifier.size(topIconSize)
                        .graphicsLayer {
                            val p = reveal.value.coerceIn(0f, 1f)
                            alpha = ((p - 0.25f) / 0.75f).coerceIn(0f, 1f)
                            translationY = (1f - p) * 24f
                        },
            )

            Spacer(modifier = Modifier.height(topSpacer))

            // Tall Liquid Glass Volume Full Capsule morphing from Col 4 screen Rect!
            Box(
                modifier =
                    Modifier.graphicsLayer {
                            val p = reveal.value.coerceIn(0f, 1.06f)
                            val inv = 1f - p
                            if (sourceRect != null && sourceRect.width > 1f && sourceRect.height > 1f) {
                                val fromCx = sourceRect.center.x - rootCenterX
                                val fromCy = sourceRect.center.y - rootCenterY
                                val startSx = (sourceRect.width / targetW).coerceIn(0.35f, 0.95f)
                                val startSy = (sourceRect.height / targetH).coerceIn(0.30f, 0.95f)
                                translationX = fromCx * inv
                                translationY = fromCy * inv
                                scaleX = startSx + (1f - startSx) * p
                                scaleY = startSy + (1f - startSy) * p
                            } else {
                                val s = 0.86f + 0.14f * p
                                scaleX = s
                                scaleY = s
                            }
                            alpha = (p / 0.16f).coerceIn(0f, 1f)
                        }
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = {},
                        )
            ) {
                Ios27VerticalGlassCapsule(
                    fraction = volumeFraction,
                    width = Ios27DetailCapsuleWidth,
                    height = capsuleHeight,
                    cornerRadius = Ios27DetailCapsuleCorner,
                    sliderId = "ios27_cc_volume_detail",
                    contentDescription = "Media volume detail",
                    interactive = true,
                    onValueChange = { f ->
                        liveFraction = f
                        volumeInteractor.setStreamFraction(
                            AudioManager.STREAM_MUSIC,
                            f,
                            volumeState.musicMin,
                            volumeState.musicMax,
                        )
                    },
                    onValueChangeFinished = { f ->
                        liveFraction = f
                        volumeInteractor.setStreamFraction(
                            AudioManager.STREAM_MUSIC,
                            f,
                            volumeState.musicMin,
                            volumeState.musicMax,
                        )
                    },
                    onLongPressDetail = null,
                    glyphContent = null,
                )
            }

            Spacer(modifier = Modifier.height(bottomSpacer))

            // Bottom borderless circular Liquid Glass Mute toggle button
            Box(
                modifier =
                    Modifier.clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = {},
                    )
            ) {
                Ios27DetailCircleToggle(
                    symbol =
                        if (isMuted) Ios27Symbol.SPEAKER_SLASH_FILL
                        else Ios27Symbol.SPEAKER_WAVE_2_FILL,
                    title = "Mute",
                    status = if (isMuted) "On" else "Off",
                    active = isMuted,
                    activeBackground = Ios27Tokens.SystemRed,
                    activeGlyphTint = Color.White,
                    enabled = true,
                    circleSize = toggleCircleSize,
                    onClick = { volumeInteractor.toggleMuteMusic(volumeState) },
                )
            }
        }
    }
}

/**
 * 100%-AGSL Apple iOS 27.2.1 `ControlSliderRecipe` Vertical Capsule (`Ios27VerticalGlassCapsule`):
 * - Renders via [ios27AgslControlSlider] (`k = 1.528665` continuous squircle, color-bleeding glass
 *   fill track, `ringShadow`, optical waterline meniscus) coherently paired with `yasGlassRegion`
 *   (`ARCH_IOS27_GLASS = 9`) — ZERO flat `Box(SliderFillWhite)` fallback!
 * - Zero-GC [Ios27SpringValue] (`Choreographer` RK4) drives rubber-band overstretch (`±5%` vertical
 *   elongation + `3%` horizontal narrowing + velocity-preserving release via baked `CCUIInvokeSettings`
 *   `ζ = 0.50, response = 0.44 s`), drag swell (`1.045x`), and waterline drag glow with **0 heap
 *   allocations and 0 Compose recompositions per 120 Hz drag frame**.
 */
@Composable
private fun Ios27VerticalGlassCapsule(
    fraction: Float,
    width: Dp?,
    height: Dp?,
    cornerRadius: Dp,
    sliderId: String,
    contentDescription: String,
    interactive: Boolean,
    onValueChange: (Float) -> Unit,
    onValueChangeFinished: (Float) -> Unit,
    onLongPressDetail: (() -> Unit)?,
    modifier: Modifier = Modifier,
    fractionProvider: (() -> Float)? = null,
    glyphContent: (@Composable (fractionProvider: () -> Float) -> Unit)? = null,
) {
    val view = androidx.compose.ui.platform.LocalView.current
    val haptics = LocalHapticFeedback.current

    val currentOnValueChange by rememberUpdatedState(onValueChange)
    val currentOnValueChangeFinished by rememberUpdatedState(onValueChangeFinished)
    val currentOnLongPressDetail by rememberUpdatedState(onLongPressDetail)
    val currentInteractive by rememberUpdatedState(interactive)

    var isDragging by remember { mutableStateOf(false) }
    val dragFractionState = remember {
        mutableFloatStateOf((fractionProvider?.invoke() ?: fraction).coerceIn(0f, 1f))
    }

    // Zero-GC Choreographer spring channels read strictly inside graphicsLayer & drawBehind
    val animTick = remember { mutableIntStateOf(0) }
    val bumpTick: (Float) -> Unit = remember { { animTick.intValue = animTick.intValue + 1 } }
    val overstretchSpring = remember {
        Ios27SpringValue(0f, Ios27SpringSpec.fromResponse(0.50f, 0.44f), bumpTick)
    }
    val dragScaleSpring = remember {
        Ios27SpringValue(1f, Ios27SpringSpec.HudMorph, bumpTick)
    }
    val dragGlowSpring = remember {
        Ios27SpringValue(0f, Ios27SpringSpec.PressDown, bumpTick)
    }

    DisposableEffect(sliderId) {
        onDispose {
            YasGestureArbiter.unregisterSlider(sliderId)
            overstretchSpring.cancel()
            dragScaleSpring.cancel()
            dragGlowSpring.cancel()
        }
    }

    LaunchedEffect(fraction, fractionProvider, isDragging) {
        if (!isDragging) {
            if (fractionProvider != null) {
                snapshotFlow { fractionProvider() }.collect { f ->
                    dragFractionState.floatValue = f.coerceIn(0f, 1f)
                }
            } else {
                dragFractionState.floatValue = fraction.coerceIn(0f, 1f)
            }
        }
    }

    val sizedModifier =
        if (width != null && height != null) {
            modifier.size(width = width, height = height)
        } else {
            modifier
        }

    Box(
        modifier =
            sizedModifier
                .semantics { this.contentDescription = contentDescription }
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
                    animTick.intValue
                    val over = overstretchSpring.value
                    val mag = abs(over).coerceIn(0f, 1f)
                    val dragS = dragScaleSpring.value.coerceIn(0.95f, 1.08f)
                    scaleY = dragS * (1f + mag * Ios27MaxOverstretchScale)
                    scaleX = dragS * (1f - mag * 0.032f)
                    translationY = -over * 11f
                    transformOrigin =
                        when {
                            over > 0.001f -> TransformOrigin(0.5f, 1f)
                            over < -0.001f -> TransformOrigin(0.5f, 0f)
                            else -> TransformOrigin.Center
                        }
                }
                .pointerInput(sliderId) {
                    val longPressTimeoutMs = minOf(viewConfiguration.longPressTimeoutMillis, 320L)
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        if (!currentInteractive) return@awaitEachGesture
                        down.consume()

                        val startY = down.position.y
                        val heightPx = size.height.toFloat().coerceAtLeast(1f)
                        var dragClaimed = false

                        try {
                            var longPressFired = false
                            val lpCallback = currentOnLongPressDetail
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
                                        com.android.systemui.yasvara.skins.ios27.Ios27Haptics.thud(
                                            view,
                                            scale = 0.82f,
                                        )
                                        currentOnLongPressDetail?.invoke()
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
                                if (lpCallback != null) {
                                    com.android.systemui.yasvara.skins.ios27.Ios27Haptics.click(
                                        view,
                                        scale = 0.50f,
                                    )
                                    lpCallback()
                                } else {
                                    val tapped = (1f - (startY / heightPx)).coerceIn(0f, 1f)
                                    dragFractionState.floatValue = tapped
                                    currentOnValueChange(tapped)
                                    currentOnValueChangeFinished(tapped)
                                }
                                return@awaitEachGesture
                            }

                            dragClaimed = true
                            isDragging = true
                            YasKacaState.isSliderDragging = true
                            YasGestureArbiter.state = YasGestureArbiter.State.SLIDER_OWNED
                            if (lpCallback != null) {
                                dragScaleSpring.animateTo(1.045f, Ios27SpringSpec.HudMorph)
                            }
                            dragGlowSpring.animateTo(1f, Ios27SpringSpec.PressDown)

                            var rawFraction = dragFractionState.floatValue
                            while (true) {
                                val event = awaitPointerEvent()
                                val change =
                                    event.changes.firstOrNull { it.id == down.id } ?: break
                                if (!change.pressed) break
                                val dy = change.positionChange().y
                                change.consume()
                                if (dy != 0f) {
                                    rawFraction -= dy / heightPx
                                    val clamped = rawFraction.coerceIn(0f, 1f)
                                    val prev = dragFractionState.floatValue
                                    if (clamped != prev) {
                                        if ((clamped == 0f || clamped == 1f) &&
                                            prev > 0f &&
                                            prev < 1f
                                        ) {
                                            // Exact BoundaryEncountered thud haptic
                                            com.android.systemui.yasvara.skins.ios27.Ios27Haptics
                                                .thud(view, scale = 0.55f)
                                        }
                                        dragFractionState.floatValue = clamped
                                        currentOnValueChange(clamped)
                                    }
                                    val excess =
                                        when {
                                            rawFraction > 1f ->
                                                Ios27SpringEngine.rubberBand(
                                                    rawFraction - 1f,
                                                    Ios27RubberBandMaxOver,
                                                    Ios27RubberBandConstant,
                                                ) / Ios27RubberBandMaxOver
                                            rawFraction < 0f ->
                                                Ios27SpringEngine.rubberBand(
                                                    rawFraction,
                                                    Ios27RubberBandMaxOver,
                                                    Ios27RubberBandConstant,
                                                ) / Ios27RubberBandMaxOver
                                            else -> 0f
                                        }
                                    if (excess != 0f || overstretchSpring.value != 0f) {
                                        overstretchSpring.trackPointer(
                                            excess.coerceIn(-1f, 1f),
                                            android.os.SystemClock.elapsedRealtimeNanos(),
                                        )
                                    }
                                }
                            }
                            currentOnValueChangeFinished(dragFractionState.floatValue)
                        } finally {
                            if (dragClaimed) {
                                isDragging = false
                                YasKacaState.isSliderDragging = false
                                if (YasGestureArbiter.state == YasGestureArbiter.State.SLIDER_OWNED) {
                                    YasGestureArbiter.reset()
                                }
                            }
                            dragScaleSpring.animateTo(1f, Ios27SpringSpec.HudMorph)
                            dragGlowSpring.animateTo(0f, Ios27SpringSpec.PressRelease)
                            if (overstretchSpring.value != 0f) {
                                overstretchSpring.animateTo(
                                    0f,
                                    Ios27SpringSpec.fromResponse(0.50f, 0.44f),
                                )
                            }
                        }
                    }
                },
    ) {
        Box(
            modifier =
                Modifier.fillMaxSize()
                    .yasGlassRegion(cornerRadius = cornerRadius)
                    .ios27AgslControlSlider(
                        cornerRadius = cornerRadius,
                        progressProvider = { dragFractionState.floatValue.coerceIn(0f, 1f) },
                        maxLuminance = 0.94f,
                        useLightGlass = false,
                        dragGlowProvider = {
                            animTick.intValue
                            dragGlowSpring.value.coerceIn(0f, 1f)
                        },
                        overStretchProvider = {
                            animTick.intValue
                            overstretchSpring.value.coerceIn(-1f, 1f)
                        },
                    ),
            contentAlignment = Alignment.BottomCenter,
        ) {
            if (glyphContent != null) {
                Box(
                    modifier =
                        Modifier.align(Alignment.BottomCenter)
                            .padding(bottom = Ios27SliderGlyphBottomInset),
                    contentAlignment = Alignment.Center,
                ) {
                    glyphContent { dragFractionState.floatValue }
                }
            }
        }
    }
}

/**
 * Circular `60 dp` borderless iOS 27 Liquid Glass action button (`Ios27GlassSurface`) with
 * two-line `SFUI` label + status beneath (`Dark Mode / On`, `Night Shift / Off`,
 * `Auto Brightness / On`, `Mute / Off`).
 */
@Composable
private fun Ios27DetailCircleToggle(
    symbol: Ios27Symbol,
    title: String,
    status: String,
    active: Boolean,
    activeBackground: Color,
    activeGlyphTint: Color,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    circleSize: Dp = Ios27DetailActionSize,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val scale by
        animateFloatAsState(
            targetValue = if (pressed && enabled) 1.045f else 1f,
            animationSpec =
                if (pressed) Ios27Tokens.PressDownSpring else Ios27Tokens.PressReleaseSpring,
            label = "Ios27DetailCircleScale",
        )
    val activeOverlay by
        animateColorAsState(
            targetValue = if (active) activeBackground else Color.Transparent,
            animationSpec = Ios27Tokens.ColorSpring,
            label = "Ios27DetailCircleOverlay",
        )
    val glyphTint by
        animateColorAsState(
            targetValue =
                when {
                    !enabled -> Color(0x66FFFFFF)
                    active -> activeGlyphTint
                    else -> Color.White
                },
            animationSpec = Ios27Tokens.ColorSpring,
            label = "Ios27DetailCircleTint",
        )

    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Ios27GlassSurface(
            cornerRadius = circleSize / 2,
            modifier =
                Modifier.size(circleSize)
                    .yasSpringScaleLayer { scale }
                    .clickable(
                        interactionSource = interactionSource,
                        indication = null,
                        enabled = enabled,
                        onClick = onClick,
                    ),
            contentAlignment = Alignment.Center,
        ) {
            if (activeOverlay != Color.Transparent) {
                Box(modifier = Modifier.fillMaxSize().background(activeOverlay))
            }
            Ios27SymbolIcon(
                symbol = symbol,
                tint = glyphTint,
                contentDescription = title,
                modifier = Modifier.size(28.dp),
            )
        }

        Spacer(modifier = Modifier.height(8.dp))

        Text(
            text = title,
            color = if (enabled) Color.White else Color(0x77FFFFFF),
            fontFamily = Ios27Fonts.sfuiSemiBold,
            fontSize = 13.sp,
            textAlign = TextAlign.Center,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = status,
            color = if (enabled) Color(0xCCFFFFFF) else Color(0x55FFFFFF),
            fontFamily = Ios27Fonts.sfuiRegular,
            fontSize = 13.sp,
            textAlign = TextAlign.Center,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * Zero-GC dynamic animated Apple `BrightnessHUD-Display.ca` Sun glyph:
 * - Central sun core + 8 rounded radiating rays whose length, gap, and rotation dynamically expand
 *   and rotate smoothly with brightness `0% -> 100%` (`05_cc_interactions.mp4`), replacing static
 *   SVG `drawPath`.
 */
@Composable
private fun Ios27BrightnessSunGlyph(
    fractionProvider: () -> Float,
    dynamicTint: Boolean,
    fixedTint: Color = Ios27SliderLightGlyphTint,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier =
            modifier.drawBehind {
                val raw = fractionProvider()
                val f = if (raw.isFinite()) raw.coerceIn(0f, 1f) else 0f
                val tint =
                    if (dynamicTint) {
                        if (f >= Ios27GlyphFlipThreshold) {
                            val highT = ((f - 0.55f) / 0.45f).coerceIn(0f, 1f)
                            lerp(Ios27BrightnessDarkYellowTint, Ios27BrightnessYellowTint, highT)
                        } else {
                            Ios27SliderLightGlyphTint
                        }
                    } else {
                        fixedTint
                    }

                val minSide = minOf(size.width, size.height)
                val cx = size.width * 0.5f
                val cy = size.height * 0.5f
                val coreR = minSide * (0.165f + 0.035f * f)
                val rayInner = minSide * (0.275f + 0.025f * f)
                val rayLen = minSide * (0.075f + 0.135f * f)
                val rayStroke = (minSide * (0.078f + 0.014f * f)).coerceAtLeast(1.8f)
                val baseAngleRad = Math.toRadians((f * 45.0))

                drawCircle(color = tint, radius = coreR, center = androidx.compose.ui.geometry.Offset(cx, cy))
                for (i in 0 until 8) {
                    val ang = baseAngleRad + i * (Math.PI * 0.25)
                    val cosA = kotlin.math.cos(ang).toFloat()
                    val sinA = kotlin.math.sin(ang).toFloat()
                    drawLine(
                        color = tint,
                        start = androidx.compose.ui.geometry.Offset(cx + cosA * rayInner, cy + sinA * rayInner),
                        end = androidx.compose.ui.geometry.Offset(
                            cx + cosA * (rayInner + rayLen),
                            cy + sinA * (rayInner + rayLen),
                        ),
                        strokeWidth = rayStroke,
                        cap = androidx.compose.ui.graphics.StrokeCap.Round,
                    )
                }
            },
    )
}

/**
 * Zero-GC dynamic animated Apple `Volume.ca` Speaker glyph:
 * - Draws the baked Apple speaker cone + progressively appearing & scaling 0/1/2/3 circular sound
 *   wave arcs across `0% / 33% / 66% / 100%` + diagonal mute slash when muted (`05_cc_interactions.mp4`).
 */
@Composable
private fun Ios27VolumeSpeakerGlyph(
    fractionProvider: () -> Float,
    muted: Boolean,
    dynamicTint: Boolean,
    fixedTint: Color = Ios27SliderLightGlyphTint,
    mutedProvider: (() -> Boolean)? = null,
    modifier: Modifier = Modifier,
) {
    val hornPath = remember { androidx.compose.ui.graphics.Path() }
    var cachedStrokeW = remember { -1f }
    var cachedArcStroke = remember {
        androidx.compose.ui.graphics.drawscope.Stroke(
            width = 2f,
            cap = androidx.compose.ui.graphics.StrokeCap.Round,
        )
    }
    Box(
        modifier =
            modifier.drawBehind {
                val raw = fractionProvider()
                val f = if (raw.isFinite()) raw.coerceIn(0f, 1f) else 0f
                val effectiveMuted = (mutedProvider?.invoke() ?: muted) || f <= 0.001f
                val tint =
                    if (dynamicTint) {
                        if (f > Ios27GlyphFlipThreshold) Ios27Tokens.CcVolumeGlyphOnWhite
                        else Ios27SliderLightGlyphTint
                    } else {
                        fixedTint
                    }

                val w = size.width
                val h = size.height
                val minSide = minOf(w, h)
                val strokeW = (minSide * 0.082f).coerceAtLeast(1.8f)
                if (strokeW != cachedStrokeW) {
                    cachedStrokeW = strokeW
                    cachedArcStroke =
                        androidx.compose.ui.graphics.drawscope.Stroke(
                            width = strokeW,
                            cap = androidx.compose.ui.graphics.StrokeCap.Round,
                        )
                }

                // Speaker horn silhouette (shifts slightly left as wave arcs expand)
                val shiftX = if (effectiveMuted) w * 0.05f else -w * 0.02f * f
                hornPath.reset()
                hornPath.moveTo(w * 0.13f + shiftX, h * 0.37f)
                hornPath.lineTo(w * 0.28f + shiftX, h * 0.37f)
                hornPath.lineTo(w * 0.47f + shiftX, h * 0.21f)
                hornPath.lineTo(w * 0.50f + shiftX, h * 0.21f)
                hornPath.lineTo(w * 0.50f + shiftX, h * 0.79f)
                hornPath.lineTo(w * 0.47f + shiftX, h * 0.79f)
                hornPath.lineTo(w * 0.28f + shiftX, h * 0.63f)
                hornPath.lineTo(w * 0.13f + shiftX, h * 0.63f)
                hornPath.close()
                drawPath(path = hornPath, color = tint)

                val waveOriginX = w * 0.51f + shiftX
                val waveOriginY = h * 0.50f

                if (effectiveMuted) {
                    // Animated crisp diagonal mute slash
                    drawLine(
                        color = tint,
                        start = androidx.compose.ui.geometry.Offset(w * 0.18f, h * 0.18f),
                        end = androidx.compose.ui.geometry.Offset(w * 0.84f, h * 0.84f),
                        strokeWidth = strokeW * 1.05f,
                        cap = androidx.compose.ui.graphics.StrokeCap.Round,
                    )
                } else {
                    // Progressive 3 circular sound wave arcs (`Volume.ca` thresholds 0.01 / 0.33 / 0.66)
                    val w1 = ((f - 0.005f) / 0.18f).coerceIn(0f, 1f)
                    val w2 = ((f - 0.30f) / 0.22f).coerceIn(0f, 1f)
                    val w3 = ((f - 0.62f) / 0.24f).coerceIn(0f, 1f)

                    if (w1 > 0.01f) {
                        val r1 = minSide * (0.145f + 0.025f * w1)
                        drawArc(
                            color = tint,
                            alpha = w1,
                            startAngle = -38f,
                            sweepAngle = 76f,
                            useCenter = false,
                            topLeft = androidx.compose.ui.geometry.Offset(waveOriginX - r1, waveOriginY - r1),
                            size = androidx.compose.ui.geometry.Size(r1 * 2f, r1 * 2f),
                            style = cachedArcStroke,
                        )
                    }
                    if (w2 > 0.01f) {
                        val r2 = minSide * (0.265f + 0.030f * w2)
                        drawArc(
                            color = tint,
                            alpha = w2,
                            startAngle = -42f,
                            sweepAngle = 84f,
                            useCenter = false,
                            topLeft = androidx.compose.ui.geometry.Offset(waveOriginX - r2, waveOriginY - r2),
                            size = androidx.compose.ui.geometry.Size(r2 * 2f, r2 * 2f),
                            style = cachedArcStroke,
                        )
                    }
                    if (w3 > 0.01f) {
                        val r3 = minSide * (0.385f + 0.035f * w3)
                        drawArc(
                            color = tint,
                            alpha = w3,
                            startAngle = -45f,
                            sweepAngle = 90f,
                            useCenter = false,
                            topLeft = androidx.compose.ui.geometry.Offset(waveOriginX - r3, waveOriginY - r3),
                            size = androidx.compose.ui.geometry.Size(r3 * 2f, r3 * 2f),
                            style = cachedArcStroke,
                        )
                    }
                }
            },
    )
}

/**
 * Baked Apple `CCUIStatusLabelViewController` transient top-center status label (`y ≈ 65–81 dp`),
 * e.g. `"Portrait Orientation Lock: On"`, `"Airplane Mode: Off"`, `"Flashlight: On"`.
 */
@Composable
fun Ios27CcStatusToast(
    message: String?,
    modifier: Modifier = Modifier,
) {
    androidx.compose.animation.AnimatedVisibility(
        visible = !message.isNullOrBlank(),
        enter = androidx.compose.animation.fadeIn(androidx.compose.animation.core.tween(150)),
        exit = androidx.compose.animation.fadeOut(androidx.compose.animation.core.tween(260)),
        modifier = modifier,
    ) {
        Text(
            text = message.orEmpty(),
            color = Color(0xF5FFFFFF),
            fontFamily = Ios27Fonts.sfuiMedium,
            fontSize = 14.sp,
            fontWeight = androidx.compose.ui.text.font.FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(horizontal = 24.dp),
        )
    }
}

private data class Ios27TorchCameraInfo(
    val cameraId: String?,
    val maxLevel: Int,
    val defaultLevel: Int,
)

private fun resolveIos27BackTorchCamera(
    cm: android.hardware.camera2.CameraManager?,
): Ios27TorchCameraInfo {
    if (cm == null) return Ios27TorchCameraInfo(null, 1, 1)
    return runCatching {
        for (id in cm.cameraIdList) {
            val chars = cm.getCameraCharacteristics(id)
            val hasFlash =
                chars.get(android.hardware.camera2.CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            val facing = chars.get(android.hardware.camera2.CameraCharacteristics.LENS_FACING)
            if (hasFlash &&
                facing == android.hardware.camera2.CameraCharacteristics.LENS_FACING_BACK
            ) {
                val max =
                    (chars.get(
                            android.hardware.camera2.CameraCharacteristics
                                .FLASH_INFO_STRENGTH_MAXIMUM_LEVEL
                        ) ?: 1)
                        .coerceAtLeast(1)
                val def =
                    (chars.get(
                            android.hardware.camera2.CameraCharacteristics
                                .FLASH_INFO_STRENGTH_DEFAULT_LEVEL
                        ) ?: 1)
                        .coerceIn(1, max)
                return@runCatching Ios27TorchCameraInfo(id, max, def)
            }
        }
        Ios27TorchCameraInfo(null, 1, 1)
    }.getOrDefault(Ios27TorchCameraInfo(null, 1, 1))
}

/**
 * 1:1 Apple iOS 27.2.1 (`24B156`) Control Center Flashlight Stepped Liquid Glass Slider
 * (`FlashlightModule` + `ControlCenterUIKit::CCUISteppedSliderView`, calibrated directly to iOS 27
 * `media_1798125585978_863aeb25.png`):
 * - Floating pure white SF Symbol (`FLASHLIGHT_OFF_FILL` / `FLASHLIGHT_ON_FILL`, `48 dp`) centered
 *   above a tall full-capsule Liquid Glass slider (`146 × 384 dp`, `r = 73 dp`).
 * - Exact **5 equal horizontal glass segments** (`step = 0` bottom = OFF with subtle frosted base
 *   floor; `steps 1..4` above = 4 hardware brightness tiers mapped via
 *   `CameraManager.turnOnTorchWithStrengthLevel`), separated by **4 crisp horizontal translucent
 *   hairline glass dividers** at exact `20% / 40% / 60% / 80%` heights.
 * - Live SurfaceFlinger Kaca `ARCH_IOS27_GLASS` (`yasGlassRegion`) + AGSL `CONTROL_SLIDER` fill
 *   over a pure translucent dim veil (NO opaque dark backdrop!) so colorful blurred Home/Wallpaper
 *   icons refract vividly right through all 5 glass segments!
 */
@Composable
fun Ios27CcFlashlightDetailOverlay(
    onDismiss: () -> Unit,
    sourceRect: Rect? = null,
    modifier: Modifier = Modifier,
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val view = androidx.compose.ui.platform.LocalView.current
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()
    val openedAtMs = remember { android.os.SystemClock.uptimeMillis() }

    val cameraManager =
        remember(context) {
            context.getSystemService(android.hardware.camera2.CameraManager::class.java)
        }
    val torchInfo = remember(cameraManager) { resolveIos27BackTorchCamera(cameraManager) }

    // 5 discrete Apple CCUISteppedSliderView levels: 0 = OFF, 1..4 = ON (25% / 50% / 75% / 100%)
    var currentStep by remember { mutableIntStateOf(0) }
    var dismissing by remember { mutableStateOf(false) }

    // Zero-GC Choreographer springs & reusable clip Path (0 heap allocations at 120 Hz!)
    val drawTick = remember { mutableIntStateOf(0) }
    val bumpTick: (Float) -> Unit = remember { { drawTick.intValue = drawTick.intValue + 1 } }
    val revealSpring = remember { Ios27SpringValue(0f, Ios27SpringSpec.HudMorph, bumpTick) }
    val fillSpring = remember { Ios27SpringValue(0f, Ios27SpringSpec.HudMorph, bumpTick) }
    val overstretchSpring = remember {
        Ios27SpringValue(0f, Ios27SpringSpec.fromResponse(0.50f, 0.44f), bumpTick)
    }
    val capsuleClipPath = remember { androidx.compose.ui.graphics.Path() }

    fun triggerDismiss() {
        if (dismissing) return
        if (android.os.SystemClock.uptimeMillis() - openedAtMs < 280L) return
        dismissing = true
        scope.launch {
            revealSpring.animateTo(0f, Ios27SpringSpec.PressDown)
            kotlinx.coroutines.delay(140L)
            onDismiss()
        }
    }

    DisposableEffect(Unit) {
        YasQsKeyguardGuard.setSecondarySheetOpen(true)
        onDispose {
            YasQsKeyguardGuard.setSecondarySheetOpen(false)
            revealSpring.cancel()
            fillSpring.cancel()
            overstretchSpring.cancel()
        }
    }
    BackHandler(enabled = true) { triggerDismiss() }

    LaunchedEffect(Unit) {
        revealSpring.animateTo(1f, Ios27SpringSpec.HudMorph)
    }

    fun stepFromHardwareLevel(level: Int): Int {
        if (torchInfo.maxLevel <= 1) return 4
        val frac = level.toFloat() / torchInfo.maxLevel.toFloat()
        return (frac * 4f).roundToInt().coerceIn(1, 4)
    }

    fun applyStep(step: Int, fromUser: Boolean) {
        val clamped = step.coerceIn(0, 4)
        val changed = clamped != currentStep
        currentStep = clamped
        val targetFill = if (clamped == 0) 0f else ((clamped + 1) / 5f).coerceIn(0f, 1f)
        fillSpring.animateTo(targetFill, Ios27SpringSpec.HudMorph)
        if (!fromUser || !changed) return

        val cm = cameraManager
        val camId = torchInfo.cameraId
        if (cm != null && camId != null) {
            runCatching {
                if (clamped == 0) {
                    cm.setTorchMode(camId, false)
                } else if (torchInfo.maxLevel > 1) {
                    val hwLvl =
                        ((clamped / 4f) * torchInfo.maxLevel)
                            .roundToInt()
                            .coerceIn(1, torchInfo.maxLevel)
                    cm.turnOnTorchWithStrengthLevel(camId, hwLvl)
                } else {
                    cm.setTorchMode(camId, true)
                }
            }
        }
        com.android.systemui.yasvara.skins.ios27.Ios27Haptics.tick(view, scale = 0.52f)
    }

    DisposableEffect(cameraManager, torchInfo.cameraId) {
        val cm = cameraManager
        val camId = torchInfo.cameraId
        if (cm == null || camId == null) {
            onDispose {}
        } else {
            val cb =
                object : android.hardware.camera2.CameraManager.TorchCallback() {
                    override fun onTorchModeChanged(cameraId: String, enabled: Boolean) {
                        if (cameraId != camId) return
                        if (enabled) {
                            val lvl =
                                runCatching { cm.getTorchStrengthLevel(camId) }
                                    .getOrDefault(torchInfo.defaultLevel)
                                    .coerceIn(1, torchInfo.maxLevel)
                            applyStep(stepFromHardwareLevel(lvl), fromUser = false)
                        } else {
                            applyStep(0, fromUser = false)
                        }
                    }

                    override fun onTorchStrengthLevelChanged(cameraId: String, newLevel: Int) {
                        if (cameraId != camId) return
                        if (currentStep > 0) {
                            applyStep(stepFromHardwareLevel(newLevel), fromUser = false)
                        }
                    }
                }
            runCatching {
                cm.registerTorchCallback(cb, android.os.Handler(android.os.Looper.getMainLooper()))
            }
            onDispose { runCatching { cm.unregisterTorchCallback(cb) } }
        }
    }

    BoxWithConstraints(
        modifier = modifier.fillMaxSize(),
        contentAlignment = Alignment.Center,
    ) {
        val isCompactHeight = maxHeight < 540.dp
        val capsuleWidth = if (isCompactHeight) 128.dp else 146.dp
        val capsuleHeight =
            if (isCompactHeight) {
                (maxHeight - 140.dp).coerceIn(220.dp, 340.dp)
            } else {
                384.dp
            }
        val capsuleRadius = capsuleWidth / 2
        val iconSize = if (isCompactHeight) 36.dp else 48.dp
        val iconGap = if (isCompactHeight) 24.dp else 54.dp

        val rootCenterX = with(density) { (maxWidth * 0.5f).toPx() }
        val rootCenterY = with(density) { (maxHeight * 0.5f).toPx() }

        // Pure translucent dim veil — preserves live blurred Home/Wallpaper icons behind all 5
        // Liquid Glass segments (`media_1798125585978_863aeb25.png`, ZERO opaque blackout!)
        Box(
            modifier =
                Modifier.fillMaxSize()
                    .graphicsLayer {
                        drawTick.intValue
                        alpha = revealSpring.value.coerceIn(0f, 1f) * 0.22f
                    }
                    .background(Color.Black)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = { triggerDismiss() },
                    ),
        )

        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            // Top centered pure white SF Symbol flashlight icon (`flashlight.off.fill` / `on.fill`)
            Ios27SymbolIcon(
                symbol =
                    if (currentStep > 0) Ios27Symbol.FLASHLIGHT_ON_FILL
                    else Ios27Symbol.FLASHLIGHT_OFF_FILL,
                tint = Color.White,
                contentDescription = "Flashlight",
                modifier =
                    Modifier.size(iconSize)
                        .graphicsLayer {
                            drawTick.intValue
                            val p = revealSpring.value.coerceIn(0f, 1f)
                            alpha = ((p - 0.20f) / 0.80f).coerceIn(0f, 1f)
                            translationY = (1f - p) * 28f
                        },
            )

            Spacer(modifier = Modifier.height(iconGap))

            // 5-Step Continuous Squircle Liquid Glass Capsule (`CCUISteppedSliderView`)
            Box(
                modifier =
                    Modifier.size(width = capsuleWidth, height = capsuleHeight)
                        .graphicsLayer {
                            drawTick.intValue
                            val p = revealSpring.value.coerceIn(0f, 1.06f)
                            val inv = 1f - p
                            val over = overstretchSpring.value
                            val mag = abs(over).coerceIn(0f, 1f)
                            val baseScale = 0.86f + 0.14f * p
                            scaleX = baseScale * (1f - mag * 0.032f)
                            scaleY = baseScale * (1f + mag * Ios27MaxOverstretchScale)
                            if (sourceRect != null && sourceRect.width > 1f && sourceRect.height > 1f) {
                                translationX = (sourceRect.center.x - rootCenterX) * inv * 0.60f
                                translationY =
                                    (sourceRect.center.y - rootCenterY) * inv * 0.60f - over * 12f
                            } else {
                                translationY = -over * 12f
                            }
                            transformOrigin =
                                when {
                                    over > 0.001f -> TransformOrigin(0.5f, 1f)
                                    over < -0.001f -> TransformOrigin(0.5f, 0f)
                                    else -> TransformOrigin.Center
                                }
                            alpha = (p / 0.16f).coerceIn(0f, 1f)
                        }
                        .pointerInput(torchInfo) {
                            awaitEachGesture {
                                val down = awaitFirstDown(requireUnconsumed = false)
                                down.consume()
                                val h = size.height.toFloat().coerceAtLeast(1f)

                                fun stepForY(y: Float): Int {
                                    val normFromBottom = (1f - (y / h)).coerceIn(0f, 0.999f)
                                    return (normFromBottom * 5f).toInt().coerceIn(0, 4)
                                }

                                var dragged = false
                                var lastStep = currentStep
                                val touchSlop = viewConfiguration.touchSlop
                                val startY = down.position.y
                                var curY = startY

                                while (true) {
                                    val ev = awaitPointerEvent()
                                    val ch = ev.changes.firstOrNull { it.id == down.id } ?: break
                                    if (!ch.pressed) {
                                        ch.consume()
                                        break
                                    }
                                    val dy = ch.positionChange().y
                                    ch.consume()
                                    curY += dy
                                    if (!dragged && abs(curY - startY) > touchSlop * 0.5f) {
                                        dragged = true
                                    }
                                    if (dragged) {
                                        val s = stepForY(curY)
                                        if (s != lastStep) {
                                            lastStep = s
                                            applyStep(s, fromUser = true)
                                        }
                                        val rawNorm = 1f - (curY / h)
                                        val excess =
                                            when {
                                                rawNorm > 1f ->
                                                    Ios27SpringEngine.rubberBand(
                                                        rawNorm - 1f,
                                                        Ios27RubberBandMaxOver,
                                                        Ios27RubberBandConstant,
                                                    ) / Ios27RubberBandMaxOver
                                                rawNorm < 0f ->
                                                    Ios27SpringEngine.rubberBand(
                                                        rawNorm,
                                                        Ios27RubberBandMaxOver,
                                                        Ios27RubberBandConstant,
                                                    ) / Ios27RubberBandMaxOver
                                                else -> 0f
                                            }
                                        if (excess != 0f || overstretchSpring.value != 0f) {
                                            overstretchSpring.trackPointer(
                                                excess.coerceIn(-1f, 1f),
                                                android.os.SystemClock.elapsedRealtimeNanos(),
                                            )
                                        }
                                    }
                                }

                                if (!dragged) {
                                    val tappedStep = stepForY(startY)
                                    applyStep(tappedStep, fromUser = true)
                                }
                                if (overstretchSpring.value != 0f) {
                                    overstretchSpring.animateTo(
                                        0f,
                                        Ios27SpringSpec.fromResponse(0.50f, 0.44f),
                                    )
                                }
                            }
                        }
                        .ios27AgslControlSlider(
                            cornerRadius = capsuleRadius,
                            progressProvider = {
                                drawTick.intValue
                                fillSpring.value.coerceIn(0f, 1f)
                            },
                            maxLuminance = 0.94f,
                            useLightGlass = false,
                            overStretchProvider = {
                                drawTick.intValue
                                overstretchSpring.value.coerceIn(-1f, 1f)
                            },
                            forceStandalone = true,
                        )
                        .drawBehind {
                            drawTick.intValue
                            val w = size.width
                            val h = size.height
                            if (w <= 1f || h <= 1f) return@drawBehind
                            val r = minOf(w, h) * 0.5f
                            val stepH = h / 5f

                            capsuleClipPath.reset()
                            capsuleClipPath.addRoundRect(
                                androidx.compose.ui.geometry.RoundRect(
                                    0f,
                                    0f,
                                    w,
                                    h,
                                    androidx.compose.ui.geometry.CornerRadius(r, r),
                                )
                            )
                            drawContext.canvas.save()
                            drawContext.canvas.clipPath(capsuleClipPath)

                            val activeFill = fillSpring.value.coerceIn(0f, 1f)
                            if (activeFill < 0.25f) {
                                // Subtle frosted matte bottom OFF segment matching `media_1798125585978_863aeb25.png`
                                drawRect(
                                    color = Color(0x36FFFFFF),
                                    topLeft = androidx.compose.ui.geometry.Offset(0f, h - stepH),
                                    size = androidx.compose.ui.geometry.Size(w, stepH),
                                )
                            }

                            val linePx = (0.85.dp.toPx()).coerceAtLeast(1f)
                            for (i in 1..4) {
                                val y = stepH * i
                                val insideFill = (1f - i / 5f) < activeFill - 0.02f
                                drawLine(
                                    color =
                                        if (insideFill) Color(0x28000000)
                                        else Color(0x47FFFFFF),
                                    start = androidx.compose.ui.geometry.Offset(0f, y),
                                    end = androidx.compose.ui.geometry.Offset(w, y),
                                    strokeWidth = linePx,
                                )
                            }
                            drawContext.canvas.restore()
                        },
            )
        }
    }
}

private val IOS27_TIMER_STEP_SECONDS =
    intArrayOf(60, 120, 180, 240, 300, 600, 900, 1200, 1800, 2700, 3600, 7200)

private fun formatIos27TimerSeconds(sec: Int): String {
    val h = sec / 3600
    val m = (sec % 3600) / 60
    val s = sec % 60
    return if (h > 0) {
        String.format("%d:%02d:%02d", h, m, s)
    } else {
        String.format("%02d:%02d", m, s)
    }
}

/**
 * 1:1 Apple iOS 27 `TimerModule` expanded overlay (`TimerModule.loctable`: `"Timer"`,
 * `"Set timer for:"`, `"Start"`, `"Pause"`, `"Resume"`).
 */
@Composable
fun Ios27CcTimerDetailOverlay(
    onDismiss: () -> Unit,
    onStatusToast: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    BackHandler(onBack = onDismiss)
    val view = androidx.compose.ui.platform.LocalView.current

    var stepIndex by remember { mutableStateOf(4) }
    var totalSeconds by remember { mutableStateOf(IOS27_TIMER_STEP_SECONDS[4]) }
    var remainingSeconds by remember { mutableStateOf(IOS27_TIMER_STEP_SECONDS[4]) }
    var running by remember { mutableStateOf(false) }
    var started by remember { mutableStateOf(false) }

    LaunchedEffect(running) {
        while (running && remainingSeconds > 0) {
            kotlinx.coroutines.delay(1000L)
            remainingSeconds = (remainingSeconds - 1).coerceAtLeast(0)
            if (remainingSeconds == 0) {
                running = false
                started = false
                com.android.systemui.yasvara.skins.ios27.Ios27Haptics.passcodeError(view)
                onStatusToast("Timer Done")
            }
        }
    }

    val fillFraction =
        if (started && totalSeconds > 0) {
            (remainingSeconds.toFloat() / totalSeconds.toFloat()).coerceIn(0f, 1f)
        } else {
            ((stepIndex + 1).toFloat() / IOS27_TIMER_STEP_SECONDS.size.toFloat()).coerceIn(0.08f, 1f)
        }

    val openedAtMs = remember { android.os.SystemClock.uptimeMillis() }
    Box(
        modifier =
            modifier
                .fillMaxSize()
                .background(Color(0x38000000))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = {
                        if (android.os.SystemClock.uptimeMillis() - openedAtMs >= 280L) {
                            onDismiss()
                        }
                    },
                ),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(18.dp),
            modifier =
                Modifier.clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = {},
                ),
        ) {
            Text(
                text = if (started) "Timer" else "Set timer for:",
                color = Color(0xCCFFFFFF),
                fontFamily = Ios27Fonts.sfuiMedium,
                fontSize = 15.sp,
            )
            Text(
                text = formatIos27TimerSeconds(if (started) remainingSeconds else totalSeconds),
                color = Color.White,
                fontFamily = Ios27Fonts.sfuiMedium,
                fontSize = 32.sp,
                fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold,
            )

            Box(
                modifier =
                    Modifier.size(width = Ios27DetailCapsuleWidth, height = 310.dp)
                        .pointerInput(started) {
                            if (started) return@pointerInput
                            awaitEachGesture {
                                val down = awaitFirstDown(requireUnconsumed = false)
                                val h = size.height.toFloat().coerceAtLeast(1f)
                                fun updateFromY(y: Float) {
                                    val frac = (1f - y / h).coerceIn(0f, 1f)
                                    val idx =
                                        (frac * (IOS27_TIMER_STEP_SECONDS.size - 1))
                                            .roundToInt()
                                            .coerceIn(0, IOS27_TIMER_STEP_SECONDS.lastIndex)
                                    if (idx != stepIndex) {
                                        stepIndex = idx
                                        totalSeconds = IOS27_TIMER_STEP_SECONDS[idx]
                                        remainingSeconds = totalSeconds
                                        com.android.systemui.yasvara.skins.ios27.Ios27Haptics.tick(
                                            view,
                                            scale = 0.45f,
                                        )
                                    }
                                }
                                updateFromY(down.position.y)
                                while (true) {
                                    val ev = awaitPointerEvent()
                                    val ch = ev.changes.firstOrNull { it.id == down.id } ?: break
                                    if (!ch.pressed) break
                                    ch.consume()
                                    updateFromY(ch.position.y)
                                }
                            }
                        },
            ) {
                Ios27GlassSurface(
                    cornerRadius = Ios27DetailCapsuleCorner,
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.BottomCenter,
                ) {
                    Box(
                        modifier =
                            Modifier.fillMaxSize()
                                .graphicsLayer {
                                    transformOrigin = TransformOrigin(0.5f, 1f)
                                    scaleY = fillFraction
                                }
                                .background(Ios27Tokens.SystemOrange.copy(alpha = 0.88f)),
                    )
                }
            }

            Row(
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (started) {
                    Box(
                        modifier =
                            Modifier.size(width = 104.dp, height = 48.dp)
                                .background(
                                    Color(0x38FFFFFF),
                                    androidx.compose.foundation.shape.RoundedCornerShape(24.dp),
                                )
                                .clickable(
                                    interactionSource = remember { MutableInteractionSource() },
                                    indication = null,
                                ) {
                                    com.android.systemui.yasvara.skins.ios27.Ios27Haptics.click(view)
                                    running = false
                                    started = false
                                    remainingSeconds = totalSeconds
                                },
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = "Cancel",
                            color = Color.White,
                            fontFamily = Ios27Fonts.sfuiMedium,
                            fontSize = 15.sp,
                        )
                    }
                }
                Box(
                    modifier =
                        Modifier.size(width = 124.dp, height = 48.dp)
                            .background(
                                if (running) Ios27Tokens.SystemOrange else Ios27Tokens.SystemGreen,
                                androidx.compose.foundation.shape.RoundedCornerShape(24.dp),
                            )
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null,
                            ) {
                                com.android.systemui.yasvara.skins.ios27.Ios27Haptics.click(view)
                                if (!started) {
                                    started = true
                                    running = true
                                    remainingSeconds = totalSeconds
                                    onStatusToast(
                                        "Timer: ${formatIos27TimerSeconds(totalSeconds)}"
                                    )
                                } else {
                                    running = !running
                                }
                            },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text =
                            when {
                                !started -> "Start"
                                running -> "Pause"
                                else -> "Resume"
                            },
                        color = Color.White,
                        fontFamily = Ios27Fonts.sfuiMedium,
                        fontSize = 15.sp,
                        fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold,
                    )
                }
            }
        }
    }
}
