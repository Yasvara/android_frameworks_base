/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.yasvara.skins.coloros

import android.graphics.Bitmap
import android.graphics.Canvas as AndroidCanvas
import android.graphics.RectF
import android.media.AudioManager
import android.service.quicksettings.Tile
import android.telephony.TelephonyManager
import androidx.activity.compose.BackHandler
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.SpringSpec
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsBottomHeight
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerDefaults
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.systemGestureExclusion
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Bluetooth
import androidx.compose.material.icons.rounded.BrightnessAuto
import androidx.compose.material.icons.rounded.BrightnessHigh
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Contrast
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.NotificationsActive
import androidx.compose.material.icons.rounded.NotificationsOff
import androidx.compose.material.icons.rounded.OpenInFull
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Podcasts
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.SkipPrevious
import androidx.compose.material.icons.rounded.Vibration
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VolumeUp
import androidx.compose.material.icons.rounded.Wifi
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
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.PointerEventTimeoutCancellationException
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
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
import com.android.systemui.qs.panels.ui.viewmodel.TileViewModel
import com.android.systemui.qs.panels.ui.viewmodel.toIconProvider
import com.android.systemui.qs.panels.ui.viewmodel.toUiState
import com.android.systemui.statusbar.StatusBarState
import com.android.systemui.statusbar.policy.KeyguardStateController
import com.android.systemui.yasvara.qs.LocalYasBlurRegionCollector
import com.android.systemui.yasvara.qs.LocalYasGlassRevealAlpha
import com.android.systemui.yasvara.qs.LocalYasGlassSceneVisible
import com.android.systemui.yasvara.qs.YasGestureArbiter
import com.android.systemui.yasvara.qs.engine.QsBlockType
import com.android.systemui.yasvara.qs.engine.QsLayoutItem
import com.android.systemui.yasvara.qs.engine.QsLayoutSchema
import com.android.systemui.yasvara.qs.engine.YasQsKeyguardGuard
import com.android.systemui.yasvara.qs.engine.YasQsLayoutStore
import com.android.systemui.yasvara.qs.hyperos4.ColorOsFlashlightSecondaryOverlay
import com.android.systemui.yasvara.qs.hyperos4.HyperOs4MediaSecondaryOverlay
import com.android.systemui.yasvara.qs.hyperos4.YasControlCenterMediaInteractor
import com.android.systemui.yasvara.qs.hyperos4.YasControlCenterVolumeInteractor
import com.android.systemui.yasvara.qs.hyperos4.YasMediaUiState
import com.android.systemui.yasvara.qs.hyperos4.YasNotificationShadeHeader
import com.android.systemui.yasvara.qs.hyperos4.YasSourceRectMorphContainer
import com.android.systemui.yasvara.qs.hyperos4.YasVolumeUiState
import com.android.systemui.yasvara.qs.hyperos4.resolveTileIcon
import com.android.systemui.yasvara.qs.hyperos4.volumeIconFor
import com.android.systemui.yasvara.qs.yasGlassRegion
import com.android.systemui.yasvara.skin.LocalYasSkinTokens
import com.android.systemui.yasvara.skin.YasQsRenderer
import com.android.systemui.yasvara.theme.YasKacaState
import com.android.systemui.yasvara.theme.YasQsConfig
import com.android.systemui.yasvara.ui.ColorOsRotatingSunIcon
import com.android.systemui.yasvara.ui.YasFillSlider
import com.android.systemui.yasvara.ui.YasSkinTileCell
import com.android.systemui.yasvara.ui.colorOsAgslGlassSurface
import javax.inject.Inject
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 1:1 Clean-room ColorOS 16 (`COS_CPH2841`) Control Center renderer:
 * - Zero root recomposition at 120 Hz (brightness, volume, media, and grid alpha are isolated to
 *   dedicated leaf composables and `graphicsLayer` draw phases).
 * - Dynamic 2-zone grid backed by [YasQsLayoutStore] + [QsLayoutSchema] (Zone A resizable blocks
 *   + Zone B horizontal pager of `62dp` capsules synced to [YasGestureArbiter]).
 * - Keyguard-safe in-place Edit Mode gated by [YasQsKeyguardGuard] with `24dp` bottom-right resize
 *   handles and drag-to-reorder reflow.
 * - Full ColorOS 16 secondary detail sheets (Brightness/Volume morph, Wi-Fi/BT glass sheet,
 *   Flashlight beam card, Media sheet) synced to [YasQsKeyguardGuard] with [BackHandler].
 */
