/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.yasvara.qs.hyperos4

import android.media.AudioManager
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.windowInsetsBottomHeight
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.android.compose.animation.Expandable
import com.android.systemui.brightness.domain.model.GammaBrightness
import com.android.systemui.brightness.ui.viewmodel.Drag
import com.android.systemui.qs.composefragment.viewmodel.QSFragmentComposeViewModel
import com.android.systemui.statusbar.StatusBarState
import com.android.systemui.yasvara.qs.LocalYasBlurRegionCollector
import com.android.systemui.yasvara.qs.LocalYasGlassRevealAlpha
import com.android.systemui.yasvara.qs.LocalYasGlassSceneVisible
import com.android.systemui.yasvara.qs.yasGlassRegion
import com.android.systemui.yasvara.skin.DEFAULT_HYPEROS4_TOKENS
import com.android.systemui.yasvara.skin.LocalYasSkinTokens
import com.android.systemui.yasvara.skin.YasQsRenderer
import com.android.systemui.yasvara.theme.YasKacaState
import com.android.systemui.yasvara.theme.YasQsConfig
import com.android.systemui.yasvara.ui.YasFillSlider
import com.android.systemui.yasvara.ui.YasHeroCardRow
import com.android.systemui.yasvara.ui.YasResponsiveTileGrid
import com.android.systemui.yasvara.ui.YasSkinEditModeOverlay
import com.android.systemui.yasvara.ui.yasStaggeredReveal
import javax.inject.Inject
import kotlin.math.roundToInt
import kotlinx.coroutines.launch

/**
 * Lazy-bound (`Provider<YasQsRenderer>`) 1:1 HyperOS 4 (`OS4.0.4.0.XOLCNXM`) Control Center
 * renderer:
 * - Compact left Date header + live AOSP carrier/status icons/battery on top-right (NO giant clock).
 * - 2×1 Connectivity hero cards (tap left icon = toggle, tap body/long-press = 36dp glass dialog).
 * - 2×2 Media Card (with audio-output chip) + 1×2 Brightness & Volume vertical sliders.
 * - Brightness Drag Mirror Mode + Long-press Brightness & Volume 1:1 Secondary Overlays.
 * - 4-column `68dp` circular Liquid Glass tiles + single centered frosted `"Edit"` pill at bottom.
 */
class HyperOs4QsRenderer
@Inject
constructor(
    private val volumeInteractor: YasControlCenterVolumeInteractor,
    private val mediaInteractor: YasControlCenterMediaInteractor,
) : YasQsRenderer {

    @Composable
    override fun Render(
        viewModel: QSFragmentComposeViewModel,
        qsConfig: YasQsConfig,
        scrollState: ScrollState,
        bottomContentPaddingPx: Int,
        modifier: Modifier,
    ) {
        val resolvedTokens =
            remember(qsConfig.tileShape) {
                DEFAULT_HYPEROS4_TOKENS.withTileShape(qsConfig.tileShape)
            }
        CompositionLocalProvider(LocalYasSkinTokens provides resolvedTokens) {
            HyperOs4ControlCenterRoot(
                viewModel = viewModel,
                qsConfig = qsConfig,
                scrollState = scrollState,
                volumeInteractor = volumeInteractor,
                mediaInteractor = mediaInteractor,
                bottomContentPaddingPx = bottomContentPaddingPx,
                modifier = modifier,
            )
        }
    }
}

private enum class HyperSecondarySheet {
    NONE,
    BRIGHTNESS,
    VOLUME,
    MEDIA,
    FLASHLIGHT,
}

