/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.yasvara.skins.coloros

import android.media.AudioManager
import android.telephony.TelephonyManager
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.interaction.MutableInteractionSource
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsBottomHeight
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.NotificationsActive
import androidx.compose.material.icons.rounded.NotificationsOff
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Vibration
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
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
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
import com.android.systemui.yasvara.qs.hyperos4.ColorOsBrightnessSecondaryOverlay
import com.android.systemui.yasvara.qs.hyperos4.ColorOsFlashlightSecondaryOverlay
import com.android.systemui.yasvara.qs.hyperos4.ColorOsVolumeSecondaryOverlay
import com.android.systemui.yasvara.qs.hyperos4.HyperOs4MediaCard
import com.android.systemui.yasvara.qs.hyperos4.HyperOs4MediaSecondaryOverlay
import com.android.systemui.yasvara.qs.hyperos4.YasControlCenterMediaInteractor
import com.android.systemui.yasvara.qs.hyperos4.YasControlCenterVolumeInteractor
import com.android.systemui.yasvara.qs.hyperos4.YasMediaUiState
import com.android.systemui.yasvara.qs.hyperos4.YasNotificationShadeHeader
import com.android.systemui.yasvara.qs.hyperos4.YasSourceRectMorphContainer
import com.android.systemui.yasvara.qs.hyperos4.YasVolumeUiState
import com.android.systemui.yasvara.qs.hyperos4.brightnessIconFor
import com.android.systemui.yasvara.qs.hyperos4.resolveHeroConnectivityTiles
import com.android.systemui.yasvara.qs.hyperos4.volumeIconFor
import com.android.systemui.yasvara.qs.yasGlassRegion
import com.android.systemui.yasvara.skin.LocalYasSkinTokens
import com.android.systemui.yasvara.skin.YasQsRenderer
import com.android.systemui.yasvara.theme.YasKacaState
import com.android.systemui.yasvara.theme.YasQsConfig
import com.android.systemui.yasvara.ui.YasFillSlider
import com.android.systemui.yasvara.ui.YasHeroCardRow
import com.android.systemui.yasvara.ui.YasResponsiveTileGrid
import com.android.systemui.yasvara.ui.YasSkinEditModeOverlay
import com.android.systemui.yasvara.ui.YasSkinTileCell
import com.android.systemui.yasvara.ui.yasStaggeredReveal
import javax.inject.Inject
import kotlin.math.roundToInt
import kotlinx.coroutines.launch

/**
 * 1:1 Clean-room ColorOS 16.1 (`COS_CPH2841`) Control Center renderer:
 * - Top bar: Left circular Edit pencil + Right circular Settings gear; Carrier below on left.
 * - Row 1: 2×1 glass hero connectivity pills (`r=32dp`) with white circular active icon badge.
 * - Row 2: 2×2 Media Card + two full-pill (`r=32dp`) Brightness & Volume sliders.
 * - Row 3: 3-segment Ringer pill (`Ring | Vibrate | Silent`) + quick tiles.
 * - Long-press Brightness / Volume opens 1:1 ColorOS 16 full-screen blurred pill overlays!
 */
