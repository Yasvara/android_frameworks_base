/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.yasvara.qs.hyperos4

import android.media.AudioManager
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsBottomHeight
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Remove
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.android.compose.animation.Expandable
import com.android.systemui.brightness.domain.model.GammaBrightness
import com.android.systemui.brightness.ui.viewmodel.BrightnessSliderViewModel
import com.android.systemui.brightness.ui.viewmodel.Drag
import com.android.systemui.plugins.ActivityStarter
import com.android.systemui.qs.composefragment.viewmodel.QSFragmentComposeViewModel
import com.android.systemui.qs.panels.ui.compose.infinitegrid.SmallTileContent
import com.android.systemui.qs.panels.ui.viewmodel.EditModeViewModel
import com.android.systemui.qs.panels.ui.viewmodel.EditTileViewModel
import com.android.systemui.qs.panels.ui.viewmodel.TileViewModel
import com.android.systemui.qs.pipeline.shared.TileSpec
import com.android.systemui.statusbar.StatusBarState
import com.android.systemui.statusbar.policy.KeyguardStateController
import com.android.systemui.yasvara.qs.LocalYasBlurRegionCollector
import com.android.systemui.yasvara.qs.LocalYasGlassRevealAlpha
import com.android.systemui.yasvara.qs.LocalYasGlassSceneVisible
import com.android.systemui.yasvara.qs.YasGestureArbiter
import com.android.systemui.yasvara.qs.engine.QsLayoutSchema
import com.android.systemui.yasvara.qs.engine.YasQsKeyguardGuard
import com.android.systemui.yasvara.qs.engine.YasQsLayoutStore
import com.android.systemui.yasvara.qs.yasGlassRegion
import com.android.systemui.yasvara.skin.DEFAULT_HYPEROS4_TOKENS
import com.android.systemui.yasvara.skin.LocalYasSkinTokens
import com.android.systemui.yasvara.skin.YasQsRenderer
import com.android.systemui.yasvara.theme.YasKacaController
import com.android.systemui.yasvara.theme.YasKacaState
import com.android.systemui.yasvara.theme.YasQsConfig
import javax.inject.Inject
import kotlin.math.roundToInt
import kotlinx.coroutines.launch

/**
 * Lazy-bound (`Provider<YasQsRenderer>`) 1:1 HyperOS 4 (`OS4.0.4.0.XOLCNXM`) Control Center
 * renderer:
 * - Pure vertical spring scroll (zero horizontal pagination), reporting `canScrollUp`/`canScrollDown`
 *   to [YasGestureArbiter].
 * - Zero root recomposition: `brightnessVm`, `volumeInteractor`, `mediaInteractor`, and grid alpha
 *   transitions are isolated into leaf composables and `graphicsLayer` passes.
 * - Radial stagger entrance from top-right (`EXPAND_START_SCALE = 0.65f`) purely in `graphicsLayer`.
 * - Landscape two side-by-side 4-column panels separated by `27.4.dp`.
 * - Keyguard-safe inline Edit Mode gated by [YasQsKeyguardGuard] with 4-way spring drag-and-drop
 *   reorder (`MIN_TILE_COUNT = 8`), `YasQsLayoutStore` + `CurrentTilesInteractor` persistence, and
 *   `BackHandler`.
 */