class ColorOsQsRenderer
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
                COLOROS_TOKENS.withTileShape(qsConfig.tileShape)
            }
        CompositionLocalProvider(LocalYasSkinTokens provides resolvedTokens) {
            ColorOsControlCenterContent(
                viewModel = viewModel,
                qsConfig = qsConfig,
                scrollState = scrollState,
                volumeInteractor = volumeInteractor,
                mediaInteractor = mediaInteractor,
                activityStarter = activityStarter,
                keyguardStateController = keyguardStateController,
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
    WIFI,
    BLUETOOTH,
    FLASHLIGHT,
}

@Composable
private fun ColorOsControlCenterContent(
    viewModel: QSFragmentComposeViewModel,
    qsConfig: YasQsConfig,
    scrollState: ScrollState,
    volumeInteractor: YasControlCenterVolumeInteractor,
    mediaInteractor: YasControlCenterMediaInteractor,
    activityStarter: ActivityStarter,
    keyguardStateController: KeyguardStateController,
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

    var activeSecondary by remember { mutableStateOf(CosSecondarySheet.NONE) }
    var inPlaceEditMode by remember { mutableStateOf(false) }
    var isAnySliderDragging by remember { mutableStateOf(false) }
    var mediaBounds by remember { mutableStateOf<Rect?>(null) }
    var brightnessBounds by remember { mutableStateOf<Rect?>(null) }
    var volumeBounds by remember { mutableStateOf<Rect?>(null) }
    var flashlightBounds by remember { mutableStateOf<Rect?>(null) }
    var connectivityBounds by remember { mutableStateOf<Rect?>(null) }

    var isKeyguardShowing by remember(keyguardStateController) {
        mutableStateOf(keyguardStateController.isShowing)
    }
    DisposableEffect(keyguardStateController) {
        val cb =
            object : KeyguardStateController.Callback {
                override fun onKeyguardShowingChanged() {
                    isKeyguardShowing = keyguardStateController.isShowing
                }
            }
        keyguardStateController.addCallback(cb)
        isKeyguardShowing = keyguardStateController.isShowing
        onDispose { keyguardStateController.removeCallback(cb) }
    }

    val containerVm = viewModel.containerViewModel
    val allTiles = containerVm.tileGridViewModel.tileViewModels
    val brightnessVm = containerVm.brightnessSliderViewModel
    val editVm = containerVm.editModeViewModel
    val settingsButton by viewModel.footerActionsViewModel.settings.collectAsStateWithLifecycle(null)

    val tileSpecs = remember(allTiles) { allTiles.map { it.spec.spec } }
    val tileBySpec =
        remember(allTiles) {
            buildMap<String, TileViewModel>(allTiles.size * 2) {
                for (t in allTiles) {
                    put(t.spec.spec.lowercase(), t)
                }
            }
        }
    val allLayouts by YasQsLayoutStore.layouts.collectAsStateWithLifecycle()
    val skinLayout =
        remember(allLayouts, tileSpecs) {
            allLayouts["coloros"] ?: YasQsLayoutStore.getLayout("coloros", tileSpecs)
        }

    val canRenderEdit =
        YasQsKeyguardGuard.canRenderEditMode(isKeyguardShowing, viewModel.statusBarState)
    val isInPlaceEditing = inPlaceEditMode && canRenderEdit

    // Teardown edit mode immediately if keyguard engages while editing.
    LaunchedEffect(canRenderEdit, inPlaceEditMode) {
        if (inPlaceEditMode && !canRenderEdit) {
            YasQsKeyguardGuard.teardownOnKeyguardOrCollapse {
                inPlaceEditMode = false
                editVm.stopEditing()
            }
        }
    }

    // Keep YasQsKeyguardGuard secondary-sheet state synchronized and clean up on dispose.
    LaunchedEffect(activeSecondary) {
        YasQsKeyguardGuard.setSecondarySheetOpen(activeSecondary != CosSecondarySheet.NONE)
    }
    DisposableEffect(Unit) {
        onDispose {
            YasQsKeyguardGuard.teardownOnKeyguardOrCollapse {
                editVm.stopEditing()
            }
            YasGestureArbiter.updatePagerState(null, 0, 1)
        }
    }

    // BackHandler for in-place edit mode (secondary sheets handle Back internally for animated dismiss).
    BackHandler(enabled = activeSecondary == CosSecondarySheet.NONE && isInPlaceEditing) {
        YasQsKeyguardGuard.teardownOnKeyguardOrCollapse {
            inPlaceEditMode = false
            editVm.stopEditing()
        }
    }

    // Root grid alpha lives in an Animatable read ONLY inside graphicsLayer (0 root recomps!).
    // Returns synchronously to 1f as soon as a secondary sheet triggers its close morph.
    var isSecondaryDismissing by remember { mutableStateOf(false) }
    val onSecondaryDismissStart: () -> Unit = remember { { isSecondaryDismissing = true } }
    LaunchedEffect(activeSecondary) {
        if (activeSecondary == CosSecondarySheet.NONE) {
            isSecondaryDismissing = false
        }
    }
    val mainGridAlphaAnim = remember { Animatable(1f) }
    val showMainGrid = activeSecondary == CosSecondarySheet.NONE || isSecondaryDismissing
    LaunchedEffect(showMainGrid) {
        mainGridAlphaAnim.animateTo(
            targetValue = if (showMainGrid) 1f else 0f,
            animationSpec = tween(160),
        )
    }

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
                        YasQsKeyguardGuard.teardownOnKeyguardOrCollapse {
                            inPlaceEditMode = false
                            editVm.stopEditing()
                            activeSecondary = CosSecondarySheet.NONE
                        }
                        scrollState.scrollTo(0)
                    }
                }
        }
        launch {
            snapshotFlow { viewModel.isQsFullyCollapsed }
                .collect { collapsed ->
                    if (collapsed) {
                        YasQsKeyguardGuard.teardownOnKeyguardOrCollapse {
                            inPlaceEditMode = false
                            editVm.stopEditing()
                            activeSecondary = CosSecondarySheet.NONE
                        }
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
                    val raw = viewModel.rawQsExpansion.let { if (it.isFinite()) it else 0f }
                    YasKacaState.verticalMorphProgress(raw).let { if (it.isFinite()) it else 0f }.coerceIn(0f, 1f)
                } else {
                    val qsP =
                        viewModel.expansionState.progress.let { if (it.isFinite()) it else 0f }.coerceIn(0f, 1f)
                    val panelP =
                        viewModel.panelExpansionFraction.let { if (it.isFinite()) it else 0f }.coerceIn(0f, 1f)
                    if (qsConfig.isSplitSwipeEffective) {
                        if (YasKacaState.isHorizontalSwitching) {
                            YasKacaState.horizontalCcReveal(qsP).let { if (it.isFinite()) it else 0f }.coerceIn(0f, 1f)
                        } else if (qsP > 0.05f || (YasKacaState.isPullingControlCenter && panelP < 0.35f)) {
                            YasKacaState.verticalMorphProgress(panelP).let { if (it.isFinite()) it else 0f }.coerceIn(0f, 1f)
                        } else {
                            0f
                        }
                    } else {
                        YasKacaState.verticalMorphProgress(qsP).let { if (it.isFinite()) it else 0f }.coerceIn(0f, 1f)
                    }
                }
            }
        }
    val rawVerticalRowReveal =
        remember(viewModel, qsConfig.isSplitSwipeEffective) {
            {
                YasKacaState.gestureStateRevision.intValue
                val isOnKeyguard = viewModel.statusBarState == StatusBarState.KEYGUARD
                if (isOnKeyguard) {
                    val raw = viewModel.rawQsExpansion.let { if (it.isFinite()) it else 0f }
                    YasKacaState.verticalMorphProgress(raw).let { if (it.isFinite()) it else 0f }.coerceIn(0f, 1f)
                } else if (qsConfig.isSplitSwipeEffective) {
                    if (YasKacaState.isHorizontalSwitching) {
                        1f
                    } else {
                        val panelP =
                            viewModel.panelExpansionFraction.let { if (it.isFinite()) it else 0f }.coerceIn(0f, 1f)
                        YasKacaState.verticalMorphProgress(panelP).let { if (it.isFinite()) it else 0f }.coerceIn(0f, 1f)
                    }
                } else {
                    ccRevealAlpha()
                }
            }
        }

    // Direct 120 Hz finger-tracked pull progress (zero lagging Animatable fight, zero jump-up!).
    val verticalRowReveal = rawVerticalRowReveal
    val panelTranslationReveal = rawVerticalRowReveal
    val isRowAppearActive =
        remember(viewModel, qsConfig.isSplitSwipeEffective) {
            {
                rawVerticalRowReveal() > 0.02f && ccRevealAlpha() > 0.02f
            }
        }

    val ccGlassAlpha =
        remember(viewModel, qsConfig.isSplitSwipeEffective, verticalRowReveal) {
            {
                YasKacaState.gestureStateRevision.intValue
                val reveal = ccRevealAlpha().let { if (it.isFinite()) it else 0f }.coerceIn(0f, 1f)
                if (reveal <= 0.02f) {
                    0f
                } else if (YasKacaState.isHorizontalSwitching) {
                    reveal
                } else {
                    val v = verticalRowReveal().let { if (it.isFinite()) it else 0f }.coerceIn(0f, 1f)
                    (v * reveal).coerceIn(0f, 1f)
                }
            }
        }
    val ccGlassVisible =
        remember(viewModel) {
            {
                viewModel.isQsVisibleAndAnyShadeExpanded &&
                    activeSecondary == CosSecondarySheet.NONE &&
                    ccGlassAlpha() > 0.02f
            }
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
                    val qsP =
                        viewModel.expansionState.progress.let { if (it.isFinite()) it else 0f }.coerceIn(0f, 1f)
                    YasKacaState.horizontalCcReveal(qsP).let { if (it.isFinite()) it else 0f }.coerceIn(0f, 1f)
                } else {
                    1f
                }
            }
        }

    val zoneAItems =
        remember(skinLayout) {
            skinLayout.items.filter { it.page == 0 }
        }
    val zoneBPages =
        remember(skinLayout) {
            val grouped = skinLayout.items.filter { it.page >= 1 }.groupBy { it.page }
            if (grouped.isEmpty()) {
                emptyList()
            } else {
                grouped.keys.sorted().map { pageNum -> pageNum to (grouped[pageNum] ?: emptyList()) }
            }
        }
    val zoneARowCount =
        remember(zoneAItems) {
            zoneAItems.maxOfOrNull { it.row + it.rowSpan } ?: 0
        }

    val flashlightLongPress: (TileViewModel, Rect?) -> Boolean =
        remember {
            { tile, bounds ->
                if (tile.spec.spec.equals("flashlight", ignoreCase = true)) {
                    if (activeSecondary == CosSecondarySheet.NONE) {
                        flashlightBounds = bounds
                    }
                    activeSecondary = CosSecondarySheet.FLASHLIGHT
                    true
                } else {
                    false
                }
            }
        }

    val openHeroDetail: (String, TileViewModel?, Rect?) -> Unit =
        remember {
            { spec, tile, bounds ->
                if (activeSecondary == CosSecondarySheet.NONE) {
                    connectivityBounds = bounds
                }
                when (spec.lowercase()) {
                    "wifi", "internet" -> activeSecondary = CosSecondarySheet.WIFI
                    "bt", "bluetooth" -> activeSecondary = CosSecondarySheet.BLUETOOTH
                    else -> tile?.mainClick(null)
                }
            }
        }

    val onResizeZoneAItem: (String, Int, Int) -> Unit =
        remember(skinLayout, context) {
            { itemId, newColSpan, newRowSpan ->
                val updated = QsLayoutSchema.resizeItem(skinLayout, itemId, newColSpan, newRowSpan)
                if (updated != skinLayout) {
                    YasQsLayoutStore.updateLayout(context, updated)
                }
            }
        }

    val onSwapItem: (String, Int, Int, Int) -> Unit =
        remember(skinLayout, context) {
            { itemId, targetPage, targetRow, targetCol ->
                val updated =
                    QsLayoutSchema.swapAndReflow(
                        layout = skinLayout,
                        fromId = itemId,
                        targetRow = targetRow,
                        targetCol = targetCol,
                        targetPage = targetPage,
                    )
                if (updated != skinLayout) {
                    YasQsLayoutStore.updateLayout(context, updated)
                }
            }
        }

    CompositionLocalProvider(
        LocalYasSkinTokens provides tokens,
        LocalYasGlassRevealAlpha provides ccGlassAlpha,
    ) {
        BoxWithConstraints(
            modifier =
                modifier
                    .fillMaxSize()
                    .clipToBounds()
        ) {
            val view = LocalView.current
            val density = LocalDensity.current
            val cutoutBottomDp =
                with(density) {
                    maxOf(
                        view.rootWindowInsets?.displayCutout?.safeInsetTop ?: 0,
                        40.dp.roundToPx(),
                    ).toDp()
                }
            val useTwoPane = maxWidth >= 600.dp
            val isSplitShadePane = viewModel.isInSplitShade
            val hasGlass = LocalYasBlurRegionCollector.current != null
            val horizontalMargin = tokens.horizontalMargin
            val contentWidth = (maxWidth - horizontalMargin * 2).coerceAtLeast(0.dp)
            val safeCols = skinLayout.columns.coerceIn(2, 6)
            val cellSize =
                ((contentWidth - ColorOsTokens.Gutter * (safeCols - 1)) / safeCols)
                    .coerceAtLeast(1.dp)

            // Notification Shade Big-Clock Header during split swipe / horizontal switch.
            if (qsConfig.isSplitSwipeEffective && !isSplitShadePane) {
                YasNotificationShadeHeader(
                    isColorOs = true,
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
                                val screenWidthPx = maxWidth.toPx().coerceAtLeast(1f)
                                val exitSign = if (swipeToNotifPositiveX) -1f else 1f
                                val notifA =
                                    (1f - ((qsP - 0.10f) / 0.70f).coerceIn(0f, 1f)) *
                                        (panelP / 0.35f).coerceIn(0f, 1f)
                                alpha = if (notifA.isFinite()) notifA.coerceIn(0f, 1f) else 0f
                                val tx = qsP * exitSign * screenWidthPx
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
                                val s = 0.78f + 0.22f * eased
                                scaleX = s
                                scaleY = s
                                translationX = 0f
                                translationY = (1f - eased) * (-18.dp.toPx())
                            }
                        },
                )
            }

            CompositionLocalProvider(
                LocalYasGlassSceneVisible provides ccGlassVisible,
            ) {
            Column(
                modifier =
                    Modifier.fillMaxSize()
                        .padding(top = cutoutBottomDp)
                        .graphicsLayer {
                            val gridA =
                                mainGridAlphaAnim.value.let { if (it.isFinite()) it else 1f }.coerceIn(0f, 1f)
                            val s = (0.94f + 0.06f * gridA).coerceIn(0.94f, 1f)
                            scaleX = s
                            scaleY = s
                            val isOnKeyguard = viewModel.statusBarState == StatusBarState.KEYGUARD
                            val isHorizontalSwitch = !isOnKeyguard && YasKacaState.isHorizontalSwitching
                            if (qsConfig.isSplitSwipeEffective && !isSplitShadePane && isHorizontalSwitch) {
                                val screenWidthPx = maxWidth.toPx().coerceAtLeast(1f)
                                val qsP =
                                    viewModel.expansionState.progress
                                        .let { if (it.isFinite()) it else 0f }
                                        .coerceIn(0f, 1f)
                                val ccA = ((qsP - 0.15f) / 0.70f).coerceIn(0f, 1f)
                                alpha = (ccA * gridA).coerceIn(0f, 1f)
                                val enterSign = if (swipeToNotifPositiveX) 1f else -1f
                                val tx = (1f - qsP) * enterSign * screenWidthPx
                                translationX = if (tx.isFinite()) tx else 0f
                                translationY = 0f
                            } else {
                                val ccA =
                                    ccRevealAlpha().let { if (it.isFinite()) it else 0f }.coerceIn(0f, 1f)
                                alpha = (ccA * gridA).coerceIn(0f, 1f)
                                translationX = 0f
                                translationY = 0f
                            }
                        }
                        .then(
                            if (useTwoPane || isInPlaceEditing) {
                                Modifier.verticalScroll(
                                    scrollState,
                                    enabled = !isAnySliderDragging && !isInPlaceEditing,
                                )
                            } else {
                                Modifier
                            }
                        ),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Column(
                    modifier = Modifier.width(contentWidth),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(ColorOsTokens.Gutter),
                ) {
                // Header Row (or Edit Mode bar when unlocked & editing)
                if (!isSplitShadePane) {
                    if (isInPlaceEditing) {
                        ColorOsEditModeHeaderBar(
                            hasGlass = hasGlass,
                            onResetClick = {
                                val defaultLayout = QsLayoutSchema.defaultFor("coloros", tileSpecs)
                                YasQsLayoutStore.updateLayout(context, defaultLayout)
                            },
                            onDoneClick = {
                                YasQsKeyguardGuard.teardownOnKeyguardOrCollapse {
                                    inPlaceEditMode = false
                                    editVm.stopEditing()
                                }
                            },
                        )
                    } else {
                        ColorOsHeaderRow(
                            carrierText = carrierText,
                            hasGlass = hasGlass,
                            onEditClick = {
                                YasQsKeyguardGuard.requestEditMode(activityStarter) {
                                    if (YasQsKeyguardGuard.canRenderEditMode(
                                            keyguardStateController.isShowing,
                                            viewModel.statusBarState,
                                        )
                                    ) {
                                        inPlaceEditMode = true
                                    }
                                }
                            },
                            onSettingsClick = settingsButton?.onClick,
                            modifier =
                                Modifier.colorOsStaggeredRow(
                                    rowIndex = 0,
                                    smoothedProgressProvider = verticalRowReveal,
                                    panelTranslationProgressProvider = panelTranslationReveal,
                                    isAppearActiveProvider = isRowAppearActive,
                                    horizontalSwitchProgressProvider = horizSwitchProgress,
                                    horizontalDir = horizDir,
                                ),
                        )
                    }
                } else {
                    Spacer(modifier = Modifier.height(8.dp))
                }

                // Zone A (page 0): dynamic resizable block grid (HERO, MEDIA, BRIGHTNESS, VOLUME, RINGER, TILE)
                ColorOsZoneAGrid(
                    items = zoneAItems,
                    columns = skinLayout.columns,
                    cellSize = cellSize,
                    tileBySpec = tileBySpec,
                    wordless = qsConfig.wordlessTiles,
                    colorMode = qsConfig.colorMode,
                    hasGlass = hasGlass,
                    isEditMode = isInPlaceEditing,
                    brightnessVm = brightnessVm,
                    volumeInteractor = volumeInteractor,
                    mediaInteractor = mediaInteractor,
                    hiddenBlockProvider = {
                        when (activeSecondary) {
                            CosSecondarySheet.BRIGHTNESS -> QsBlockType.BRIGHTNESS
                            CosSecondarySheet.VOLUME -> QsBlockType.VOLUME
                            else -> null
                        }
                    },
                    revealProgressProvider = verticalRowReveal,
                    panelTranslationProgressProvider = panelTranslationReveal,
                    isAppearActiveProvider = isRowAppearActive,
                    horizontalSwitchProgressProvider = horizSwitchProgress,
                    horizontalDir = horizDir,
                    onHeroDetailClick = openHeroDetail,
                    onOpenMediaSheet = { activeSecondary = CosSecondarySheet.MEDIA },
                    onBrightnessLongPress = { activeSecondary = CosSecondarySheet.BRIGHTNESS },
                    onVolumeLongPress = { activeSecondary = CosSecondarySheet.VOLUME },
                    onTileLongPressOverride = flashlightLongPress,
                    onMediaBounds = { if (activeSecondary == CosSecondarySheet.NONE) mediaBounds = it },
                    onBrightnessBounds = { if (activeSecondary == CosSecondarySheet.NONE) brightnessBounds = it },
                    onVolumeBounds = { if (activeSecondary == CosSecondarySheet.NONE) volumeBounds = it },
                    onSliderDragActiveChanged = { isAnySliderDragging = it },
                    onResizeItem = onResizeZoneAItem,
                    onMoveItem = { id, row, col -> onSwapItem(id, 0, row, col) },
                )

                // Zone B (page >= 1): HorizontalPager of 1x1 (62dp) capsules + 6dp indicator dots
                if (zoneBPages.isNotEmpty()) {
                    ColorOsZoneBPagerSection(
                        pages = zoneBPages,
                        columns = skinLayout.columns,
                        cellSize = cellSize,
                        tileBySpec = tileBySpec,
                        wordless = qsConfig.wordlessTiles,
                        colorMode = qsConfig.colorMode,
                        isEditMode = isInPlaceEditing,
                        isQsFullyCollapsed = viewModel.isQsFullyCollapsed,
                        revealProgressProvider = verticalRowReveal,
                        panelTranslationProgressProvider = panelTranslationReveal,
                        isAppearActiveProvider = isRowAppearActive,
                        horizontalSwitchProgressProvider = horizSwitchProgress,
                        horizontalDir = horizDir,
                        startRowIndex = zoneARowCount + 1,
                        onTileLongPressOverride = flashlightLongPress,
                        onMoveItem = onSwapItem,
                    )
                } else {
                    DisposableEffect(Unit) {
                        YasGestureArbiter.updatePagerState(null, 0, 1)
                        onDispose { YasGestureArbiter.updatePagerState(null, 0, 1) }
                    }
                }

                Spacer(modifier = Modifier.height(22.dp))
                if (bottomContentPaddingPx > 0) Spacer(modifier = Modifier.height(16.dp))
                Spacer(modifier = Modifier.windowInsetsBottomHeight(WindowInsets.systemBars))
                }
            }
            }

            // Secondary Detail Sheets (each isolated in its own leaf composable so root stays 0-recomp!)
            // Placed outside the main-grid LocalYasGlassSceneVisible scope so sheets keep live hardware blur.
            when (activeSecondary) {
                CosSecondarySheet.BRIGHTNESS -> {
                    ColorOsBrightnessDetailSheetLeaf(
                        brightnessVm = brightnessVm,
                        allTiles = allTiles,
                        sourceBounds = brightnessBounds,
                        onDismissStart = onSecondaryDismissStart,
                        onDismiss = { activeSecondary = CosSecondarySheet.NONE },
                    )
                }
                CosSecondarySheet.VOLUME -> {
                    ColorOsVolumeDetailSheetLeaf(
                        volumeInteractor = volumeInteractor,
                        sourceBounds = volumeBounds,
                        onDismissStart = onSecondaryDismissStart,
                        onDismiss = { activeSecondary = CosSecondarySheet.NONE },
                    )
                }
                CosSecondarySheet.MEDIA -> {
                    ColorOsMediaDetailSheetLeaf(
                        mediaInteractor = mediaInteractor,
                        volumeInteractor = volumeInteractor,
                        sourceBounds = mediaBounds,
                        onDismissStart = onSecondaryDismissStart,
                        onDismiss = { activeSecondary = CosSecondarySheet.NONE },
                    )
                }
                CosSecondarySheet.WIFI -> {
                    ColorOsConnectivityDetailSheetLeaf(
                        title = "Wi-Fi",
                        icon = Icons.Rounded.Wifi,
                        tile = resolveTileForSpec(tileBySpec, "wifi"),
                        sourceBounds = connectivityBounds,
                        onDismissStart = onSecondaryDismissStart,
                        onDismiss = { activeSecondary = CosSecondarySheet.NONE },
                    )
                }
                CosSecondarySheet.BLUETOOTH -> {
                    ColorOsConnectivityDetailSheetLeaf(
                        title = "Bluetooth",
                        icon = Icons.Rounded.Bluetooth,
                        tile = resolveTileForSpec(tileBySpec, "bt"),
                        sourceBounds = connectivityBounds,
                        onDismissStart = onSecondaryDismissStart,
                        onDismiss = { activeSecondary = CosSecondarySheet.NONE },
                    )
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

private fun resolveTileForSpec(
    tileBySpec: Map<String, TileViewModel>,
    spec: String,
): TileViewModel? {
    val key = spec.lowercase()
    tileBySpec[key]?.let { return it }
    return when (key) {
        "wifi" -> tileBySpec["internet"]
        "internet" -> tileBySpec["wifi"]
        "bt" -> tileBySpec["bluetooth"]
        "bluetooth" -> tileBySpec["bt"]
        else -> null
    }
}

// ColorOS 16 panel pull-down & row entrance physics constants
// (OplusPanelAnimationExImpl / SeparatePanelAnimation / NotificationPanelChildAppearAnimationManagerImpl)
private val CosPanelSettleSpring: SpringSpec<Float> =
    spring(dampingRatio = 1.0f, stiffness = 400f)
private val CosPanelTranslationSpring: SpringSpec<Float> =
    spring(dampingRatio = 1.0f, stiffness = 246.74f) // COUI response = 0.40s
private val CosRowAppearShowSpring: SpringSpec<Float> =
    spring(dampingRatio = 0.90f, stiffness = 986.96f) // COUI response = 0.20s
private val CosRowAppearHideSpring: SpringSpec<Float> =
    spring(dampingRatio = 0.90f, stiffness = 1754.60f) // COUI response = 0.15s
private val CosPanelContainerOffsetDp: Dp = 16.dp
private val CosPanelBaseOffsetDp: Dp = 48.dp
private const val CosRowStaggerStepMs: Long = 16L

/**
 * Pure `graphicsLayer` ColorOS 16 per-row geometric pull-down decay (`SeparatePanelAnimation`) +
 * `16L * rowIndex` ms staggered COUI spring entrance (`alpha 0f -> 1f`, `scale 0.80f -> 1.0f`,
 * `response = 0.20s` show / `0.15s` hide). All animation state is read strictly inside
 * `graphicsLayer` so 0 Compose recompositions occur during pull-down.
 */
@Composable
private fun Modifier.colorOsStaggeredRow(
    rowIndex: Int,
    smoothedProgressProvider: () -> Float,
    panelTranslationProgressProvider: () -> Float,
    isAppearActiveProvider: () -> Boolean,
    horizontalSwitchProgressProvider: (() -> Float)? = null,
    horizontalDir: Float = 1f,
): Modifier {
    val safeRow = rowIndex.coerceAtLeast(0)
    return this.graphicsLayer {
        val rawP = smoothedProgressProvider().coerceIn(0f, 1f)
        val rowDelay = (safeRow * 0.032f).coerceAtMost(0.18f)
        val localP = ((rawP - rowDelay) / (0.88f - rowDelay).coerceAtLeast(0.25f)).coerceIn(0f, 1f)
        val inv = 1f - localP
        val eased = 1f - inv * inv * inv

        alpha = (localP * 1.35f).coerceIn(0f, 1f)
        val s = if (safeRow == 0) 0.94f + 0.06f * eased else 0.88f + 0.12f * eased
        scaleX = s
        scaleY = s
        transformOrigin = TransformOrigin(0.5f, 0f)

        // Row 0 (header) stays anchored at 0f so Edit/Settings never clip off the top edge.
        // Content rows settle gently downward (max 16dp) synchronously with the finger pull.
        translationY =
            if (safeRow == 0) {
                0f
            } else {
                val maxTravelDp = (8f + (safeRow - 1) * 1.8f).coerceAtMost(16f)
                -(1f - eased) * maxTravelDp.dp.toPx()
            }

        val hProv = horizontalSwitchProgressProvider
        if (hProv != null) {
            val hP = hProv().coerceIn(0f, 1f)
            if (hP < 0.999f) {
                val hDelay = (safeRow * 0.04f).coerceAtMost(0.20f)
                val hLocal = ((hP - hDelay) / (1f - hDelay).coerceAtLeast(0.25f)).coerceIn(0f, 1f)
                translationX = (1f - hLocal) * horizontalDir * 24.dp.toPx()
            } else {
                translationX = 0f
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
    val circleBg = if (hasGlass) ColorOsTokens.InactiveGlass else ColorOsTokens.FrostedGlassFallback
    val extraBottomGap = (ColorOsTokens.HeaderBottomGap - ColorOsTokens.Gutter).coerceAtLeast(0.dp)
    Column(
        modifier =
            modifier
                .fillMaxWidth()
                .padding(top = ColorOsTokens.HeaderTopPadding, bottom = extraBottomGap),
        verticalArrangement = Arrangement.spacedBy(ColorOsTokens.HeaderRowGap),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().height(ColorOsTokens.HeaderHeight),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier =
                    Modifier.size(ColorOsTokens.HeaderHeight)
                        .yasGlassRegion(cornerRadius = ColorOsTokens.HeaderHeight / 2)
                        .clip(CircleShape)
                        .background(circleBg)
                        .border(0.5.dp, tokens.luminousBorder, CircleShape)
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = onEditClick,
                        ),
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
                            Modifier.size(ColorOsTokens.HeaderHeight)
                                .yasGlassRegion(cornerRadius = ColorOsTokens.HeaderHeight / 2)
                                .clip(CircleShape)
                                .background(circleBg)
                                .border(0.5.dp, tokens.luminousBorder, CircleShape)
                                .clickable(
                                    interactionSource = remember { MutableInteractionSource() },
                                    indication = null,
                                ) { onSettingsClick(expandable) },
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

        Box(
            modifier = Modifier.fillMaxWidth().height(20.dp).padding(end = 136.dp),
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

@Composable
private fun ColorOsEditModeHeaderBar(
    hasGlass: Boolean,
    onResetClick: () -> Unit,
    onDoneClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val pillBg = if (hasGlass) ColorOsTokens.InactiveGlass else ColorOsTokens.FrostedGlassFallback
    Row(
        modifier =
            modifier
                .fillMaxWidth()
                .padding(top = ColorOsTokens.HeaderTopPadding)
                .height(ColorOsTokens.HeaderHeight),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            modifier =
                Modifier.height(ColorOsTokens.HeaderHeight)
                    .clip(CircleShape)
                    .background(pillBg)
                    .clickable(onClick = onResetClick)
                    .padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Icon(
                imageVector = Icons.Rounded.Refresh,
                contentDescription = "Reset layout",
                tint = Color.White,
                modifier = Modifier.size(16.dp),
            )
            Text(
                text = "Reset",
                color = Color.White,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
            )
        }

        Text(
            text = "Edit Control Center",
            color = Color.White,
            fontSize = 14.sp,
            fontWeight = FontWeight.SemiBold,
        )

        Row(
            modifier =
                Modifier.height(ColorOsTokens.HeaderHeight)
                    .clip(CircleShape)
                    .background(ColorOsTokens.ActiveBlue)
                    .clickable(onClick = onDoneClick)
                    .padding(horizontal = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Icon(
                imageVector = Icons.Rounded.Check,
                contentDescription = "Done editing",
                tint = Color.White,
                modifier = Modifier.size(16.dp),
            )
            Text(
                text = "Done",
                color = Color.White,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
            )
        }
    }
}

/**
 * Dynamic Zone A (page 0) grid laid out from [QsLayoutItem] `(col, row, colSpan, rowSpan)` with
 * exact ColorOS 16 `14dp` gutters, `54dp` Hero rows, `148dp` 2-row tall modules, and `62dp` capsule
 * rows. Supports live in-place drag-to-reorder and bottom-right `24dp` resize handles in Edit Mode.
 */
@Composable
private fun ColorOsZoneAGrid(
    items: List<QsLayoutItem>,
    columns: Int,
    cellSize: Dp,
    tileBySpec: Map<String, TileViewModel>,
    wordless: Boolean,
    colorMode: String,
    hasGlass: Boolean,
    isEditMode: Boolean,
    brightnessVm: BrightnessSliderViewModel,
    volumeInteractor: YasControlCenterVolumeInteractor,
    mediaInteractor: YasControlCenterMediaInteractor,
    hiddenBlockProvider: () -> QsBlockType?,
    revealProgressProvider: () -> Float,
    panelTranslationProgressProvider: () -> Float,
    isAppearActiveProvider: () -> Boolean,
    horizontalSwitchProgressProvider: (() -> Float)?,
    horizontalDir: Float,
    onHeroDetailClick: (String, TileViewModel?, Rect?) -> Unit,
    onOpenMediaSheet: () -> Unit,
    onBrightnessLongPress: () -> Unit,
    onVolumeLongPress: () -> Unit,
    onTileLongPressOverride: (TileViewModel, Rect?) -> Boolean,
    onMediaBounds: (Rect) -> Unit,
    onBrightnessBounds: (Rect) -> Unit,
    onVolumeBounds: (Rect) -> Unit,
    onSliderDragActiveChanged: (Boolean) -> Unit,
    onResizeItem: (String, Int, Int) -> Unit,
    onMoveItem: (String, Int, Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (items.isEmpty()) return
    val safeCols = columns.coerceIn(2, 6)
    val density = LocalDensity.current
    val gutterPx = with(density) { ColorOsTokens.Gutter.roundToPx() }
    val heroRowPx = with(density) { ColorOsTokens.HeroHeight.roundToPx() }
    val tallHalfRowPx =
        with(density) { ((ColorOsTokens.MediaHeight - ColorOsTokens.Gutter) / 2f).roundToPx() }
    val capsuleRowPx = with(density) { ColorOsTokens.CapsuleSize.roundToPx() }
    val standardRowPx =
        with(density) {
            (if (wordless) ColorOsTokens.CapsuleSize else ColorOsTokens.CellSize).roundToPx()
        }
    val sliderPillRadius = (cellSize / 2f).coerceAtLeast(ColorOsTokens.SliderRadius)
    val cellStrideXPx = with(density) { (cellSize + ColorOsTokens.Gutter).toPx() }.coerceAtLeast(1f)
    val cellStrideYPx = (standardRowPx + gutterPx).toFloat().coerceAtLeast(1f)

    val totalRows = remember(items) { items.maxOf { it.row + it.rowSpan }.coerceAtLeast(1) }
    val rowHeightsPx =
        remember(items, totalRows, heroRowPx, tallHalfRowPx, capsuleRowPx, standardRowPx) {
            IntArray(totalRows) { r ->
                val overlapping = items.filter { r >= it.row && r < it.row + it.rowSpan }
                when {
                    overlapping.any { it.rowSpan >= 2 } -> tallHalfRowPx
                    overlapping.isNotEmpty() && overlapping.all { it.type == QsBlockType.HERO } ->
                        heroRowPx
                    overlapping.isNotEmpty() &&
                        overlapping.all {
                            it.type == QsBlockType.RINGER ||
                                (it.type == QsBlockType.TILE && it.rowSpan == 1)
                        } -> capsuleRowPx
                    else -> standardRowPx
                }
            }
        }
    val rowTopsPx =
        remember(rowHeightsPx, gutterPx) {
            IntArray(rowHeightsPx.size).also { tops ->
                var y = 0
                for (r in rowHeightsPx.indices) {
                    tops[r] = y
                    y += rowHeightsPx[r] + gutterPx
                }
            }
        }
    val totalHeightPx =
        remember(rowHeightsPx, gutterPx) {
            rowHeightsPx.sum() + gutterPx * (rowHeightsPx.size - 1).coerceAtLeast(0)
        }

    Layout(
        content = {
            items.forEach { item ->
                androidx.compose.runtime.key(item.id) {
                    val staggerMod =
                        Modifier.colorOsStaggeredRow(
                            rowIndex = item.row + 1,
                            smoothedProgressProvider = revealProgressProvider,
                            panelTranslationProgressProvider = panelTranslationProgressProvider,
                            isAppearActiveProvider = isAppearActiveProvider,
                            horizontalSwitchProgressProvider = horizontalSwitchProgressProvider,
                            horizontalDir = horizontalDir,
                        )
                    ColorOsEditWrapBox(
                        item = item,
                        isEditMode = isEditMode,
                        cellStrideXPx = cellStrideXPx,
                        cellStrideYPx = cellStrideYPx,
                        maxCols = safeCols,
                        showResizeHandle = true,
                        onMove = { newRow, newCol -> onMoveItem(item.id, newRow, newCol) },
                        onResize = { newC, newR -> onResizeItem(item.id, newC, newR) },
                        modifier = staggerMod,
                    ) {
                        when (item.type) {
                            QsBlockType.HERO -> {
                                val tile = resolveTileForSpec(tileBySpec, item.spec)
                                if (tile != null) {
                                    ColorOsHeroPill(
                                        tile = tile,
                                        spec = item.spec,
                                        colSpan = item.colSpan,
                                        hasGlass = hasGlass,
                                        enabled = !isEditMode,
                                        onOpenDetail = { bounds ->
                                            onHeroDetailClick(item.spec, tile, bounds)
                                        },
                                        modifier = Modifier.fillMaxSize(),
                                    )
                                } else {
                                    Box(modifier = Modifier.fillMaxSize())
                                }
                            }
                            QsBlockType.MEDIA -> {
                                ColorOsMediaCardLeaf(
                                    mediaInteractor = mediaInteractor,
                                    hasGlass = hasGlass,
                                    enabled = !isEditMode,
                                    onOpenMediaSheet = onOpenMediaSheet,
                                    onBoundsChanged = onMediaBounds,
                                    modifier = Modifier.fillMaxSize(),
                                )
                            }
                            QsBlockType.BRIGHTNESS -> {
                                Box(
                                    modifier =
                                        Modifier.fillMaxSize().graphicsLayer {
                                            alpha =
                                                if (hiddenBlockProvider() == QsBlockType.BRIGHTNESS) 0f
                                                else 1f
                                        },
                                    contentAlignment = Alignment.Center,
                                ) {
                                    ColorOsBrightnessSliderLeaf(
                                        brightnessVm = brightnessVm,
                                        hasGlass = hasGlass,
                                        enabled = !isEditMode,
                                        pillRadius = ColorOsTokens.SliderRadius,
                                        onLongPress = onBrightnessLongPress,
                                        onBoundsChanged = onBrightnessBounds,
                                        onDragActiveChanged = onSliderDragActiveChanged,
                                        modifier =
                                            Modifier.width(ColorOsTokens.SliderWidth).fillMaxHeight(),
                                    )
                                }
                            }
                            QsBlockType.VOLUME -> {
                                Box(
                                    modifier =
                                        Modifier.fillMaxSize().graphicsLayer {
                                            alpha =
                                                if (hiddenBlockProvider() == QsBlockType.VOLUME) 0f
                                                else 1f
                                        },
                                    contentAlignment = Alignment.Center,
                                ) {
                                    ColorOsVolumeSliderLeaf(
                                        volumeInteractor = volumeInteractor,
                                        hasGlass = hasGlass,
                                        enabled = !isEditMode,
                                        pillRadius = ColorOsTokens.SliderRadius,
                                        onLongPress = onVolumeLongPress,
                                        onBoundsChanged = onVolumeBounds,
                                        onDragActiveChanged = onSliderDragActiveChanged,
                                        modifier =
                                            Modifier.width(ColorOsTokens.SliderWidth).fillMaxHeight(),
                                    )
                                }
                            }
                            QsBlockType.RINGER -> {
                                ColorOsRingerPillLeaf(
                                    volumeInteractor = volumeInteractor,
                                    hasGlass = hasGlass,
                                    enabled = !isEditMode,
                                    modifier = Modifier.fillMaxSize(),
                                )
                            }
                            QsBlockType.TILE -> {
                                val tile = resolveTileForSpec(tileBySpec, item.spec)
                                if (tile != null) {
                                    Box(
                                        modifier = Modifier.fillMaxSize(),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        if (item.colSpan >= 2) {
                                            ColorOsHeroPill(
                                                tile = tile,
                                                spec = item.spec,
                                                colSpan = item.colSpan,
                                                hasGlass = hasGlass,
                                                enabled = !isEditMode,
                                                onOpenDetail = { bounds ->
                                                    onHeroDetailClick(item.spec, tile, bounds)
                                                },
                                                modifier = Modifier.fillMaxSize(),
                                            )
                                        } else {
                                            YasSkinTileCell(
                                                tile = tile,
                                                cellSize = ColorOsTokens.CapsuleSize,
                                                wordless = wordless || item.rowSpan == 1,
                                                colorMode = colorMode,
                                                onLongPressOverride =
                                                    if (isEditMode) null else onTileLongPressOverride,
                                            )
                                        }
                                    }
                                } else {
                                    Box(modifier = Modifier.fillMaxSize())
                                }
                            }
                        }
                    }
                }
            }
        },
        modifier = modifier.fillMaxWidth(),
    ) { measurables, constraints ->
        val totalWidthPx = constraints.maxWidth.coerceAtLeast(1)
        val colWidthPx = ((totalWidthPx - gutterPx * (safeCols - 1)) / safeCols).coerceAtLeast(1)
        val gridWidthPx = colWidthPx * safeCols + gutterPx * (safeCols - 1)
        val startOffsetPx = ((totalWidthPx - gridWidthPx) / 2).coerceAtLeast(0)

        val placeables =
            measurables.mapIndexed { idx, measurable ->
                val item = items[idx]
                val wPx =
                    (colWidthPx * item.colSpan + gutterPx * (item.colSpan - 1)).coerceAtLeast(1)
                var hPx = 0
                val endRow = (item.row + item.rowSpan).coerceAtMost(rowHeightsPx.size)
                for (r in item.row until endRow) {
                    hPx += rowHeightsPx[r]
                    if (r < endRow - 1) hPx += gutterPx
                }
                measurable.measure(Constraints.fixed(wPx, hPx.coerceAtLeast(1)))
            }

        layout(totalWidthPx, totalHeightPx.coerceAtLeast(1)) {
            placeables.forEachIndexed { idx, placeable ->
                val item = items[idx]
                val x = startOffsetPx + item.col * (colWidthPx + gutterPx)
                val y = rowTopsPx.getOrElse(item.row) { 0 }
                placeable.placeRelative(x, y)
            }
        }
    }
}

/**
 * In-place Edit Mode wrapper providing:
 * - Drag-to-reorder in `graphicsLayer` (0 recompositions during drag) calling [onMove] on drop.
 * - Optional ColorOS 16 bottom-right `24dp` resize drag handle snapping at the 0.5-cell midpoint
 *   and calling [onResize].
 */
@Composable
private fun ColorOsEditWrapBox(
    item: QsLayoutItem,
    isEditMode: Boolean,
    cellStrideXPx: Float,
    cellStrideYPx: Float,
    maxCols: Int,
    showResizeHandle: Boolean,
    onMove: (targetRow: Int, targetCol: Int) -> Unit,
    onResize: (newColSpan: Int, newRowSpan: Int) -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    if (!isEditMode) {
        Box(modifier = modifier) { content() }
        return
    }

    val haptic = LocalHapticFeedback.current
    var dragOffsetX by remember(item.id) { mutableFloatStateOf(0f) }
    var dragOffsetY by remember(item.id) { mutableFloatStateOf(0f) }
    var isDraggingBody by remember(item.id) { mutableStateOf(false) }

    val currentItem by rememberUpdatedState(item)
    val currentOnMove by rememberUpdatedState(onMove)
    val currentOnResize by rememberUpdatedState(onResize)

    Box(
        modifier =
            modifier
                .zIndex(if (isDraggingBody) 20f else 1f)
                .graphicsLayer {
                    translationX = dragOffsetX
                    translationY = dragOffsetY
                    val s = if (isDraggingBody) 1.04f else 0.97f
                    scaleX = s
                    scaleY = s
                }
                .pointerInput(item.id, cellStrideXPx, cellStrideYPx) {
                    detectDragGestures(
                        onDragStart = {
                            isDraggingBody = true
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        },
                        onDragCancel = {
                            isDraggingBody = false
                            dragOffsetX = 0f
                            dragOffsetY = 0f
                        },
                        onDragEnd = {
                            val dCol = (dragOffsetX / cellStrideXPx).roundToInt()
                            val dRow = (dragOffsetY / cellStrideYPx).roundToInt()
                            isDraggingBody = false
                            dragOffsetX = 0f
                            dragOffsetY = 0f
                            if (dCol != 0 || dRow != 0) {
                                val targetCol =
                                    (currentItem.col + dCol)
                                        .coerceIn(0, (maxCols - currentItem.colSpan).coerceAtLeast(0))
                                val targetRow = (currentItem.row + dRow).coerceAtLeast(0)
                                currentOnMove(targetRow, targetCol)
                            }
                        },
                        onDrag = { change, dragAmount ->
                            change.consume()
                            dragOffsetX += dragAmount.x
                            dragOffsetY += dragAmount.y
                        },
                    )
                }
    ) {
        content()

        // Edit highlight ring matched to actual leaf geometry & corner radius
        val ringShape =
            when (item.type) {
                QsBlockType.BRIGHTNESS, QsBlockType.VOLUME, QsBlockType.RINGER ->
                    RoundedCornerShape(ColorOsTokens.SliderRadius)
                QsBlockType.MEDIA ->
                    RoundedCornerShape(ColorOsTokens.MediaRadius)
                QsBlockType.HERO ->
                    RoundedCornerShape(ColorOsTokens.HeroRadius)
                QsBlockType.TILE ->
                    if (item.colSpan >= 2) RoundedCornerShape(ColorOsTokens.HeroRadius)
                    else CircleShape
            }
        val ringModifier =
            when {
                item.type == QsBlockType.BRIGHTNESS || item.type == QsBlockType.VOLUME ->
                    Modifier.align(Alignment.Center)
                        .width(ColorOsTokens.SliderWidth)
                        .fillMaxHeight()
                item.type == QsBlockType.TILE && item.colSpan == 1 && item.rowSpan == 1 ->
                    Modifier.align(Alignment.Center)
                        .size(ColorOsTokens.CapsuleSize)
                else ->
                    Modifier.fillMaxSize()
            }
        Box(
            modifier = ringModifier.border(1.5.dp, Color(0x99FFFFFF), ringShape)
        )

        // ColorOS 16 bottom-right 24dp resize handle snapping at 0.5-cell midpoint
        if (showResizeHandle) {
            var resizeDx by remember(item.id) { mutableFloatStateOf(0f) }
            var resizeDy by remember(item.id) { mutableFloatStateOf(0f) }
            Box(
                modifier =
                    Modifier.align(Alignment.BottomEnd)
                        .size(ColorOsTokens.EditResizeHandleSize)
                        .clip(CircleShape)
                        .background(ColorOsTokens.ActiveBlue)
                        .border(1.dp, Color.White, CircleShape)
                        .pointerInput(item.id, cellStrideXPx, cellStrideYPx) {
                            detectDragGestures(
                                onDragStart = {
                                    resizeDx = 0f
                                    resizeDy = 0f
                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                },
                                onDragCancel = {
                                    resizeDx = 0f
                                    resizeDy = 0f
                                },
                                onDragEnd = {
                                    resizeDx = 0f
                                    resizeDy = 0f
                                },
                                onDrag = { change, dragAmount ->
                                    change.consume()
                                    resizeDx += dragAmount.x
                                    resizeDy += dragAmount.y
                                    val deltaCols = (resizeDx / cellStrideXPx).roundToInt()
                                    val deltaRows = (resizeDy / cellStrideYPx).roundToInt()
                                    if (deltaCols != 0 || deltaRows != 0) {
                                        val nextColSpan =
                                            (currentItem.colSpan + deltaCols).coerceIn(1, maxCols)
                                        val nextRowSpan =
                                            (currentItem.rowSpan + deltaRows).coerceIn(1, 2)
                                        if (nextColSpan != currentItem.colSpan ||
                                            nextRowSpan != currentItem.rowSpan
                                        ) {
                                            haptic.performHapticFeedback(
                                                HapticFeedbackType.TextHandleMove
                                            )
                                            currentOnResize(nextColSpan, nextRowSpan)
                                            resizeDx = 0f
                                            resizeDy = 0f
                                        }
                                    }
                                },
                            )
                        },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Rounded.OpenInFull,
                    contentDescription = "Resize block",
                    tint = Color.White,
                    modifier = Modifier.size(13.dp),
                )
            }
        }
    }
}

/**
 * Zone B (`page >= 1`): `HorizontalPager` of `1x1` (`62dp`) capsules with `6dp` indicator dots
 * (`4dp` spacing, hidden when `<= 1` page) and exact [YasGestureArbiter.updatePagerState] reporting.
 */
@Composable
private fun ColorOsZoneBPagerSection(
    pages: List<Pair<Int, List<QsLayoutItem>>>,
    columns: Int,
    cellSize: Dp,
    tileBySpec: Map<String, TileViewModel>,
    wordless: Boolean,
    colorMode: String,
    isEditMode: Boolean,
    isQsFullyCollapsed: Boolean,
    revealProgressProvider: () -> Float,
    panelTranslationProgressProvider: () -> Float,
    isAppearActiveProvider: () -> Boolean,
    horizontalSwitchProgressProvider: (() -> Float)?,
    horizontalDir: Float,
    startRowIndex: Int,
    onTileLongPressOverride: (TileViewModel, Rect?) -> Boolean,
    onMoveItem: (String, Int, Int, Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    val safeCols = columns.coerceIn(3, 5)
    val pageCount = pages.size.coerceAtLeast(1)
    val pagerState = rememberPagerState(pageCount = { pageCount })
    var pagerBoundsWindow by remember { mutableStateOf<RectF?>(null) }

    LaunchedEffect(pagerState.isScrollInProgress) {
        if (pagerState.isScrollInProgress) {
            YasGestureArbiter.state = YasGestureArbiter.State.PAGER_OWNED
        } else if (YasGestureArbiter.state == YasGestureArbiter.State.PAGER_OWNED) {
            YasGestureArbiter.reset()
        }
    }
    LaunchedEffect(pagerState.currentPage, pageCount, isQsFullyCollapsed, pagerBoundsWindow) {
        if (isQsFullyCollapsed && pagerState.currentPage != 0) {
            pagerState.scrollToPage(0)
        }
        YasGestureArbiter.updatePagerState(
            boundsInWindow = pagerBoundsWindow,
            currentPage = pagerState.currentPage,
            pageCount = pageCount,
        )
        YasKacaState.ccTilePage = pagerState.currentPage
        YasKacaState.ccTilePageCount = pageCount
    }
    DisposableEffect(Unit) {
        onDispose {
            if (YasGestureArbiter.state == YasGestureArbiter.State.PAGER_OWNED) {
                YasGestureArbiter.reset()
            }
            YasGestureArbiter.updatePagerState(null, 0, 1)
            YasKacaState.ccTilePage = 0
            YasKacaState.ccTilePageCount = 1
        }
    }

    Column(
        modifier = modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        HorizontalPager(
            state = pagerState,
            contentPadding = PaddingValues(0.dp),
            pageSpacing = 0.dp,
            modifier =
                Modifier.fillMaxWidth().onGloballyPositioned { coords ->
                    pagerBoundsWindow =
                        if (coords.isAttached && coords.size.width > 0 && coords.size.height > 0) {
                            val b = coords.boundsInWindow()
                            RectF(b.left, b.top, b.right, b.bottom)
                        } else {
                            null
                        }
                },
            userScrollEnabled = pageCount > 1 && !isEditMode,
            flingBehavior =
                PagerDefaults.flingBehavior(
                    state = pagerState,
                    snapAnimationSpec = ColorOsTokens.PagerSpring,
                    snapPositionalThreshold = 0.25f,
                ),
            beyondViewportPageCount = 1,
            verticalAlignment = Alignment.Top,
        ) { pageIdx ->
            val (layoutPageNum, pageItems) = pages[pageIdx]
            ColorOsZoneBPageGrid(
                layoutPageNum = layoutPageNum,
                items = pageItems,
                columns = safeCols,
                cellSize = cellSize,
                tileBySpec = tileBySpec,
                wordless = wordless,
                colorMode = colorMode,
                isEditMode = isEditMode,
                revealProgressProvider = revealProgressProvider,
                panelTranslationProgressProvider = panelTranslationProgressProvider,
                isAppearActiveProvider = isAppearActiveProvider,
                horizontalSwitchProgressProvider = horizontalSwitchProgressProvider,
                horizontalDir = horizontalDir,
                startRowIndex = startRowIndex,
                onTileLongPressOverride = onTileLongPressOverride,
                onMoveItem = onMoveItem,
            )
        }

        // 6dp indicator dots with 4dp spacing, hidden when <= 1 page
        if (pageCount > 1) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement =
                    Arrangement.spacedBy(ColorOsTokens.PagerDotSpacing, Alignment.CenterHorizontally),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                repeat(pageCount) { idx ->
                    val active = idx == pagerState.currentPage
                    Box(
                        modifier =
                            Modifier.size(ColorOsTokens.PagerDotSize)
                                .clip(CircleShape)
                                .background(
                                    if (active) Color(0xF5FFFFFF) else Color(0x55FFFFFF)
                                )
                                .clickable(
                                    interactionSource = remember { MutableInteractionSource() },
                                    indication = null,
                                ) {
                                    scope.launch { pagerState.animateScrollToPage(idx) }
                                }
                    )
                }
            }
        }
    }
}

@Composable
private fun ColorOsZoneBPageGrid(
    layoutPageNum: Int,
    items: List<QsLayoutItem>,
    columns: Int,
    cellSize: Dp,
    tileBySpec: Map<String, TileViewModel>,
    wordless: Boolean,
    colorMode: String,
    isEditMode: Boolean,
    revealProgressProvider: () -> Float,
    panelTranslationProgressProvider: () -> Float,
    isAppearActiveProvider: () -> Boolean,
    horizontalSwitchProgressProvider: (() -> Float)?,
    horizontalDir: Float,
    startRowIndex: Int,
    onTileLongPressOverride: (TileViewModel, Rect?) -> Boolean,
    onMoveItem: (String, Int, Int, Int) -> Unit,
) {
    if (items.isEmpty()) return
    val density = LocalDensity.current
    val rows = remember(items) { (items.maxOf { it.row } + 1).coerceIn(1, 3) }
    val slotMap = remember(items) { items.associateBy { it.row to it.col } }
    val strideXPx = with(density) { (cellSize + ColorOsTokens.Gutter).toPx() }.coerceAtLeast(1f)
    val strideYPx =
        with(density) {
            ((if (wordless) ColorOsTokens.CapsuleSize else ColorOsTokens.CellSize) +
                    ColorOsTokens.Gutter)
                .toPx()
        }
            .coerceAtLeast(1f)

    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(ColorOsTokens.Gutter),
    ) {
        for (r in 0 until rows) {
            Row(
                modifier =
                    Modifier.fillMaxWidth()
                        .colorOsStaggeredRow(
                            rowIndex = startRowIndex + r,
                            smoothedProgressProvider = revealProgressProvider,
                            panelTranslationProgressProvider = panelTranslationProgressProvider,
                            isAppearActiveProvider = isAppearActiveProvider,
                            horizontalSwitchProgressProvider = horizontalSwitchProgressProvider,
                            horizontalDir = horizontalDir,
                        ),
                horizontalArrangement = Arrangement.spacedBy(ColorOsTokens.Gutter),
            ) {
                for (c in 0 until columns) {
                    val item = slotMap[r to c]
                    val tile = item?.let { resolveTileForSpec(tileBySpec, it.spec) }
                    Box(
                        modifier = Modifier.weight(1f),
                        contentAlignment = Alignment.Center,
                    ) {
                        if (item != null && tile != null) {
                            ColorOsEditWrapBox(
                                item = item,
                                isEditMode = isEditMode,
                                cellStrideXPx = strideXPx,
                                cellStrideYPx = strideYPx,
                                maxCols = columns,
                                showResizeHandle = false,
                                onMove = { targetRow, targetCol ->
                                    onMoveItem(
                                        item.id,
                                        layoutPageNum,
                                        targetRow.coerceIn(0, 2),
                                        targetCol.coerceIn(0, columns - 1),
                                    )
                                },
                                onResize = { _, _ -> },
                            ) {
                                YasSkinTileCell(
                                    tile = tile,
                                    cellSize = ColorOsTokens.CapsuleSize,
                                    wordless = wordless,
                                    colorMode = colorMode,
                                    onLongPressOverride =
                                        if (isEditMode) null else onTileLongPressOverride,
                                )
                            }
                        } else {
                            Spacer(modifier = Modifier.size(ColorOsTokens.CapsuleSize))
                        }
                    }
                }
            }
        }
    }
}

/**
 * 1:1 ColorOS 16 Hero pill (`2x1` `54dp` height, `40dp` radius, `42dp` left circular toggle badge
 * + right text area — NO divider, NO chevron).
 * Tapping left badge toggles tile; tapping right text area opens secondary detail sheet.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ColorOsHeroPill(
    tile: TileViewModel,
    spec: String,
    colSpan: Int,
    hasGlass: Boolean,
    enabled: Boolean,
    onOpenDetail: (Rect?) -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = LocalYasSkinTokens.current
    val resources = LocalResources.current
    val uiState by
        produceState(tile.currentState.toUiState(resources), tile, resources) {
            tile.state.collect { value = it.toUiState(resources) }
        }
    val iconProvider by
        produceState(tile.currentState.toIconProvider(), tile) {
            tile.state.collect { value = it.toIconProvider() }
        }

    val isActive = uiState.visualState == Tile.STATE_ACTIVE
    val isUnavailable = uiState.visualState == Tile.STATE_UNAVAILABLE
    val pillShape = RoundedCornerShape(ColorOsTokens.HeroRadius)
    var pillBounds by remember { mutableStateOf<Rect?>(null) }

    val badgeColor by
        animateColorAsState(
            targetValue =
                when {
                    isUnavailable -> Color(0x1EFFFFFF)
                    isActive -> ColorOsTokens.HeroActiveBadge
                    else -> ColorOsTokens.HeroInactiveBadge
                },
            animationSpec = tokens.stateColorSpring,
            label = "CosHeroBadgeBg",
        )
    val badgeIconColor by
        animateColorAsState(
            targetValue =
                when {
                    isUnavailable -> Color(0x70FFFFFF)
                    isActive -> ColorOsTokens.ActiveBlue
                    else -> Color(0xE6FFFFFF)
                },
            animationSpec = tokens.stateColorSpring,
            label = "CosHeroBadgeIconTint",
        )
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val pressScale by
        animateFloatAsState(
            targetValue = if (pressed && enabled) tokens.heroPressScale else 1f,
            animationSpec = if (pressed) tokens.pressDownSpring else tokens.pressSpring,
            label = "CosHeroPressScale",
        )

    Row(
        modifier =
            modifier
                .onGloballyPositioned { coords ->
                    if (coords.isAttached) pillBounds = coords.boundsInRoot()
                }
                .graphicsLayer {
                    scaleX = pressScale
                    scaleY = pressScale
                }
                .yasGlassRegion(cornerRadius = ColorOsTokens.HeroRadius)
                .clip(pillShape)
                .colorOsAgslGlassSurface(
                    cornerRadius = ColorOsTokens.HeroRadius,
                    isActive = false,
                    hasBackdropBlur = hasGlass,
                )
                .padding(start = 10.dp, end = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        // Left 42dp circular toggle badge
        Box(
            modifier =
                Modifier.size(ColorOsTokens.HeroBadgeSize)
                    .clip(CircleShape)
                    .background(badgeColor)
                    .clickable(
                        enabled = enabled && !isUnavailable,
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                    ) {
                        if (uiState.handlesToggleClick) {
                            tile.toggleClick()
                        } else {
                            tile.mainClick(null)
                        }
                    },
            contentAlignment = Alignment.Center,
        ) {
            SmallTileContent(
                iconProvider = { resolveTileIcon(iconProvider) },
                color = badgeIconColor,
                size = { 24.dp },
            )
        }

        // Right text area (NO divider, NO chevron): taps open secondary detail sheet
        if (colSpan >= 2) {
            Column(
                modifier =
                    Modifier.weight(1f)
                        .fillMaxSize()
                        .combinedClickable(
                            enabled = enabled && !isUnavailable,
                            interactionSource = interactionSource,
                            indication = null,
                            onClick = { onOpenDetail(pillBounds) },
                            onLongClick = { onOpenDetail(pillBounds) },
                        )
                        .padding(end = 8.dp),
                verticalArrangement = Arrangement.Center,
            ) {
                Text(
                    text = uiState.label,
                    color = Color.White,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.basicMarquee(iterations = 1),
                )
                val subtitle =
                    uiState.secondaryLabel?.takeIf { it.isNotBlank() }
                        ?: if (isActive) "On" else "Off"
                Text(
                    text = subtitle,
                    color = Color(0xB8FFFFFF),
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Normal,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/**
 * Isolated leaf composable for ColorOS 16 `2x2` Media Card (`148dp`, `28dp` radius, `42dp` cover
 * `13dp` radius, `24dp` output icon top-right, `24dp` Prev/Play/Next bottom, `"Not playing"` empty
 * state at `0.55f` alpha). Collects `mediaInteractor.state` locally so root NEVER recomposes.
 */
@Composable
private fun ColorOsMediaCardLeaf(
    mediaInteractor: YasControlCenterMediaInteractor,
    hasGlass: Boolean,
    enabled: Boolean,
    onOpenMediaSheet: () -> Unit,
    onBoundsChanged: (Rect) -> Unit,
    modifier: Modifier = Modifier,
) {
    val mediaState by
        mediaInteractor.state.collectAsStateWithLifecycle(initialValue = YasMediaUiState())
    val context = LocalContext.current
    val shape = RoundedCornerShape(ColorOsTokens.MediaRadius)

    var artworkBitmap by remember(mediaState.artwork) { mutableStateOf<ImageBitmap?>(null) }
    LaunchedEffect(mediaState.artwork) {
        val icon = mediaState.artwork
        if (icon == null) {
            artworkBitmap = null
            return@LaunchedEffect
        }
        artworkBitmap =
            withContext(Dispatchers.IO) {
                runCatching {
                        val drawable = icon.loadDrawable(context) ?: return@runCatching null
                        val sizePx = 168
                        val bmp = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
                        val canvas = AndroidCanvas(bmp)
                        drawable.setBounds(0, 0, sizePx, sizePx)
                        drawable.draw(canvas)
                        bmp.asImageBitmap()
                    }
                    .getOrNull()
            }
    }

    Box(
        modifier =
            modifier
                .onGloballyPositioned { coords ->
                    if (coords.isAttached) onBoundsChanged(coords.boundsInRoot())
                }
                .yasGlassRegion(cornerRadius = ColorOsTokens.MediaRadius)
                .clip(shape)
                .colorOsAgslGlassSurface(
                    cornerRadius = ColorOsTokens.MediaRadius,
                    isActive = false,
                    hasBackdropBlur = hasGlass,
                )
                .clickable(enabled = enabled, onClick = onOpenMediaSheet)
    ) {
        artworkBitmap?.let { art ->
            Image(
                bitmap = art,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize().graphicsLayer { alpha = 0.24f },
            )
            Box(
                modifier =
                    Modifier.fillMaxSize()
                        .background(
                            Brush.verticalGradient(
                                colors = listOf(Color(0x33000000), Color(0x880A0D14))
                            )
                        )
            )
        }

        Column(
            modifier =
                Modifier.fillMaxSize().padding(start = 14.dp, top = 14.dp, end = 14.dp, bottom = 12.dp),
            verticalArrangement = Arrangement.SpaceBetween,
        ) {
            // Top row: 42dp cover (13dp radius) + 24dp output icon top-right
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.Top,
            ) {
                Box(
                    modifier =
                        Modifier.size(ColorOsTokens.MediaCoverSize)
                            .clip(RoundedCornerShape(ColorOsTokens.MediaCoverRadius))
                            .background(Color(0x2EFFFFFF)),
                    contentAlignment = Alignment.Center,
                ) {
                    val art = artworkBitmap
                    if (art != null) {
                        Image(
                            bitmap = art,
                            contentDescription = null,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize(),
                        )
                    } else {
                        Icon(
                            imageVector = Icons.Rounded.MusicNote,
                            contentDescription = null,
                            tint = Color.White.copy(alpha = if (mediaState.hasMedia) 0.9f else 0.55f),
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }

                Box(
                    modifier =
                        Modifier.size(ColorOsTokens.MediaIconSize)
                            .clip(CircleShape)
                            .clickable(enabled = enabled, onClick = onOpenMediaSheet),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Podcasts,
                        contentDescription = "Media output",
                        tint = Color.White.copy(alpha = if (mediaState.hasMedia) 0.9f else 0.55f),
                        modifier = Modifier.size(ColorOsTokens.MediaIconSize),
                    )
                }
            }

            // Middle: track title / artist or "Not playing" at 0.55f alpha
            Column(
                modifier =
                    Modifier.fillMaxWidth().graphicsLayer {
                        alpha = if (mediaState.hasMedia) 1f else 0.55f
                    }
            ) {
                Text(
                    text =
                        if (mediaState.hasMedia && mediaState.title.isNotBlank()) mediaState.title
                        else "Not playing",
                    color = Color.White,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.basicMarquee(iterations = 1),
                )
                if (mediaState.hasMedia && mediaState.artist.isNotBlank()) {
                    Text(
                        text = mediaState.artist,
                        color = Color(0xB8FFFFFF),
                        fontSize = 12.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            // Bottom row: 24dp Prev / Play-Pause / Next
            Row(
                modifier =
                    Modifier.fillMaxWidth().graphicsLayer {
                        alpha = if (mediaState.hasMedia) 1f else 0.55f
                    },
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    imageVector = Icons.Rounded.SkipPrevious,
                    contentDescription = "Previous track",
                    tint = Color.White,
                    modifier =
                        Modifier.size(ColorOsTokens.MediaIconSize).clickable(
                            enabled = enabled && mediaState.hasMedia
                        ) {
                            mediaInteractor.skipPrevious(mediaState)
                        },
                )
                Icon(
                    imageVector =
                        if (mediaState.isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                    contentDescription = if (mediaState.isPlaying) "Pause" else "Play",
                    tint = Color.White,
                    modifier =
                        Modifier.size(ColorOsTokens.MediaIconSize).clickable(enabled = enabled) {
                            mediaInteractor.togglePlayPause(mediaState)
                        },
                )
                Icon(
                    imageVector = Icons.Rounded.SkipNext,
                    contentDescription = "Next track",
                    tint = Color.White,
                    modifier =
                        Modifier.size(ColorOsTokens.MediaIconSize).clickable(
                            enabled = enabled && mediaState.hasMedia
                        ) {
                            mediaInteractor.skipNext(mediaState)
                        },
                )
            }
        }
    }
}

/**
 * Isolated leaf composable for ColorOS 16 Brightness vertical pill (`62dp` wide, `31dp` radius,
 * `0.33dp` `#4DFFFFFF` stroke, `36dp` rotating sun `0..360°` + gold `"A"` cutout when Auto ON,
 * vertical rubber-band `<= 4dp`). Reads `brightnessVm.currentBrightness` ONLY inside this leaf!
 */
@Composable
private fun ColorOsBrightnessSliderLeaf(
    brightnessVm: BrightnessSliderViewModel,
    hasGlass: Boolean,
    enabled: Boolean,
    pillRadius: Dp = ColorOsTokens.SliderRadius,
    onLongPress: () -> Unit,
    onBoundsChanged: (Rect) -> Unit,
    onDragActiveChanged: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    val minGamma = brightnessVm.minBrightness.value
    val maxGamma = brightnessVm.maxBrightness.value.coerceAtLeast(minGamma + 1)
    val currentGamma = brightnessVm.currentBrightness.value
    val fraction =
        if (currentGamma < 0) 0.5f
        else ((currentGamma - minGamma).toFloat() / (maxGamma - minGamma).toFloat()).coerceIn(0f, 1f)
    val autoMode = brightnessVm.autoMode

    fun dispatch(f: Float, stopped: Boolean) {
        val gamma = (minGamma + (maxGamma - minGamma) * f).roundToInt().coerceIn(minGamma, maxGamma)
        scope.launch {
            brightnessVm.onDrag(
                if (stopped) Drag.Stopped(GammaBrightness(gamma))
                else Drag.Dragging(GammaBrightness(gamma))
            )
        }
    }

    Box(modifier = modifier, contentAlignment = Alignment.Center) {
        ColorOsVerticalPillSlider(
            fraction = fraction,
            contentDescription = "Display brightness",
            hasGlass = hasGlass,
            enabled = enabled,
            pillRadius = pillRadius,
            isBrightnessSun = true,
            brightnessAuto = autoMode,
            volumeIcon = Icons.Rounded.BrightnessHigh,
            isMuted = false,
            onValueChange = { f -> dispatch(f, false) },
            onValueChangeFinished = { f -> dispatch(f, true) },
            onIconClick = { brightnessVm.onIconClick() },
            onLongPress = onLongPress,
            onBoundsChanged = onBoundsChanged,
            onDragActiveChanged = onDragActiveChanged,
            modifier = Modifier.fillMaxSize(),
        )
    }
}

/**
 * Isolated leaf composable for ColorOS 16 Volume vertical pill (`1x2` full column width, pill radius,
 * subtle translucent glass track, vertical rubber-band `<= 4dp`). Collects `volumeInteractor.state`
 * ONLY inside this leaf!
 */
@Composable
private fun ColorOsVolumeSliderLeaf(
    volumeInteractor: YasControlCenterVolumeInteractor,
    hasGlass: Boolean,
    enabled: Boolean,
    pillRadius: Dp = ColorOsTokens.SliderRadius,
    onLongPress: () -> Unit,
    onBoundsChanged: (Rect) -> Unit,
    onDragActiveChanged: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val volumeState by
        volumeInteractor.state.collectAsStateWithLifecycle(initialValue = YasVolumeUiState())

    Box(modifier = modifier, contentAlignment = Alignment.Center) {
        ColorOsVerticalPillSlider(
            fraction = volumeState.musicFraction,
            contentDescription = "Media volume",
            hasGlass = hasGlass,
            enabled = enabled,
            pillRadius = pillRadius,
            isBrightnessSun = false,
            brightnessAuto = false,
            volumeIcon = volumeIconFor(volumeState.musicFraction, volumeState.musicMuted),
            isMuted = volumeState.musicMuted,
            onValueChange = { f ->
                volumeInteractor.setStreamFraction(
                    AudioManager.STREAM_MUSIC,
                    f,
                    volumeState.musicMin,
                    volumeState.musicMax,
                )
            },
            onValueChangeFinished = { f ->
                volumeInteractor.setStreamFraction(
                    AudioManager.STREAM_MUSIC,
                    f,
                    volumeState.musicMin,
                    volumeState.musicMax,
                )
            },
            onIconClick = { volumeInteractor.toggleMuteMusic(volumeState) },
            onLongPress = onLongPress,
            onBoundsChanged = onBoundsChanged,
            onDragActiveChanged = onDragActiveChanged,
            modifier = Modifier.fillMaxSize(),
        )
    }
}

private enum class CosSliderOutcome {
    TAP,
    DRAG,
    YIELD,
}

private suspend fun AwaitPointerEventScope.awaitCosVerticalSlopOrTap(
    pointerId: PointerId,
    startPos: Offset,
    touchSlop: Float,
): CosSliderOutcome {
    while (true) {
        val event = awaitPointerEvent()
        val change = event.changes.firstOrNull { it.id == pointerId }
        if (change == null || change.isConsumed) return CosSliderOutcome.YIELD
        if (!change.pressed) return CosSliderOutcome.TAP
        val dx = abs(change.position.x - startPos.x)
        val dy = abs(change.position.y - startPos.y)
        if (dx > touchSlop && dx > dy) return CosSliderOutcome.YIELD
        if (dy > touchSlop && dy >= dx) {
            change.consume()
            return CosSliderOutcome.DRAG
        }
    }
}

/**
 * 1:1 ColorOS 16 vertical fill slider (`62dp` wide, `31dp` radius, `0.33dp` `#4DFFFFFF` stroke,
 * `<= 4dp` rubber-band, `36dp` rotating sun `0..360°` + gold `"A"` cutout for auto brightness).
 * All per-frame motion runs strictly in `drawBehind` / `Canvas` / `graphicsLayer` (0 recomps).
 */
@Composable
private fun ColorOsVerticalPillSlider(
    fraction: Float,
    contentDescription: String,
    hasGlass: Boolean,
    enabled: Boolean,
    pillRadius: Dp = ColorOsTokens.SliderRadius,
    isBrightnessSun: Boolean,
    brightnessAuto: Boolean,
    volumeIcon: ImageVector,
    isMuted: Boolean,
    onValueChange: (Float) -> Unit,
    onValueChangeFinished: (Float) -> Unit,
    onIconClick: () -> Unit,
    onLongPress: () -> Unit,
    onBoundsChanged: (Rect) -> Unit,
    onDragActiveChanged: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = LocalYasSkinTokens.current
    val haptic = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()

    val currentOnValueChange by rememberUpdatedState(onValueChange)
    val currentOnValueChangeFinished by rememberUpdatedState(onValueChangeFinished)
    val currentOnIconClick by rememberUpdatedState(onIconClick)
    val currentOnLongPress by rememberUpdatedState(onLongPress)
    val currentOnDragActiveChanged by rememberUpdatedState(onDragActiveChanged)

    val arbiterId = remember { "CosSlider_${System.identityHashCode(Any())}_${System.nanoTime()}" }
    DisposableEffect(arbiterId) {
        onDispose { YasGestureArbiter.unregisterSlider(arbiterId) }
    }

    var isDragging by remember { mutableStateOf(false) }
    var lastDragEndMs by remember { mutableStateOf(0L) }
    val animatedFraction = remember { Animatable(fraction.coerceIn(0f, 1f)) }
    val overDrag = remember { Animatable(0f) }
    val pressScale = remember { Animatable(1f) }

    LaunchedEffect(fraction, isDragging) {
        if (!isDragging && System.currentTimeMillis() - lastDragEndMs > 220L) {
            val target = fraction.coerceIn(0f, 1f)
            if (abs(animatedFraction.value - target) > 0.002f) {
                animatedFraction.animateTo(
                    targetValue = target,
                    animationSpec = spring(dampingRatio = 0.82f, stiffness = 520f),
                )
            } else {
                animatedFraction.snapTo(target)
            }
        }
    }

    val shape = RoundedCornerShape(pillRadius)
    val trackColor = if (hasGlass) ColorOsTokens.InactiveGlass else ColorOsTokens.FrostedGlassFallback
    val fillColor = ColorOsTokens.SliderFillMilk
    val volumePainter = rememberVectorPainter(volumeIcon)

    Box(
        modifier =
            modifier
                .semantics { this.contentDescription = contentDescription }
                .systemGestureExclusion()
                .onGloballyPositioned { coords ->
                    if (coords.isAttached && coords.size.width > 0 && coords.size.height > 0) {
                        onBoundsChanged(coords.boundsInRoot())
                        val win = coords.boundsInWindow()
                        YasGestureArbiter.registerSlider(
                            arbiterId,
                            RectF(win.left, win.top, win.right, win.bottom),
                        )
                    } else {
                        YasGestureArbiter.unregisterSlider(arbiterId)
                    }
                }
                .graphicsLayer {
                    val ps = pressScale.value.coerceIn(0.90f, 1.03f)
                    val maxRubberPx = ColorOsTokens.SliderRubberBandMax.toPx()
                    val clampedOver = overDrag.value.coerceIn(-1f, 1f)
                    scaleX = ps
                    scaleY = ps
                    translationY = clampedOver * maxRubberPx
                }
                .yasGlassRegion(cornerRadius = pillRadius)
                .clip(shape)
                .background(trackColor)
                .drawBehind {
                    drawRect(
                        color = Color.White.copy(alpha = 0.14f),
                        blendMode = androidx.compose.ui.graphics.BlendMode.Overlay,
                    )
                    val f = animatedFraction.value.coerceIn(0f, 1f)
                    val fillH = size.height * f
                    if (fillH > 0.5f) {
                        drawRect(
                            color = fillColor,
                            topLeft = Offset(0f, size.height - fillH),
                            size = Size(size.width, fillH),
                        )
                    }
                }
                .border(
                    width = ColorOsTokens.SliderStrokeWidth,
                    brush = com.android.systemui.yasvara.ui.ColorOsMixColorTokens.specularRimBrush(isActive = false),
                    shape = shape,
                )
                .then(
                    if (!enabled) {
                        Modifier
                    } else {
                        Modifier.pointerInput(Unit) {
                            val longPressTimeoutMs = 340L
                            val touchSlop = viewConfiguration.touchSlop
                            awaitEachGesture {
                                val down = awaitFirstDown(requireUnconsumed = false)
                                var claimedDrag = false
                                var claimedLongPress = false
                                scope.launch {
                                    pressScale.animateTo(
                                        0.95f,
                                        spring(dampingRatio = 0.85f, stiffness = 987f),
                                    )
                                }
                                try {
                                    val outcome =
                                        try {
                                            withTimeout(longPressTimeoutMs) {
                                                awaitCosVerticalSlopOrTap(
                                                    pointerId = down.id,
                                                    startPos = down.position,
                                                    touchSlop = touchSlop,
                                                )
                                            }
                                        } catch (_: PointerEventTimeoutCancellationException) {
                                            claimedLongPress = true
                                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                            currentOnLongPress()
                                            CosSliderOutcome.YIELD
                                        }

                                    when (outcome) {
                                        CosSliderOutcome.YIELD -> Unit
                                        CosSliderOutcome.TAP -> {
                                            val tapInIconZone = down.position.y >= size.height * 0.65f
                                            if (tapInIconZone) {
                                                haptic.performHapticFeedback(
                                                    HapticFeedbackType.TextHandleMove
                                                )
                                                currentOnIconClick()
                                            } else if (size.height > 0) {
                                                val newF =
                                                    (1f - down.position.y / size.height.toFloat())
                                                        .coerceIn(0f, 1f)
                                                scope.launch { animatedFraction.snapTo(newF) }
                                                currentOnValueChange(newF)
                                                currentOnValueChangeFinished(newF)
                                                lastDragEndMs = System.currentTimeMillis()
                                            }
                                        }
                                        CosSliderOutcome.DRAG -> {
                                            claimedDrag = true
                                            isDragging = true
                                            YasGestureArbiter.state = YasGestureArbiter.State.SLIDER_OWNED
                                            currentOnDragActiveChanged(true)
                                            var cur = animatedFraction.value
                                            var rawOver = 0f
                                            while (true) {
                                                val ev = awaitPointerEvent()
                                                val ch = ev.changes.firstOrNull { it.id == down.id }
                                                if (ch == null || !ch.pressed) break
                                                val dy = ch.positionChange().y
                                                ch.consume()
                                                if (size.height > 0) {
                                                    val next = cur - dy / size.height.toFloat()
                                                    if (next < 0f) {
                                                        cur = 0f
                                                        rawOver = (rawOver - dy / 90f).coerceIn(-1f, 1f)
                                                    } else if (next > 1f) {
                                                        cur = 1f
                                                        rawOver = (rawOver - dy / 90f).coerceIn(-1f, 1f)
                                                    } else {
                                                        cur = next
                                                        rawOver = 0f
                                                    }
                                                    scope.launch {
                                                        animatedFraction.snapTo(cur)
                                                        overDrag.snapTo(-rawOver.coerceIn(-1f, 1f))
                                                    }
                                                    currentOnValueChange(cur)
                                                }
                                            }
                                            currentOnValueChangeFinished(cur)
                                            lastDragEndMs = System.currentTimeMillis()
                                        }
                                    }
                                } finally {
                                    if (claimedDrag) {
                                        isDragging = false
                                        YasGestureArbiter.reset()
                                        currentOnDragActiveChanged(false)
                                    }
                                    scope.launch {
                                        overDrag.animateTo(
                                            0f,
                                            spring(dampingRatio = 0.72f, stiffness = 380f),
                                        )
                                    }
                                    scope.launch {
                                        pressScale.animateTo(
                                            1f,
                                            if (claimedLongPress) tokens.pressDownSpring
                                            else tokens.pressSpring,
                                        )
                                    }
                                }
                            }
                        }
                    }
                ),
        contentAlignment = Alignment.BottomCenter,
    ) {
        if (isBrightnessSun) {
            // Compact rotating sun (0..360°) + gold "A" cutout when Auto ON (0 recomps!)
            ColorOsRotatingSunIcon(
                fractionProvider = { animatedFraction.value },
                brightnessAuto = brightnessAuto,
                fillColor = fillColor,
                autoSunColor = ColorOsTokens.AutoSunGold,
                tintFlipThreshold = 0.145f,
                modifier = Modifier.padding(bottom = 16.dp).size(ColorOsTokens.SunIconSize),
            )
        } else {
            Canvas(
                modifier = Modifier.padding(bottom = 16.dp).size(24.dp)
            ) {
                val frac = animatedFraction.value.coerceIn(0f, 1f)
                val tint =
                    when {
                        isMuted -> tokens.inactiveIconTint
                        frac >= 0.145f -> ColorOsTokens.ActiveBlue
                        else -> Color.White
                    }
                with(volumePainter) {
                    draw(
                        size = size,
                        colorFilter = ColorFilter.tint(tint),
                    )
                }
            }
        }
    }
}

/**
 * Isolated leaf composable for ColorOS 16 3-stage Ringer pill (`Ring | Vibrate | Silent`) with
 * sliding `42dp` circular indicator (`bounce=0.25, response=0.30` -> [ColorOsTokens.RingerSpring])
 * and `1.2f` icon scale on the active stage. Collects `volumeInteractor.state` locally!
 */
@Composable
private fun ColorOsRingerPillLeaf(
    volumeInteractor: YasControlCenterVolumeInteractor,
    hasGlass: Boolean,
    enabled: Boolean,
    modifier: Modifier = Modifier,
) {
    val volumeState by
        volumeInteractor.state.collectAsStateWithLifecycle(initialValue = YasVolumeUiState())
    val tokens = LocalYasSkinTokens.current
    val haptic = LocalHapticFeedback.current
    val pillShape = RoundedCornerShape(ColorOsTokens.SliderRadius)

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

    val thumbPos = remember { Animatable(selectedIdx.toFloat()) }
    LaunchedEffect(selectedIdx) {
        thumbPos.animateTo(
            targetValue = selectedIdx.toFloat(),
            animationSpec = ColorOsTokens.RingerSpring,
        )
    }

    BoxWithConstraints(
        modifier =
            modifier
                .height(ColorOsTokens.CapsuleSize)
                .yasGlassRegion(cornerRadius = ColorOsTokens.SliderRadius)
                .clip(pillShape)
                .colorOsAgslGlassSurface(
                    cornerRadius = ColorOsTokens.SliderRadius,
                    isActive = false,
                    hasBackdropBlur = hasGlass,
                )
                .padding(horizontal = 6.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        val slotWidth = maxWidth / 3f
        val indicatorSize = ColorOsTokens.RingerIndicatorSize

        // Sliding 42dp circular indicator (0 recomps during glide!)
        Box(
            modifier =
                Modifier.size(indicatorSize)
                    .align(Alignment.CenterStart)
                    .graphicsLayer {
                        val slotPx = slotWidth.toPx()
                        val indPx = indicatorSize.toPx()
                        val centerOffset = (slotPx - indPx) / 2f
                        translationX = thumbPos.value * slotPx + centerOffset
                    }
                    .clip(CircleShape)
                    .background(ColorOsTokens.ActiveMilkSurface)
        )

        Row(
            modifier = Modifier.fillMaxSize(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            modes.forEachIndexed { idx, (mode, icon, label) ->
                val selected = idx == selectedIdx
                val iconScale by
                    animateFloatAsState(
                        targetValue = if (selected) ColorOsTokens.RingerSelectedIconScale else 1f,
                        animationSpec = ColorOsTokens.RingerSpring,
                        label = "CosRingerScale$idx",
                    )
                val iconTint by
                    animateColorAsState(
                        targetValue =
                            if (selected) {
                                if (mode == AudioManager.RINGER_MODE_SILENT) tokens.accentRed
                                else ColorOsTokens.ActiveBlue
                            } else {
                                Color(0xCCFFFFFF)
                            },
                        animationSpec = tween(160),
                        label = "CosRingerTint$idx",
                    )
                Box(
                    modifier =
                        Modifier.weight(1f)
                            .fillMaxSize()
                            .clickable(
                                enabled = enabled,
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
                            Modifier.size(20.dp).graphicsLayer {
                                scaleX = iconScale
                                scaleY = iconScale
                            },
                    )
                }
            }
        }
    }
}

// ── Secondary Detail Sheets (each isolated in its own leaf composable) ──

/**
 * 1:1 ColorOS 16 Brightness morph detail sheet (`130x320dp` vertical pill slider + 3 `76x104dp`
 * sub-tiles: Auto brightness, Dark mode, Eye comfort).
 */
@Composable
private fun ColorOsBrightnessDetailSheetLeaf(
    brightnessVm: BrightnessSliderViewModel,
    allTiles: List<TileViewModel>,
    sourceBounds: Rect?,
    onDismissStart: () -> Unit = {},
    onDismiss: () -> Unit,
) {
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    val minGamma = brightnessVm.minBrightness.value
    val maxGamma = brightnessVm.maxBrightness.value.coerceAtLeast(minGamma + 1)
    val currentGamma = brightnessVm.currentBrightness.value
    val brightnessFraction =
        if (currentGamma < 0) 0.5f
        else ((currentGamma - minGamma).toFloat() / (maxGamma - minGamma).toFloat()).coerceIn(0f, 1f)
    val brightnessAuto = brightnessVm.autoMode

    val sliderMorph = remember { Animatable(0f) }
    val detailFade = remember { Animatable(0f) }
    var targetSliderBounds by remember { mutableStateOf<Rect?>(null) }
    var dismissing by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        launch { sliderMorph.animateTo(1f, spring(dampingRatio = 0.82f, stiffness = 246.7f)) }
        launch {
            kotlinx.coroutines.delay(70L)
            detailFade.animateTo(1f, spring(dampingRatio = 0.82f, stiffness = 987.0f))
        }
    }

    fun triggerDismiss() {
        if (dismissing) return
        dismissing = true
        onDismissStart()
        scope.launch {
            launch { detailFade.animateTo(0f, spring(dampingRatio = 0.90f, stiffness = 987.0f)) }
            sliderMorph.animateTo(0f, spring(dampingRatio = 0.90f, stiffness = 438.6f))
            onDismiss()
        }
    }

    BackHandler { triggerDismiss() }

    fun dispatchBrightness(f: Float, stopped: Boolean) {
        val gamma = (minGamma + (maxGamma - minGamma) * f).roundToInt().coerceIn(minGamma, maxGamma)
        scope.launch {
            brightnessVm.onDrag(
                if (stopped) Drag.Stopped(GammaBrightness(gamma))
                else Drag.Dragging(GammaBrightness(gamma))
            )
        }
    }

    val darkTile = remember(allTiles) {
        allTiles.firstOrNull { it.spec.spec.equals("dark", ignoreCase = true) }
    }
    val nightTile = remember(allTiles) {
        allTiles.firstOrNull { it.spec.spec.equals("night", ignoreCase = true) }
    }
    val darkActive by
        produceState(darkTile?.currentState?.state == Tile.STATE_ACTIVE, darkTile, resources) {
            val t = darkTile ?: return@produceState
            t.state.collect { value = it.toUiState(resources).visualState == Tile.STATE_ACTIVE }
        }
    val nightActive by
        produceState(nightTile?.currentState?.state == Tile.STATE_ACTIVE, nightTile, resources) {
            val t = nightTile ?: return@produceState
            t.state.collect { value = it.toUiState(resources).visualState == Tile.STATE_ACTIVE }
        }

    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Box(
            modifier =
                Modifier.fillMaxSize()
                    .graphicsLayer { alpha = sliderMorph.value.coerceIn(0f, 1f) }
                    .background(Color(0x52000000))
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = { triggerDismiss() },
                    )
        )
        Column(
            modifier = Modifier.padding(horizontal = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(24.dp),
        ) {
            Column(
                modifier =
                    Modifier.graphicsLayer {
                        val a = detailFade.value.coerceIn(0f, 1f)
                        alpha = a
                        translationY = (1f - a) * 14.dp.toPx()
                    },
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.BrightnessHigh,
                    contentDescription = null,
                    tint = Color.White,
                    modifier = Modifier.size(32.dp),
                )
                Text(
                    text = "Brightness",
                    color = Color.White,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Medium,
                )
            }

            // 130x320dp vertical pill slider morphing from sourceBounds
            YasFillSlider(
                fraction = brightnessFraction,
                icon = Icons.Rounded.BrightnessHigh,
                activeIconTint = ColorOsTokens.AutoSunGold,
                contentDescription = "Display brightness",
                orientation = Orientation.Vertical,
                cornerRadius = 65.dp,
                iconSize = 24.dp,
                iconBottomPadding = 16.dp,
                tintFlipThreshold = 0.145f,
                iconScaleProvider = {
                    val rawP = sliderMorph.value
                    val p = if (rawP.isFinite()) rawP.coerceIn(0f, 1.08f) else 1f
                    val mult = 1f + (32f / 24f - 1f) * p.coerceIn(0f, 1f)
                    val from = sourceBounds
                    val to = targetSliderBounds
                    if (from != null && to != null && to.width > 1f && to.height > 1f) {
                        val sx = (from.width / to.width).coerceIn(0.25f, 1f)
                        val sy = (from.height / to.height).coerceIn(0.25f, 1f)
                        val curSx = (sx + (1f - sx) * p).coerceAtLeast(0.20f)
                        val curSy = (sy + (1f - sy) * p).coerceAtLeast(0.20f)
                        Pair(mult / curSx, mult / curSy)
                    } else {
                        val s = (0.72f + 0.28f * p).coerceAtLeast(0.20f)
                        Pair(mult / s, mult / s)
                    }
                },
                customIconContent = { fracProvider, fillColor ->
                    ColorOsRotatingSunIcon(
                        fractionProvider = fracProvider,
                        brightnessAuto = brightnessAuto,
                        fillColor = fillColor,
                        autoSunColor = ColorOsTokens.AutoSunGold,
                        tintFlipThreshold = 0.145f,
                    )
                },
                onValueChange = { f -> dispatchBrightness(f, false) },
                onValueChangeFinished = { f -> dispatchBrightness(f, true) },
                modifier =
                    Modifier.width(ColorOsTokens.DetailSliderWidth)
                        .height(ColorOsTokens.DetailSliderHeight)
                        .onGloballyPositioned { coords ->
                            if (targetSliderBounds == null &&
                                coords.size.width > 0 &&
                                coords.size.height > 0
                            ) {
                                targetSliderBounds = coords.boundsInRoot()
                            }
                        }
                        .graphicsLayer {
                            val rawP = sliderMorph.value
                            val p = if (rawP.isFinite()) rawP.coerceIn(0f, 1.08f) else 0f
                            val from = sourceBounds
                            val to = targetSliderBounds
                            if (from != null && to == null) {
                                alpha = 0f
                                return@graphicsLayer
                            }
                            if (from != null && to != null && to.width > 1f && to.height > 1f) {
                                val sx = (from.width / to.width).coerceIn(0.25f, 1f)
                                val sy = (from.height / to.height).coerceIn(0.25f, 1f)
                                scaleX = sx + (1f - sx) * p
                                scaleY = sy + (1f - sy) * p
                                val pp = p.coerceIn(0f, 1f)
                                translationX = (from.center.x - to.center.x) * (1f - pp)
                                translationY = (from.center.y - to.center.y) * (1f - pp)
                            } else {
                                val s = 0.72f + 0.28f * p
                                scaleX = s
                                scaleY = s
                            }
                        },
            )

            // 3 x 76x104dp sub-tiles
            Row(
                modifier =
                    Modifier.graphicsLayer {
                        val a = detailFade.value.coerceIn(0f, 1f)
                        alpha = a
                        translationY = (1f - a) * (-14.dp.toPx())
                    },
                horizontalArrangement = Arrangement.spacedBy(18.dp, Alignment.CenterHorizontally),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ColorOsDetailSubTile(
                    icon = Icons.Rounded.BrightnessAuto,
                    label = "Auto",
                    active = brightnessAuto,
                    activeColor = ColorOsTokens.AutoSunGold,
                    enabled = true,
                    onClick = { brightnessVm.onIconClick() },
                )
                ColorOsDetailSubTile(
                    icon = Icons.Rounded.Contrast,
                    label = "Dark mode",
                    active = darkActive,
                    activeColor = ColorOsTokens.ActiveBlue,
                    enabled = darkTile != null,
                    onClick = { darkTile?.mainClick(null) },
                )
                ColorOsDetailSubTile(
                    icon = Icons.Rounded.Visibility,
                    label = "Eye comfort",
                    active = nightActive,
                    activeColor = ColorOsTokens.AutoSunGold,
                    enabled = nightTile != null,
                    onClick = { nightTile?.mainClick(null) },
                )
            }
        }
    }
}

/**
 * 1:1 ColorOS 16 Volume morph detail sheet (`130x320dp` vertical pill slider + 3 `76x104dp`
 * sub-tiles: Ring, Vibrate, Silent).
 */
@Composable
private fun ColorOsVolumeDetailSheetLeaf(
    volumeInteractor: YasControlCenterVolumeInteractor,
    sourceBounds: Rect?,
    onDismissStart: () -> Unit = {},
    onDismiss: () -> Unit,
) {
    val volumeState by
        volumeInteractor.state.collectAsStateWithLifecycle(initialValue = YasVolumeUiState())
    val scope = rememberCoroutineScope()
    val sliderMorph = remember { Animatable(0f) }
    val detailFade = remember { Animatable(0f) }
    var targetSliderBounds by remember { mutableStateOf<Rect?>(null) }
    var dismissing by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        launch { sliderMorph.animateTo(1f, spring(dampingRatio = 0.82f, stiffness = 246.7f)) }
        launch {
            kotlinx.coroutines.delay(70L)
            detailFade.animateTo(1f, spring(dampingRatio = 0.82f, stiffness = 987.0f))
        }
    }

    fun triggerDismiss() {
        if (dismissing) return
        dismissing = true
        onDismissStart()
        scope.launch {
            launch { detailFade.animateTo(0f, spring(dampingRatio = 0.90f, stiffness = 987.0f)) }
            sliderMorph.animateTo(0f, spring(dampingRatio = 0.90f, stiffness = 438.6f))
            onDismiss()
        }
    }

    BackHandler { triggerDismiss() }

    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Box(
            modifier =
                Modifier.fillMaxSize()
                    .graphicsLayer { alpha = sliderMorph.value.coerceIn(0f, 1f) }
                    .background(Color(0x52000000))
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = { triggerDismiss() },
                    )
        )
        Column(
            modifier = Modifier.padding(horizontal = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(24.dp),
        ) {
            Column(
                modifier =
                    Modifier.graphicsLayer {
                        val a = detailFade.value.coerceIn(0f, 1f)
                        alpha = a
                        translationY = (1f - a) * 14.dp.toPx()
                    },
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.VolumeUp,
                    contentDescription = null,
                    tint = Color.White,
                    modifier = Modifier.size(32.dp),
                )
                Text(
                    text = "Media volume",
                    color = Color.White,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Medium,
                )
            }

            // 130x320dp vertical pill slider morphing from sourceBounds
            YasFillSlider(
                fraction = volumeState.musicFraction,
                icon = volumeIconFor(volumeState.musicFraction, volumeState.musicMuted),
                activeIconTint = ColorOsTokens.ActiveBlue,
                contentDescription = "Media volume",
                orientation = Orientation.Vertical,
                cornerRadius = 65.dp,
                iconSize = 24.dp,
                iconBottomPadding = 16.dp,
                tintFlipThreshold = 0.145f,
                iconScaleProvider = {
                    val rawP = sliderMorph.value
                    val p = if (rawP.isFinite()) rawP.coerceIn(0f, 1.08f) else 1f
                    val mult = 1f + (32f / 24f - 1f) * p.coerceIn(0f, 1f)
                    val from = sourceBounds
                    val to = targetSliderBounds
                    if (from != null && to != null && to.width > 1f && to.height > 1f) {
                        val sx = (from.width / to.width).coerceIn(0.25f, 1f)
                        val sy = (from.height / to.height).coerceIn(0.25f, 1f)
                        val curSx = (sx + (1f - sx) * p).coerceAtLeast(0.20f)
                        val curSy = (sy + (1f - sy) * p).coerceAtLeast(0.20f)
                        Pair(mult / curSx, mult / curSy)
                    } else {
                        val s = (0.72f + 0.28f * p).coerceAtLeast(0.20f)
                        Pair(mult / s, mult / s)
                    }
                },
                isMutedOrInactive = volumeState.musicMuted,
                onValueChange = { f ->
                    volumeInteractor.setStreamFraction(
                        AudioManager.STREAM_MUSIC,
                        f,
                        volumeState.musicMin,
                        volumeState.musicMax,
                    )
                },
                modifier =
                    Modifier.width(ColorOsTokens.DetailSliderWidth)
                        .height(ColorOsTokens.DetailSliderHeight)
                        .onGloballyPositioned { coords ->
                            if (targetSliderBounds == null &&
                                coords.size.width > 0 &&
                                coords.size.height > 0
                            ) {
                                targetSliderBounds = coords.boundsInRoot()
                            }
                        }
                        .graphicsLayer {
                            val rawP = sliderMorph.value
                            val p = if (rawP.isFinite()) rawP.coerceIn(0f, 1.08f) else 0f
                            val from = sourceBounds
                            val to = targetSliderBounds
                            if (from != null && to == null) {
                                alpha = 0f
                                return@graphicsLayer
                            }
                            if (from != null && to != null && to.width > 1f && to.height > 1f) {
                                val sx = (from.width / to.width).coerceIn(0.25f, 1f)
                                val sy = (from.height / to.height).coerceIn(0.25f, 1f)
                                scaleX = sx + (1f - sx) * p
                                scaleY = sy + (1f - sy) * p
                                val pp = p.coerceIn(0f, 1f)
                                translationX = (from.center.x - to.center.x) * (1f - pp)
                                translationY = (from.center.y - to.center.y) * (1f - pp)
                            } else {
                                val s = 0.72f + 0.28f * p
                                scaleX = s
                                scaleY = s
                            }
                        },
            )

            // 3 x 76x104dp sub-tiles (Ring / Vibrate / Silent)
            Row(
                modifier =
                    Modifier.graphicsLayer {
                        val a = detailFade.value.coerceIn(0f, 1f)
                        alpha = a
                        translationY = (1f - a) * (-14.dp.toPx())
                    },
                horizontalArrangement = Arrangement.spacedBy(18.dp, Alignment.CenterHorizontally),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ColorOsDetailSubTile(
                    icon = Icons.Rounded.NotificationsActive,
                    label = "Ring",
                    active = volumeState.ringerMode == AudioManager.RINGER_MODE_NORMAL,
                    activeColor = ColorOsTokens.ActiveBlue,
                    enabled = true,
                    onClick = { volumeInteractor.setRingerMode(AudioManager.RINGER_MODE_NORMAL) },
                )
                ColorOsDetailSubTile(
                    icon = Icons.Rounded.Vibration,
                    label = "Vibrate",
                    active = volumeState.ringerMode == AudioManager.RINGER_MODE_VIBRATE,
                    activeColor = ColorOsTokens.ActiveBlue,
                    enabled = true,
                    onClick = { volumeInteractor.setRingerMode(AudioManager.RINGER_MODE_VIBRATE) },
                )
                ColorOsDetailSubTile(
                    icon = Icons.Rounded.NotificationsOff,
                    label = "Silent",
                    active = volumeState.ringerMode == AudioManager.RINGER_MODE_SILENT,
                    activeColor = COLOROS_TOKENS.accentRed,
                    enabled = true,
                    onClick = { volumeInteractor.setRingerMode(AudioManager.RINGER_MODE_SILENT) },
                )
            }
        }
    }
}

@Composable
private fun ColorOsDetailSubTile(
    icon: ImageVector,
    label: String,
    active: Boolean,
    activeColor: Color,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val hasGlass = LocalYasBlurRegionCollector.current != null
    val activeOverlay by
        animateColorAsState(
            targetValue = if (active) ColorOsTokens.ActiveMilkSurface else Color.Transparent,
            animationSpec = tween(160),
            label = "CosSubTileBg_$label",
        )
    Column(
        modifier =
            Modifier.width(ColorOsTokens.DetailSubTileWidth)
                .height(ColorOsTokens.DetailSubTileHeight)
                .clickable(
                    enabled = enabled,
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onClick,
                ),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterVertically),
    ) {
        Box(
            modifier =
                Modifier.size(58.dp)
                    .yasGlassRegion(cornerRadius = 29.dp)
                    .clip(CircleShape)
                    .colorOsAgslGlassSurface(
                        cornerRadius = 29.dp,
                        isActive = active,
                        hasBackdropBlur = hasGlass,
                    )
                    .background(activeOverlay),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = label,
                tint = if (active) activeColor else Color.White,
                modifier = Modifier.size(24.dp),
            )
        }
        Text(
            text = label,
            color = if (enabled) Color.White else Color(0x70FFFFFF),
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium,
            textAlign = TextAlign.Center,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * 1:1 ColorOS 16 Wi-Fi / Bluetooth connectivity detail sheet (`312dp` wide x `<= 396dp` tall,
 * `36dp` radius) morphing from the hero pill.
 */
@Composable
private fun ColorOsConnectivityDetailSheetLeaf(
    title: String,
    icon: ImageVector,
    tile: TileViewModel?,
    sourceBounds: Rect?,
    onDismissStart: () -> Unit = {},
    onDismiss: () -> Unit,
) {
    val resources = LocalResources.current
    val tileUiState =
        if (tile != null) {
            produceState(tile.currentState.toUiState(resources), tile, resources) {
                tile.state.collect { value = it.toUiState(resources) }
            }.value
        } else {
            null
        }
    val isActive = tileUiState?.visualState == Tile.STATE_ACTIVE
    val statusText =
        tileUiState?.secondaryLabel?.takeIf { it.isNotBlank() }
            ?: if (isActive) "Connected" else "Off"

    YasSourceRectMorphContainer(
        sourceBounds = sourceBounds,
        onDismiss = onDismiss,
        onDismissStart = onDismissStart,
    ) { morphProgress, requestDismiss ->
        val hasGlass = LocalYasBlurRegionCollector.current != null
        val shape = RoundedCornerShape(ColorOsTokens.ConnectivitySheetRadius)
        Column(
            modifier =
                Modifier.width(ColorOsTokens.ConnectivitySheetWidth)
                    .heightIn(max = ColorOsTokens.ConnectivitySheetMaxHeight)
                    .then(
                        if (hasGlass) {
                            Modifier.yasGlassRegion(
                                    cornerRadius = ColorOsTokens.ConnectivitySheetRadius
                                )
                                .clip(shape)
                                .colorOsAgslGlassSurface(
                                    cornerRadius = ColorOsTokens.ConnectivitySheetRadius,
                                    isActive = false,
                                    hasBackdropBlur = true,
                                )
                                .background(Color(0x45141720))
                        } else {
                            Modifier.clip(shape)
                                .background(Color(0xEB1C212B))
                                .border(0.75.dp, Color(0x4DFFFFFF), shape)
                        }
                    )
                    .padding(20.dp),
        ) {
            Column(
                modifier =
                    Modifier.fillMaxWidth().graphicsLayer {
                        val p = morphProgress().let { if (it.isFinite()) it else 0f }
                        alpha = ((p - 0.25f) / 0.55f).coerceIn(0f, 1f)
                    },
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Box(
                        modifier =
                            Modifier.size(40.dp)
                                .clip(CircleShape)
                                .background(
                                    if (isActive) ColorOsTokens.ActiveBlue
                                    else ColorOsTokens.InactiveGlass
                                ),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = icon,
                            contentDescription = null,
                            tint = Color.White,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                    Column {
                        Text(
                            text = title,
                            color = Color.White,
                            fontSize = 17.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = statusText,
                            color = Color(0xB8FFFFFF),
                            fontSize = 12.5.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                Switch(
                    checked = isActive,
                    onCheckedChange = {
                        if (tile != null) {
                            if (tileUiState?.handlesToggleClick == true) {
                                tile.toggleClick()
                            } else {
                                tile.mainClick(null)
                            }
                        }
                    },
                    colors =
                        SwitchDefaults.colors(
                            checkedThumbColor = Color.White,
                            checkedTrackColor = ColorOsTokens.ActiveBlue,
                            uncheckedThumbColor = Color.White,
                            uncheckedTrackColor = Color(0x44FFFFFF),
                        ),
                )
            }

            Box(
                modifier =
                    Modifier.fillMaxWidth()
                        .clip(RoundedCornerShape(20.dp))
                        .background(Color(0x1EFFFFFF))
                        .padding(horizontal = 16.dp, vertical = 14.dp)
            ) {
                Text(
                    text =
                        if (isActive) {
                            "Active: $statusText. Open full system dialog to switch networks or paired devices."
                        } else {
                            "$title is currently turned off. Toggle above or open settings to configure."
                        },
                    color = Color(0xCCFFFFFF),
                    fontSize = 13.sp,
                    lineHeight = 18.sp,
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Expandable(
                    color = Color.Transparent,
                    shape = CircleShape,
                    modifier = Modifier.weight(1f),
                ) { expandable ->
                    Box(
                        modifier =
                            Modifier.fillMaxWidth()
                                .height(44.dp)
                                .clip(CircleShape)
                                .background(Color(0x28FFFFFF))
                                .clickable {
                                    requestDismiss()
                                    if (tile != null) {
                                        if (tileUiState?.handlesToggleClick == true) {
                                            tile.mainClick(null)
                                        } else {
                                            tile.settingsClick(expandable)
                                        }
                                    }
                                },
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = "More settings",
                            color = Color.White,
                            fontSize = 13.5.sp,
                            fontWeight = FontWeight.Medium,
                        )
                    }
                }

                Box(
                    modifier =
                        Modifier.weight(1f)
                            .height(44.dp)
                            .clip(CircleShape)
                            .background(ColorOsTokens.ActiveBlue)
                            .clickable(onClick = requestDismiss),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = "Done",
                        color = Color.White,
                        fontSize = 13.5.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
            }
        }
    }
}

@Composable
private fun ColorOsMediaDetailSheetLeaf(
    mediaInteractor: YasControlCenterMediaInteractor,
    volumeInteractor: YasControlCenterVolumeInteractor,
    sourceBounds: Rect?,
    onDismissStart: () -> Unit = {},
    onDismiss: () -> Unit,
) {
    val mediaState by
        mediaInteractor.state.collectAsStateWithLifecycle(initialValue = YasMediaUiState())
    val volumeState by
        volumeInteractor.state.collectAsStateWithLifecycle(initialValue = YasVolumeUiState())

    YasSourceRectMorphContainer(
        sourceBounds = sourceBounds,
        onDismiss = onDismiss,
        onDismissStart = onDismissStart,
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