class ColorOsQsRenderer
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
                COLOROS_TOKENS.withTileShape(qsConfig.tileShape)
            }
        CompositionLocalProvider(LocalYasSkinTokens provides resolvedTokens) {
            ColorOsControlCenterContent(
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

private enum class CosSecondarySheet {
    NONE,
    BRIGHTNESS,
    VOLUME,
    MEDIA,
    FLASHLIGHT,
}

@Composable
private fun ColorOsControlCenterContent(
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
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var wordlessLocal by remember(qsConfig.wordlessTiles) { mutableStateOf(qsConfig.wordlessTiles) }
    var activeSecondary by remember { mutableStateOf(CosSecondarySheet.NONE) }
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

    val carrierText =
        remember(context) {
            runCatching {
                    val tm = context.getSystemService(TelephonyManager::class.java)
                    tm?.networkOperatorName?.takeIf { it.isNotBlank() }
                        ?: tm?.simOperatorName?.takeIf { it.isNotBlank() }
                        ?: ""
                }
                .getOrDefault("")
        }

    LaunchedEffect(viewModel) {
        launch {
            snapshotFlow { viewModel.isQsVisibleAndAnyShadeExpanded }
                .collect { visible ->
                    if (!visible) {
                        editVm.stopEditing()
                        activeSecondary = CosSecondarySheet.NONE
                        scrollState.scrollTo(0)
                    }
                }
        }
        launch {
            snapshotFlow { viewModel.isQsFullyCollapsed }
                .collect { collapsed ->
                    if (collapsed) {
                        activeSecondary = CosSecondarySheet.NONE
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
        if (isListening) allTiles.forEach { it.startListening(token) }
        onDispose { if (isListening) allTiles.forEach { it.stopListening(token) } }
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
                    activeSecondary == CosSecondarySheet.NONE &&
                    ccGlassAlpha() > 0.02f
            }
        }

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
            val cosSpecs =
                if (qsConfig.cards == listOf("wifi", "cell")) listOf("wifi", "bt")
                else qsConfig.cards
            resolveHeroConnectivityTiles(allTiles, cosSpecs)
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
        if (currentGamma < 0) 0.5f
        else ((currentGamma - minGamma).toFloat() / (maxGamma - minGamma).toFloat()).coerceIn(0f, 1f)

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
    val mainGridAlpha by
        androidx.compose.animation.core.animateFloatAsState(
            targetValue = if (activeSecondary == CosSecondarySheet.NONE) 1f else 0f,
            animationSpec = tween(160),
            label = "CosMainGridAlpha",
        )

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

            // 1:1 ColorOS 16 Notification Shade Big-Clock Header (vertical pull-down, horizontal switch)
            if (qsConfig.isSplitSwipeEffective && !isSplitShadePane) {
                YasNotificationShadeHeader(
                    isColorOs = true,
                    modifier =
                        Modifier.align(Alignment.TopStart).graphicsLayer {
                            YasKacaState.gestureStateRevision.intValue
                            val isOnKeyguard = viewModel.statusBarState == StatusBarState.KEYGUARD
                            val isHorizontalSwitch = !isOnKeyguard && YasKacaState.isHorizontalSwitching
                            val qsP = viewModel.expansionState.progress.coerceIn(0f, 1f)
                            val panelP = viewModel.panelExpansionFraction.coerceIn(0f, 1f)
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
                                val s = 0.78f + 0.22f * eased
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
                                val enterSign = if (swipeToNotifPositiveX) 1f else -1f
                                translationX = (1f - ccA) * enterSign * 140.dp.toPx()
                            } else {
                                translationX = 0f
                            }
                        }
                        // 1:1 ColorOS 16: portrait CC uses horizontal tile pagination (NO vertical
                        // scroll!) so horizontal Notif <-> CC swipe & sliders never fight scrolling!
                        .then(
                            if (useTwoPane) {
                                Modifier.verticalScroll(scrollState, enabled = !isAnySliderDragging)
                            } else {
                                Modifier
                            }
                        )
                        .padding(horizontal = tokens.horizontalMargin),
                verticalArrangement = Arrangement.spacedBy(tokens.verticalGutter),
            ) {
                // Row 0: 1:1 ColorOS 16 Top Bar (`4dp + 38dp + 8dp + 26dp = 76dp` below statusBars:
                // Row 1 Edit/Settings circles, Row 2 Carrier aligned 1:1 with `ShadeHeaderController`!)
                if (!isSplitShadePane) {
                    ColorOsHeaderRow(
                        carrierText = carrierText,
                        hasGlass = hasGlass,
                        onEditClick = { editVm.startEditing() },
                        onSettingsClick = settingsButton?.onClick,
                        modifier =
                            Modifier.yasStaggeredReveal(
                                rowIndex = 0,
                                progressProvider = verticalRowReveal,
                                startScale = tokens.pullStartScale,
                                pivotX = tokens.pullPivotX,
                                horizontalSwitchProgressProvider = horizSwitchProgress,
                                horizontalDir = horizDir,
                            ),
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
                            ColorOsMediaAndSlidersRow(
                                mediaState = mediaState,
                                mediaInteractor = mediaInteractor,
                                brightnessFraction = brightnessFraction,
                                brightnessAuto = brightnessVm.autoMode,
                                onBrightnessDragging = { f -> dispatchBrightnessDrag(f, false) },
                                onBrightnessStopped = { f -> dispatchBrightnessDrag(f, true) },
                                onBrightnessAutoToggle = { brightnessVm.onIconClick() },
                                onBrightnessLongPress = {
                                    activeSecondary = CosSecondarySheet.BRIGHTNESS
                                },
                                volumeState = volumeState,
                                volumeInteractor = volumeInteractor,
                                onVolumeLongPress = { activeSecondary = CosSecondarySheet.VOLUME },
                                onOpenMediaSheet = { activeSecondary = CosSecondarySheet.MEDIA },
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
                            ColorOsRingerSegmentRow(
                                volumeState = volumeState,
                                volumeInteractor = volumeInteractor,
                                hasGlass = hasGlass,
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
                        }
                        Column(
                            modifier = Modifier.weight(1.1f),
                            verticalArrangement = Arrangement.spacedBy(tokens.verticalGutter),
                        ) {
                            YasHeroCardRow(
                                tiles = heroTiles,
                                colorMode = qsConfig.colorMode,
                                heroBadgeStyle = true,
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
                        heroBadgeStyle = true,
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

                    ColorOsMediaAndSlidersRow(
                        mediaState = mediaState,
                        mediaInteractor = mediaInteractor,
                        brightnessFraction = brightnessFraction,
                        brightnessAuto = brightnessVm.autoMode,
                        onBrightnessDragging = { f -> dispatchBrightnessDrag(f, false) },
                        onBrightnessStopped = { f -> dispatchBrightnessDrag(f, true) },
                        onBrightnessAutoToggle = { brightnessVm.onIconClick() },
                        onBrightnessLongPress = { activeSecondary = CosSecondarySheet.BRIGHTNESS },
                        volumeState = volumeState,
                        volumeInteractor = volumeInteractor,
                        onVolumeLongPress = { activeSecondary = CosSecondarySheet.VOLUME },
                        onOpenMediaSheet = { activeSecondary = CosSecondarySheet.MEDIA },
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

                    // Row 3 (1:1 Reference Photo 2 left): 2 quick circle tiles + 2-col Ringer pill!
                    val flashlightLongPress: (com.android.systemui.qs.panels.ui.viewmodel.TileViewModel, Rect?) -> Boolean =
                        { tile, bounds ->
                            if (tile.spec.spec.equals("flashlight", ignoreCase = true)) {
                                flashlightBounds = bounds
                                activeSecondary = CosSecondarySheet.FLASHLIGHT
                                true
                            } else {
                                false
                            }
                        }
                    val ringerRowTiles = gridTiles.take(2)
                    val remainingGridTiles =
                        if (ringerRowTiles.size == 2) gridTiles.drop(2) else gridTiles
                    Row(
                        modifier =
                            Modifier.fillMaxWidth()
                                .yasStaggeredReveal(
                                    rowIndex = 3,
                                    progressProvider = verticalRowReveal,
                                    startScale = tokens.pullStartScale,
                                    pivotX = tokens.pullPivotX,
                                    horizontalSwitchProgressProvider = horizSwitchProgress,
                                    horizontalDir = horizDir,
                                ),
                        horizontalArrangement = Arrangement.spacedBy(tokens.horizontalGutter),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (ringerRowTiles.size == 2) {
                            ringerRowTiles.forEach { tile ->
                                Box(
                                    modifier = Modifier.weight(1f),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    YasSkinTileCell(
                                        tile = tile,
                                        cellSize = 62.dp,
                                        wordless = true,
                                        colorMode = qsConfig.colorMode,
                                        onLongPressOverride = flashlightLongPress,
                                    )
                                }
                            }
                            ColorOsRingerSegmentRow(
                                volumeState = volumeState,
                                volumeInteractor = volumeInteractor,
                                hasGlass = hasGlass,
                                modifier = Modifier.weight(2f),
                            )
                        } else {
                            ColorOsRingerSegmentRow(
                                volumeState = volumeState,
                                volumeInteractor = volumeInteractor,
                                hasGlass = hasGlass,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }

                    // 1:1 ColorOS 16 Horizontal Paged 3×4 Tile Grid + COUI `• • •` Page Indicator!
                    val cols = qsConfig.columnsPortrait.coerceIn(3, 5)
                    val pageSize = cols * 3 // 3 rows × 4 cols = 12 tiles per page (Photo 2 left!)
                    val pages =
                        remember(remainingGridTiles, pageSize) {
                            remainingGridTiles.chunked(pageSize).ifEmpty { listOf(emptyList()) }
                        }
                    val pagerState = rememberPagerState(pageCount = { pages.size })
                    LaunchedEffect(pagerState.currentPage, viewModel.isQsFullyCollapsed) {
                        if (viewModel.isQsFullyCollapsed && pagerState.currentPage != 0) {
                            pagerState.scrollToPage(0)
                        }
                        YasKacaState.ccTilePage = pagerState.currentPage
                    }
                    DisposableEffect(Unit) {
                        onDispose { YasKacaState.ccTilePage = 0 }
                    }

                    HorizontalPager(
                        state = pagerState,
                        modifier = Modifier.fillMaxWidth(),
                        beyondViewportPageCount = 1,
                        verticalAlignment = Alignment.Top,
                    ) { pageIdx ->
                        YasResponsiveTileGrid(
                            tiles = pages[pageIdx],
                            columns = cols,
                            wordless = wordlessLocal,
                            colorMode = qsConfig.colorMode,
                            revealProgressProvider = verticalRowReveal,
                            horizontalSwitchProgressProvider = horizSwitchProgress,
                            horizontalDir = horizDir,
                            startRowIndex = 4,
                            onTileLongPressOverride = flashlightLongPress,
                        )
                    }

                    if (pages.size > 1) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(top = 2.dp),
                            horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            repeat(pages.size) { idx ->
                                val active = idx == pagerState.currentPage
                                Box(
                                    modifier =
                                        Modifier.size(
                                                width = if (active) 14.dp else 5.dp,
                                                height = 5.dp,
                                            )
                                            .clip(CircleShape)
                                            .background(
                                                if (active) Color(0xF0FFFFFF) else Color(0x55FFFFFF)
                                            )
                                )
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.height(22.dp))
                if (bottomContentPaddingPx > 0) Spacer(modifier = Modifier.height(16.dp))
                Spacer(modifier = Modifier.windowInsetsBottomHeight(WindowInsets.systemBars))
            }

            // 1:1 ColorOS 16 Source-Rect -> Center Morph Secondary Overlays
            // (`OplusQsSliderDetailAnimationManager` — COUI bounce=0.18, response=0.40)
            when (activeSecondary) {
                CosSecondarySheet.BRIGHTNESS -> {
                    ColorOsBrightnessSecondaryOverlay(
                        brightnessFraction = brightnessFraction,
                        brightnessAuto = brightnessVm.autoMode,
                        allTiles = allTiles,
                        sourceBounds = brightnessBounds,
                        onBrightnessDragging = { f -> dispatchBrightnessDrag(f, false) },
                        onBrightnessStopped = { f -> dispatchBrightnessDrag(f, true) },
                        onAutoBrightnessToggle = { brightnessVm.onIconClick() },
                        onDismiss = { activeSecondary = CosSecondarySheet.NONE },
                    )
                }
                CosSecondarySheet.VOLUME -> {
                    ColorOsVolumeSecondaryOverlay(
                        volumeState = volumeState,
                        volumeInteractor = volumeInteractor,
                        sourceBounds = volumeBounds,
                        onDismiss = { activeSecondary = CosSecondarySheet.NONE },
                    )
                }
                CosSecondarySheet.MEDIA -> {
                    YasSourceRectMorphContainer(
                        sourceBounds = mediaBounds,
                        onDismiss = { activeSecondary = CosSecondarySheet.NONE },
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
                CosSecondarySheet.FLASHLIGHT -> {
                    ColorOsFlashlightSecondaryOverlay(
                        sourceBounds = flashlightBounds,
                        onDismiss = { activeSecondary = CosSecondarySheet.NONE },
                    )
                }
                CosSecondarySheet.NONE -> Unit
            }
        }
    }
}

@Composable
private fun ColorOsHeaderRow(
    carrierText: String,
    hasGlass: Boolean,
    onEditClick: () -> Unit,
    onSettingsClick: ((com.android.systemui.animation.Expandable) -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val tokens = LocalYasSkinTokens.current
    val circleBg = if (hasGlass) Color(0x32FFFFFF) else Color(0x4D1E222A)
    // Exact COS_CPH2841 RE metrics: top=34dp (clears cutout!), Row1 Edit/Settings=38dp (34..72dp),
    // gap=14dp, Row2 Carrier=24dp (86..110dp) — LOCKED to exact same y=86dp as Notif Shade!
    Column(
        modifier = modifier.fillMaxWidth().padding(top = 34.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().height(38.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier =
                    Modifier.size(38.dp)
                        .yasGlassRegion(cornerRadius = 19.dp)
                        .clip(CircleShape)
                        .background(circleBg)
                        .border(0.75.dp, tokens.luminousBorder, CircleShape)
                        .clickable(onClick = onEditClick),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Rounded.Edit,
                    contentDescription = "Edit tiles",
                    tint = Color.White,
                    modifier = Modifier.size(18.dp),
                )
            }

            if (onSettingsClick != null) {
                Expandable(color = Color.Transparent, shape = CircleShape) { expandable ->
                    Box(
                        modifier =
                            Modifier.size(38.dp)
                                .yasGlassRegion(cornerRadius = 19.dp)
                                .clip(CircleShape)
                                .background(circleBg)
                                .border(0.75.dp, tokens.luminousBorder, CircleShape)
                                .clickable { onSettingsClick(expandable) },
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Settings,
                            contentDescription = "Settings",
                            tint = Color.White,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            }
        }

        // Row 2: 24dp tall aligned horizontally with `ShadeHeaderController` live status icons at y=86dp!
        Box(
            modifier = Modifier.fillMaxWidth().height(24.dp),
            contentAlignment = Alignment.CenterStart,
        ) {
            if (carrierText.isNotEmpty()) {
                Text(
                    text = carrierText,
                    color = Color(0xE6FFFFFF),
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/**
 * 1:1 ColorOS 16 3-segment Ringer pill (`Ring | Vibrate | Silent`, `62dp` tall — Photo 2 left!)
 * with full liquid COUI animations:
 * - White active capsule glides smoothly across slots via `COUI spring(0.72f, 438.6f)` with
 *   mid-flight horizontal jelly stretch (`1.0 -> 1.14 -> 1.0`).
 * - Per-mode iconic micro-motion on selection: Ring bell wiggle (`±16°`), Vibrate rapid horizontal
 *   buzz (`±3.5dp`), Silent tactile pop (`0.78 -> 1.08 -> 1.0`) + smooth color tint morph!
 */
@Composable
private fun ColorOsRingerSegmentRow(
    volumeState: YasVolumeUiState,
    volumeInteractor: YasControlCenterVolumeInteractor,
    hasGlass: Boolean,
    modifier: Modifier = Modifier,
) {
    val tokens = LocalYasSkinTokens.current
    val haptic = LocalHapticFeedback.current
    val pillShape = RoundedCornerShape(31.dp)
    val bg = if (hasGlass) tokens.inactiveGlassSurface else tokens.inactiveSurface

    val modes =
        remember {
            listOf(
                Triple(AudioManager.RINGER_MODE_NORMAL, Icons.Rounded.NotificationsActive, "Ring"),
                Triple(AudioManager.RINGER_MODE_VIBRATE, Icons.Rounded.Vibration, "Vibrate"),
                Triple(AudioManager.RINGER_MODE_SILENT, Icons.Rounded.NotificationsOff, "Silent"),
            )
        }
    val selectedIdx =
        when (volumeState.ringerMode) {
            AudioManager.RINGER_MODE_VIBRATE -> 1
            AudioManager.RINGER_MODE_SILENT -> 2
            else -> 0
        }

    // Smooth COUI sliding thumb position in [0f..2f] + per-mode icon micro-animations
    val thumbPos = remember { Animatable(selectedIdx.toFloat()) }
    val ringRotation = remember { Animatable(0f) }
    val vibrateOffsetX = remember { Animatable(0f) }
    val silentScale = remember { Animatable(1f) }

    LaunchedEffect(selectedIdx) {
        launch {
            thumbPos.animateTo(
                targetValue = selectedIdx.toFloat(),
                animationSpec = spring(dampingRatio = 0.72f, stiffness = 438.6f),
            )
        }
        when (selectedIdx) {
            0 -> {
                // Ring: crisp bell swing wiggle
                ringRotation.snapTo(0f)
                for (deg in listOf(18f, -15f, 10f, -6f, 0f)) {
                    ringRotation.animateTo(deg, tween(60))
                }
            }
            1 -> {
                // Vibrate: rapid horizontal buzz shake
                vibrateOffsetX.snapTo(0f)
                for (dx in listOf(-3.8f, 3.8f, -3.0f, 3.0f, -1.6f, 0f)) {
                    vibrateOffsetX.animateTo(dx, tween(42))
                }
            }
            2 -> {
                // Silent: tactile jelly pop
                silentScale.snapTo(0.76f)
                silentScale.animateTo(1f, spring(dampingRatio = 0.45f, stiffness = 520f))
            }
        }
    }

    BoxWithConstraints(
        modifier =
            modifier
                .height(62.dp)
                .yasGlassRegion(cornerRadius = 31.dp)
                .clip(pillShape)
                .background(bg)
                .border(0.75.dp, tokens.luminousBorder, pillShape)
                .padding(horizontal = 5.dp, vertical = 5.dp),
    ) {
        val segW = maxWidth / 3f

        // Sliding liquid white thumb behind the 3 icons (0 recomps during glide!)
        Box(
            modifier =
                Modifier.width(segW)
                    .height(52.dp)
                    .align(Alignment.CenterStart)
                    .graphicsLayer {
                        val pos = thumbPos.value
                        translationX = pos * segW.toPx()
                        // Liquid jelly stretch while mid-transition between slots
                        val frac = kotlin.math.abs(pos - kotlin.math.round(pos))
                        scaleX = 1f + frac * 0.28f
                        scaleY = 1f - frac * 0.08f
                    }
                    .clip(CircleShape)
                    .background(Color(0xF5FFFFFF))
        )

        Row(
            modifier = Modifier.fillMaxSize(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            modes.forEachIndexed { idx, (mode, icon, label) ->
                val selected = idx == selectedIdx
                val iconTint by
                    animateColorAsState(
                        targetValue =
                            if (selected) {
                                if (mode == AudioManager.RINGER_MODE_SILENT) tokens.accentRed
                                else tokens.accentBlue
                            } else {
                                Color(0xCCFFFFFF)
                            },
                        animationSpec = tween(180),
                        label = "CosRingerTint$idx",
                    )
                Box(
                    modifier =
                        Modifier.weight(1f)
                            .height(52.dp)
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null,
                            ) {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                volumeInteractor.setRingerMode(mode)
                            },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = icon,
                        contentDescription = label,
                        tint = iconTint,
                        modifier =
                            Modifier.size(21.dp).graphicsLayer {
                                when (idx) {
                                    0 -> rotationZ = ringRotation.value
                                    1 -> translationX = vibrateOffsetX.value.dp.toPx()
                                    2 -> {
                                        scaleX = silentScale.value
                                        scaleY = silentScale.value
                                    }
                                }
                            },
                    )
                }
            }
        }
    }
}

@Composable
private fun ColorOsMediaAndSlidersRow(
    mediaState: YasMediaUiState,
    mediaInteractor: YasControlCenterMediaInteractor,
    brightnessFraction: Float,
    brightnessAuto: Boolean,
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
                    .onGloballyPositioned { onMediaBounds(it.boundsInRoot()) },
        )

        YasFillSlider(
            fraction = brightnessFraction,
            icon = brightnessIconFor(brightnessFraction, brightnessAuto),
            activeIconTint = tokens.brightnessIconTint,
            contentDescription = "Display brightness",
            orientation = Orientation.Vertical,
            cornerRadius = 32.dp, // ColorOS 16 full-pill vertical slider (Photo 2 left!)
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
            cornerRadius = 32.dp,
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
                    .onGloballyPositioned { onVolumeBounds(it.boundsInRoot()) },
        )
    }
}