class HyperOs4QsRenderer
@Inject
constructor(
    private val volumeInteractor: YasControlCenterVolumeInteractor,
    private val mediaInteractor: YasControlCenterMediaInteractor,
    private val activityStarter: ActivityStarter,
    private val keyguardStateController: KeyguardStateController,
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
                activityStarter = activityStarter,
                keyguardStateController = keyguardStateController,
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
    activityStarter: ActivityStarter? = null,
    keyguardStateController: KeyguardStateController? = null,
) {
    val baseTokens = LocalYasSkinTokens.current
    val tokens =
        remember(baseTokens, qsConfig.tileShape) {
            baseTokens.withTileShape(qsConfig.tileShape)
        }

    var wordlessLocal by remember(qsConfig.wordlessTiles) { mutableStateOf(qsConfig.wordlessTiles) }
    var activeSecondary by remember { mutableStateOf(HyperSecondarySheet.NONE) }
    var isSecondaryDismissing by remember { mutableStateOf(false) }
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
    val isEditing = editVm.isEditing

    // Observe Keyguard state reactively so Edit Mode is strictly gated and torn down on lock.
    var isKeyguardShowing by remember(keyguardStateController) {
        mutableStateOf(keyguardStateController?.isShowing ?: false)
    }
    DisposableEffect(keyguardStateController) {
        if (keyguardStateController == null) {
            onDispose {}
        } else {
            isKeyguardShowing = keyguardStateController.isShowing
            val callback =
                object : KeyguardStateController.Callback {
                    override fun onKeyguardShowingChanged() {
                        isKeyguardShowing = keyguardStateController.isShowing
                    }
                }
            keyguardStateController.addCallback(callback)
            onDispose { keyguardStateController.removeCallback(callback) }
        }
    }

    val canRenderEditMode =
        YasQsKeyguardGuard.canRenderEditMode(isKeyguardShowing, viewModel.statusBarState)
    val showInlineEdit = isEditing && canRenderEditMode

    LaunchedEffect(canRenderEditMode, isEditing) {
        if (isEditing && !canRenderEditMode) {
            YasQsKeyguardGuard.teardownOnKeyguardOrCollapse { editVm.stopEditing() }
        }
    }

    LaunchedEffect(activeSecondary) {
        if (activeSecondary == HyperSecondarySheet.NONE) {
            isSecondaryDismissing = false
        }
        YasQsKeyguardGuard.setSecondarySheetOpen(activeSecondary != HyperSecondarySheet.NONE)
    }

    // Pure vertical spring scroll: clear any stale pager state and report vertical scroll bounds
    // to YasGestureArbiter so upward swipe cleanly dismisses at bottom or when not scrollable.
    LaunchedEffect(scrollState) {
        YasGestureArbiter.updatePagerState(null, 0, 1)
        launch {
            snapshotFlow { scrollState.canScrollBackward to scrollState.canScrollForward }
                .collect { (canScrollUp, canScrollDown) ->
                    YasGestureArbiter.updateVerticalScrollState(
                        canScrollUp = canScrollUp,
                        canScrollDown = canScrollDown,
                    )
                }
        }
        launch {
            snapshotFlow {
                Triple(
                    scrollState.isScrollInProgress,
                    scrollState.canScrollForward,
                    scrollState.canScrollBackward,
                )
            }
                .collect { (scrolling, canScrollForward, canScrollBackward) ->
                    if (scrolling && (canScrollForward || canScrollBackward)) {
                        if (canScrollForward) {
                            if (YasGestureArbiter.state != YasGestureArbiter.State.VERTICAL_DISMISS) {
                                YasGestureArbiter.state = YasGestureArbiter.State.VERTICAL_SCROLL
                            }
                        } else if (YasGestureArbiter.state == YasGestureArbiter.State.VERTICAL_SCROLL) {
                            // At bottom boundary (!canScrollForward): release latch so upward
                            // dismiss is never blocked by bottom overscroll.
                            YasGestureArbiter.reset()
                        }
                    } else if (YasGestureArbiter.state == YasGestureArbiter.State.VERTICAL_SCROLL) {
                        YasGestureArbiter.reset()
                    }
                }
        }
    }
    DisposableEffect(Unit) {
        onDispose {
            YasGestureArbiter.updateVerticalScrollState(canScrollUp = false, canScrollDown = false)
            if (YasGestureArbiter.state == YasGestureArbiter.State.VERTICAL_SCROLL) {
                YasGestureArbiter.reset()
            }
        }
    }

    LaunchedEffect(viewModel) {
        launch {
            snapshotFlow { viewModel.isQsVisibleAndAnyShadeExpanded }
                .collect { visible ->
                    if (!visible) {
                        YasQsKeyguardGuard.teardownOnKeyguardOrCollapse { editVm.stopEditing() }
                        isSecondaryDismissing = false
                        activeSecondary = HyperSecondarySheet.NONE
                        isBrightnessDragging = false
                        isAnySliderDragging = false
                        scrollState.scrollTo(0)
                    }
                }
        }
        launch {
            snapshotFlow { viewModel.isQsFullyCollapsed }
                .collect { collapsed ->
                    if (collapsed) {
                        YasQsKeyguardGuard.teardownOnKeyguardOrCollapse { editVm.stopEditing() }
                        isSecondaryDismissing = false
                        activeSecondary = HyperSecondarySheet.NONE
                        isBrightnessDragging = false
                        isAnySliderDragging = false
                        scrollState.scrollTo(0)
                    }
                }
        }
        launch {
            snapshotFlow { viewModel.expansionState.progress <= 0.01f }
                .collect { closed ->
                    if (closed && scrollState.value != 0) {
                        scrollState.scrollTo(0)
                    }
                }
        }
    }

    // Zero root recomposition: drive mirrorOtherAlpha and mainGridAlpha via Animatables read
    // strictly inside graphicsLayer draw/layer passes.
    val mirrorOtherAlphaAnim = remember { Animatable(1f) }
    LaunchedEffect(isBrightnessDragging, activeSecondary) {
        val target =
            if (isBrightnessDragging && activeSecondary == HyperSecondarySheet.NONE) 0.06f else 1f
        mirrorOtherAlphaAnim.animateTo(target, tween(160))
    }

    val mainGridAlphaAnim = remember { Animatable(1f) }
    LaunchedEffect(activeSecondary, isSecondaryDismissing) {
        val target =
            if (activeSecondary == HyperSecondarySheet.NONE || isSecondaryDismissing) 1f else 0f
        mainGridAlphaAnim.animateTo(target, tween(160))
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
                val raw =
                    if (isOnKeyguard) {
                        val kgP = viewModel.rawQsExpansion.takeIf { it.isFinite() } ?: 0f
                        YasKacaController.verticalMorphProgress(kgP)
                    } else {
                        val qsP =
                            viewModel.expansionState.progress
                                .takeIf { it.isFinite() }
                                ?.coerceIn(0f, 1f) ?: 0f
                        val panelP =
                            viewModel.panelExpansionFraction
                                .takeIf { it.isFinite() }
                                ?.coerceIn(0f, 1f) ?: 0f
                        if (qsConfig.isSplitSwipeEffective) {
                            if (YasKacaState.isHorizontalSwitching) {
                                YasKacaController.horizontalCcReveal(qsP)
                            } else if (qsP > 0.05f ||
                                (YasKacaState.isPullingControlCenter && panelP < 0.35f)
                            ) {
                                YasKacaController.verticalMorphProgress(panelP)
                            } else {
                                0f
                            }
                        } else {
                            YasKacaController.verticalMorphProgress(qsP)
                        }
                    }
                if (raw.isFinite()) raw.coerceIn(0f, 1f) else 0f
            }
        }
    val verticalRowReveal =
        remember(viewModel, qsConfig.isSplitSwipeEffective) {
            {
                YasKacaState.gestureStateRevision.intValue
                val isOnKeyguard = viewModel.statusBarState == StatusBarState.KEYGUARD
                val raw =
                    if (isOnKeyguard) {
                        viewModel.rawQsExpansion
                    } else if (qsConfig.isSplitSwipeEffective) {
                        if (YasKacaState.isHorizontalSwitching) 1f
                        else viewModel.panelExpansionFraction
                    } else {
                        viewModel.expansionState.progress
                    }
                if (raw.isFinite()) raw.coerceIn(0f, 1f) else 0f
            }
        }
    val ccGlassAlpha =
        remember(viewModel, qsConfig.isSplitSwipeEffective) {
            {
                YasKacaState.gestureStateRevision.intValue
                val reveal = ccRevealAlpha().takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: 0f
                if (reveal <= 0.02f) {
                    0f
                } else if (YasKacaState.isHorizontalSwitching) {
                    reveal
                } else {
                    val v = verticalRowReveal().takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: 0f
                    val morph =
                        YasKacaController.verticalMorphProgress(v)
                            .takeIf { it.isFinite() }
                            ?.coerceIn(0f, 1f) ?: 0f
                    (morph * reveal).coerceIn(0f, 1f)
                }
            }
        }
    val ccGlassVisible =
        remember(viewModel) {
            {
                viewModel.isQsVisibleAndAnyShadeExpanded &&
                    !viewModel.isEditing &&
                    (activeSecondary == HyperSecondarySheet.NONE || isSecondaryDismissing) &&
                    ccGlassAlpha() > 0.02f
            }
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

            // Notification Shade Big-Clock Header (only visible when Notification Shade is showing).
            if (qsConfig.isSplitSwipeEffective && !isSplitShadePane && !showInlineEdit) {
                YasNotificationShadeHeader(
                    isColorOs = false,
                    modifier =
                        Modifier.align(Alignment.TopStart).graphicsLayer {
                            YasKacaState.gestureStateRevision.intValue
                            val isOnKeyguard = viewModel.statusBarState == StatusBarState.KEYGUARD
                            val isHorizontalSwitch = !isOnKeyguard && YasKacaState.isHorizontalSwitching
                            val rawQsP = viewModel.expansionState.progress
                            val qsP = if (rawQsP.isFinite()) rawQsP.coerceIn(0f, 1f) else 0f
                            val rawPanelP = viewModel.panelExpansionFraction
                            val panelP = if (rawPanelP.isFinite()) rawPanelP.coerceIn(0f, 1f) else 0f
                            val blockedByCcPull =
                                !isHorizontalSwitch &&
                                    (qsP > 0.05f ||
                                        (YasKacaState.isPullingControlCenter && panelP < 0.35f))
                            if (isOnKeyguard || blockedByCcPull) {
                                alpha = 0f
                                return@graphicsLayer
                            }
                            transformOrigin = TransformOrigin(if (isRtl) 1f else 0f, 0f)
                            if (isHorizontalSwitch) {
                                val travel = (maxWidth.toPx() * 0.48f).coerceAtLeast(1f)
                                val exitSign = if (swipeToNotifPositiveX) -1f else 1f
                                val notifA =
                                    (1f - ((qsP - 0.15f) / 0.70f).coerceIn(0f, 1f)) *
                                        (panelP / 0.35f).coerceIn(0f, 1f)
                                alpha = if (notifA.isFinite()) notifA.coerceIn(0f, 1f) else 0f
                                val tx = qsP * exitSign * travel
                                translationX = if (tx.isFinite()) tx else 0f
                                translationY = 0f
                                scaleX = 1f
                                scaleY = 1f
                            } else {
                                val notifA =
                                    ((1f - qsP * 2.0f) * (panelP / 0.35f).coerceIn(0f, 1f))
                                        .coerceIn(0f, 1f)
                                alpha = if (notifA.isFinite()) notifA else 0f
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

            if (showInlineEdit) {
                // Keyguard-Safe Inline Edit Mode: hides big connectivity cards, media, and sliders;
                // supports 4-way spring drag-and-drop reorder, MIN_TILE_COUNT=8, BackHandler,
                // and persists to YasQsLayoutStore + CurrentTilesInteractor.
                HyperOs4InlineEditContent(
                    editVm = editVm,
                    scrollState = scrollState,
                    columns = qsConfig.columnsPortrait.coerceIn(3, 5),
                    wordless = wordlessLocal,
                    onToggleWordless = { wordlessLocal = !wordlessLocal },
                    onExitEdit = {
                        YasQsKeyguardGuard.teardownOnKeyguardOrCollapse { editVm.stopEditing() }
                    },
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                val systemBarsBottomDp =
                    WindowInsets.systemBars.asPaddingValues().calculateBottomPadding()
                val scrollBottomPaddingDp =
                    HyperOs4Tokens.FooterBottomSpace +
                        (if (bottomContentPaddingPx > 0) 16.dp else 0.dp) +
                        systemBarsBottomDp
                val mainGridGlassRevealAlpha =
                    remember(ccRevealAlpha, mainGridAlphaAnim) {
                        {
                            val reveal =
                                ccRevealAlpha().takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: 0f
                            val gridA =
                                mainGridAlphaAnim.value
                                    .takeIf { it.isFinite() }
                                    ?.coerceIn(0f, 1f) ?: 1f
                            (reveal * gridA).coerceIn(0f, 1f)
                        }
                    }

                CompositionLocalProvider(
                    LocalYasGlassRevealAlpha provides mainGridGlassRevealAlpha,
                ) {
                    Column(
                        modifier =
                            Modifier.fillMaxSize()
                                .graphicsLayer {
                                    val isOnKeyguard =
                                        viewModel.statusBarState == StatusBarState.KEYGUARD
                                    val isHorizontalSwitch =
                                        !isOnKeyguard && YasKacaState.isHorizontalSwitching
                                    val gridAlpha =
                                        mainGridAlphaAnim.value
                                            .takeIf { it.isFinite() }
                                            ?.coerceIn(0f, 1f) ?: 1f
                                    if (qsConfig.isSplitSwipeEffective &&
                                        !isSplitShadePane &&
                                        isHorizontalSwitch
                                    ) {
                                        val qsP =
                                            viewModel.expansionState.progress
                                                .takeIf { it.isFinite() }
                                                ?.coerceIn(0f, 1f) ?: 0f
                                        val ccA = ((qsP - 0.15f) / 0.70f).coerceIn(0f, 1f)
                                        alpha = (ccA * gridAlpha).coerceIn(0f, 1f)
                                        val travel = (maxWidth.toPx() * 0.48f).coerceAtLeast(1f)
                                        val enterSign = if (swipeToNotifPositiveX) 1f else -1f
                                        val tx = (1f - qsP) * enterSign * travel
                                        translationX = if (tx.isFinite()) tx else 0f
                                    } else {
                                        val ccA =
                                            ccRevealAlpha()
                                                .takeIf { it.isFinite() }
                                                ?.coerceIn(0f, 1f) ?: 0f
                                        alpha = (ccA * gridAlpha).coerceIn(0f, 1f)
                                        translationX = 0f
                                    }
                                    val s =
                                        (0.94f + 0.06f * gridAlpha).takeIf { it.isFinite() } ?: 1f
                                    scaleX = s
                                    scaleY = s
                                },
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        // Portrait: pin HyperOs4Header outside verticalScroll so Mon, Dec 14 stays
                        // 0-frame locked with ShadeHeaderController's status icons at sbTopPx+105dp.
                        if (!isSplitShadePane && !useTwoPane) {
                            HyperOs4Header(
                                modifier =
                                    Modifier.fillMaxWidth()
                                        .padding(horizontal = HyperOs4Tokens.HorizontalMargin)
                                        .hyperRadialReveal(
                                            rowIndex = 0,
                                            progressProvider = verticalRowReveal,
                                            horizontalSwitchProgressProvider = horizSwitchProgress,
                                            horizontalDir = horizDir,
                                        )
                                        .graphicsLayer {
                                            alpha =
                                                mirrorOtherAlphaAnim.value
                                                    .takeIf { it.isFinite() }
                                                    ?.coerceIn(0f, 1f) ?: 1f
                                        },
                            )
                        }

                        Column(
                            modifier =
                                Modifier.weight(1f)
                                    .fillMaxWidth()
                                    .clipToBounds()
                                    .graphicsLayer {
                                        compositingStrategy = CompositingStrategy.Offscreen
                                    }
                                    .drawWithContent {
                                        drawContent()
                                        if (!isSplitShadePane && !useTwoPane && size.height > 1f) {
                                            val fadePx =
                                                minOf(
                                                        18.dp.toPx(),
                                                        scrollState.value.toFloat(),
                                                    )
                                                    .coerceIn(0f, size.height)
                                            if (fadePx.isFinite() && fadePx > 0.5f) {
                                                drawRect(
                                                    brush =
                                                        Brush.verticalGradient(
                                                            colors =
                                                                listOf(
                                                                    Color.Transparent,
                                                                    Color.Black,
                                                                ),
                                                            startY = 0f,
                                                            endY = fadePx,
                                                        ),
                                                    size = Size(size.width, fadePx),
                                                    blendMode = BlendMode.DstIn,
                                                )
                                            }
                                        }
                                    }
                                    .verticalScroll(scrollState, enabled = !isAnySliderDragging)
                                    .padding(
                                        start = HyperOs4Tokens.HorizontalMargin,
                                        end = HyperOs4Tokens.HorizontalMargin,
                                        top =
                                            when {
                                                !isSplitShadePane && !useTwoPane ->
                                                    HyperOs4Tokens.Gutter
                                                isSplitShadePane -> 8.dp
                                                else -> 0.dp
                                            },
                                        bottom = scrollBottomPaddingDp,
                                    ),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(HyperOs4Tokens.Gutter),
                        ) {
                            if (!isSplitShadePane && useTwoPane) {
                                HyperOs4Header(
                                    modifier =
                                        Modifier.fillMaxWidth()
                                            .hyperRadialReveal(
                                                rowIndex = 0,
                                                progressProvider = verticalRowReveal,
                                                horizontalSwitchProgressProvider =
                                                    horizSwitchProgress,
                                                horizontalDir = horizDir,
                                            )
                                            .graphicsLayer {
                                                alpha =
                                                    mirrorOtherAlphaAnim.value
                                                        .takeIf { it.isFinite() }
                                                        ?.coerceIn(0f, 1f) ?: 1f
                                            },
                                )
                            }

                            if (useTwoPane) {
                                // Landscape: 2 side-by-side 4-column panels separated by 27.4.dp center gap.
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement =
                                        Arrangement.spacedBy(HyperOs4Tokens.LandscapePanelGap),
                                ) {
                                    Column(
                                        modifier = Modifier.weight(1f),
                                        verticalArrangement =
                                            Arrangement.spacedBy(HyperOs4Tokens.Gutter),
                                    ) {
                                        HyperOs4ConnectivityRow(
                                            tiles = heroTiles,
                                            colorMode = qsConfig.colorMode,
                                            modifier =
                                                Modifier.hyperRadialReveal(
                                                        rowIndex = 1,
                                                        progressProvider = verticalRowReveal,
                                                        horizontalSwitchProgressProvider =
                                                            horizSwitchProgress,
                                                        horizontalDir = horizDir,
                                                    )
                                                    .graphicsLayer {
                                                        alpha =
                                                            mirrorOtherAlphaAnim.value
                                                                .takeIf { it.isFinite() }
                                                                ?.coerceIn(0f, 1f) ?: 1f
                                                    },
                                        )
                                        HyperOs4MediaAndSlidersBlock(
                                            brightnessVm = brightnessVm,
                                            volumeInteractor = volumeInteractor,
                                            mediaInteractor = mediaInteractor,
                                            mirrorOtherAlphaProvider = {
                                                mirrorOtherAlphaAnim.value
                                            },
                                            activeSecondaryProvider = { activeSecondary },
                                            onBrightnessDragStateChanged = { dragging ->
                                                isBrightnessDragging = dragging
                                            },
                                            onBrightnessLongPress = {
                                                isBrightnessDragging = false
                                                isSecondaryDismissing = false
                                                activeSecondary = HyperSecondarySheet.BRIGHTNESS
                                            },
                                            onVolumeLongPress = {
                                                isSecondaryDismissing = false
                                                activeSecondary = HyperSecondarySheet.VOLUME
                                            },
                                            onOpenMediaSheet = {
                                                isSecondaryDismissing = false
                                                activeSecondary = HyperSecondarySheet.MEDIA
                                            },
                                            onMediaBounds = {
                                                if (activeSecondary == HyperSecondarySheet.NONE) {
                                                    mediaBounds = it
                                                }
                                            },
                                            onBrightnessBounds = {
                                                if (activeSecondary == HyperSecondarySheet.NONE) {
                                                    brightnessBounds = it
                                                }
                                            },
                                            onVolumeBounds = {
                                                if (activeSecondary == HyperSecondarySheet.NONE) {
                                                    volumeBounds = it
                                                }
                                            },
                                            onSliderDragActiveChanged = { isAnySliderDragging = it },
                                            modifier =
                                                Modifier.hyperRadialReveal(
                                                    rowIndex = 2,
                                                    progressProvider = verticalRowReveal,
                                                    horizontalSwitchProgressProvider =
                                                        horizSwitchProgress,
                                                    horizontalDir = horizDir,
                                                ),
                                        )
                                    }

                                    Column(
                                        modifier =
                                            Modifier.weight(1f).graphicsLayer {
                                                alpha =
                                                    mirrorOtherAlphaAnim.value
                                                        .takeIf { it.isFinite() }
                                                        ?.coerceIn(0f, 1f) ?: 1f
                                            },
                                        verticalArrangement =
                                            Arrangement.spacedBy(HyperOs4Tokens.Gutter),
                                    ) {
                                        HyperOs4TileGrid(
                                            tiles = gridTiles,
                                            columns = HyperOs4Tokens.COLUMNS_PORTRAIT,
                                            wordless = wordlessLocal,
                                            colorMode = qsConfig.colorMode,
                                            revealProgressProvider = verticalRowReveal,
                                            horizontalSwitchProgressProvider = horizSwitchProgress,
                                            horizontalDir = horizDir,
                                            startRowIndex = 1,
                                            onTileLongPressOverride = { tile, bounds ->
                                                if (tile.spec.spec.equals(
                                                        "flashlight",
                                                        ignoreCase = true,
                                                    )
                                                ) {
                                                    if (activeSecondary ==
                                                        HyperSecondarySheet.NONE
                                                    ) {
                                                        flashlightBounds = bounds
                                                    }
                                                    isSecondaryDismissing = false
                                                    activeSecondary =
                                                        HyperSecondarySheet.FLASHLIGHT
                                                    true
                                                } else {
                                                    false
                                                }
                                            },
                                        )
                                    }
                                }
                            } else {
                                Column(
                                    modifier =
                                        Modifier.fillMaxWidth()
                                            .widthIn(max = HyperOs4Tokens.PanelWidth),
                                    verticalArrangement =
                                        Arrangement.spacedBy(HyperOs4Tokens.Gutter),
                                ) {
                                    HyperOs4ConnectivityRow(
                                        tiles = heroTiles,
                                        colorMode = qsConfig.colorMode,
                                        modifier =
                                            Modifier.hyperRadialReveal(
                                                    rowIndex = 1,
                                                    progressProvider = verticalRowReveal,
                                                    horizontalSwitchProgressProvider =
                                                        horizSwitchProgress,
                                                    horizontalDir = horizDir,
                                                )
                                                .graphicsLayer {
                                                    alpha =
                                                        mirrorOtherAlphaAnim.value
                                                            .takeIf { it.isFinite() }
                                                            ?.coerceIn(0f, 1f) ?: 1f
                                                },
                                    )

                                    HyperOs4MediaAndSlidersBlock(
                                        brightnessVm = brightnessVm,
                                        volumeInteractor = volumeInteractor,
                                        mediaInteractor = mediaInteractor,
                                        mirrorOtherAlphaProvider = {
                                            mirrorOtherAlphaAnim.value
                                        },
                                        activeSecondaryProvider = { activeSecondary },
                                        onBrightnessDragStateChanged = { dragging ->
                                            isBrightnessDragging = dragging
                                        },
                                        onBrightnessLongPress = {
                                            isBrightnessDragging = false
                                            isSecondaryDismissing = false
                                            activeSecondary = HyperSecondarySheet.BRIGHTNESS
                                        },
                                        onVolumeLongPress = {
                                            isSecondaryDismissing = false
                                            activeSecondary = HyperSecondarySheet.VOLUME
                                        },
                                        onOpenMediaSheet = {
                                            isSecondaryDismissing = false
                                            activeSecondary = HyperSecondarySheet.MEDIA
                                        },
                                        onMediaBounds = {
                                            if (activeSecondary == HyperSecondarySheet.NONE) {
                                                mediaBounds = it
                                            }
                                        },
                                        onBrightnessBounds = {
                                            if (activeSecondary == HyperSecondarySheet.NONE) {
                                                brightnessBounds = it
                                            }
                                        },
                                        onVolumeBounds = {
                                            if (activeSecondary == HyperSecondarySheet.NONE) {
                                                volumeBounds = it
                                            }
                                        },
                                        onSliderDragActiveChanged = { isAnySliderDragging = it },
                                        modifier =
                                            Modifier.hyperRadialReveal(
                                                rowIndex = 2,
                                                progressProvider = verticalRowReveal,
                                                horizontalSwitchProgressProvider =
                                                    horizSwitchProgress,
                                                horizontalDir = horizDir,
                                            ),
                                    )

                                    HyperOs4TileGrid(
                                        tiles = gridTiles,
                                        columns = qsConfig.columnsPortrait,
                                        wordless = wordlessLocal,
                                        colorMode = qsConfig.colorMode,
                                        revealProgressProvider = verticalRowReveal,
                                        horizontalSwitchProgressProvider = horizSwitchProgress,
                                        horizontalDir = horizDir,
                                        startRowIndex = 3,
                                        onTileLongPressOverride = { tile, bounds ->
                                            if (tile.spec.spec.equals(
                                                    "flashlight",
                                                    ignoreCase = true,
                                                )
                                            ) {
                                                if (activeSecondary == HyperSecondarySheet.NONE) {
                                                    flashlightBounds = bounds
                                                }
                                                isSecondaryDismissing = false
                                                activeSecondary = HyperSecondarySheet.FLASHLIGHT
                                                true
                                            } else {
                                                false
                                            }
                                        },
                                        modifier =
                                            Modifier.graphicsLayer {
                                                alpha =
                                                    mirrorOtherAlphaAnim.value
                                                        .takeIf { it.isFinite() }
                                                        ?.coerceIn(0f, 1f) ?: 1f
                                            },
                                    )
                                }
                            }

                            // Bottom 120.dp-radius Edit pill + Settings shortcut leaf.
                            HyperOs4FooterLeaf(
                                viewModel = viewModel,
                                hasGlass = hasGlass,
                                luminousBorder = tokens.luminousBorder,
                                mirrorOtherAlphaProvider = { mirrorOtherAlphaAnim.value },
                                onEditClick = {
                                    YasQsKeyguardGuard.requestEditMode(activityStarter) {
                                        editVm.startEditing()
                                    }
                                },
                            )
                        }
                    }
                }

                // Secondary Panels isolated in a leaf composable so main root never collects
                // brightness/volume/media flows.
                if (activeSecondary != HyperSecondarySheet.NONE) {
                    HyperOs4SecondaryOverlayHost(
                        activeSecondary = activeSecondary,
                        brightnessVm = brightnessVm,
                        volumeInteractor = volumeInteractor,
                        mediaInteractor = mediaInteractor,
                        allTiles = allTiles,
                        mediaBounds = mediaBounds,
                        brightnessBounds = brightnessBounds,
                        volumeBounds = volumeBounds,
                        flashlightBounds = flashlightBounds,
                        onDismissStart = { isSecondaryDismissing = true },
                        onDismiss = {
                            isSecondaryDismissing = false
                            activeSecondary = HyperSecondarySheet.NONE
                        },
                    )
                }
            }
        }
    }
}

/**
 * Pure `graphicsLayer` radial stagger entrance from top-right (`EXPAND_START_SCALE = 0.65f`),
 * causing zero recompositions during shade pull-down or horizontal switching.
 */
private fun Modifier.hyperRadialReveal(
    rowIndex: Int,
    progressProvider: () -> Float,
    horizontalSwitchProgressProvider: (() -> Float)? = null,
    horizontalDir: Float = 1f,
): Modifier =
    this.graphicsLayer {
        val rawIn = progressProvider()
        val raw = if (rawIn.isFinite()) rawIn.coerceIn(0f, 1f) else 0f
        val fastP = (raw / 0.92f).coerceIn(0f, 1f)
        val delay = (rowIndex * 0.032f).coerceAtMost(0.16f)
        val local = ((fastP - delay) / (1f - delay).coerceAtLeast(0.2f)).coerceIn(0f, 1f)
        val inv = 1f - local
        val eased = (1f - inv * inv * inv).takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: 0f
        alpha = eased
        val s =
            (HyperOs4Tokens.EXPAND_START_SCALE +
                    (1f - HyperOs4Tokens.EXPAND_START_SCALE) * eased)
                .takeIf { it.isFinite() } ?: 1f
        scaleX = s
        scaleY = s
        transformOrigin = TransformOrigin(0.92f, 0f)
        val shiftYDp = (18f + rowIndex * 11f).coerceAtMost(64f)
        val ty = (1f - eased) * (-shiftYDp.dp.toPx())
        translationY = if (ty.isFinite()) ty else 0f
        val rawHp = horizontalSwitchProgressProvider?.invoke() ?: 1f
        val hP = if (rawHp.isFinite()) rawHp.coerceIn(0f, 1f) else 1f
        val pullShiftX = (1f - eased) * (10.dp.toPx())
        val switchShiftX = (1f - hP) * horizontalDir * (14f + rowIndex * 4f).dp.toPx()
        val tx = pullShiftX + switchShiftX
        translationX = if (tx.isFinite()) tx else 0f
    }

@Composable
private fun HyperOs4MediaAndSlidersBlock(
    brightnessVm: BrightnessSliderViewModel,
    volumeInteractor: YasControlCenterVolumeInteractor,
    mediaInteractor: YasControlCenterMediaInteractor,
    mirrorOtherAlphaProvider: () -> Float,
    activeSecondaryProvider: () -> HyperSecondarySheet,
    onBrightnessDragStateChanged: (Boolean) -> Unit,
    onBrightnessLongPress: () -> Unit,
    onVolumeLongPress: () -> Unit,
    onOpenMediaSheet: () -> Unit,
    onMediaBounds: (Rect) -> Unit,
    onBrightnessBounds: (Rect) -> Unit,
    onVolumeBounds: (Rect) -> Unit,
    onSliderDragActiveChanged: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(HyperOs4Tokens.Gutter),
    ) {
        HyperOs4MediaLeaf(
            mediaInteractor = mediaInteractor,
            onOpenMediaSheet = onOpenMediaSheet,
            modifier =
                Modifier.weight(2f)
                    .onGloballyPositioned { onMediaBounds(it.boundsInRoot()) }
                    .graphicsLayer { alpha = mirrorOtherAlphaProvider() },
        )

        HyperOs4BrightnessSliderLeaf(
            brightnessVm = brightnessVm,
            onBrightnessDragStateChanged = onBrightnessDragStateChanged,
            onBrightnessLongPress = onBrightnessLongPress,
            onSliderDragActiveChanged = onSliderDragActiveChanged,
            modifier =
                Modifier.weight(1f)
                    .onGloballyPositioned { onBrightnessBounds(it.boundsInRoot()) }
                    .graphicsLayer {
                        alpha =
                            if (activeSecondaryProvider() == HyperSecondarySheet.BRIGHTNESS) 0f
                            else 1f
                    },
        )

        HyperOs4VolumeSliderLeaf(
            volumeInteractor = volumeInteractor,
            onVolumeLongPress = onVolumeLongPress,
            onSliderDragActiveChanged = onSliderDragActiveChanged,
            modifier =
                Modifier.weight(1f)
                    .onGloballyPositioned { onVolumeBounds(it.boundsInRoot()) }
                    .graphicsLayer {
                        val base = mirrorOtherAlphaProvider().let { if (it.isFinite()) it else 1f }
                        alpha =
                            if (activeSecondaryProvider() == HyperSecondarySheet.VOLUME) 0f
                            else base.coerceIn(0f, 1f)
                    },
        )
    }
}

/** Leaf composable isolating `mediaInteractor.state` from root recomposition. */
@Composable
private fun HyperOs4MediaLeaf(
    mediaInteractor: YasControlCenterMediaInteractor,
    onOpenMediaSheet: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val mediaState by
        mediaInteractor.state.collectAsStateWithLifecycle(initialValue = YasMediaUiState())
    HyperOs4MediaCard(
        mediaState = mediaState,
        onPlayPause = { mediaInteractor.togglePlayPause(mediaState) },
        onPrev = { mediaInteractor.skipPrevious(mediaState) },
        onNext = { mediaInteractor.skipNext(mediaState) },
        onOpenApp = onOpenMediaSheet,
        onOpenOutputSwitcher = onOpenMediaSheet,
        modifier = modifier,
    )
}

/** Leaf composable isolating `brightnessVm` state reads from root recomposition. */
@Composable
private fun HyperOs4BrightnessSliderLeaf(
    brightnessVm: BrightnessSliderViewModel,
    onBrightnessDragStateChanged: (Boolean) -> Unit,
    onBrightnessLongPress: () -> Unit,
    onSliderDragActiveChanged: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    val minGamma = brightnessVm.minBrightness.value
    val maxGamma = brightnessVm.maxBrightness.value.coerceAtLeast(minGamma + 1)
    val currentGamma = brightnessVm.currentBrightness.value
    val brightnessFraction =
        if (currentGamma < 0) {
            0.5f
        } else {
            ((currentGamma - minGamma).toFloat() / (maxGamma - minGamma).toFloat()).coerceIn(0f, 1f)
        }

    fun dispatchBrightnessDrag(f: Float, stopped: Boolean) {
        val gamma =
            (minGamma + (maxGamma - minGamma) * f).roundToInt().coerceIn(minGamma, maxGamma)
        scope.launch {
            brightnessVm.onDrag(
                if (stopped) Drag.Stopped(GammaBrightness(gamma))
                else Drag.Dragging(GammaBrightness(gamma))
            )
        }
    }

    HyperOs4VerticalSlider(
        fraction = brightnessFraction,
        icon = brightnessIconFor(brightnessFraction, brightnessVm.autoMode),
        activeIconTint = HyperOs4Tokens.SliderIconBrightness,
        contentDescription = "Display brightness",
        sliderId = "hyperos4_brightness",
        onValueChange = { f ->
            onBrightnessDragStateChanged(true)
            dispatchBrightnessDrag(f, stopped = false)
        },
        onValueChangeFinished = { f ->
            onBrightnessDragStateChanged(false)
            dispatchBrightnessDrag(f, stopped = true)
        },
        onIconClick = { brightnessVm.onIconClick() },
        onLongPress = onBrightnessLongPress,
        onDragActiveChanged = { active ->
            onSliderDragActiveChanged(active)
            if (!active) onBrightnessDragStateChanged(false)
        },
        modifier = modifier,
    )
}

/** Leaf composable isolating `volumeInteractor.state` from root recomposition. */
@Composable
private fun HyperOs4VolumeSliderLeaf(
    volumeInteractor: YasControlCenterVolumeInteractor,
    onVolumeLongPress: () -> Unit,
    onSliderDragActiveChanged: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val volumeState by
        volumeInteractor.state.collectAsStateWithLifecycle(initialValue = YasVolumeUiState())

    HyperOs4VerticalSlider(
        fraction = volumeState.musicFraction,
        icon = volumeIconFor(volumeState.musicFraction, volumeState.musicMuted),
        activeIconTint = HyperOs4Tokens.SliderIconVolume,
        contentDescription = "Media volume",
        sliderId = "hyperos4_volume",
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
        modifier = modifier,
    )
}

/** Leaf composable isolating `footerActionsViewModel.settings` and hosting the 120.dp-radius Edit pill. */
@Composable
private fun HyperOs4FooterLeaf(
    viewModel: QSFragmentComposeViewModel,
    hasGlass: Boolean,
    luminousBorder: Color,
    mirrorOtherAlphaProvider: () -> Float,
    onEditClick: () -> Unit,
) {
    val settingsButton by viewModel.footerActionsViewModel.settings.collectAsStateWithLifecycle(null)
    val editShape = RoundedCornerShape(HyperOs4Tokens.EditPillCornerRadius)

    Row(
        modifier =
            Modifier.fillMaxWidth()
                .padding(top = 6.dp)
                .graphicsLayer { alpha = mirrorOtherAlphaProvider() },
        horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier =
                Modifier.height(36.dp)
                    .yasGlassRegion(cornerRadius = HyperOs4Tokens.EditPillCornerRadius)
                    .clip(editShape)
                    .background(if (hasGlass) Color(0x32FFFFFF) else Color(0x4D1E222A))
                    .border(0.85.dp, luminousBorder, editShape)
                    .clickable(onClick = onEditClick)
                    .padding(horizontal = 24.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = "Edit",
                color = HyperOs4Tokens.EditButtonText,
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
                            .border(0.85.dp, luminousBorder, CircleShape)
                            .clickable { openSettings(expandable) },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Settings,
                        contentDescription = "Settings",
                        tint = HyperOs4Tokens.EditButtonText,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
        }
    }
}

/** Leaf host for secondary panels so main root stays isolated from brightness/volume/media flows. */
@Composable
private fun HyperOs4SecondaryOverlayHost(
    activeSecondary: HyperSecondarySheet,
    brightnessVm: BrightnessSliderViewModel,
    volumeInteractor: YasControlCenterVolumeInteractor,
    mediaInteractor: YasControlCenterMediaInteractor,
    allTiles: List<TileViewModel>,
    mediaBounds: Rect?,
    brightnessBounds: Rect?,
    volumeBounds: Rect?,
    flashlightBounds: Rect?,
    onDismissStart: () -> Unit,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    when (activeSecondary) {
        HyperSecondarySheet.BRIGHTNESS -> {
            val minGamma = brightnessVm.minBrightness.value
            val maxGamma = brightnessVm.maxBrightness.value.coerceAtLeast(minGamma + 1)
            val currentGamma = brightnessVm.currentBrightness.value
            val brightnessFraction =
                if (currentGamma < 0) {
                    0.5f
                } else {
                    ((currentGamma - minGamma).toFloat() / (maxGamma - minGamma).toFloat())
                        .coerceIn(0f, 1f)
                }
            fun dispatchBrightness(f: Float, stopped: Boolean) {
                val gamma =
                    (minGamma + (maxGamma - minGamma) * f).roundToInt().coerceIn(minGamma, maxGamma)
                scope.launch {
                    brightnessVm.onDrag(
                        if (stopped) Drag.Stopped(GammaBrightness(gamma))
                        else Drag.Dragging(GammaBrightness(gamma))
                    )
                }
            }
            HyperOs4BrightnessSecondaryOverlay(
                brightnessFraction = brightnessFraction,
                brightnessAuto = brightnessVm.autoMode,
                allTiles = allTiles,
                sourceBounds = brightnessBounds,
                onBrightnessDragging = { f -> dispatchBrightness(f, stopped = false) },
                onBrightnessStopped = { f -> dispatchBrightness(f, stopped = true) },
                onAutoBrightnessToggle = { brightnessVm.onIconClick() },
                onDismissStart = onDismissStart,
                onDismiss = onDismiss,
            )
        }
        HyperSecondarySheet.VOLUME -> {
            val volumeState by
                volumeInteractor.state.collectAsStateWithLifecycle(initialValue = YasVolumeUiState())
            HyperOs4VolumeSecondaryOverlay(
                volumeState = volumeState,
                volumeInteractor = volumeInteractor,
                sourceBounds = volumeBounds,
                onDismissStart = onDismissStart,
                onDismiss = onDismiss,
            )
        }
        HyperSecondarySheet.MEDIA -> {
            val mediaState by
                mediaInteractor.state.collectAsStateWithLifecycle(initialValue = YasMediaUiState())
            val volumeState by
                volumeInteractor.state.collectAsStateWithLifecycle(initialValue = YasVolumeUiState())
            YasSourceRectMorphContainer(
                sourceBounds = mediaBounds,
                onDismissStart = onDismissStart,
                onDismiss = onDismiss,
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
                onDismissStart = onDismissStart,
                onDismiss = onDismiss,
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

/**
 * Keyguard-safe inline Edit Mode for HyperOS 4 Control Center:
 * - Hides big connectivity cards, media card, and vertical sliders.
 * - 4-way spring drag-and-drop reorder on active circular tiles (`MIN_TILE_COUNT = 8`).
 * - Persists mutations to both [YasQsLayoutStore.updateLayout] and `CurrentTilesInteractor`
 *   (via [EditModeViewModel.setTiles]).
 * - Cleanly exits on hardware/gesture back via [BackHandler].
 */
@Composable
private fun HyperOs4InlineEditContent(
    editVm: EditModeViewModel,
    scrollState: ScrollState,
    columns: Int,
    wordless: Boolean,
    onToggleWordless: () -> Unit,
    onExitEdit: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val haptic = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    val hasGlass = LocalYasBlurRegionCollector.current != null

    val allEditTiles by editVm.tiles.collectAsStateWithLifecycle(initialValue = emptyList())
    val activeTiles = remember(allEditTiles) { allEditTiles.filter { it.isCurrent } }
    val availableTiles = remember(allEditTiles) { allEditTiles.filterNot { it.isCurrent } }

    var localActiveOrder by remember(activeTiles) { mutableStateOf(activeTiles) }
    var draggingSpec by remember { mutableStateOf<TileSpec?>(null) }
    val dragOffsetX = remember { Animatable(0f) }
    val dragOffsetY = remember { Animatable(0f) }

    val enterProgress = remember { Animatable(0f) }
    var exiting by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        enterProgress.animateTo(1f, HyperOs4Tokens.ToggleSpring)
    }

    fun persistSpecs(newSpecs: List<TileSpec>) {
        editVm.setTiles(newSpecs)
        val layout = QsLayoutSchema.defaultFor("hyperos4", newSpecs.map { it.spec })
        YasQsLayoutStore.updateLayout(context, layout)
    }

    fun finishEditing() {
        if (exiting) return
        exiting = true
        scope.launch {
            enterProgress.animateTo(0f, tween(130))
            onExitEdit()
        }
    }

    BackHandler(enabled = true) { finishEditing() }

    val safeCols = columns.coerceIn(3, 5)
    val sectionBg = if (hasGlass) Color(0x28000000) else Color(0x9912151B)
    val sectionShape = RoundedCornerShape(HyperOs4Tokens.CardCornerRadius)
    val doneShape = RoundedCornerShape(HyperOs4Tokens.EditPillCornerRadius)

    Column(
        modifier =
            modifier
                .graphicsLayer {
                    val p = enterProgress.value.coerceIn(0f, 1.05f)
                    alpha = p.coerceIn(0f, 1f)
                    val s = 0.94f + 0.06f * p
                    scaleX = s
                    scaleY = s
                }
                .verticalScroll(scrollState, enabled = draggingSpec == null)
                .padding(
                    start = HyperOs4Tokens.HorizontalMargin,
                    end = HyperOs4Tokens.HorizontalMargin,
                    top = 42.dp,
                    bottom = 16.dp,
                ),
        verticalArrangement = Arrangement.spacedBy(HyperOs4Tokens.Gutter),
    ) {
        // Top Inline Edit Header
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Edit tiles",
                    color = Color.White,
                    fontSize = 22.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = "Drag to reorder • Tap −/+ to edit (min ${HyperOs4Tokens.MIN_TILE_COUNT})",
                    color = Color(0xB3FFFFFF),
                    fontSize = 12.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            Row(
                modifier =
                    Modifier.height(38.dp)
                        .yasGlassRegion(cornerRadius = HyperOs4Tokens.EditPillCornerRadius)
                        .clip(doneShape)
                        .background(HyperOs4Tokens.AccentDefaultBlue)
                        .clickable { finishEditing() }
                        .padding(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(5.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    imageVector = Icons.Rounded.Check,
                    contentDescription = "Done",
                    tint = Color.White,
                    modifier = Modifier.size(17.dp),
                )
                Text(
                    text = "Done",
                    color = Color.White,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    softWrap = false,
                )
            }
        }

        // Wordless toggle pill
        Row(
            modifier =
                Modifier.fillMaxWidth()
                    .height(54.dp)
                    .yasGlassRegion(cornerRadius = 20.dp)
                    .clip(RoundedCornerShape(20.dp))
                    .background(sectionBg)
                    .border(0.75.dp, HyperOs4Tokens.LuminousBorder, RoundedCornerShape(20.dp))
                    .clickable {
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onToggleWordless()
                    }
                    .padding(horizontal = 16.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "Don't show icon labels",
                color = HyperOs4Tokens.EditButtonText,
                fontSize = 14.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f).padding(end = 12.dp),
            )
            Switch(
                checked = wordless,
                onCheckedChange = {
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    onToggleWordless()
                },
                colors =
                    SwitchDefaults.colors(
                        checkedThumbColor = Color.White,
                        checkedTrackColor = HyperOs4Tokens.AccentDefaultBlue,
                        uncheckedThumbColor = Color.White,
                        uncheckedTrackColor = Color(0x45FFFFFF),
                        uncheckedBorderColor = Color.Transparent,
                    ),
            )
        }

        // Active Tiles Section with 4-way spring drag-and-drop reorder
        Column(
            modifier =
                Modifier.fillMaxWidth()
                    .yasGlassRegion(cornerRadius = HyperOs4Tokens.CardCornerRadius)
                    .clip(sectionShape)
                    .background(sectionBg)
                    .border(0.75.dp, HyperOs4Tokens.LuminousBorder, sectionShape)
                    .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = "Active (${localActiveOrder.size})",
                color = Color(0xCCFFFFFF),
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
            )

            BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
                val density = LocalDensity.current
                val gutterPx = with(density) { HyperOs4Tokens.Gutter.toPx() }
                val cellPitchXPx =
                    with(density) {
                        ((maxWidth - HyperOs4Tokens.Gutter * (safeCols - 1)) / safeCols).toPx() +
                            gutterPx
                    }
                val cellPitchYPx =
                    with(density) { HyperOs4Tokens.RowPitchLabeled.toPx() }
                val canRemove = localActiveOrder.size > HyperOs4Tokens.MIN_TILE_COUNT
                val rows = localActiveOrder.chunked(safeCols)

                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    rows.forEachIndexed { rowIdx, rowTiles ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(HyperOs4Tokens.Gutter),
                        ) {
                            rowTiles.forEachIndexed { colIdx, tile ->
                                val isDraggingThis = draggingSpec == tile.tileSpec
                                var accumX by remember(tile.tileSpec) { mutableFloatStateOf(0f) }
                                var accumY by remember(tile.tileSpec) { mutableFloatStateOf(0f) }

                                HyperOs4EditTileCell(
                                    tile = tile,
                                    isActiveSection = true,
                                    canRemove = canRemove,
                                    isDragging = isDraggingThis,
                                    dragOffsetXProvider = {
                                        if (isDraggingThis) dragOffsetX.value else 0f
                                    },
                                    dragOffsetYProvider = {
                                        if (isDraggingThis) dragOffsetY.value else 0f
                                    },
                                    onBadgeClick = {
                                        if (canRemove) {
                                            haptic.performHapticFeedback(
                                                HapticFeedbackType.TextHandleMove
                                            )
                                            val updated =
                                                localActiveOrder.filterNot {
                                                    it.tileSpec == tile.tileSpec
                                                }
                                            localActiveOrder = updated
                                            persistSpecs(updated.map { it.tileSpec })
                                        }
                                    },
                                    modifier =
                                        Modifier.weight(1f)
                                            .zIndex(if (isDraggingThis) 10f else 0f)
                                            .pointerInput(tile.tileSpec, safeCols, cellPitchXPx, cellPitchYPx) {
                                                detectDragGestures(
                                                    onDragStart = {
                                                        draggingSpec = tile.tileSpec
                                                        accumX = 0f
                                                        accumY = 0f
                                                        haptic.performHapticFeedback(
                                                            HapticFeedbackType.LongPress
                                                        )
                                                        scope.launch {
                                                            dragOffsetX.snapTo(0f)
                                                            dragOffsetY.snapTo(0f)
                                                        }
                                                    },
                                                    onDragEnd = {
                                                        val finalSpecs =
                                                            localActiveOrder.map { it.tileSpec }
                                                        persistSpecs(finalSpecs)
                                                        draggingSpec = null
                                                        scope.launch {
                                                            launch {
                                                                dragOffsetX.animateTo(
                                                                    0f,
                                                                    HyperOs4Tokens.ReleaseSpring,
                                                                )
                                                            }
                                                            launch {
                                                                dragOffsetY.animateTo(
                                                                    0f,
                                                                    HyperOs4Tokens.ReleaseSpring,
                                                                )
                                                            }
                                                        }
                                                    },
                                                    onDragCancel = {
                                                        draggingSpec = null
                                                        scope.launch {
                                                            launch {
                                                                dragOffsetX.animateTo(
                                                                    0f,
                                                                    HyperOs4Tokens.ReleaseSpring,
                                                                )
                                                            }
                                                            launch {
                                                                dragOffsetY.animateTo(
                                                                    0f,
                                                                    HyperOs4Tokens.ReleaseSpring,
                                                                )
                                                            }
                                                        }
                                                    },
                                                    onDrag = { change, dragAmount ->
                                                        change.consume()
                                                        accumX += dragAmount.x
                                                        accumY += dragAmount.y

                                                        val curIdx =
                                                            localActiveOrder.indexOfFirst {
                                                                it.tileSpec == tile.tileSpec
                                                            }
                                                        if (curIdx >= 0) {
                                                            val curRow = curIdx / safeCols
                                                            val curCol = curIdx % safeCols
                                                            val dCol =
                                                                (accumX / cellPitchXPx)
                                                                    .roundToInt()
                                                            val dRow =
                                                                (accumY / cellPitchYPx)
                                                                    .roundToInt()
                                                            if (dCol != 0 || dRow != 0) {
                                                                val maxRow =
                                                                    (localActiveOrder.size - 1) /
                                                                        safeCols
                                                                val targetRow =
                                                                    (curRow + dRow)
                                                                        .coerceIn(0, maxRow)
                                                                val targetCol =
                                                                    (curCol + dCol)
                                                                        .coerceIn(0, safeCols - 1)
                                                                val targetIdx =
                                                                    (targetRow * safeCols +
                                                                            targetCol)
                                                                        .coerceIn(
                                                                            0,
                                                                            localActiveOrder.lastIndex,
                                                                        )
                                                                if (targetIdx != curIdx) {
                                                                    val mutable =
                                                                        localActiveOrder
                                                                            .toMutableList()
                                                                    val moved =
                                                                        mutable.removeAt(curIdx)
                                                                    mutable.add(targetIdx, moved)
                                                                    localActiveOrder = mutable
                                                                    accumX -=
                                                                        (targetCol - curCol) *
                                                                            cellPitchXPx
                                                                    accumY -=
                                                                        (targetRow - curRow) *
                                                                            cellPitchYPx
                                                                    haptic.performHapticFeedback(
                                                                        HapticFeedbackType
                                                                            .TextHandleMove
                                                                    )
                                                                }
                                                            }
                                                        }
                                                        scope.launch {
                                                            dragOffsetX.snapTo(accumX)
                                                            dragOffsetY.snapTo(accumY)
                                                        }
                                                    },
                                                )
                                            },
                                )
                            }
                            repeat(safeCols - rowTiles.size) {
                                Spacer(modifier = Modifier.weight(1f))
                            }
                        }
                    }
                }
            }
        }

        // Available Tiles Section
        if (availableTiles.isNotEmpty()) {
            Column(
                modifier =
                    Modifier.fillMaxWidth()
                        .yasGlassRegion(cornerRadius = HyperOs4Tokens.CardCornerRadius)
                        .clip(sectionShape)
                        .background(sectionBg)
                        .border(0.75.dp, HyperOs4Tokens.LuminousBorder, sectionShape)
                        .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = "Available (${availableTiles.size})",
                    color = Color(0xCCFFFFFF),
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                val availRows = remember(availableTiles, safeCols) { availableTiles.chunked(safeCols) }
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    availRows.forEach { rowTiles ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(HyperOs4Tokens.Gutter),
                        ) {
                            rowTiles.forEach { tile ->
                                HyperOs4EditTileCell(
                                    tile = tile,
                                    isActiveSection = false,
                                    canRemove = false,
                                    isDragging = false,
                                    dragOffsetXProvider = { 0f },
                                    dragOffsetYProvider = { 0f },
                                    onBadgeClick = {
                                        haptic.performHapticFeedback(
                                            HapticFeedbackType.TextHandleMove
                                        )
                                        val updated = localActiveOrder + tile
                                        localActiveOrder = updated
                                        persistSpecs(updated.map { it.tileSpec })
                                    },
                                    modifier =
                                        Modifier.weight(1f).clickable {
                                            haptic.performHapticFeedback(
                                                HapticFeedbackType.TextHandleMove
                                            )
                                            val updated = localActiveOrder + tile
                                            localActiveOrder = updated
                                            persistSpecs(updated.map { it.tileSpec })
                                        },
                                )
                            }
                            repeat(safeCols - rowTiles.size) {
                                Spacer(modifier = Modifier.weight(1f))
                            }
                        }
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(16.dp))
        Spacer(modifier = Modifier.windowInsetsBottomHeight(WindowInsets.systemBars))
    }
}