@Composable
fun HyperOs4ControlCenterRoot(
    viewModel: QSFragmentComposeViewModel,
    qsConfig: YasQsConfig,
    scrollState: ScrollState,
    volumeInteractor: YasControlCenterVolumeInteractor,
    mediaInteractor: YasControlCenterMediaInteractor,
    bottomContentPaddingPx: Int,
    modifier: Modifier = Modifier,
) {
    val baseTokens = LocalYasSkinTokens.current
    val tokens =
        remember(baseTokens, qsConfig.tileShape) {
            baseTokens.withTileShape(qsConfig.tileShape)
        }
    val scope = rememberCoroutineScope()

    var wordlessLocal by remember(qsConfig.wordlessTiles) { mutableStateOf(qsConfig.wordlessTiles) }
    var activeSecondary by remember { mutableStateOf(HyperSecondarySheet.NONE) }
    var isBrightnessDragging by remember { mutableStateOf(false) }
    var isAnySliderDragging by remember { mutableStateOf(false) }
    var mediaBounds by remember { mutableStateOf<Rect?>(null) }
    var brightnessBounds by remember { mutableStateOf<Rect?>(null) }
    var volumeBounds by remember { mutableStateOf<Rect?>(null) }
    var flashlightBounds by remember { mutableStateOf<Rect?>(null) }

    val containerVm = viewModel.containerViewModel
    val allTiles = containerVm.tileGridViewModel.tileViewModels
    val brightnessVm = containerVm.brightnessSliderViewModel
    val editVm = containerVm.editModeViewModel
    val isEditing by editVm.isEditing.collectAsStateWithLifecycle()
    val settingsButton by viewModel.footerActionsViewModel.settings.collectAsStateWithLifecycle(null)

    val volumeState by
        volumeInteractor.state.collectAsStateWithLifecycle(initialValue = YasVolumeUiState())
    val mediaState by
        mediaInteractor.state.collectAsStateWithLifecycle(initialValue = YasMediaUiState())

    LaunchedEffect(viewModel) {
        launch {
            snapshotFlow { viewModel.isQsVisibleAndAnyShadeExpanded }
                .collect { visible ->
                    if (!visible) {
                        editVm.stopEditing()
                        activeSecondary = HyperSecondarySheet.NONE
                        isBrightnessDragging = false
                        scrollState.scrollTo(0)
                    }
                }
        }
        launch {
            snapshotFlow { viewModel.isQsFullyCollapsed }
                .collect { collapsed ->
                    if (collapsed) {
                        activeSecondary = HyperSecondarySheet.NONE
                        isBrightnessDragging = false
                        scrollState.scrollTo(0)
                    }
                }
        }
    }

    val isListening by
        remember(viewModel) {
            derivedStateOf {
                viewModel.isQsVisibleAndAnyShadeExpanded &&
                    viewModel.expansionState.progress > 0.02f &&
                    !viewModel.isEditing
            }
        }
    DisposableEffect(allTiles, isListening) {
        val token = Any()
        if (isListening) {
            allTiles.forEach { it.startListening(token) }
        }
        onDispose {
            if (isListening) {
                allTiles.forEach { it.stopListening(token) }
            }
        }
    }

    val ccRevealAlpha =
        remember(viewModel, qsConfig.isSplitSwipeEffective) {
            {
                YasKacaState.gestureStateRevision.intValue
                val isOnKeyguard = viewModel.statusBarState == StatusBarState.KEYGUARD
                if (isOnKeyguard) {
                    (viewModel.rawQsExpansion / 0.24f).coerceIn(0f, 1f)
                } else {
                    val qsP = viewModel.expansionState.progress.coerceIn(0f, 1f)
                    val panelP = viewModel.panelExpansionFraction.coerceIn(0f, 1f)
                    if (qsConfig.isSplitSwipeEffective) {
                        if (YasKacaState.isHorizontalSwitching) {
                            ((qsP - 0.02f) / 0.30f).coerceIn(0f, 1f)
                        } else if (qsP > 0.05f || (YasKacaState.isPullingControlCenter && panelP < 0.35f)) {
                            (panelP / 0.24f).coerceIn(0f, 1f)
                        } else {
                            0f
                        }
                    } else {
                        ((qsP - 0.02f) / 0.28f).coerceIn(0f, 1f)
                    }
                }
            }
        }
    // C2 continuous vertical pull progress (0..1, ZERO 0.98f jump!) during pull-down; locked at 1f
    // ONLY during active horizontal switch (`YasKacaState.isHorizontalSwitching`).
    val verticalRowReveal =
        remember(viewModel, qsConfig.isSplitSwipeEffective) {
            {
                YasKacaState.gestureStateRevision.intValue
                val isOnKeyguard = viewModel.statusBarState == StatusBarState.KEYGUARD
                if (isOnKeyguard) {
                    viewModel.rawQsExpansion
                } else if (qsConfig.isSplitSwipeEffective) {
                    if (YasKacaState.isHorizontalSwitching) 1f
                    else viewModel.panelExpansionFraction.coerceIn(0f, 1f)
                } else {
                    ccRevealAlpha()
                }
            }
        }
    // Per-card hardware BlurRegion reveal:
    // - Horizontal switch: tracks `ccRevealAlpha` continuously (0..1) -> ZERO sudden glass dimming!
    // - Vertical open/close: fades in cleanly (0.56 -> 0.90) after `yasStaggeredReveal` (0 -> 0.52)
    //   finishes scaling/translating cards -> ZERO RenderThread BlurRegion shadow lag on close!
    val ccGlassAlpha =
        remember(viewModel, qsConfig.isSplitSwipeEffective) {
            {
                YasKacaState.gestureStateRevision.intValue
                val reveal = ccRevealAlpha()
                if (reveal <= 0.02f) {
                    0f
                } else if (YasKacaState.isHorizontalSwitching) {
                    reveal
                } else {
                    val v = verticalRowReveal()
                    (((v - 0.56f) / 0.34f).coerceIn(0f, 1f) * reveal).coerceIn(0f, 1f)
                }
            }
        }
    val ccGlassVisible =
        remember(viewModel) {
            {
                viewModel.isQsVisibleAndAnyShadeExpanded &&
                    !viewModel.isEditing &&
                    activeSecondary == HyperSecondarySheet.NONE &&
                    ccGlassAlpha() > 0.02f
            }
        }

    // 1:1 HyperOS 4 Edit Mode (replaces stock AOSP EditMode)
    if (isEditing) {
        CompositionLocalProvider(
            LocalYasSkinTokens provides tokens,
            LocalYasGlassSceneVisible provides { viewModel.isQsVisibleAndAnyShadeExpanded },
            LocalYasGlassRevealAlpha provides { 1f },
        ) {
            YasSkinEditModeOverlay(
                editViewModel = editVm,
                columns = qsConfig.columnsPortrait,
                wordless = wordlessLocal,
                onToggleWordless = { wordlessLocal = !wordlessLocal },
                modifier = modifier,
            )
        }
        return
    }

    val heroTiles =
        remember(allTiles, qsConfig.cards) {
            resolveHeroConnectivityTiles(allTiles, qsConfig.cards)
        }
    val heroSpecSet = remember(heroTiles) { heroTiles.map { it.spec.spec.lowercase() }.toSet() }
    val gridTiles =
        remember(allTiles, heroSpecSet) {
            allTiles.filterNot { it.spec.spec.lowercase() in heroSpecSet }
        }

    val minGamma = brightnessVm.minBrightness.value
    val maxGamma = brightnessVm.maxBrightness.value.coerceAtLeast(minGamma + 1)
    val currentGamma = brightnessVm.currentBrightness.value
    val brightnessFraction =
        if (currentGamma < 0) {
            0.5f
        } else {
            ((currentGamma - minGamma).toFloat() / (maxGamma - minGamma).toFloat()).coerceIn(0f, 1f)
        }

    // Brightness Drag Mirror Mode: fade non-slider elements to 0.06f while dragging brightness
    val mirrorOtherAlpha by
        animateFloatAsState(
            targetValue = if (isBrightnessDragging && activeSecondary == HyperSecondarySheet.NONE) 0.06f else 1f,
            animationSpec = tween(160),
            label = "HyperMirrorAlpha",
        )
    // Secondary Sheet Backdrop Mode: fade & scale main CC grid completely out behind Brightness/Volume
    // sheets so ZERO tiles ghost through the centered glass sheet (1:1 Photo 1 & Photo 3 right!).
    val mainGridAlpha by
        animateFloatAsState(
            targetValue = if (activeSecondary == HyperSecondarySheet.NONE) 1f else 0f,
            animationSpec = tween(160),
            label = "HyperMainGridAlpha",
        )

    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val swipeToNotifPositiveX = qsConfig.swapSplitSides == isRtl
    val horizDir = if (swipeToNotifPositiveX) 1f else -1f
    val horizSwitchProgress =
        remember(viewModel, qsConfig.isSplitSwipeEffective) {
            {
                YasKacaState.gestureStateRevision.intValue
                val isOnKeyguard = viewModel.statusBarState == StatusBarState.KEYGUARD
                if (!isOnKeyguard &&
                    qsConfig.isSplitSwipeEffective &&
                    YasKacaState.isHorizontalSwitching
                ) {
                    viewModel.expansionState.progress.coerceIn(0f, 1f)
                } else {
                    1f
                }
            }
        }

    fun dispatchBrightnessDrag(f: Float, stopped: Boolean) {
        val gamma = (minGamma + (maxGamma - minGamma) * f).roundToInt().coerceIn(minGamma, maxGamma)
        scope.launch {
            brightnessVm.onDrag(
                if (stopped) Drag.Stopped(GammaBrightness(gamma))
                else Drag.Dragging(GammaBrightness(gamma))
            )
        }
    }

    CompositionLocalProvider(
        LocalYasSkinTokens provides tokens,
        LocalYasGlassSceneVisible provides ccGlassVisible,
        LocalYasGlassRevealAlpha provides ccGlassAlpha,
    ) {
        BoxWithConstraints(
            modifier =
                modifier
                    .fillMaxSize()
                    .windowInsetsPadding(WindowInsets.statusBars)
                    .clipToBounds()
        ) {
            val useTwoPane = maxWidth >= 600.dp
            val isSplitShadePane = viewModel.isInSplitShade
            val hasGlass = LocalYasBlurRegionCollector.current != null

            // 1:1 HyperOS 4 Notification Shade Big-Clock Header:
            // Visible ONLY when Notification Shade is showing (NEVER bleeds during right-swipe CC!).
            // Slides vertically on pull-down, slides horizontally off-left on Notif -> CC switch.
            if (qsConfig.isSplitSwipeEffective && !isSplitShadePane) {
                YasNotificationShadeHeader(
                    isColorOs = false,
                    modifier =
                        Modifier.align(Alignment.TopStart).graphicsLayer {
                            YasKacaState.gestureStateRevision.intValue
                            val isOnKeyguard = viewModel.statusBarState == StatusBarState.KEYGUARD
                            val isHorizontalSwitch = !isOnKeyguard && YasKacaState.isHorizontalSwitching
                            val qsP = viewModel.expansionState.progress.coerceIn(0f, 1f)
                            val panelP = viewModel.panelExpansionFraction.coerceIn(0f, 1f)
                            // NEVER show Notification Header on Lockscreen or during direct
                            // right-side CC pull-down; self-healing if panelP >= 0.35 && qsP <= 0.05!
                            val blockedByCcPull =
                                !isHorizontalSwitch &&
                                    (qsP > 0.05f ||
                                        (YasKacaState.isPullingControlCenter && panelP < 0.35f))
                            if (isOnKeyguard || blockedByCcPull) {
                                alpha = 0f
                                return@graphicsLayer
                            }
                            val notifA = ((1f - qsP * 2.0f) * (panelP / 0.35f).coerceIn(0f, 1f)).coerceIn(0f, 1f)
                            alpha = notifA
                            transformOrigin = TransformOrigin(if (isRtl) 1f else 0f, 0f)
                            if (isHorizontalSwitch) {
                                val exitSign = if (swipeToNotifPositiveX) -1f else 1f
                                translationX = qsP * exitSign * 140.dp.toPx()
                                translationY = 0f
                                scaleX = 1f
                                scaleY = 1f
                            } else {
                                val pullP = (panelP / 0.48f).coerceIn(0f, 1f)
                                val inv = 1f - pullP
                                val eased = 1f - inv * inv * inv
                                val s = 0.72f + 0.28f * eased
                                scaleX = s
                                scaleY = s
                                translationX = 0f
                                translationY = (1f - eased) * (-18.dp.toPx())
                            }
                        },
                )
            }

            Column(
                modifier =
                    Modifier.fillMaxSize()
                        .graphicsLayer {
                            val ccA = ccRevealAlpha()
                            alpha = ccA * mainGridAlpha
                            val s = 0.94f + 0.06f * mainGridAlpha
                            scaleX = s
                            scaleY = s
                            val isOnKeyguard = viewModel.statusBarState == StatusBarState.KEYGUARD
                            val isHorizontalSwitch = !isOnKeyguard && YasKacaState.isHorizontalSwitching
                            if (qsConfig.isSplitSwipeEffective && !isSplitShadePane && isHorizontalSwitch) {
                                // Pure horizontal slide ONLY when actually switching Notif <-> CC!
                                val enterSign = if (swipeToNotifPositiveX) 1f else -1f
                                translationX = (1f - ccA) * enterSign * 140.dp.toPx()
                            } else {
                                translationX = 0f
                            }
                        }
                        .verticalScroll(scrollState, enabled = !isAnySliderDragging)
                        .padding(horizontal = tokens.horizontalMargin),
                verticalArrangement = Arrangement.spacedBy(tokens.verticalGutter),
            ) {
                // Row 0: 1:1 HyperOS 4 Header (`58dp` below statusBars: Row 1 right Carrier `18dp`,
                // Row 2 left Date `26dp` aligned 1:1 with `ShadeHeaderController` live status icons!)
                if (!isSplitShadePane) {
                    HyperOs4Header(
                        modifier =
                            Modifier.yasStaggeredReveal(
                                    rowIndex = 0,
                                    progressProvider = verticalRowReveal,
                                    startScale = tokens.pullStartScale,
                                    pivotX = tokens.pullPivotX,
                                    horizontalSwitchProgressProvider = horizSwitchProgress,
                                    horizontalDir = horizDir,
                                )
                                .graphicsLayer { alpha = mirrorOtherAlpha }
                    )
                } else {
                    Spacer(modifier = Modifier.height(8.dp))
                }

                if (useTwoPane) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(tokens.horizontalGutter),
                    ) {
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(tokens.verticalGutter),
                        ) {
                            HyperOs4MediaAndSlidersBlock(
                                mediaState = mediaState,
                                mediaInteractor = mediaInteractor,
                                brightnessFraction = brightnessFraction,
                                brightnessAuto = brightnessVm.autoMode,
                                mirrorOtherAlpha = mirrorOtherAlpha,
                                onBrightnessDragging = { f ->
                                    isBrightnessDragging = true
                                    dispatchBrightnessDrag(f, stopped = false)
                                },
                                onBrightnessStopped = { f ->
                                    isBrightnessDragging = false
                                    dispatchBrightnessDrag(f, stopped = true)
                                },
                                onBrightnessAutoToggle = { brightnessVm.onIconClick() },
                                onBrightnessLongPress = {
                                    isBrightnessDragging = false
                                    activeSecondary = HyperSecondarySheet.BRIGHTNESS
                                },
                                volumeState = volumeState,
                                volumeInteractor = volumeInteractor,
                                onVolumeLongPress = {
                                    activeSecondary = HyperSecondarySheet.VOLUME
                                },
                                onOpenMediaSheet = {
                                    activeSecondary = HyperSecondarySheet.MEDIA
                                },
                                onMediaBounds = { mediaBounds = it },
                                onBrightnessBounds = { brightnessBounds = it },
                                onVolumeBounds = { volumeBounds = it },
                                onSliderDragActiveChanged = { isAnySliderDragging = it },
                                modifier =
                                    Modifier.yasStaggeredReveal(
                                        rowIndex = 1,
                                        progressProvider = verticalRowReveal,
                                        startScale = tokens.pullStartScale,
                                        pivotX = tokens.pullPivotX,
                                        horizontalSwitchProgressProvider = horizSwitchProgress,
                                        horizontalDir = horizDir,
                                    ),
                            )
                        }

                        Column(
                            modifier =
                                Modifier.weight(1.1f).graphicsLayer { alpha = mirrorOtherAlpha },
                            verticalArrangement = Arrangement.spacedBy(tokens.verticalGutter),
                        ) {
                            YasHeroCardRow(
                                tiles = heroTiles,
                                colorMode = qsConfig.colorMode,
                                modifier =
                                    Modifier.yasStaggeredReveal(
                                        rowIndex = 1,
                                        progressProvider = verticalRowReveal,
                                        startScale = tokens.pullStartScale,
                                        pivotX = tokens.pullPivotX,
                                        horizontalSwitchProgressProvider = horizSwitchProgress,
                                        horizontalDir = horizDir,
                                    ),
                            )
                            YasResponsiveTileGrid(
                                tiles = gridTiles,
                                columns = qsConfig.columnsPortrait,
                                wordless = wordlessLocal,
                                colorMode = qsConfig.colorMode,
                                revealProgressProvider = verticalRowReveal,
                                horizontalSwitchProgressProvider = horizSwitchProgress,
                                horizontalDir = horizDir,
                                startRowIndex = 2,
                            )
                        }
                    }
                } else {
                    YasHeroCardRow(
                        tiles = heroTiles,
                        colorMode = qsConfig.colorMode,
                        modifier =
                            Modifier.yasStaggeredReveal(
                                    rowIndex = 1,
                                    progressProvider = verticalRowReveal,
                                    startScale = tokens.pullStartScale,
                                    pivotX = tokens.pullPivotX,
                                    horizontalSwitchProgressProvider = horizSwitchProgress,
                                    horizontalDir = horizDir,
                                )
                                .graphicsLayer { alpha = mirrorOtherAlpha },
                    )

                    HyperOs4MediaAndSlidersBlock(
                        mediaState = mediaState,
                        mediaInteractor = mediaInteractor,
                        brightnessFraction = brightnessFraction,
                        brightnessAuto = brightnessVm.autoMode,
                        mirrorOtherAlpha = mirrorOtherAlpha,
                        onBrightnessDragging = { f ->
                            isBrightnessDragging = true
                            dispatchBrightnessDrag(f, stopped = false)
                        },
                        onBrightnessStopped = { f ->
                            isBrightnessDragging = false
                            dispatchBrightnessDrag(f, stopped = true)
                        },
                        onBrightnessAutoToggle = { brightnessVm.onIconClick() },
                        onBrightnessLongPress = {
                            isBrightnessDragging = false
                            activeSecondary = HyperSecondarySheet.BRIGHTNESS
                        },
                        volumeState = volumeState,
                        volumeInteractor = volumeInteractor,
                        onVolumeLongPress = { activeSecondary = HyperSecondarySheet.VOLUME },
                        onOpenMediaSheet = { activeSecondary = HyperSecondarySheet.MEDIA },
                        onMediaBounds = { mediaBounds = it },
                        onBrightnessBounds = { brightnessBounds = it },
                        onVolumeBounds = { volumeBounds = it },
                        onSliderDragActiveChanged = { isAnySliderDragging = it },
                        modifier =
                            Modifier.yasStaggeredReveal(
                                rowIndex = 2,
                                progressProvider = verticalRowReveal,
                                startScale = tokens.pullStartScale,
                                pivotX = tokens.pullPivotX,
                                horizontalSwitchProgressProvider = horizSwitchProgress,
                                horizontalDir = horizDir,
                            ),
                    )

                    YasResponsiveTileGrid(
                        tiles = gridTiles,
                        columns = qsConfig.columnsPortrait,
                        wordless = wordlessLocal,
                        colorMode = qsConfig.colorMode,
                        revealProgressProvider = verticalRowReveal,
                        horizontalSwitchProgressProvider = horizSwitchProgress,
                        horizontalDir = horizDir,
                        startRowIndex = 3,
                        onTileLongPressOverride = { tile, bounds ->
                            if (tile.spec.spec.equals("flashlight", ignoreCase = true)) {
                                flashlightBounds = bounds
                                activeSecondary = HyperSecondarySheet.FLASHLIGHT
                                true
                            } else {
                                false
                            }
                        },
                        modifier = Modifier.graphicsLayer { alpha = mirrorOtherAlpha },
                    )
                }

                // Bottom frosted glass "Edit" pill + Settings shortcut circle (1:1 HyperOS 4!)
                Row(
                    modifier =
                        Modifier.fillMaxWidth()
                            .padding(top = 6.dp)
                            .graphicsLayer { alpha = mirrorOtherAlpha },
                    horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterHorizontally),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val editShape = RoundedCornerShape(18.dp)
                    Box(
                        modifier =
                            Modifier.height(36.dp)
                                .yasGlassRegion(cornerRadius = 18.dp)
                                .clip(editShape)
                                .background(if (hasGlass) Color(0x32FFFFFF) else Color(0x4D1E222A))
                                .border(0.85.dp, tokens.luminousBorder, editShape)
                                .clickable { editVm.startEditing() }
                                .padding(horizontal = 24.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = "Edit",
                            color = Color(0xF0FFFFFF),
                            fontSize = 13.5.sp,
                            fontWeight = FontWeight.Medium,
                        )
                    }

                    settingsButton?.onClick?.let { openSettings ->
                        Expandable(color = Color.Transparent, shape = CircleShape) { expandable ->
                            Box(
                                modifier =
                                    Modifier.size(36.dp)
                                        .yasGlassRegion(cornerRadius = 18.dp)
                                        .clip(CircleShape)
                                        .background(if (hasGlass) Color(0x32FFFFFF) else Color(0x4D1E222A))
                                        .border(0.85.dp, tokens.luminousBorder, CircleShape)
                                        .clickable { openSettings(expandable) },
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Settings,
                                    contentDescription = "Settings",
                                    tint = Color(0xF0FFFFFF),
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.height(HyperOs4Tokens.FooterBottomSpace))
                if (bottomContentPaddingPx > 0) {
                    Spacer(modifier = Modifier.height(16.dp))
                }
                Spacer(modifier = Modifier.windowInsetsBottomHeight(WindowInsets.systemBars))
            }

            // True Component-Level Folme Morph Secondary Panels (`BrightnessPanelAnimator`,
            // `VolumePanelAnimator`, `MediaPanelAnimator`, `DetailPanelAnimator`):
            when (activeSecondary) {
                HyperSecondarySheet.BRIGHTNESS -> {
                    HyperOs4BrightnessSecondaryOverlay(
                        brightnessFraction = brightnessFraction,
                        brightnessAuto = brightnessVm.autoMode,
                        allTiles = allTiles,
                        sourceBounds = brightnessBounds,
                        onBrightnessDragging = { f -> dispatchBrightnessDrag(f, stopped = false) },
                        onBrightnessStopped = { f -> dispatchBrightnessDrag(f, stopped = true) },
                        onAutoBrightnessToggle = { brightnessVm.onIconClick() },
                        onDismiss = { activeSecondary = HyperSecondarySheet.NONE },
                    )
                }
                HyperSecondarySheet.VOLUME -> {
                    HyperOs4VolumeSecondaryOverlay(
                        volumeState = volumeState,
                        volumeInteractor = volumeInteractor,
                        sourceBounds = volumeBounds,
                        onDismiss = { activeSecondary = HyperSecondarySheet.NONE },
                    )
                }
                HyperSecondarySheet.MEDIA -> {
                    YasSourceRectMorphContainer(
                        sourceBounds = mediaBounds,
                        onDismiss = { activeSecondary = HyperSecondarySheet.NONE },
                    ) { morphProgress, requestDismiss ->
                        HyperOs4MediaSecondaryOverlay(
                            mediaState = mediaState,
                            mediaInteractor = mediaInteractor,
                            volumeState = volumeState,
                            volumeInteractor = volumeInteractor,
                            onDismiss = requestDismiss,
                            morphProgress = morphProgress,
                        )
                    }
                }
                HyperSecondarySheet.FLASHLIGHT -> {
                    YasSourceRectMorphContainer(
                        sourceBounds = flashlightBounds,
                        onDismiss = { activeSecondary = HyperSecondarySheet.NONE },
                    ) { morphProgress, requestDismiss ->
                        HyperOs4FlashlightSecondaryOverlay(
                            onDismiss = requestDismiss,
                            morphProgress = morphProgress,
                        )
                    }
                }
                HyperSecondarySheet.NONE -> Unit
            }
        }
    }
}