@Composable
private fun HyperOs4EditTileCell(
    tile: EditTileViewModel,
    isActiveSection: Boolean,
    canRemove: Boolean,
    isDragging: Boolean,
    dragOffsetXProvider: () -> Float,
    dragOffsetYProvider: () -> Float,
    onBadgeClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val tileShape = RoundedCornerShape(HyperOs4Tokens.TileCornerRadius)
    Column(
        modifier =
            modifier.graphicsLayer {
                translationX = dragOffsetXProvider()
                translationY = dragOffsetYProvider()
                val s = if (isDragging) 1.08f else 1f
                scaleX = s
                scaleY = s
            },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Box(modifier = Modifier.size(HyperOs4Tokens.TileCircleSize)) {
            Box(
                modifier =
                    Modifier.fillMaxSize()
                        .clip(tileShape)
                        .background(
                            when {
                                isDragging -> HyperOs4Tokens.AccentDefaultBlue.copy(alpha = 0.65f)
                                isActiveSection -> Color(0x36FFFFFF)
                                else -> Color(0x1EFFFFFF)
                            }
                        )
                        .border(
                            width = if (isDragging) 2.dp else 0.75.dp,
                            color = if (isDragging) Color.White else HyperOs4Tokens.LuminousBorder,
                            shape = tileShape,
                        ),
                contentAlignment = Alignment.Center,
            ) {
                SmallTileContent(
                    iconProvider = { tile.icon },
                    color = Color.White,
                    size = { HyperOs4Tokens.TileIconSize },
                )
            }

            if (canRemove || !isActiveSection) {
                Box(
                    modifier =
                        Modifier.align(Alignment.TopEnd)
                            .size(22.dp)
                            .clip(CircleShape)
                            .background(
                                if (isActiveSection) {
                                    HyperOs4Tokens.AccentMuteRed
                                } else {
                                    HyperOs4Tokens.AccentCellularGreen
                                }
                            )
                            .clickable(onClick = onBadgeClick),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector =
                            if (isActiveSection) Icons.Rounded.Remove else Icons.Rounded.Add,
                        contentDescription = if (isActiveSection) "Remove" else "Add",
                        tint = Color.White,
                        modifier = Modifier.size(14.dp),
                    )
                }
            }
        }
        Text(
            text = tile.label.text,
            color = Color(0xD9FFFFFF),
            fontSize = 11.sp,
            lineHeight = 13.sp,
            textAlign = TextAlign.Center,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.widthIn(max = HyperOs4Tokens.TileCircleSize + 8.dp).height(26.dp),
        )
    }
}