@Composable
private fun HyperOs4MediaAndSlidersBlock(
    mediaState: YasMediaUiState,
    mediaInteractor: YasControlCenterMediaInteractor,
    brightnessFraction: Float,
    brightnessAuto: Boolean,
    mirrorOtherAlpha: Float,
    onBrightnessDragging: (Float) -> Unit,
    onBrightnessStopped: (Float) -> Unit,
    onBrightnessAutoToggle: () -> Unit,
    onBrightnessLongPress: () -> Unit,
    volumeState: YasVolumeUiState,
    volumeInteractor: YasControlCenterVolumeInteractor,
    onVolumeLongPress: () -> Unit,
    onOpenMediaSheet: () -> Unit,
    onMediaBounds: (Rect) -> Unit,
    onBrightnessBounds: (Rect) -> Unit,
    onVolumeBounds: (Rect) -> Unit,
    onSliderDragActiveChanged: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = LocalYasSkinTokens.current
    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(tokens.horizontalGutter),
    ) {
        HyperOs4MediaCard(
            mediaState = mediaState,
            onPlayPause = { mediaInteractor.togglePlayPause(mediaState) },
            onPrev = { mediaInteractor.skipPrevious(mediaState) },
            onNext = { mediaInteractor.skipNext(mediaState) },
            onOpenApp = onOpenMediaSheet,
            onOpenOutputSwitcher = onOpenMediaSheet,
            modifier =
                Modifier.weight(2f)
                    .onGloballyPositioned { onMediaBounds(it.boundsInRoot()) }
                    .graphicsLayer { alpha = mirrorOtherAlpha },
        )

        YasFillSlider(
            fraction = brightnessFraction,
            icon = brightnessIconFor(brightnessFraction, brightnessAuto),
            activeIconTint = tokens.brightnessIconTint,
            contentDescription = "Display brightness",
            orientation = Orientation.Vertical,
            onValueChange = onBrightnessDragging,
            onValueChangeFinished = onBrightnessStopped,
            onIconClick = onBrightnessAutoToggle,
            onLongPress = onBrightnessLongPress,
            onDragActiveChanged = onSliderDragActiveChanged,
            modifier =
                Modifier.weight(1f)
                    .height(tokens.tallModuleHeight)
                    .onGloballyPositioned { onBrightnessBounds(it.boundsInRoot()) },
        )

        YasFillSlider(
            fraction = volumeState.musicFraction,
            icon = volumeIconFor(volumeState.musicFraction, volumeState.musicMuted),
            activeIconTint = tokens.volumeIconTint,
            contentDescription = "Media volume",
            orientation = Orientation.Vertical,
            isMutedOrInactive = volumeState.musicMuted,
            onValueChange = { f ->
                volumeInteractor.setStreamFraction(
                    AudioManager.STREAM_MUSIC,
                    f,
                    volumeState.musicMin,
                    volumeState.musicMax,
                )
            },
            onIconClick = { volumeInteractor.toggleMuteMusic(volumeState) },
            onLongPress = onVolumeLongPress,
            onDragActiveChanged = onSliderDragActiveChanged,
            modifier =
                Modifier.weight(1f)
                    .height(tokens.tallModuleHeight)
                    .onGloballyPositioned { onVolumeBounds(it.boundsInRoot()) }
                    .graphicsLayer { alpha = mirrorOtherAlpha },
        )
    }
}
