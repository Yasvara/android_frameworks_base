/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.yasvara.skins.ios27.qs

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.Canvas as AndroidCanvas
import android.graphics.Paint as AndroidPaint
import android.graphics.Rect as AndroidRect
import android.graphics.RectF as AndroidRectF
import android.media.AudioManager
import android.os.Build
import android.provider.MediaStore
import android.service.quicksettings.Tile
import android.text.format.DateFormat
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.pager.PagerDefaults
import androidx.compose.foundation.pager.PagerSnapDistance
import androidx.compose.foundation.pager.VerticalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.systemGestureExclusion
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.unit.Velocity
import androidx.compose.runtime.compositionLocalOf
import kotlin.math.PI
import kotlin.math.abs
import com.android.systemui.yasvara.skins.ios27.core.Ios27SpringSpec
import com.android.systemui.yasvara.skins.ios27.core.Ios27SpringValue
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.android.compose.animation.Expandable
import com.android.systemui.animation.Expandable as SysUiExpandable
import com.android.systemui.brightness.ui.viewmodel.BrightnessSliderViewModel
import com.android.systemui.plugins.ActivityStarter
import com.android.systemui.qs.composefragment.viewmodel.QSFragmentComposeViewModel
import com.android.systemui.qs.panels.ui.compose.infinitegrid.SmallTileContent
import com.android.systemui.qs.panels.ui.viewmodel.TileViewModel
import com.android.systemui.qs.panels.ui.viewmodel.toIconProvider
import com.android.systemui.qs.panels.ui.viewmodel.toUiState
import com.android.systemui.shade.ShadeController
import com.android.systemui.statusbar.StatusBarState
import com.android.systemui.statusbar.policy.FlashlightController
import com.android.systemui.yasvara.qs.LocalYasBlurRegionCollector
import com.android.systemui.yasvara.qs.LocalYasGlassRevealAlpha
import com.android.systemui.yasvara.qs.LocalYasGlassSceneVisible
import com.android.systemui.yasvara.qs.YasGestureArbiter
import com.android.systemui.yasvara.qs.engine.YasQsKeyguardGuard
import com.android.systemui.yasvara.qs.hyperos4.YasControlCenterMediaInteractor
import com.android.systemui.yasvara.qs.hyperos4.YasControlCenterVolumeInteractor
import com.android.systemui.yasvara.qs.hyperos4.YasMediaUiState
import com.android.systemui.yasvara.qs.hyperos4.YasVolumeUiState
import com.android.systemui.yasvara.qs.hyperos4.resolveTileIcon
import com.android.systemui.yasvara.qs.YasBlurRegionHost
import com.android.systemui.yasvara.qs.yasGlassRegion
import com.android.systemui.yasvara.skin.LocalYasEditModeTrigger
import com.android.systemui.yasvara.skin.LocalYasSkinTokens
import com.android.systemui.yasvara.skin.YasLockscreenCallbacks
import com.android.systemui.yasvara.skin.YasLockscreenChromeState
import com.android.systemui.yasvara.skin.YasQsRenderer
import com.android.systemui.yasvara.skin.canRenderCustomSkinEditMode
import com.android.systemui.yasvara.skin.requestCustomSkinEditMode
import com.android.systemui.yasvara.skin.teardownCustomSkinEditMode
import com.android.systemui.yasvara.skins.ios27.Ios27Fonts
import com.android.systemui.yasvara.skins.ios27.Ios27GlassCircleButton
import com.android.systemui.yasvara.skins.ios27.Ios27GlassSurface
import com.android.systemui.yasvara.skins.ios27.Ios27HomeIndicator
import com.android.systemui.yasvara.skins.ios27.Ios27Symbol
import com.android.systemui.yasvara.skins.ios27.Ios27SymbolIcon
import com.android.systemui.yasvara.skins.ios27.Ios27Tokens
import com.android.systemui.yasvara.skins.ios27.core.ios27AgslControlCenterTile
import com.android.systemui.yasvara.skins.ios27.core.ios27AgslStatusBarFeather
import com.android.systemui.yasvara.skins.ios27.ios27SymbolForTileSpec
import com.android.systemui.yasvara.skins.ios27.lockscreen.Ios27BottomActions
import com.android.systemui.yasvara.skins.ios27.lockscreen.Ios27CoverSheetGlassCurtain
import com.android.systemui.yasvara.skins.ios27.lockscreen.rememberIos27BackdropSnapshot
import com.android.systemui.yasvara.theme.YasKacaController
import com.android.systemui.yasvara.theme.YasKacaState
import com.android.systemui.yasvara.theme.YasLockscreenConfig
import com.android.systemui.yasvara.theme.YasLockscreenStyles
import com.android.systemui.yasvara.theme.YasQsConfig
import com.android.systemui.yasvara.ui.yasSpringScaleLayer
import android.icu.util.TimeZone
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Date
import java.util.Locale
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.yasvara.clocks.ClockColors
import org.yasvara.clocks.ClockFrame
import org.yasvara.clocks.ClockStyle
import org.yasvara.clocks.ClockTime
import org.yasvara.clocks.designs.Ios27GlassClockDesign

private enum class Ios27CcDetailOverlay {
    NONE,
    CONNECTIVITY,
    MEDIA,
    BRIGHTNESS,
    VOLUME,
    FOCUS,
    FLASHLIGHT,
    TIMER,
    ADD_CONTROL,
}

private data class Ios27CcTileActions(
    val onExpandFlashlight: () -> Unit = {},
    val onExpandTimer: () -> Unit = {},
    val onStatusToast: (String) -> Unit = {},
)

private val LocalIos27CcTileActions = compositionLocalOf { Ios27CcTileActions() }

/**
 * Zero-recomposition over-pull stretch fraction `[0..1]` from baked `CCUIInvokeSettings`
 * (`0x2265aa8dc`, `overscrollRubberbandDistance = 184 pt`, `maxOverscrollRubberbandModuleSpread = 15 pt`).
 */
private val LocalIos27OverPullStretch = compositionLocalOf<() -> Float> { { 0f } }

/**
 * Zero-recomposition signed vertical paging velocity `[-1..+1]` from baked `CCUIFluidPagingSettings`
 * (`0x2265ad4cc`, `stretchAnimationSettings: ζ=0.75, response=0.35s`, `velocityForMaxStretch=1000pt/s`).
 */
private val LocalIos27PageVelocity = compositionLocalOf<() -> Float> { { 0f } }

private val IOS27_CONNECTIVITY_SPECS =
    setOf(
        "airplane",
        "wifi",
        "internet",
        "cell",
        "mobile",
        "mobiledata",
        "bt",
        "bluetooth",
        "hotspot",
        "tether",
        "vpn",
    )

private val IOS27_AIRDROP_KEYWORDS = listOf("nearby", "nearby_share", "quickshare", "nfc", "share")

private val IOS27_FOCUS_SPECS = setOf("dnd", "bedtime")

private val IOS27_ROW3_PREFERRED_SPECS = listOf("rotation", "cast", "screenrecord", "dark", "night")

/**
 * 1:1 Apple iOS 27.2.1 (`24B156`) 3-Page Liquid Glass Control Center (`@StringKey("ios27")`).
 *
 * Calibrated directly against `04_control_center_page1.png`, `05_control_center_page2.png`,
 * `05b_control_center_page3.png`, `05_cc_edit_mode.png`, `05_cc_add_control.png`, and
 * `EXACT_LAYOUTS_AND_METRICS.md §1`:
 * - **Top Header Bar:** Left `30.2 dp` borderless live-glass `+` edit-mode button (routed via
 *   [LocalYasEditModeTrigger] / [YasQsKeyguardGuard]); Right `30.2 dp` Power button or `"Done"`
 *   glass pill while editing, aligned with `39.4 dp` L/R grid margins above a dedicated status-bar
 *   clearance band (`58 dp` portrait / `14 dp` edit mode / `12 dp` landscape).
 * - **Right Vertical 3-Page Rail:** Heart (Favorites), Music Note (Now Playing), Antenna
 *   (Connectivity), plus hollow circle indicator when in Edit Mode (`57 dp` center-to-center pitch,
 *   centered `20 dp` from right edge); smooth spring-animated page switching.
 * - **Page 0 (Favorites):** Exact 4-column portrait grid (`39.4 dp` L/R margin, `15.6 dp` H-gutter,
 *   `16.3 dp` V-gutter, `35.1 dp` capsule / `31.1 dp` 2×2 corner radius) and 2-pane landscape layout:
 *   - Row 1–2: 2×2 [Ios27CcConnectivityPlatter] + 2×2 [Ios27CcMediaPlatter].
 *   - Row 3–4: Left 2×2 sub-grid (2 circular 1×1 tiles + 2×1 Focus/DND pill) + Right side-by-side
 *     1×2 [Ios27CcBrightnessSlider] + 1×2 [Ios27CcVolumeSlider].
 *   - Row 5+: Remaining native [TileViewModel]s as `70.2 dp` circular Liquid Glass tiles with
 *     genuine SF Symbols and [Ios27CcEditBadgeOverlay] in Edit Mode.
 * - **Page 1 (Now Playing):** Full-page centered Now Playing Liquid Glass card (`max = 420 dp`) +
 *   live Volume capsule scrubber + AirPlay pill.
 * - **Page 2 (Connectivity):** Full-page interactive Connectivity toggles list (`max = 420 dp`)
 *   matching `05b_control_center_page3.png`.
 * - **Secondary Detail Overlays:** Animated overlay host for [Ios27CcConnectivityDetailOverlay],
 *   [Ios27CcMediaDetailOverlay], [Ios27CcBrightnessDetailOverlay], [Ios27CcVolumeDetailOverlay],
 *   and [Ios27CcAddControlGalleryOverlay].
 */
class Ios27QsRenderer
@Inject
constructor(
    private val volumeInteractor: YasControlCenterVolumeInteractor,
    private val mediaInteractor: YasControlCenterMediaInteractor,
    private val activityStarter: ActivityStarter,
    private val flashlightController: FlashlightController,
    private val shadeController: ShadeController,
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
                Ios27Tokens.SkinTokens.withTileShape(qsConfig.tileShape)
            }
        CompositionLocalProvider(LocalYasSkinTokens provides resolvedTokens) {
            Ios27ControlCenterRoot(
                viewModel = viewModel,
                qsConfig = qsConfig,
                scrollState = scrollState,
                volumeInteractor = volumeInteractor,
                mediaInteractor = mediaInteractor,
                activityStarter = activityStarter,
                flashlightController = flashlightController,
                onDismissControlCenter = { shadeController.animateCollapseShade() },
                bottomContentPaddingPx = bottomContentPaddingPx,
                modifier = modifier,
            )
        }
    }
}

@Composable
private fun Ios27ControlCenterRoot(
    viewModel: QSFragmentComposeViewModel,
    qsConfig: YasQsConfig,
    scrollState: ScrollState,
    volumeInteractor: YasControlCenterVolumeInteractor,
    mediaInteractor: YasControlCenterMediaInteractor,
    activityStarter: ActivityStarter,
    flashlightController: FlashlightController,
    onDismissControlCenter: () -> Unit,
    bottomContentPaddingPx: Int,
    modifier: Modifier = Modifier,
) {
    val haptic = LocalHapticFeedback.current
    val editModeTrigger = LocalYasEditModeTrigger.current
    val containerVm = viewModel.containerViewModel
    val allTiles = containerVm.tileGridViewModel.tileViewModels
    val brightnessVm = containerVm.brightnessSliderViewModel
    val editVm = containerVm.editModeViewModel
    val powerAction = viewModel.footerActionsViewModel.power
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    val pagerState = rememberPagerState(initialPage = 0, pageCount = { 3 })

    // Exact baked CCUIInvokeSettings (0x2265aa8dc) rubber-band over-pull & bouncy spring state
    val localOverPullPx = remember { Animatable(0f) }
    var rawOverPullAccum by remember { mutableFloatStateOf(0f) }
    var wasCcOpen by remember { mutableStateOf(false) }

    // Exact baked CCUIFluidPagingSettings (0x2265ad4cc):
    //  - scrollSettlingAnimationSettings: ζ=0.72..0.80, response=0.46..0.50 s (springy overshoot!)
    //  - stretchAnimationSettings: ζ=0.75, response=0.35 s (velocity-driven elastic stretch & row spread!)
    val pageVelTick = remember { mutableIntStateOf(0) }
    val pageVelSpring = remember {
        Ios27SpringValue(0f, Ios27SpringSpec.fromResponse(0.75f, 0.35f)) {
            pageVelTick.intValue = pageVelTick.intValue + 1
        }
    }
    val pagingSnapSpring = remember {
        val omega = (2.0 * PI / 0.46).toFloat()
        spring<Float>(dampingRatio = 0.72f, stiffness = omega * omega)
    }
    val railTabSpring = remember {
        val omega = (2.0 * PI / 0.48).toFloat()
        spring<Float>(dampingRatio = 0.70f, stiffness = omega * omega)
    }
    val pagerFlingBehavior =
        PagerDefaults.flingBehavior(
            state = pagerState,
            pagerSnapDistance = PagerSnapDistance.atMost(2),
            snapAnimationSpec = pagingSnapSpring,
        )
    LaunchedEffect(pagerState) {
        var lastPos = pagerState.currentPage + pagerState.currentPageOffsetFraction
        var lastNs = android.os.SystemClock.elapsedRealtimeNanos()
        snapshotFlow {
            val pos = pagerState.currentPage + pagerState.currentPageOffsetFraction
            pos to pagerState.isScrollInProgress
        }.collect { (pos, scrolling) ->
            val nowNs = android.os.SystemClock.elapsedRealtimeNanos()
            val dtSec = ((nowNs - lastNs) / 1e9f).coerceIn(0.004f, 0.12f)
            val delta = pos - lastPos
            lastPos = pos
            lastNs = nowNs
            if (scrolling && abs(delta) > 0.0005f) {
                val velPagesPerSec = (delta / dtSec).coerceIn(-6f, 6f)
                val targetVel = (velPagesPerSec / 2.2f).coerceIn(-1f, 1f)
                pageVelSpring.animateTo(targetVel, Ios27SpringSpec.fromResponse(0.75f, 0.35f))
            } else if (!scrolling) {
                pageVelSpring.animateTo(0f, Ios27SpringSpec.fromResponse(0.75f, 0.35f))
            }
        }
    }

    var editModeRequested by remember { mutableStateOf(false) }
    var activeOverlay by remember { mutableStateOf(Ios27CcDetailOverlay.NONE) }
    var statusToastMessage by remember { mutableStateOf<String?>(null) }
    var statusToastNonce by remember { mutableStateOf(0) }
    LaunchedEffect(statusToastNonce) {
        if (statusToastNonce > 0 && statusToastMessage != null) {
            kotlinx.coroutines.delay(1800L)
            statusToastMessage = null
        }
    }
    val showStatusToast: (String) -> Unit = { msg ->
        statusToastMessage = msg
        statusToastNonce++
    }
    val tileActions =
        remember {
            Ios27CcTileActions(
                onExpandFlashlight = { activeOverlay = Ios27CcDetailOverlay.FLASHLIGHT },
                onExpandTimer = { activeOverlay = Ios27CcDetailOverlay.TIMER },
                onStatusToast = showStatusToast,
            )
        }
    var hiddenSpecs by remember { mutableStateOf<Set<String>>(emptySet()) }
    var selectedFocusMode by remember { mutableStateOf(Ios27FocusMode.DO_NOT_DISTURB) }
    val moduleRects = remember { HashMap<Ios27CcDetailOverlay, Rect>(6) }

    val isOnKeyguard = viewModel.statusBarState == StatusBarState.KEYGUARD
    val canRenderEdit =
        canRenderCustomSkinEditMode(
            qsConfig = qsConfig,
            isKeyguardShowing = isOnKeyguard,
            statusBarState = viewModel.statusBarState,
        )
    val editMode = editModeRequested && canRenderEdit

    fun requestEnterEditMode() {
        val onGranted = {
            activeOverlay = Ios27CcDetailOverlay.NONE
            editModeRequested = true
        }
        if (editModeTrigger != null) {
            editModeTrigger(onGranted)
        } else {
            requestCustomSkinEditMode(
                qsConfig = qsConfig,
                activityStarter = activityStarter,
                onGranted = onGranted,
            )
        }
    }

    fun exitEditMode() {
        teardownCustomSkinEditMode(qsConfig) {
            editModeRequested = false
            if (activeOverlay == Ios27CcDetailOverlay.ADD_CONTROL) {
                activeOverlay = Ios27CcDetailOverlay.NONE
            }
            editVm.stopEditing()
        }
    }

    // Automatically tear down Edit Mode if keyguard engages.
    LaunchedEffect(canRenderEdit, editModeRequested) {
        if (editModeRequested && !canRenderEdit) {
            exitEditMode()
        }
    }

    // Exact baked ControlCenterUI:-[CCUIMainViewController _handleDismissalTapGestureRecognizer:]
    // (0x2265a8d4c) & overlayBackgroundViewTapped: (0x2265a87e8):
    // 1. If an expanded module overlay is open -> dismiss overlay.
    // 2. Else if in Edit Mode -> exit Edit Mode ([self setEditing:NO]).
    // 3. Else -> dismiss Control Center immediately ([self dismissAnimated:YES])!
    fun handleBackgroundTap() {
        when {
            activeOverlay != Ios27CcDetailOverlay.NONE -> activeOverlay = Ios27CcDetailOverlay.NONE
            editMode -> exitEditMode()
            else -> onDismissControlCenter()
        }
    }

    // Exact baked ControlCenterUI:-[CCUIMainViewController _editingLongPressGestureRecognizerShouldBegin:]
    // (0x2265a9584): ONLY begins on empty background when !isEditing && expandedModuleCount == 0.
    fun handleBackgroundLongPress() {
        if (!editMode && activeOverlay == Ios27CcDetailOverlay.NONE) {
            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
            requestEnterEditMode()
        }
    }

    // Sync secondary-sheet flag with YasQsKeyguardGuard & arbitrate VerticalPager scrolling
    // matching CCUIMainViewController::_scrollPanGestureRecognizerCanBeginForGestureVelocity:
    // (0x2265a9774) so Page 0 <-> Page 1 <-> Page 2 drags NEVER get stolen by Shade collapse!
    LaunchedEffect(activeOverlay) {
        YasQsKeyguardGuard.setSecondarySheetOpen(activeOverlay != Ios27CcDetailOverlay.NONE)
    }

    LaunchedEffect(pagerState, scrollState, viewModel) {
        launch {
            snapshotFlow { pagerState.isScrollInProgress }
                .collect { paging ->
                    YasGestureArbiter.setPagerOwned(paging)
                }
        }
        snapshotFlow {
            val open = viewModel.isQsVisibleAndAnyShadeExpanded && !viewModel.isQsFullyCollapsed
            val hasOverlay = activeOverlay != Ios27CcDetailOverlay.NONE
            val page = pagerState.currentPage
            // Always allow downward over-pull on Page 0 (baked CCUIInvokeSettings 184pt rubber-band
            // bouncy spring!) and downward page scrolling from Page 1 / Page 2.
            val canUp = open
            val canDown = open && (hasOverlay || page < 2 || scrollState.canScrollForward)
            canUp to canDown
        }
            .collect { (canUp, canDown) ->
                YasGestureArbiter.updateVerticalScrollState(
                    canScrollUp = canUp,
                    canScrollDown = canDown,
                )
            }
    }

    // Reset overlays, edit mode, and scroll position when shade collapses; apply genuine
    // baked CCUIInvokeSettings (ζ=0.56, response=0.44s) arrival landing bounce when CC settles!
    LaunchedEffect(viewModel, density) {
        launch {
            snapshotFlow {
                val visible = viewModel.isQsVisibleAndAnyShadeExpanded && !viewModel.isQsFullyCollapsed
                val p =
                    if (viewModel.statusBarState == StatusBarState.KEYGUARD) {
                        viewModel.rawQsExpansion
                    } else {
                        viewModel.panelExpansionFraction
                    }
                val isCc =
                    visible &&
                        (viewModel.expansionState.progress > 0.05f ||
                            YasKacaState.isPullingControlCenter) &&
                        !YasKacaState.isHorizontalSwitching
                Triple(visible, isCc, if (p.isFinite()) p else 0f)
            }.collect { (visible, isCc, progress) ->
                if (!visible) {
                    wasCcOpen = false
                    rawOverPullAccum = 0f
                    localOverPullPx.snapTo(0f)
                    pageVelSpring.snapTo(0f)
                    YasKacaState.setIos27CcBounce(0f, 0f)
                    YasGestureArbiter.updateVerticalScrollState(false, false)
                    teardownCustomSkinEditMode(qsConfig) {
                        editModeRequested = false
                        activeOverlay = Ios27CcDetailOverlay.NONE
                        editVm.stopEditing()
                    }
                    pagerState.scrollToPage(0)
                    scrollState.scrollTo(0)
                } else if (!wasCcOpen && isCc && progress >= 0.94f) {
                    wasCcOpen = true
                    if (!editMode && activeOverlay == Ios27CcDetailOverlay.NONE &&
                        rawOverPullAccum == 0f
                    ) {
                        // Subtle baked landing bounce (ζ=0.56, response=0.44s) cascading across
                        // Status Bar, +/Power header, and all Control Center rows!
                        val impulsePx = with(density) { 26.dp.toPx() }
                        val omega = (2.0 * PI / 0.44).toFloat()
                        localOverPullPx.snapTo(impulsePx)
                        localOverPullPx.animateTo(
                            targetValue = 0f,
                            animationSpec = spring(dampingRatio = 0.56f, stiffness = omega * omega),
                        )
                    }
                }
            }
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            pageVelSpring.cancel()
            YasKacaState.setIos27CcBounce(0f, 0f)
            YasGestureArbiter.updateVerticalScrollState(false, false)
            teardownCustomSkinEditMode(qsConfig) {
                editVm.stopEditing()
            }
        }
    }

    // Start/stop native QSTile listening based on visibility.
    val isListening by
        remember(viewModel) {
            derivedStateOf {
                viewModel.isQsVisibleAndAnyShadeExpanded &&
                    viewModel.expansionState.progress > 0.02f
            }
        }
    DisposableEffect(allTiles, isListening) {
        val token = Any()
        if (isListening) allTiles.forEach { it.startListening(token) }
        onDispose { if (isListening) allTiles.forEach { it.stopListening(token) } }
    }

    BackHandler(enabled = activeOverlay != Ios27CcDetailOverlay.NONE || editMode) {
        if (activeOverlay != Ios27CcDetailOverlay.NONE) {
            activeOverlay = Ios27CcDetailOverlay.NONE
        } else if (editMode) {
            exitEditMode()
        }
    }

    // Continuous 120 Hz reveal alpha read strictly in graphicsLayer / blur region providers.
    val ccRevealAlpha =
        remember(viewModel, qsConfig.isSplitSwipeEffective) {
            {
                YasKacaState.gestureStateRevision.intValue
                val onKg = viewModel.statusBarState == StatusBarState.KEYGUARD
                val raw =
                    if (onKg) {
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

    val visibleTiles =
        remember(allTiles, hiddenSpecs) {
            if (hiddenSpecs.isEmpty()) allTiles
            else allTiles.filterNot { it.spec.spec.lowercase() in hiddenSpecs }
        }

    // Partition native TileViewModels cleanly so Row 3, Focus pill, and Row 5+ never duplicate.
    val partitioned =
        remember(visibleTiles) {
            partitionIos27FavoriteTiles(visibleTiles)
        }

    val statusTopDp = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    val systemBottomDp = WindowInsets.systemBars.asPaddingValues().calculateBottomPadding()
    val bottomPaddingDp = with(LocalDensity.current) { bottomContentPaddingPx.toDp() } + systemBottomDp

    val mainContentAlphaState =
        animateFloatAsState(
            targetValue = if (activeOverlay == Ios27CcDetailOverlay.NONE) 1f else 0f,
            animationSpec = tween(160),
            label = "Ios27MainContentAlpha",
        )
    // Keep mainContentScale strictly at 1f (NO 0.94f whole-CC backward shrink effect!)
    val mainContentScale = 1f

    // Synchronize Page 1 glass visibility with mainContentAlphaState (> 0.04f) so background glass
    // NEVER blinks out 160 ms early during overlay open/close transitions ("kedip-kedip")!
    val ccGlassVisible =
        remember(viewModel) {
            {
                viewModel.isQsVisibleAndAnyShadeExpanded &&
                    mainContentAlphaState.value > 0.04f &&
                    ccRevealAlpha() > 0.02f
            }
        }

    // Secondary overlays (Focus, Brightness, Volume, Media, Connectivity, Flashlight, Add Control)
    // keep live Kaca ARCH_IOS27_GLASS continuously active!
    val overlayGlassVisible =
        remember(viewModel, activeOverlay) {
            {
                viewModel.isQsVisibleAndAnyShadeExpanded &&
                    activeOverlay != Ios27CcDetailOverlay.NONE
            }
        }
    val overlayRevealAlpha = remember { { 1f } }

    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val swipeToNotifPositiveX = qsConfig.swapSplitSides == isRtl

    BoxWithConstraints(
        modifier =
            modifier
                .fillMaxSize()
                .systemGestureExclusion()
                .clipToBounds(),
    ) {
        val isSplitShadePane = viewModel.isInSplitShade
        val useTwoPane = !isSplitShadePane && maxWidth >= 640.dp
        val isLandscape = useTwoPane || isSplitShadePane || maxWidth > maxHeight
        val wideLandscape = useTwoPane && maxWidth >= 780.dp

        // Exact baked CCUIGeometryProvider metrics:
        // - Portrait: 4 cols x 8 rows (39.4 dp L/R, 70.2 dp cell, 15.6 dp H / 16.3 dp V gutter)
        // - Landscape: 8 cols x 4 rows centered horizontally (`landscapeGridLayoutTopMargin = 15.6 dp`)
        val gridGutterDp =
            when {
                isSplitShadePane -> 11.dp
                useTwoPane -> 14.dp
                else -> Ios27Tokens.CcGutter
            }
        val gridVGutterDp =
            when {
                isSplitShadePane -> 11.dp
                useTwoPane -> 14.dp
                else -> Ios27Tokens.CcVerticalGutter
            }
        val cellSizeDp =
            if (useTwoPane) {
                val availW = (maxWidth - 112.dp - gridGutterDp * 7f).coerceAtLeast(360.dp)
                val availH = (maxHeight - 86.dp - gridVGutterDp * 3f).coerceAtLeast(180.dp)
                minOf(availW / 8f, availH / 4f).coerceIn(48.dp, Ios27Tokens.CcTileSize)
            } else {
                val contentW =
                    (maxWidth - (if (isSplitShadePane) 48.dp else Ios27Tokens.CcHorizontalMargin * 2f))
                        .coerceAtLeast(180.dp)
                ((contentW - gridGutterDp * 3f) / 4f).coerceIn(48.dp, Ios27Tokens.CcTileSize)
            }
        val landscapeGridWidthDp = cellSizeDp * 8f + gridGutterDp * 7f
        val startMarginDp =
            when {
                isSplitShadePane -> 16.dp
                useTwoPane -> ((maxWidth - landscapeGridWidthDp) * 0.5f).coerceAtLeast(48.dp)
                else -> Ios27Tokens.CcHorizontalMargin
            }
        val endMarginDp =
            when {
                isSplitShadePane -> 32.dp
                useTwoPane -> ((maxWidth - landscapeGridWidthDp) * 0.5f).coerceAtLeast(56.dp)
                else -> Ios27Tokens.CcHorizontalMargin
            }
        val module2x2HeightDp = cellSizeDp * 2f + gridVGutterDp

        val pageTopPadding by
            animateDpAsState(
                targetValue =
                    when {
                        isSplitShadePane -> 10.dp
                        useTwoPane -> 15.6.dp // Baked CCUIGeometryProvider landscapeGridLayoutTopMargin
                        editMode -> 14.dp
                        else -> 58.dp
                    },
                animationSpec =
                    spring(
                        dampingRatio = Ios27Tokens.PosterSpring.dampingRatio,
                        stiffness = Ios27Tokens.PosterSpring.stiffness,
                    ),
                label = "Ios27CcPageTopPadding",
            )

        // ── Left-Swipe iOS 27 Cover Sheet = FULL LOCK SCREEN CURTAIN (SBCoverSheetSlidingVC) ──
        if (qsConfig.isSplitSwipeEffective && !isSplitShadePane && !editMode) {
            Ios27CoverSheetNotificationOverlay(
                viewModel = viewModel,
                flashlightController = flashlightController,
                activityStarter = activityStarter,
                statusTopDp = statusTopDp,
                swipeToNotifPositiveX = swipeToNotifPositiveX,
                isRtl = isRtl,
                containerWidthPx = with(LocalDensity.current) { maxWidth.toPx() },
                containerHeightPx = with(LocalDensity.current) { maxHeight.toPx() },
            )
        }

        // Exact baked CCUIInvokeSettings::setDefaultValues (0x2265aa8dc):
        // Portrait overscrollRubberbandDistance = 184.0 pt (191.9 dp), Landscape = 24.0 pt (25.0 dp)
        val maxRubberDistPx =
            with(density) { (if (useTwoPane) 25.0.dp else 191.9.dp).toPx() }.coerceAtLeast(1f)

        val overPullOffsetPx: () -> Float = {
            val sysOver = viewModel.overScrollAmount.toFloat().coerceAtLeast(0f)
            val localOver = localOverPullPx.value
            val rawSigned =
                if (sysOver > 0.1f && sysOver >= localOver) {
                    sysOver
                } else {
                    localOver
                }
            when {
                rawSigned > 0.1f -> {
                    // Asymptotic Apple rubber-band curve (`BSUIConstrainValueWithRubberBand`)
                    (1f - 1f / ((rawSigned * 0.55f / maxRubberDistPx) + 1f)) * maxRubberDistPx
                }
                rawSigned < -0.1f -> {
                    // Preserve genuine spring overshoot above 0 AND bottom-of-Page-2 rubber-band!
                    val mag = -rawSigned
                    if (rawOverPullAccum < -0.5f) {
                        val bottomMax = maxRubberDistPx * 0.58f
                        -((1f - 1f / ((mag * 0.55f / bottomMax) + 1f)) * bottomMax)
                    } else {
                        rawSigned.coerceAtLeast(-maxRubberDistPx * 0.22f)
                    }
                }
                else -> 0f
            }
        }
        val overPullStretch: () -> Float = {
            (overPullOffsetPx() / maxRubberDistPx).coerceIn(-0.45f, 1f)
        }
        val pageVelProvider: () -> Float = {
            pageVelTick.intValue
            pageVelSpring.value.coerceIn(-1f, 1f)
        }

        // Captures BOTH downward over-pull past top of Page 0 AND upward over-pull past bottom
        // of Page 2, snapping back with Apple's exact dynamic bouncy spring (0x226587d2c:
        // ζ = 0.80 - 0.30*s -> 0.50, response = 0.55 - 0.20*s -> 0.35s)!
        val overPullNestedScroll =
            remember(pagerState, scrollState, maxRubberDistPx, editMode, activeOverlay) {
                object : NestedScrollConnection {
                    override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                        if (source == NestedScrollSource.UserInput) {
                            if (available.y < 0f && rawOverPullAccum > 0f) {
                                val next = (rawOverPullAccum + available.y).coerceAtLeast(0f)
                                val consumedY = next - rawOverPullAccum
                                rawOverPullAccum = next
                                scope.launch { localOverPullPx.snapTo(next) }
                                return Offset(0f, consumedY)
                            }
                            if (available.y > 0f && rawOverPullAccum < 0f) {
                                val next = (rawOverPullAccum + available.y).coerceAtMost(0f)
                                val consumedY = next - rawOverPullAccum
                                rawOverPullAccum = next
                                scope.launch { localOverPullPx.snapTo(next) }
                                return Offset(0f, consumedY)
                            }
                        }
                        return Offset.Zero
                    }

                    override fun onPostScroll(
                        consumed: Offset,
                        available: Offset,
                        source: NestedScrollSource,
                    ): Offset {
                        if (
                            source == NestedScrollSource.UserInput &&
                                !editMode &&
                                activeOverlay == Ios27CcDetailOverlay.NONE
                        ) {
                            if (
                                available.y > 0f &&
                                    pagerState.currentPage == 0 &&
                                    scrollState.value == 0
                            ) {
                                rawOverPullAccum =
                                    (rawOverPullAccum + available.y).coerceAtMost(maxRubberDistPx * 3.5f)
                                scope.launch { localOverPullPx.snapTo(rawOverPullAccum) }
                                return Offset(0f, available.y)
                            }
                            if (available.y < 0f && pagerState.currentPage == 2) {
                                rawOverPullAccum =
                                    (rawOverPullAccum + available.y).coerceAtLeast(-maxRubberDistPx * 2.2f)
                                scope.launch { localOverPullPx.snapTo(rawOverPullAccum) }
                                return Offset(0f, available.y)
                            }
                        }
                        return Offset.Zero
                    }

                    override suspend fun onPreFling(available: Velocity): Velocity {
                        if (abs(rawOverPullAccum) > 0.5f || abs(localOverPullPx.value) > 0.5f) {
                            val peakOffset = overPullOffsetPx()
                            val peakStretch = (abs(peakOffset) / maxRubberDistPx).coerceIn(0f, 1f)
                            rawOverPullAccum = 0f
                            // Exact baked 0x226587d2c dynamic bounciness modulation!
                            val zeta = (0.80f - 0.30f * peakStretch).coerceIn(0.50f, 0.80f)
                            val response = (0.55f - 0.20f * peakStretch).coerceIn(0.35f, 0.55f)
                            val omega = (2.0 * PI / response).toFloat()
                            val k = omega * omega
                            localOverPullPx.snapTo(peakOffset)
                            localOverPullPx.animateTo(
                                targetValue = 0f,
                                animationSpec = spring(dampingRatio = zeta, stiffness = k),
                            )
                            return available
                        }
                        return Velocity.Zero
                    }
                }
            }

        // ── Primary 3-Page Control Center Layer (Scoped to ccGlassVisible) ──
        CompositionLocalProvider(
            LocalYasGlassRevealAlpha provides ccRevealAlpha,
            LocalYasGlassSceneVisible provides ccGlassVisible,
            LocalIos27OverPullStretch provides overPullStretch,
            LocalIos27PageVelocity provides pageVelProvider,
            LocalIos27CcTileActions provides tileActions,
        ) {
            Box(
                modifier =
                    Modifier.fillMaxSize()
                        .graphicsLayer {
                            YasKacaState.gestureStateRevision.intValue
                            val onKg = viewModel.statusBarState == StatusBarState.KEYGUARD
                            val isHorizontalSwitch = !onKg && YasKacaState.isHorizontalSwitching
                            val reveal = ccRevealAlpha().coerceIn(0f, 1f)
                            if (qsConfig.isSplitSwipeEffective &&
                                !isSplitShadePane &&
                                isHorizontalSwitch
                            ) {
                                val qsP =
                                    viewModel.expansionState.progress
                                        .takeIf { it.isFinite() }
                                        ?.coerceIn(0f, 1f) ?: 0f
                                val ccA = ((qsP - 0.12f) / 0.72f).coerceIn(0f, 1f)
                                alpha = (ccA * mainContentAlphaState.value).coerceIn(0f, 1f)
                                val travel = (size.width * 0.42f).coerceAtLeast(1f)
                                val enterSign = if (swipeToNotifPositiveX) 1f else -1f
                                translationX = (1f - qsP) * enterSign * travel
                                translationY = 0f
                                transformOrigin = TransformOrigin.Center
                                scaleX = mainContentScale
                                scaleY = mainContentScale
                            } else {
                                alpha = (reveal * mainContentAlphaState.value).coerceIn(0f, 1f)
                                translationX = 0f
                                // Exact iOS 27 pull-down origin: top-right descending cascade!
                                transformOrigin = TransformOrigin(0.75f, 0f)
                                val revealScale = 0.88f + 0.12f * reveal
                                val combinedScale = (revealScale * mainContentScale).coerceIn(0.80f, 1.05f)
                                scaleX = combinedScale
                                scaleY = combinedScale
                                translationY = -(1f - reveal) * (32.dp.toPx())
                            }
                        },
            ) {
                // Exact baked CCUIMainViewController::_handleDismissalTapGestureRecognizer: (0x2265a8d4c)
                // + _handleEditingLongPressGestureRecognizer: (0x2265a9620):
                // Tap ANY empty area -> exit Edit Mode OR dismiss Control Center in 1 tap!
                // Long-press empty area -> enter Edit Mode (never consumes drags from VerticalPager!).
                Box(
                    modifier =
                        Modifier.fillMaxSize()
                            .pointerInput(editMode, activeOverlay) {
                                detectTapGestures(
                                    onTap = { handleBackgroundTap() },
                                    onLongPress = { handleBackgroundLongPress() },
                                )
                            },
                )

                Column(modifier = Modifier.fillMaxSize()) {
                    // Top Action Header Bar (`+` left, Power or `Done` pill right — 30.2 dp discs)
                    // Baked `_headerViewTransformForTransitionState:` (0x226588984): rides the exact
                    // same 184 pt bouncy rubber-band + overshoot spring as Status Bar & CC modules!
                    Ios27CcTopHeaderBar(
                        editMode = editMode,
                        powerAction = powerAction?.onClick,
                        onAddOrToggleEdit = {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            if (editMode) {
                                activeOverlay = Ios27CcDetailOverlay.ADD_CONTROL
                            } else {
                                requestEnterEditMode()
                            }
                        },
                        onDoneEdit = {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            exitEditMode()
                        },
                        modifier =
                            Modifier.fillMaxWidth()
                                .ios27PullCascadeLayer(ccRevealAlpha, rowIndex = 0)
                                .graphicsLayer {
                                    val offY = overPullOffsetPx()
                                    val s = overPullStretch()
                                    if (offY != 0f || s != 0f) {
                                        translationY = offY * 0.38f
                                        scaleX = (1f - 0.025f * s).coerceIn(0.96f, 1.02f)
                                        scaleY = (1f + 0.025f * s).coerceIn(0.98f, 1.04f)
                                        transformOrigin = TransformOrigin(0.5f, 0f)
                                    }
                                }
                                .padding(
                                    top = (if (isSplitShadePane || useTwoPane) 8.dp else statusTopDp + 4.dp),
                                    start = startMarginDp,
                                    end = endMarginDp,
                                ),
                    )

                    // Continuous Finger-Tracked 3-Page VerticalPager (`04_cc_pull_and_pages.mp4`)
                    // with exact baked `_applyPageStretch` (0x22658b45c) + `CCUIFluidPagingSettings`
                    // (0x2265ad4cc) underdamped spring snap, velocity stretch & Status Bar sync!
                    VerticalPager(
                        state = pagerState,
                        flingBehavior = pagerFlingBehavior,
                        beyondViewportPageCount = 1,
                        userScrollEnabled = !editMode && activeOverlay == Ios27CcDetailOverlay.NONE,
                        modifier =
                            Modifier.weight(1f)
                                .fillMaxWidth()
                                .nestedScroll(overPullNestedScroll)
                                .graphicsLayer {
                                    val s = overPullStretch()
                                    val offY = overPullOffsetPx()
                                    val vel = pageVelProvider()
                                    val velMag = abs(vel)
                                    // Sync Status Bar (`ShadeHeaderController`) in 120 Hz lockstep!
                                    YasKacaState.setIos27CcBounce(offY, s)
                                    val sRubber = s * 0.03f
                                    val sVel = velMag * 0.03f
                                    if (offY != 0f || s != 0f || velMag > 0.002f) {
                                        translationY = offY * 0.42f
                                        scaleX = (1f - sRubber - sVel).coerceIn(0.93f, 1.03f)
                                        scaleY = (1f + sRubber + sVel).coerceIn(0.97f, 1.07f)
                                        transformOrigin =
                                            if (offY < 0f) TransformOrigin(0.5f, 1f)
                                            else TransformOrigin(0.5f, 0f)
                                    }
                                },
                    ) { page ->
                        val pageDist =
                            abs((pagerState.currentPage - page) + pagerState.currentPageOffsetFraction)
                                .coerceIn(0f, 1f)
                        Box(
                            modifier =
                                Modifier.fillMaxSize().graphicsLayer {
                                    // Subtle Apple fluid-paging depth settle when pages glide past
                                    val sc = 1f - 0.045f * pageDist
                                    scaleX = sc
                                    scaleY = sc
                                    alpha = 1f - 0.14f * pageDist
                                },
                        ) {
                        when (page) {
                            0 ->
                                Ios27CcFavoritesPage(
                                    allTiles = visibleTiles,
                                    partitioned = partitioned,
                                    brightnessViewModel = brightnessVm,
                                    volumeInteractor = volumeInteractor,
                                    mediaInteractor = mediaInteractor,
                                    selectedFocusMode = selectedFocusMode,
                                    editMode = editMode,
                                    useTwoPane = useTwoPane,
                                    wideLandscape = wideLandscape,
                                    startMarginDp = startMarginDp,
                                    endMarginDp = endMarginDp,
                                    gridGutterDp = gridGutterDp,
                                    gridVGutterDp = gridVGutterDp,
                                    module2x2HeightDp = module2x2HeightDp,
                                    topPaddingDp = pageTopPadding,
                                    scrollState = scrollState,
                                    bottomPaddingDp = bottomPaddingDp + if (editMode) 84.dp else 28.dp,
                                    revealAlphaProvider = ccRevealAlpha,
                                    onRegisterModuleRect = { key, rect -> moduleRects[key] = rect },
                                    onExpandConnectivity = {
                                        activeOverlay = Ios27CcDetailOverlay.CONNECTIVITY
                                    },
                                    onExpandMedia = {
                                        activeOverlay = Ios27CcDetailOverlay.MEDIA
                                    },
                                    onExpandBrightness = {
                                        activeOverlay = Ios27CcDetailOverlay.BRIGHTNESS
                                    },
                                    onExpandVolume = {
                                        activeOverlay = Ios27CcDetailOverlay.VOLUME
                                    },
                                    onExpandFocus = {
                                        activeOverlay = Ios27CcDetailOverlay.FOCUS
                                    },
                                    onRemoveTile = { spec ->
                                        hiddenSpecs = hiddenSpecs + spec.lowercase()
                                    },
                                    onBackgroundTap = { handleBackgroundTap() },
                                    onBackgroundLongPress = { handleBackgroundLongPress() },
                                )
                            1 ->
                                Ios27CcFullMediaPage(
                                    mediaInteractor = mediaInteractor,
                                    volumeInteractor = volumeInteractor,
                                    isLandscape = isLandscape,
                                    startMarginDp = startMarginDp,
                                    endMarginDp = endMarginDp,
                                    topPaddingDp = pageTopPadding,
                                    bottomPaddingDp = bottomPaddingDp + 28.dp,
                                    onBackgroundTap = { handleBackgroundTap() },
                                    onBackgroundLongPress = { handleBackgroundLongPress() },
                                )
                            else ->
                                Ios27CcFullConnectivityPage(
                                    tiles = visibleTiles,
                                    startMarginDp = startMarginDp,
                                    endMarginDp = endMarginDp,
                                    topPaddingDp = pageTopPadding,
                                    bottomPaddingDp = bottomPaddingDp + 28.dp,
                                    onBackgroundTap = { handleBackgroundTap() },
                                    onBackgroundLongPress = { handleBackgroundLongPress() },
                                )
                        }
                        }
                    }
                }

                // Right-edge Vertical 3-Page Rail (`04_control_center_page1.png` at x = 1216 px)
                Ios27CcRightPageRail(
                    pagePositionProvider = {
                        pagerState.currentPage + pagerState.currentPageOffsetFraction
                    },
                    editMode = editMode,
                    onSelectPage = { target ->
                        if (target != pagerState.currentPage) {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            scope.launch {
                                pagerState.animateScrollToPage(
                                    page = target,
                                    animationSpec = railTabSpring,
                                )
                            }
                        }
                    },
                    onAddPageClick = {
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        activeOverlay = Ios27CcDetailOverlay.ADD_CONTROL
                    },
                    modifier =
                        Modifier.align(Alignment.CenterEnd)
                            .padding(end = if (isSplitShadePane) 3.dp else 7.dp),
                )

                // Floating bottom "+ Add a Control" Liquid Glass pill in Edit Mode (`05_cc_edit_mode.png`)
                AnimatedVisibility(
                    visible = editMode && activeOverlay == Ios27CcDetailOverlay.NONE,
                    enter =
                        fadeIn(tween(180)) +
                            slideInVertically(animationSpec = tween(220)) { it / 2 },
                    exit =
                        fadeOut(tween(140)) +
                            slideOutVertically(animationSpec = tween(160)) { it / 2 },
                    modifier =
                        Modifier.align(Alignment.BottomCenter)
                            .padding(bottom = bottomPaddingDp + 20.dp),
                ) {
                    Ios27CcFloatingAddPill(
                        onClick = { activeOverlay = Ios27CcDetailOverlay.ADD_CONTROL },
                    )
                }

                // Exact baked CSCoverSheetDismissGestureSettings (0x226706860: extendedEdgeRegionSize=64pt)
                // + CCUIOverlayStatusBarPresentationProvider (0x226586c04: dismissalFlickMinVelocity=600pt/s)
                // + SBControlCenterController::homeGesturePerformedForBarSwipeAffordanceView: (0x226fdc9e0):
                // Swiping up from bottom Home Indicator dismisses Control Center cleanly from ANY page!
                if (!editMode && activeOverlay == Ios27CcDetailOverlay.NONE) {
                    Box(
                        modifier =
                            Modifier.align(Alignment.BottomCenter)
                                .fillMaxWidth()
                                .height(66.dp)
                                .pointerInput(onDismissControlCenter) {
                                    var totalDy = 0f
                                    var startNs = 0L
                                    var dismissed = false
                                    detectVerticalDragGestures(
                                        onDragStart = {
                                            totalDy = 0f
                                            startNs = System.nanoTime()
                                            dismissed = false
                                        },
                                        onVerticalDrag = { change, dragAmount ->
                                            totalDy += dragAmount
                                            if (totalDy < -12.dp.toPx()) {
                                                change.consume()
                                            }
                                            if (!dismissed && totalDy < -52.dp.toPx()) {
                                                dismissed = true
                                                onDismissControlCenter()
                                            }
                                        },
                                        onDragEnd = {
                                            if (dismissed) return@detectVerticalDragGestures
                                            val dtSec =
                                                ((System.nanoTime() - startNs) / 1e9f)
                                                    .coerceAtLeast(0.016f)
                                            val upVelPx = -totalDy / dtSec
                                            val minFlickPx = 600.dp.toPx()
                                            if (totalDy < -35.dp.toPx() || upVelPx >= minFlickPx) {
                                                onDismissControlCenter()
                                            }
                                        },
                                    )
                                },
                        contentAlignment = Alignment.BottomCenter,
                    ) {
                        Ios27HomeIndicator(
                            useLightGlass = false,
                            modifier = Modifier.padding(bottom = Ios27Tokens.HomeIndicatorBottomInset),
                        )
                    }
                }
            }
        }

        // Transient top-center status label (CCUIStatusLabelViewController, y ≈ 65-81 dp)
        Ios27CcStatusToast(
            message = statusToastMessage,
            modifier =
                Modifier.align(Alignment.TopCenter)
                    .padding(top = statusTopDp + 44.dp),
        )

        // ── Secondary Detail & Gallery Overlay Host (Dedicated Hardware Glass Scope!) ──
        if (activeOverlay != Ios27CcDetailOverlay.NONE) {
            CompositionLocalProvider(
                LocalYasGlassSceneVisible provides overlayGlassVisible,
                LocalYasGlassRevealAlpha provides overlayRevealAlpha,
            ) {
                Ios27CcOverlayHost(
                    overlay = activeOverlay,
                    sourceRect = moduleRects[activeOverlay],
                    allTiles = allTiles,
                    focusTile = partitioned.focusTile,
                    selectedFocusMode = selectedFocusMode,
                    onSelectFocusMode = { selectedFocusMode = it },
                    hiddenSpecs = hiddenSpecs,
                    brightnessViewModel = brightnessVm,
                    volumeInteractor = volumeInteractor,
                    mediaInteractor = mediaInteractor,
                    onStatusToast = showStatusToast,
                    onRestoreOrToggleTile = { tile ->
                        val specKey = tile.spec.spec.lowercase()
                        if (specKey in hiddenSpecs) {
                            hiddenSpecs = hiddenSpecs - specKey
                        } else {
                            tile.mainClick(null)
                        }
                        activeOverlay = Ios27CcDetailOverlay.NONE
                    },
                    onDismiss = { activeOverlay = Ios27CcDetailOverlay.NONE },
                )
            }
        }
    }
}

// ── Top Header Bar (`+` Left, Power / `Done` Right) ──────────────────────────

@Composable
private fun Ios27CcTopHeaderBar(
    editMode: Boolean,
    powerAction: ((SysUiExpandable) -> Unit)?,
    onAddOrToggleEdit: () -> Unit,
    onDoneEdit: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier.height(34.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Left: AGSL Liquid Glass `+` button (`CCUIHeaderPocketView::_configureTopButtons` 0x226593edc)
        Ios27GlassCircleButton(
            size = Ios27Tokens.CcHeaderButtonSize,
            onClick = onAddOrToggleEdit,
        ) {
            Ios27SymbolIcon(
                symbol = Ios27Symbol.PLUS,
                tint = Color.White,
                contentDescription = if (editMode) "Add control" else "Edit Control Center",
                modifier = Modifier.size(18.dp),
            )
        }

        // Right: `"Done"` Liquid Glass pill while editing, otherwise AGSL Liquid Glass Power button
        AnimatedContent(
            targetState = editMode,
            transitionSpec = { fadeIn(tween(150)) togetherWith fadeOut(tween(120)) },
            label = "Ios27TopRightAction",
        ) { isEditing ->
            if (isEditing) {
                Ios27GlassSurface(
                    cornerRadius = Ios27Tokens.CcHeaderButtonSize / 2,
                    useLightGlass = true,
                    modifier =
                        Modifier.height(Ios27Tokens.CcHeaderButtonSize)
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null,
                                onClick = onDoneEdit,
                            ),
                ) {
                    Text(
                        text = "Done",
                        color = Color.White,
                        fontSize = 14.sp,
                        fontFamily = Ios27Fonts.sfuiSemiBold,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(horizontal = 14.dp),
                    )
                }
            } else {
                Expandable(
                    color = Color.Transparent,
                    shape = CircleShape,
                    modifier = Modifier.size(Ios27Tokens.CcHeaderButtonSize),
                ) { expandable ->
                    Ios27GlassCircleButton(
                        size = Ios27Tokens.CcHeaderButtonSize,
                        onClick = { powerAction?.invoke(expandable) },
                    ) {
                        Ios27SymbolIcon(
                            symbol = Ios27Symbol.POWER,
                            tint = Color.White,
                            contentDescription = "Power menu",
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            }
        }
    }
}

// ── Right Vertical 3-Page Rail (`04_control_center_page1.png`) ───────────────

@Composable
private fun Ios27CcRightPageRail(
    pagePositionProvider: () -> Float,
    editMode: Boolean,
    onSelectPage: (Int) -> Unit,
    onAddPageClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(31.dp),
    ) {
        Ios27PageRailIcon(
            symbol = Ios27Symbol.HEART_FILL,
            iconSize = 17.dp,
            contentDescription = "Favorites page",
            pageIndex = 0,
            pagePositionProvider = pagePositionProvider,
            onClick = { onSelectPage(0) },
        )
        Ios27PageRailIcon(
            symbol = Ios27Symbol.MUSIC_NOTE,
            iconSize = 17.dp,
            contentDescription = "Now Playing page",
            pageIndex = 1,
            pagePositionProvider = pagePositionProvider,
            onClick = { onSelectPage(1) },
        )
        Ios27PageRailIcon(
            symbol = Ios27Symbol.ANTENNA_RADIOWAVES_LEFT_AND_RIGHT,
            iconSize = 18.dp,
            contentDescription = "Connectivity page",
            pageIndex = 2,
            pagePositionProvider = pagePositionProvider,
            onClick = { onSelectPage(2) },
        )
        if (editMode) {
            Ios27PageRailAddDot(onClick = onAddPageClick)
        }
    }
}

@Composable
private fun Ios27PageRailIcon(
    symbol: Ios27Symbol,
    iconSize: Dp,
    contentDescription: String,
    pageIndex: Int,
    pagePositionProvider: () -> Float,
    onClick: () -> Unit,
) {
    // Zero-recomposition continuous fluid rail bloom tracking `pagerState` at 120 Hz!
    Box(
        modifier =
            Modifier.size(28.dp)
                .graphicsLayer {
                    val dist = abs(pagePositionProvider() - pageIndex).coerceIn(0f, 1f)
                    val sel = 1f - dist
                    val sc = 0.94f + 0.24f * sel
                    scaleX = sc
                    scaleY = sc
                    alpha = 0.48f + 0.52f * sel
                }
                .clip(CircleShape)
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onClick,
                ),
        contentAlignment = Alignment.Center,
    ) {
        Ios27SymbolIcon(
            symbol = symbol,
            tint = Color.White,
            contentDescription = contentDescription,
            modifier = Modifier.size(iconSize),
        )
    }
}

@Composable
private fun Ios27PageRailAddDot(onClick: () -> Unit) {
    val density = LocalDensity.current
    val strokePx = with(density) { 2.dp.toPx() }
    val ringStroke = remember(strokePx) { androidx.compose.ui.graphics.drawscope.Stroke(width = strokePx) }
    Box(
        modifier =
            Modifier.size(26.dp)
                .clip(CircleShape)
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onClick,
                ),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier =
                Modifier.size(16.dp).drawBehind {
                    drawCircle(
                        color = Color(0x78FFFFFF),
                        radius = (minOf(size.width, size.height) - strokePx) * 0.5f,
                        style = ringStroke,
                    )
                },
        )
    }
}

// ── Page 0: Favorites 4-Column Grid (`04_control_center_page1.png`) ──────────

private data class Ios27PartitionedTiles(
    val row3Left: TileViewModel?,
    val row3Right: TileViewModel?,
    val focusTile: TileViewModel?,
    val remainingTiles: List<TileViewModel>,
)

private fun findIos27TileByKeywords(
    tiles: List<TileViewModel>,
    keywords: List<String>,
): TileViewModel? {
    for (keyword in keywords) {
        val exact = tiles.firstOrNull { it.spec.spec.equals(keyword, ignoreCase = true) }
        if (exact != null) return exact
    }
    for (keyword in keywords) {
        val partial =
            tiles.firstOrNull { it.spec.spec.lowercase().contains(keyword.lowercase()) }
        if (partial != null) return partial
    }
    return null
}

private fun partitionIos27FavoriteTiles(allTiles: List<TileViewModel>): Ios27PartitionedTiles {
    val claimedAirDrop = findIos27TileByKeywords(allTiles, IOS27_AIRDROP_KEYWORDS)
    val claimedTether =
        allTiles.firstOrNull {
            it.spec.spec.equals("hotspot", ignoreCase = true) ||
                it.spec.spec.lowercase().contains("tether")
        }
    val nonConnectivity =
        allTiles.filterNot { tile ->
            val spec = tile.spec.spec.lowercase()
            spec in IOS27_CONNECTIVITY_SPECS ||
                tile == claimedAirDrop ||
                tile == claimedTether
        }
    val usedSpecs = HashSet<String>()

    val focusTile =
        nonConnectivity.firstOrNull { it.spec.spec.lowercase() in IOS27_FOCUS_SPECS }
            ?.also { usedSpecs.add(it.spec.spec.lowercase()) }

    val row3Picked = ArrayList<TileViewModel>(2)
    for (pref in IOS27_ROW3_PREFERRED_SPECS) {
        if (row3Picked.size >= 2) break
        val found =
            nonConnectivity.firstOrNull {
                it.spec.spec.equals(pref, ignoreCase = true) &&
                    it.spec.spec.lowercase() !in usedSpecs
            }
        if (found != null) {
            row3Picked.add(found)
            usedSpecs.add(found.spec.spec.lowercase())
        }
    }
    for (tile in nonConnectivity) {
        if (row3Picked.size >= 2) break
        if (usedSpecs.add(tile.spec.spec.lowercase())) {
            row3Picked.add(tile)
        }
    }

    val remaining = nonConnectivity.filterNot { it.spec.spec.lowercase() in usedSpecs }
    return Ios27PartitionedTiles(
        row3Left = row3Picked.getOrNull(0),
        row3Right = row3Picked.getOrNull(1),
        focusTile = focusTile,
        remainingTiles = remaining,
    )
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun Ios27CcFavoritesPage(
    allTiles: List<TileViewModel>,
    partitioned: Ios27PartitionedTiles,
    brightnessViewModel: BrightnessSliderViewModel,
    volumeInteractor: YasControlCenterVolumeInteractor,
    mediaInteractor: YasControlCenterMediaInteractor,
    selectedFocusMode: Ios27FocusMode,
    editMode: Boolean,
    useTwoPane: Boolean,
    wideLandscape: Boolean,
    startMarginDp: Dp,
    endMarginDp: Dp,
    gridGutterDp: Dp,
    gridVGutterDp: Dp,
    module2x2HeightDp: Dp,
    topPaddingDp: Dp,
    scrollState: ScrollState,
    bottomPaddingDp: Dp,
    revealAlphaProvider: () -> Float,
    onRegisterModuleRect: (Ios27CcDetailOverlay, Rect) -> Unit,
    onExpandConnectivity: () -> Unit,
    onExpandMedia: () -> Unit,
    onExpandBrightness: () -> Unit,
    onExpandVolume: () -> Unit,
    onExpandFocus: () -> Unit,
    onRemoveTile: (String) -> Unit,
    onBackgroundTap: () -> Unit = {},
    onBackgroundLongPress: () -> Unit = {},
) {
    if (useTwoPane) {
        // ── Exact Baked CCUIGeometryProvider 8-Column × 4-Row Full-Screen Landscape Layout ──
        // Left 4 cols: [Connectivity 2×2 | Media 2×2] + [lower 4 tiles / remaining].
        // Right 4 cols: [Rotation/Mirror/Focus 2×2 | Brightness 1×2 | Volume 1×2] + [remaining].
        val leftScrollState = rememberScrollState()
        val leftExtraTiles = partitioned.remainingTiles.take(4)
        val rightExtraTiles = partitioned.remainingTiles.drop(4)
        Row(
            modifier =
                Modifier.fillMaxSize()
                    .padding(start = startMarginDp, end = endMarginDp),
            horizontalArrangement = Arrangement.spacedBy(gridGutterDp),
        ) {
            Column(
                modifier =
                    Modifier.weight(1f)
                        .fillMaxHeight()
                        .verticalScroll(
                            state = leftScrollState,
                            enabled = leftScrollState.maxValue > 0,
                        )
                        .padding(top = topPaddingDp, bottom = bottomPaddingDp),
                verticalArrangement = Arrangement.spacedBy(gridVGutterDp),
            ) {
                Ios27FavoritesHeroPlattersRow(
                    allTiles = allTiles,
                    mediaInteractor = mediaInteractor,
                    editMode = editMode,
                    gridGutterDp = gridGutterDp,
                    module2x2HeightDp = module2x2HeightDp,
                    revealAlphaProvider = revealAlphaProvider,
                    onRegisterModuleRect = onRegisterModuleRect,
                    onExpandConnectivity = onExpandConnectivity,
                    onExpandMedia = onExpandMedia,
                )
                if (leftExtraTiles.isNotEmpty()) {
                    Ios27FavoritesRemainingGrid(
                        remainingTiles = leftExtraTiles,
                        editMode = editMode,
                        gridGutterDp = gridGutterDp,
                        revealAlphaProvider = revealAlphaProvider,
                        onRegisterModuleRect = onRegisterModuleRect,
                        onRemoveTile = onRemoveTile,
                    )
                }
            }

            Column(
                modifier =
                    Modifier.weight(1f)
                        .fillMaxHeight()
                        .verticalScroll(
                            state = scrollState,
                            enabled = scrollState.maxValue > 0,
                        )
                        .padding(top = topPaddingDp, bottom = bottomPaddingDp),
                verticalArrangement = Arrangement.spacedBy(gridVGutterDp),
            ) {
                Ios27FavoritesControlsAndSlidersRow(
                    partitioned = partitioned,
                    brightnessViewModel = brightnessViewModel,
                    volumeInteractor = volumeInteractor,
                    selectedFocusMode = selectedFocusMode,
                    editMode = editMode,
                    gridGutterDp = gridGutterDp,
                    gridVGutterDp = gridVGutterDp,
                    module2x2HeightDp = module2x2HeightDp,
                    revealAlphaProvider = revealAlphaProvider,
                    onRegisterModuleRect = onRegisterModuleRect,
                    onExpandBrightness = onExpandBrightness,
                    onExpandVolume = onExpandVolume,
                    onExpandFocus = onExpandFocus,
                    onRemoveTile = onRemoveTile,
                )
                if (rightExtraTiles.isNotEmpty()) {
                    Ios27FavoritesRemainingGrid(
                        remainingTiles = rightExtraTiles,
                        editMode = editMode,
                        gridGutterDp = gridGutterDp,
                        revealAlphaProvider = revealAlphaProvider,
                        onRegisterModuleRect = onRegisterModuleRect,
                        onRemoveTile = onRemoveTile,
                    )
                }
            }
        }
    } else {
        // ── Portrait & Landscape Split-Shade 4-Column Responsive Control Center Grid ──
        // Note: background tap/long-press lives strictly on the underlying background Box behind
        // VerticalPager so pressing/holding any tile or vertical slider NEVER triggers "back"!
        Column(
            modifier =
                Modifier.fillMaxSize()
                    .verticalScroll(
                        state = scrollState,
                        enabled = scrollState.maxValue > 0,
                    )
                    .padding(
                        start = startMarginDp,
                        end = endMarginDp,
                        top = topPaddingDp,
                        bottom = bottomPaddingDp,
                    ),
            verticalArrangement = Arrangement.spacedBy(gridVGutterDp),
        ) {
            Ios27FavoritesHeroPlattersRow(
                allTiles = allTiles,
                mediaInteractor = mediaInteractor,
                editMode = editMode,
                gridGutterDp = gridGutterDp,
                module2x2HeightDp = module2x2HeightDp,
                revealAlphaProvider = revealAlphaProvider,
                onRegisterModuleRect = onRegisterModuleRect,
                onExpandConnectivity = onExpandConnectivity,
                onExpandMedia = onExpandMedia,
            )

            Ios27FavoritesControlsAndSlidersRow(
                partitioned = partitioned,
                brightnessViewModel = brightnessViewModel,
                volumeInteractor = volumeInteractor,
                selectedFocusMode = selectedFocusMode,
                editMode = editMode,
                gridGutterDp = gridGutterDp,
                gridVGutterDp = gridVGutterDp,
                module2x2HeightDp = module2x2HeightDp,
                revealAlphaProvider = revealAlphaProvider,
                onRegisterModuleRect = onRegisterModuleRect,
                onExpandBrightness = onExpandBrightness,
                onExpandVolume = onExpandVolume,
                onExpandFocus = onExpandFocus,
                onRemoveTile = onRemoveTile,
            )

            Ios27FavoritesRemainingGrid(
                remainingTiles = partitioned.remainingTiles,
                editMode = editMode,
                gridGutterDp = gridGutterDp,
                revealAlphaProvider = revealAlphaProvider,
                onRegisterModuleRect = onRegisterModuleRect,
                onRemoveTile = onRemoveTile,
            )
        }
    }
}

@Composable
private fun Ios27FavoritesHeroPlattersRow(
    allTiles: List<TileViewModel>,
    mediaInteractor: YasControlCenterMediaInteractor,
    editMode: Boolean,
    gridGutterDp: Dp,
    module2x2HeightDp: Dp,
    revealAlphaProvider: () -> Float,
    onRegisterModuleRect: (Ios27CcDetailOverlay, Rect) -> Unit,
    onExpandConnectivity: () -> Unit,
    onExpandMedia: () -> Unit,
) {
    Row(
        modifier =
            Modifier.fillMaxWidth()
                .ios27PullCascadeLayer(revealAlphaProvider, rowIndex = 1),
        horizontalArrangement = Arrangement.spacedBy(gridGutterDp),
    ) {
        Ios27CcEditBadgeOverlay(
            visible = editMode,
            showResizeHandle = true,
            onRemove = {},
            jigglePhaseOffset = 0f,
            modifier =
                Modifier.weight(2f)
                    .height(module2x2HeightDp)
                    .onGloballyPositioned { c ->
                        if (c.isAttached) {
                            onRegisterModuleRect(Ios27CcDetailOverlay.CONNECTIVITY, c.boundsInRoot())
                        }
                    },
        ) {
            Ios27CcConnectivityPlatter(
                tiles = allTiles,
                editMode = editMode,
                onExpandDetail = onExpandConnectivity,
                modifier = Modifier.fillMaxSize(),
            )
        }

        Ios27CcEditBadgeOverlay(
            visible = editMode,
            showResizeHandle = true,
            onRemove = {},
            jigglePhaseOffset = 0.6f,
            modifier =
                Modifier.weight(2f)
                    .height(module2x2HeightDp)
                    .onGloballyPositioned { c ->
                        if (c.isAttached) {
                            onRegisterModuleRect(Ios27CcDetailOverlay.MEDIA, c.boundsInRoot())
                        }
                    },
        ) {
            Ios27MediaPlatterLeaf(
                mediaInteractor = mediaInteractor,
                editMode = editMode,
                onExpandDetail = onExpandMedia,
                modifier = Modifier.fillMaxSize(),
            )
        }
    }
}

@Composable
private fun Ios27FavoritesControlsAndSlidersRow(
    partitioned: Ios27PartitionedTiles,
    brightnessViewModel: BrightnessSliderViewModel,
    volumeInteractor: YasControlCenterVolumeInteractor,
    selectedFocusMode: Ios27FocusMode,
    editMode: Boolean,
    gridGutterDp: Dp,
    gridVGutterDp: Dp,
    module2x2HeightDp: Dp,
    revealAlphaProvider: () -> Float,
    onRegisterModuleRect: (Ios27CcDetailOverlay, Rect) -> Unit,
    onExpandBrightness: () -> Unit,
    onExpandVolume: () -> Unit,
    onExpandFocus: () -> Unit,
    onRemoveTile: (String) -> Unit,
) {
    Row(
        modifier =
            Modifier.fillMaxWidth()
                .ios27PullCascadeLayer(revealAlphaProvider, rowIndex = 2),
        horizontalArrangement = Arrangement.spacedBy(gridGutterDp),
    ) {
        Column(
            modifier = Modifier.weight(2f).height(module2x2HeightDp),
            verticalArrangement = Arrangement.spacedBy(gridVGutterDp),
        ) {
            // Row 3 Left: two 1×1 circular Liquid Glass tiles (Rotation Lock + Mirroring/Tile)
            Row(
                modifier = Modifier.fillMaxWidth().weight(1f),
                horizontalArrangement = Arrangement.spacedBy(gridGutterDp),
            ) {
                val leftTile = partitioned.row3Left
                Box(
                    modifier = Modifier.weight(1f).fillMaxHeight(),
                    contentAlignment = Alignment.Center,
                ) {
                    Ios27CcEditBadgeOverlay(
                        visible = editMode && leftTile != null,
                        showResizeHandle = true,
                        onRemove = { leftTile?.let { onRemoveTile(it.spec.spec) } },
                        jigglePhaseOffset = 0.2f,
                        modifier =
                            Modifier.fillMaxHeight()
                                .aspectRatio(1f, matchHeightConstraintsFirst = true),
                    ) {
                        if (leftTile != null) {
                            Ios27CircularControlTile(
                                tile = leftTile,
                                editMode = editMode,
                                modifier = Modifier.fillMaxSize(),
                            )
                        } else {
                            Ios27FallbackCircleTile(
                                symbol = Ios27Symbol.LOCK_ROTATION,
                                contentDescription = "Rotation Lock",
                                modifier = Modifier.fillMaxSize(),
                            )
                        }
                    }
                }

                val rightTile = partitioned.row3Right
                Box(
                    modifier = Modifier.weight(1f).fillMaxHeight(),
                    contentAlignment = Alignment.Center,
                ) {
                    Ios27CcEditBadgeOverlay(
                        visible = editMode && rightTile != null,
                        showResizeHandle = true,
                        onRemove = { rightTile?.let { onRemoveTile(it.spec.spec) } },
                        jigglePhaseOffset = 0.8f,
                        modifier =
                            Modifier.fillMaxHeight()
                                .aspectRatio(1f, matchHeightConstraintsFirst = true),
                    ) {
                        if (rightTile != null) {
                            Ios27CircularControlTile(
                                tile = rightTile,
                                editMode = editMode,
                                modifier = Modifier.fillMaxSize(),
                            )
                        } else {
                            Ios27FallbackCircleTile(
                                symbol = Ios27Symbol.RECTANGLE_ON_RECTANGLE,
                                contentDescription = "Screen Mirroring",
                                modifier = Modifier.fillMaxSize(),
                            )
                        }
                    }
                }
            }

            // Row 4 Left: 2×1 wide Liquid Glass Focus / Do Not Disturb capsule pill
            Ios27CcEditBadgeOverlay(
                visible = editMode,
                showResizeHandle = true,
                onRemove = { partitioned.focusTile?.let { onRemoveTile(it.spec.spec) } },
                jigglePhaseOffset = 0.4f,
                modifier =
                    Modifier.fillMaxWidth()
                        .weight(1f)
                        .onGloballyPositioned { c ->
                            if (c.isAttached) {
                                onRegisterModuleRect(Ios27CcDetailOverlay.FOCUS, c.boundsInRoot())
                            }
                        },
            ) {
                Ios27FocusCapsulePill(
                    tile = partitioned.focusTile,
                    selectedMode = selectedFocusMode,
                    editMode = editMode,
                    onExpandFocus = onExpandFocus,
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }

        // Right 2 columns: Side-by-side 1×2 Brightness + 1×2 Volume vertical capsule sliders
        Row(
            modifier = Modifier.weight(2f).height(module2x2HeightDp),
            horizontalArrangement = Arrangement.spacedBy(gridGutterDp),
        ) {
            Ios27CcEditBadgeOverlay(
                visible = editMode,
                showResizeHandle = false,
                onRemove = {},
                jigglePhaseOffset = 0.1f,
                modifier =
                    Modifier.weight(1f)
                        .fillMaxHeight()
                        .onGloballyPositioned { c ->
                            if (c.isAttached) {
                                onRegisterModuleRect(Ios27CcDetailOverlay.BRIGHTNESS, c.boundsInRoot())
                            }
                        },
            ) {
                Ios27CcBrightnessSlider(
                    brightnessViewModel = brightnessViewModel,
                    editMode = editMode,
                    onLongPressDetail = onExpandBrightness,
                    modifier = Modifier.fillMaxSize(),
                )
            }

            Ios27CcEditBadgeOverlay(
                visible = editMode,
                showResizeHandle = false,
                onRemove = {},
                jigglePhaseOffset = 0.7f,
                modifier =
                    Modifier.weight(1f)
                        .fillMaxHeight()
                        .onGloballyPositioned { c ->
                            if (c.isAttached) {
                                onRegisterModuleRect(Ios27CcDetailOverlay.VOLUME, c.boundsInRoot())
                            }
                        },
            ) {
                Ios27VolumeSliderLeaf(
                    volumeInteractor = volumeInteractor,
                    editMode = editMode,
                    onLongPressDetail = onExpandVolume,
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
    }
}

@Composable
private fun Ios27FavoritesRemainingGrid(
    remainingTiles: List<TileViewModel>,
    editMode: Boolean,
    gridGutterDp: Dp,
    revealAlphaProvider: () -> Float,
    onRegisterModuleRect: (Ios27CcDetailOverlay, Rect) -> Unit = { _, _ -> },
    onRemoveTile: (String) -> Unit,
) {
    val rows = remember(remainingTiles) { remainingTiles.chunked(4) }
    rows.forEachIndexed { rowIdx, rowTiles ->
        Row(
            modifier =
                Modifier.fillMaxWidth()
                    .ios27PullCascadeLayer(revealAlphaProvider, rowIndex = 3 + rowIdx.coerceAtMost(3)),
            horizontalArrangement = Arrangement.spacedBy(gridGutterDp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            rowTiles.forEachIndexed { colIdx, tile ->
                val isFlashlight =
                    tile.spec.spec.contains("flashlight", ignoreCase = true) ||
                        tile.spec.spec.contains("torch", ignoreCase = true)
                Ios27CcEditBadgeOverlay(
                    visible = editMode,
                    showResizeHandle = true,
                    onRemove = { onRemoveTile(tile.spec.spec) },
                    jigglePhaseOffset = if ((rowIdx + colIdx) % 2 == 0) 0f else 0.7f,
                    modifier =
                        Modifier.weight(1f)
                            .aspectRatio(1f)
                            .onGloballyPositioned { c ->
                                if (isFlashlight && c.isAttached) {
                                    onRegisterModuleRect(
                                        Ios27CcDetailOverlay.FLASHLIGHT,
                                        c.boundsInRoot(),
                                    )
                                }
                            },
                ) {
                    Ios27CircularControlTile(
                        tile = tile,
                        editMode = editMode,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
            repeat(4 - rowTiles.size) {
                if (editMode) {
                    Ios27EmptyEditSlot(modifier = Modifier.weight(1f).aspectRatio(1f))
                } else {
                    Spacer(modifier = Modifier.weight(1f))
                }
            }
        }
    }

    // Faint translucent empty circular placeholders in Edit Mode (`05_cc_edit_mode.png`)
    if (editMode) {
        repeat(2) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(gridGutterDp),
            ) {
                repeat(4) {
                    Ios27EmptyEditSlot(modifier = Modifier.weight(1f).aspectRatio(1f))
                }
            }
        }
    }
}

/** Leaf composable isolating `mediaInteractor.state` from root recompositions. */
@Composable
private fun Ios27MediaPlatterLeaf(
    mediaInteractor: YasControlCenterMediaInteractor,
    editMode: Boolean,
    onExpandDetail: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val mediaState by
        mediaInteractor.state.collectAsStateWithLifecycle(initialValue = YasMediaUiState())
    Ios27CcMediaPlatter(
        mediaState = mediaState,
        mediaInteractor = mediaInteractor,
        editMode = editMode,
        onExpandDetail = onExpandDetail,
        modifier = modifier,
    )
}

/** Zero-recomposition leaf isolating `volumeInteractor.state` into draw-phase updates. */
@Composable
private fun Ios27VolumeSliderLeaf(
    volumeInteractor: YasControlCenterVolumeInteractor,
    editMode: Boolean,
    onLongPressDetail: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Ios27CcVolumeSlider(
        volumeInteractor = volumeInteractor,
        editMode = editMode,
        onLongPressDetail = onLongPressDetail,
        modifier = modifier,
    )
}

/**
 * 1:1 iOS 27 circular Liquid Glass 1×1 tile (`70.2 dp`, `04_control_center_page1.png` &
 * `05_cc_tile_tapped.png`):
 * - Inactive: translucent dark Liquid Glass + white icon.
 * - Active: high-luminance frosted white disc (`Ios27Tokens.GlassActiveWhite`) + semantic glyph
 *   color (red-coral for Rotation Lock, indigo for Flashlight/Focus, blue/green/amber accents).
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun Ios27CircularControlTile(
    tile: TileViewModel,
    editMode: Boolean,
    modifier: Modifier = Modifier,
) {
    val resources = LocalResources.current
    val view = LocalView.current
    val tileActions = LocalIos27CcTileActions.current
    val hasLiveGlass = LocalYasBlurRegionCollector.current != null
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
    val activeAccent = ios27SemanticGlyphColor(tile.spec.spec)

    val bgTarget =
        when {
            isUnavailable -> Color(0x1F000000)
            isActive -> Ios27Tokens.GlassActiveWhite
            hasLiveGlass -> Ios27Tokens.GlassActiveWhite.copy(alpha = 0f)
            else -> Ios27Tokens.glassFill(useLightGlass = false, active = false, hasLiveGlass = false)
        }
    val iconTintTarget =
        when {
            isUnavailable -> Color(0x66FFFFFF)
            isActive -> activeAccent
            else -> Color(0xF2FFFFFF)
        }

    val animatedBg by
        animateColorAsState(
            targetValue = bgTarget,
            animationSpec = Ios27Tokens.ColorSpring,
            label = "Ios27TileBg",
        )
    val animatedIconTint by
        animateColorAsState(
            targetValue = iconTintTarget,
            animationSpec = Ios27Tokens.ColorSpring,
            label = "Ios27TileIcon",
        )

    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val tileTick = remember { androidx.compose.runtime.mutableIntStateOf(0) }
    val bumpTileTick: (Float) -> Unit = remember { { tileTick.intValue = tileTick.intValue + 1 } }
    val pressScaleSpring = remember { Ios27SpringValue(1f, Ios27SpringSpec.PressDown, bumpTileTick) }
    val pressGlowSpring = remember { Ios27SpringValue(0f, Ios27SpringSpec.PressDown, bumpTileTick) }
    val activeMixSpring = remember {
        Ios27SpringValue(if (isActive) 1f else 0f, Ios27SpringSpec.StateSettle, bumpTileTick)
    }
    DisposableEffect(Unit) {
        onDispose {
            pressScaleSpring.cancel()
            pressGlowSpring.cancel()
            activeMixSpring.cancel()
        }
    }
    LaunchedEffect(pressed, editMode) {
        val down = pressed && !editMode
        pressScaleSpring.animateTo(
            if (down) 1.045f else 1f,
            if (down) Ios27SpringSpec.PressDown else Ios27SpringSpec.PressRelease,
        )
        pressGlowSpring.animateTo(
            if (down) 1f else 0f,
            if (down) Ios27SpringSpec.PressDown else Ios27SpringSpec.PressRelease,
        )
    }
    LaunchedEffect(isActive) {
        activeMixSpring.animateTo(if (isActive) 1f else 0f, Ios27SpringSpec.StateSettle)
    }

    val sfSymbol =
        remember(tile.spec.spec, isActive) {
            ios27SymbolForTileSpec(tile.spec.spec, isActive)
        }

    Expandable(
        color = Color.Transparent,
        shape = CircleShape,
        modifier =
            modifier.yasSpringScaleLayer {
                tileTick.intValue
                pressScaleSpring.value.coerceIn(0.82f, 1.08f)
            },
    ) { expandable ->
        Box(
            modifier =
                Modifier.fillMaxSize()
                    .yasGlassRegion(cornerRadius = Ios27Tokens.CcModuleCorner)
                    .ios27AgslControlCenterTile(
                        cornerRadius = Ios27Tokens.CcModuleCorner,
                        activeMixProvider = {
                            tileTick.intValue
                            if (isUnavailable) 0f else activeMixSpring.value.coerceIn(0f, 1f)
                        },
                        pressMixProvider = {
                            tileTick.intValue
                            pressGlowSpring.value.coerceIn(0f, 1f)
                        },
                        editPulseProvider = { if (editMode) 0.65f else 0f },
                        tint = if (isUnavailable) Color(0x28000000) else Color.Transparent,
                    )
                    .clip(CircleShape)
                    .combinedClickable(
                        interactionSource = interactionSource,
                        indication = null,
                        enabled = !isUnavailable && !editMode,
                        onClick = {
                            com.android.systemui.yasvara.skins.ios27.Ios27Haptics.click(view)
                            val specLower = tile.spec.spec.lowercase()
                            val nextOn = !isActive
                            val toastLabel =
                                when {
                                    "rotation" in specLower ->
                                        if (nextOn) "Portrait Orientation Lock: Off"
                                        else "Portrait Orientation Lock: On"
                                    "airplane" in specLower ->
                                        if (nextOn) "Airplane Mode: On" else "Airplane Mode: Off"
                                    "battery" in specLower || "saver" in specLower ->
                                        if (nextOn) "Low Power Mode: On" else "Low Power Mode: Off"
                                    "flashlight" in specLower || "torch" in specLower ->
                                        if (nextOn) "Flashlight: On" else "Flashlight: Off"
                                    "dark" in specLower ->
                                        if (nextOn) "Dark Mode: On" else "Dark Mode: Off"
                                    else -> null
                                }
                            if (toastLabel != null) tileActions.onStatusToast(toastLabel)
                            if (uiState.handlesToggleClick) {
                                tile.toggleClick()
                            } else {
                                tile.mainClick(expandable)
                            }
                        },
                        onLongClick = {
                            com.android.systemui.yasvara.skins.ios27.Ios27Haptics.thud(view)
                            val specLower = tile.spec.spec.lowercase()
                            when {
                                "flashlight" in specLower || "torch" in specLower ->
                                    tileActions.onExpandFlashlight()
                                "timer" in specLower || "alarm" in specLower || "clock" in specLower ->
                                    tileActions.onExpandTimer()
                                else -> tile.settingsClick(expandable)
                            }
                        },
                    ),
            contentAlignment = Alignment.Center,
        ) {
            if (sfSymbol != null) {
                Ios27SymbolIcon(
                    symbol = sfSymbol,
                    tint = animatedIconTint,
                    contentDescription = uiState.label.ifBlank { tile.spec.spec },
                    modifier = Modifier.size(28.dp),
                )
            } else {
                SmallTileContent(
                    iconProvider = { resolveTileIcon(iconProvider) },
                    color = animatedIconTint,
                    size = { 28.dp },
                )
            }
        }
    }
}

@Composable
private fun Ios27FallbackCircleTile(
    symbol: Ios27Symbol,
    contentDescription: String,
    modifier: Modifier = Modifier,
) {
    Ios27GlassSurface(
        cornerRadius = Ios27Tokens.CcModuleCorner,
        modifier = modifier,
    ) {
        Ios27SymbolIcon(
            symbol = symbol,
            tint = Color(0xE6FFFFFF),
            contentDescription = contentDescription,
            modifier = Modifier.size(28.dp),
        )
    }
}

/**
 * 2×1 wide Liquid Glass Focus / Do Not Disturb capsule pill (`155.9 × 70.2 dp`, `35.1 dp` full
 * capsule radius — `04_control_center_page1.png` & `05_cc_tile_tapped.png`):
 * - Left circular inner badge (`44 dp`, frosted white disc + indigo crescent when active; frosted
 *   translucent glass + white crescent when inactive).
 * - Right title (`"Focus"` inactive / `"Do Not\nDisturb"` active) with subtle chevron indicator.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun Ios27FocusCapsulePill(
    tile: TileViewModel?,
    selectedMode: Ios27FocusMode,
    editMode: Boolean,
    onExpandFocus: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val resources = LocalResources.current
    val haptic = LocalHapticFeedback.current
    val uiState by
        produceState(tile?.currentState?.toUiState(resources), tile, resources) {
            val t = tile ?: return@produceState
            t.state.collect { value = it.toUiState(resources) }
        }
    val isActive = uiState?.visualState == Tile.STATE_ACTIVE
    val hasLiveGlass = LocalYasBlurRegionCollector.current != null

    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val pillTick = remember { androidx.compose.runtime.mutableIntStateOf(0) }
    val bumpPillTick: (Float) -> Unit = remember { { pillTick.intValue = pillTick.intValue + 1 } }
    val pressScaleSpring = remember { Ios27SpringValue(1f, Ios27SpringSpec.PressDown, bumpPillTick) }
    val pressGlowSpring = remember { Ios27SpringValue(0f, Ios27SpringSpec.PressDown, bumpPillTick) }
    DisposableEffect(Unit) {
        onDispose {
            pressScaleSpring.cancel()
            pressGlowSpring.cancel()
        }
    }
    LaunchedEffect(pressed, editMode) {
        val down = pressed && !editMode
        pressScaleSpring.animateTo(
            if (down) 1.025f else 1f,
            if (down) Ios27SpringSpec.PressDown else Ios27SpringSpec.PressRelease,
        )
        pressGlowSpring.animateTo(
            if (down) 1f else 0f,
            if (down) Ios27SpringSpec.PressDown else Ios27SpringSpec.PressRelease,
        )
    }

    val badgeBg by
        animateColorAsState(
            targetValue = if (isActive) Ios27Tokens.GlassActiveWhite else Color(0x28FFFFFF),
            animationSpec = Ios27Tokens.ColorSpring,
            label = "Ios27FocusBadgeBg",
        )
    val glyphTint by
        animateColorAsState(
            targetValue = if (isActive) selectedMode.accent else Color.White,
            animationSpec = Ios27Tokens.ColorSpring,
            label = "Ios27FocusGlyphTint",
        )

    val label = if (isActive) selectedMode.compactLabel else "Focus"
    val pillShape = RoundedCornerShape(Ios27Tokens.CcModuleCorner)

    Expandable(
        color = Color.Transparent,
        shape = pillShape,
        modifier =
            modifier.yasSpringScaleLayer {
                pillTick.intValue
                pressScaleSpring.value.coerceIn(0.86f, 1.06f)
            },
    ) { expandable ->
        BoxWithConstraints(
            modifier =
                Modifier.fillMaxSize()
                    .yasGlassRegion(cornerRadius = Ios27Tokens.CcModuleCorner)
                    .ios27AgslControlCenterTile(
                        cornerRadius = Ios27Tokens.CcModuleCorner,
                        pressMixProvider = {
                            pillTick.intValue
                            pressGlowSpring.value.coerceIn(0f, 1f)
                        },
                        editPulseProvider = { if (editMode) 0.65f else 0f },
                    )
                    .clip(pillShape)
                    .combinedClickable(
                        interactionSource = interactionSource,
                        indication = null,
                        enabled = !editMode,
                        onClick = {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onExpandFocus()
                        },
                        onLongClick = {
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            onExpandFocus()
                        },
                    )
                    .padding(horizontal = 10.dp),
            contentAlignment = Alignment.CenterStart,
        ) {
            val discSize = (maxHeight * 0.64f).coerceIn(32.dp, 44.dp)
            val compact = maxWidth < 128.dp
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(if (compact) 6.dp else 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // Tapping the left circular icon toggles Do Not Disturb directly!
                Box(
                    modifier =
                        Modifier.size(discSize)
                            .clip(CircleShape)
                            .background(badgeBg)
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null,
                                enabled = tile != null && !editMode,
                                onClick = {
                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    if (uiState?.handlesToggleClick == true) {
                                        tile?.toggleClick()
                                    } else {
                                        tile?.mainClick(expandable)
                                    }
                                },
                            ),
                    contentAlignment = Alignment.Center,
                ) {
                    Ios27SymbolIcon(
                        symbol = Ios27Symbol.MOON_FILL,
                        tint = glyphTint,
                        contentDescription = label,
                        modifier = Modifier.size((discSize * 0.50f).coerceIn(16.dp, 22.dp)),
                    )
                }

                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    Text(
                        text = label,
                        color = Color.White,
                        fontSize = if (compact) 12.5.sp else 15.sp,
                        lineHeight = if (compact) 14.sp else 17.sp,
                        fontFamily = Ios27Fonts.sfuiMedium,
                        fontWeight = FontWeight.Medium,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    Ios27SymbolIcon(
                        symbol = Ios27Symbol.CHEVRON_UP_CHEVRON_DOWN,
                        tint = Color(0x99FFFFFF),
                        modifier = Modifier.size(if (compact) 11.dp else 13.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun Ios27EmptyEditSlot(modifier: Modifier = Modifier) {
    Box(
        modifier =
            modifier
                .clip(CircleShape)
                .background(Color(0x10FFFFFF)),
    )
}

private fun ios27SemanticGlyphColor(spec: String): Color {
    val key = spec.lowercase()
    return when {
        key == "rotation" -> Ios27Tokens.SystemRed
        key in setOf("flashlight", "dnd", "bedtime", "dark", "inversion", "color_correction") ->
            Ios27Tokens.SystemIndigo
        key in setOf("cell", "mobile", "mobiledata", "hotspot", "saver", "battery") ->
            Ios27Tokens.SystemGreen
        key in setOf("night", "airplane", "caffeine", "reduce_brightness") -> Ios27Tokens.SystemOrange
        "rekam" in key || key in setOf("screenrecord", "mute", "sound", "cameratoggle", "mictoggle") ->
            Ios27Tokens.SystemRed
        else -> Ios27Tokens.SystemBlue
    }
}

// ── Page 1: Full-Page Now Playing Liquid Glass Card (`05_control_center_page2.png`) ──

@Composable
private fun Ios27CcFullMediaPage(
    mediaInteractor: YasControlCenterMediaInteractor,
    volumeInteractor: YasControlCenterVolumeInteractor,
    isLandscape: Boolean,
    startMarginDp: Dp,
    endMarginDp: Dp,
    topPaddingDp: Dp,
    bottomPaddingDp: Dp,
    onBackgroundTap: () -> Unit = {},
    onBackgroundLongPress: () -> Unit = {},
) {
    val context = LocalContext.current
    val haptic = LocalHapticFeedback.current
    val scrollState = rememberScrollState()
    val mediaState by
        mediaInteractor.state.collectAsStateWithLifecycle(initialValue = YasMediaUiState())
    val volumeState by
        volumeInteractor.state.collectAsStateWithLifecycle(initialValue = YasVolumeUiState())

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
                        val px = 512
                        val bmp = Bitmap.createBitmap(px, px, Bitmap.Config.ARGB_8888)
                        val canvas = AndroidCanvas(bmp)
                        drawable.setBounds(0, 0, px, px)
                        drawable.draw(canvas)
                        bmp.asImageBitmap()
                    }
                    .getOrNull()
            }
    }

    val durationMs = mediaState.durationMs.coerceAtLeast(0L)
    val progressFraction =
        if (durationMs > 0L) (mediaState.positionMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f)
        else 0f

    Box(
        modifier =
            Modifier.fillMaxSize()
                .pointerInput(onBackgroundTap, onBackgroundLongPress) {
                    detectTapGestures(
                        onTap = { onBackgroundTap() },
                        onLongPress = { onBackgroundLongPress() },
                    )
                }
                .verticalScroll(
                    state = scrollState,
                    enabled = scrollState.maxValue > 0,
                )
                .padding(
                    start = startMarginDp,
                    end = endMarginDp,
                    top = topPaddingDp,
                    bottom = bottomPaddingDp,
                ),
        contentAlignment = Alignment.TopCenter,
    ) {
        Ios27GlassSurface(
            cornerRadius = Ios27Tokens.CcMediumModuleCorner,
            modifier =
                Modifier.widthIn(max = 420.dp)
                    .fillMaxWidth()
                    .ios27PageRowSpringLayer(rowIndex = 2, centerRow = 2f, spreadDp = 18.dp)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = {},
                    ),
        ) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(22.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(18.dp),
            ) {
                // Large rounded album art square (blank translucent frosted square when idle,
                // matching `05_control_center_page2.png`)
                Box(
                    modifier =
                        (if (isLandscape) Modifier.size(152.dp) else Modifier.fillMaxWidth().aspectRatio(1f))
                            .clip(RoundedCornerShape(22.dp))
                            .background(Color(0x24FFFFFF))
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null,
                                enabled = mediaState.hasMedia,
                            ) {
                                mediaInteractor.openPlayerApp(mediaState)
                            },
                    contentAlignment = Alignment.Center,
                ) {
                    val art = artworkBitmap
                    if (art != null) {
                        Image(
                            bitmap = art,
                            contentDescription = mediaState.title,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                }

                // Track Title + Subtitle (no subtitle when idle)
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    Text(
                        text =
                            if (mediaState.hasMedia && mediaState.title.isNotBlank()) {
                                mediaState.title
                            } else {
                                "Not Playing"
                            },
                        color = Color.White,
                        fontSize = 18.sp,
                        fontFamily = Ios27Fonts.sfuiSemiBold,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.basicMarquee(iterations = 1),
                    )
                    val subtitle =
                        if (mediaState.hasMedia) {
                            mediaState.artist.takeIf { it.isNotBlank() }
                                ?: mediaState.appName.takeIf { it.isNotBlank() }
                                ?: mediaState.deviceName.takeIf { it.isNotBlank() }
                        } else {
                            null
                        }
                    if (subtitle != null) {
                        Text(
                            text = subtitle,
                            color = Color(0xA6FFFFFF),
                            fontSize = 14.sp,
                            fontFamily = Ios27Fonts.sfuiRegular,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }

                // Scrubber bar + timestamps (`-:--` when idle, exact `05_control_center_page2.png`)
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Ios27CapsuleScrubber(
                        fraction = progressFraction,
                        enabled = mediaState.hasMedia && durationMs > 0L,
                        onFractionChange = { f ->
                            if (durationMs > 0L) {
                                mediaInteractor.seekTo(mediaState, (durationMs * f).toLong())
                            }
                        },
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text =
                                if (durationMs > 0L) formatMediaTime(mediaState.positionMs)
                                else "-:--",
                            color = Color(0x8CFFFFFF),
                            fontSize = 11.5.sp,
                            fontFamily = Ios27Fonts.sfuiMedium,
                        )
                        Text(
                            text =
                                if (durationMs > 0L) {
                                    "-${formatMediaTime((durationMs - mediaState.positionMs).coerceAtLeast(0L))}"
                                } else {
                                    "--:--"
                                },
                            color = Color(0x8CFFFFFF),
                            fontSize = 11.5.sp,
                            fontFamily = Ios27Fonts.sfuiMedium,
                        )
                    }
                }

                // Transport Controls (Rewind / Play-Pause / Forward)
                Row(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                    horizontalArrangement = Arrangement.SpaceEvenly,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Ios27MediaTransportButton(
                        symbol = Ios27Symbol.BACKWARD_FILL,
                        contentDescription = "Previous",
                        iconSize = 32.dp,
                        enabled = mediaState.hasMedia,
                        onClick = {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            mediaInteractor.skipPrevious(mediaState)
                        },
                    )
                    Ios27MediaTransportButton(
                        symbol =
                            if (mediaState.isPlaying) Ios27Symbol.PAUSE_FILL
                            else Ios27Symbol.PLAY_FILL,
                        contentDescription = if (mediaState.isPlaying) "Pause" else "Play",
                        iconSize = 40.dp,
                        enabled = true,
                        onClick = {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            mediaInteractor.togglePlayPause(mediaState)
                        },
                    )
                    Ios27MediaTransportButton(
                        symbol = Ios27Symbol.FORWARD_FILL,
                        contentDescription = "Next",
                        iconSize = 32.dp,
                        enabled = mediaState.hasMedia,
                        onClick = {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            mediaInteractor.skipNext(mediaState)
                        },
                    )
                }

                // Live Volume Capsule Slider Row
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Ios27SymbolIcon(
                        symbol = Ios27Symbol.SPEAKER_FILL,
                        tint = Color(0x99FFFFFF),
                        contentDescription = "Lower volume",
                        modifier = Modifier.size(16.dp),
                    )
                    Ios27CapsuleScrubber(
                        fraction = volumeState.musicFraction,
                        enabled = true,
                        onFractionChange = { f ->
                            volumeInteractor.setStreamFraction(
                                AudioManager.STREAM_MUSIC,
                                f,
                                volumeState.musicMin,
                                volumeState.musicMax,
                            )
                        },
                        modifier = Modifier.weight(1f),
                    )
                    Ios27SymbolIcon(
                        symbol = Ios27Symbol.SPEAKER_WAVE_3_FILL,
                        tint = Color(0x99FFFFFF),
                        contentDescription = "Raise volume",
                        modifier = Modifier.size(18.dp),
                    )
                }

                // AirPlay / Output Switcher Liquid Glass pill (`05_control_center_page2.png`)
                Ios27GlassSurface(
                    cornerRadius = 18.dp,
                    modifier =
                        Modifier.height(36.dp)
                            .clickable {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                mediaInteractor.openOutputSwitcher(mediaState)
                            },
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 16.dp),
                        horizontalArrangement = Arrangement.spacedBy(7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Ios27SymbolIcon(
                            symbol = Ios27Symbol.AIRPLAY_AUDIO,
                            tint = Color.White,
                            modifier = Modifier.size(16.dp),
                        )
                        Text(
                            text = mediaState.deviceName.takeIf { it.isNotBlank() } ?: "AirPlay",
                            color = Color.White,
                            fontSize = 14.sp,
                            fontFamily = Ios27Fonts.sfuiMedium,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun Ios27CapsuleScrubber(
    fraction: Float,
    enabled: Boolean,
    onFractionChange: (Float) -> Unit,
    modifier: Modifier = Modifier,
) {
    var localFraction by remember(fraction) { mutableFloatStateOf(fraction) }
    Box(
        modifier =
            modifier
                .fillMaxWidth()
                .height(8.dp)
                .clip(CircleShape)
                .background(Color(0x45FFFFFF))
                .pointerInput(enabled) {
                    if (!enabled) return@pointerInput
                    detectHorizontalDragGestures { change, _ ->
                        change.consume()
                        val w = size.width.toFloat().coerceAtLeast(1f)
                        val updated = (change.position.x / w).coerceIn(0f, 1f)
                        localFraction = updated
                        onFractionChange(updated)
                    }
                },
        contentAlignment = Alignment.CenterStart,
    ) {
        Box(
            modifier =
                Modifier.fillMaxWidth(localFraction.coerceIn(0f, 1f))
                    .fillMaxHeight()
                    .clip(CircleShape)
                    .background(Color(0xEBFFFFFF)),
        )
    }
}

@Composable
private fun Ios27MediaTransportButton(
    symbol: Ios27Symbol,
    contentDescription: String,
    iconSize: Dp,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val scale by
        animateFloatAsState(
            targetValue = if (pressed) 0.84f else 1f,
            animationSpec =
                if (pressed) Ios27Tokens.PressDownSpring else Ios27Tokens.PressReleaseSpring,
            label = "Ios27MediaBtnScale",
        )
    Box(
        modifier =
            Modifier.size(56.dp)
                .yasSpringScaleLayer { scale }
                .clip(CircleShape)
                .clickable(
                    interactionSource = interactionSource,
                    indication = null,
                    enabled = enabled,
                    onClick = onClick,
                ),
        contentAlignment = Alignment.Center,
    ) {
        Ios27SymbolIcon(
            symbol = symbol,
            tint = Color.White.copy(alpha = if (enabled) 0.96f else 0.42f),
            contentDescription = contentDescription,
            modifier = Modifier.size(iconSize),
        )
    }
}

private fun formatMediaTime(ms: Long): String {
    val totalSec = (ms / 1000L).coerceAtLeast(0L)
    val min = totalSec / 60L
    val sec = totalSec % 60L
    return "$min:${sec.toString().padStart(2, '0')}"
}

// ── Page 2: Full-Page Connectivity List (`05b_control_center_page3.png`) ─────

@Composable
private fun Ios27CcFullConnectivityPage(
    tiles: List<TileViewModel>,
    startMarginDp: Dp,
    endMarginDp: Dp,
    topPaddingDp: Dp,
    bottomPaddingDp: Dp,
    onBackgroundTap: () -> Unit = {},
    onBackgroundLongPress: () -> Unit = {},
) {
    val scrollState = rememberScrollState()
    val bySpec = remember(tiles) { tiles.associateBy { it.spec.spec.lowercase() } }

    val airplaneTile = bySpec["airplane"]
    val wifiTile = bySpec["wifi"] ?: bySpec["internet"]
    val airdropTile = remember(tiles) { findIos27TileByKeywords(tiles, IOS27_AIRDROP_KEYWORDS) }
    val cellularTile = bySpec["cell"] ?: bySpec["mobile"] ?: bySpec["mobiledata"]
    val bluetoothTile = bySpec["bt"] ?: bySpec["bluetooth"]
    val hotspotTile =
        remember(tiles, bySpec) {
            bySpec["hotspot"] ?: findIos27TileByKeywords(tiles, listOf("tether"))
        }
    val vpnTile = bySpec["vpn"]

    Box(
        modifier =
            Modifier.fillMaxSize()
                .pointerInput(onBackgroundTap, onBackgroundLongPress) {
                    detectTapGestures(
                        onTap = { onBackgroundTap() },
                        onLongPress = { onBackgroundLongPress() },
                    )
                },
        contentAlignment = Alignment.TopCenter,
    ) {
        Column(
            modifier =
                Modifier.widthIn(max = 420.dp)
                    .fillMaxWidth()
                    .verticalScroll(
                        state = scrollState,
                        enabled = scrollState.maxValue > 0,
                    )
                    .padding(
                        start = startMarginDp,
                        end = endMarginDp,
                        top = topPaddingDp,
                        bottom = bottomPaddingDp,
                    ),
            verticalArrangement = Arrangement.spacedBy(Ios27Tokens.CcVerticalGutter),
        ) {
            // Full-width Airplane Mode capsule (`05b_control_center_page3.png`)
            Ios27ConnectivityWideCapsule(
                tile = airplaneTile,
                fallbackTitle = "Airplane Mode",
                fixedTitle = "Airplane Mode",
                symbol = Ios27Symbol.AIRPLANE,
                activeCircleColor = Ios27Tokens.SystemOrange,
                modifier = Modifier.ios27PageRowSpringLayer(rowIndex = 0),
            )

            // Row 1 (2×2 square cards): Wi-Fi / WLAN + AirDrop / NFC
            Row(
                modifier = Modifier.fillMaxWidth().ios27PageRowSpringLayer(rowIndex = 1),
                horizontalArrangement = Arrangement.spacedBy(Ios27Tokens.CcGutter),
            ) {
                Ios27ConnectivitySquareCard(
                    tile = wifiTile,
                    fallbackTitle = "Wi-Fi",
                    fixedTitle = "Wi-Fi",
                    symbol = Ios27Symbol.WIFI,
                    activeCircleColor = Ios27Tokens.SystemBlue,
                    modifier = Modifier.weight(1f),
                )
                val isNfcSlot = airdropTile?.spec?.spec?.equals("nfc", ignoreCase = true) == true
                Ios27ConnectivitySquareCard(
                    tile = airdropTile,
                    fallbackTitle = if (isNfcSlot) "NFC" else "AirDrop",
                    fixedTitle = if (isNfcSlot) "NFC" else null,
                    symbol = Ios27Symbol.AIRDROP,
                    activeCircleColor = Ios27Tokens.SystemBlue,
                    modifier = Modifier.weight(1f),
                )
            }

            // Row 2 (2×2 square cards): Cellular Data + Bluetooth
            Row(
                modifier = Modifier.fillMaxWidth().ios27PageRowSpringLayer(rowIndex = 2),
                horizontalArrangement = Arrangement.spacedBy(Ios27Tokens.CcGutter),
            ) {
                Ios27ConnectivitySquareCard(
                    tile = cellularTile,
                    fallbackTitle = "Cellular Data",
                    fixedTitle = "Cellular Data",
                    symbol = Ios27Symbol.CELLULARBARS,
                    activeCircleColor = Ios27Tokens.SystemGreen,
                    modifier = Modifier.weight(1f),
                )
                Ios27ConnectivitySquareCard(
                    tile = bluetoothTile,
                    fallbackTitle = "Bluetooth",
                    fixedTitle = "Bluetooth",
                    symbol = Ios27Symbol.BLUETOOTH,
                    activeCircleColor = Ios27Tokens.SystemBlue,
                    modifier = Modifier.weight(1f),
                )
            }

            // Full-width Personal Hotspot capsule
            Ios27ConnectivityWideCapsule(
                tile = hotspotTile,
                fallbackTitle = "Personal Hotspot",
                fixedTitle = "Personal Hotspot",
                symbol = Ios27Symbol.PERSONALHOTSPOT,
                inactiveSymbol = Ios27Symbol.PERSONALHOTSPOT_SLASH,
                activeCircleColor = Ios27Tokens.SystemGreen,
                modifier = Modifier.ios27PageRowSpringLayer(rowIndex = 3),
            )

            // Full-width VPN capsule
            Ios27ConnectivityWideCapsule(
                tile = vpnTile,
                fallbackTitle = "VPN",
                fixedTitle = "VPN",
                symbol = Ios27Symbol.NETWORK,
                activeCircleColor = Ios27Tokens.SystemBlue,
                modifier = Modifier.ios27PageRowSpringLayer(rowIndex = 4),
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun Ios27ConnectivityWideCapsule(
    tile: TileViewModel?,
    fallbackTitle: String,
    symbol: Ios27Symbol,
    activeCircleColor: Color,
    inactiveSymbol: Ios27Symbol = symbol,
    fixedTitle: String? = null,
    modifier: Modifier = Modifier,
) {
    val resources = LocalResources.current
    val haptic = LocalHapticFeedback.current
    val uiState by
        produceState(tile?.currentState?.toUiState(resources), tile, resources) {
            val t = tile ?: return@produceState
            t.state.collect { value = it.toUiState(resources) }
        }
    val isActive = uiState?.visualState == Tile.STATE_ACTIVE
    val isUnavailable = tile == null || uiState?.visualState == Tile.STATE_UNAVAILABLE

    val circleBg by
        animateColorAsState(
            targetValue = if (isActive) activeCircleColor else Color(0x28FFFFFF),
            animationSpec = Ios27Tokens.ColorSpring,
            label = "Ios27ConnCapsuleBg",
        )
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val scale by
        animateFloatAsState(
            targetValue = if (pressed) 1.025f else 1f,
            animationSpec =
                if (pressed) Ios27Tokens.PressDownSpring else Ios27Tokens.PressReleaseSpring,
            label = "Ios27ConnCapsuleScale",
        )

    val title = fixedTitle ?: uiState?.label?.takeIf { it.isNotBlank() } ?: fallbackTitle
    val subtitle =
        uiState?.secondaryLabel?.takeIf { it.isNotBlank() }
            ?: if (isActive) "On" else "Off"

    Expandable(
        color = Color.Transparent,
        shape = RoundedCornerShape(Ios27Tokens.CcModuleCorner),
        modifier = modifier.fillMaxWidth().height(72.dp).yasSpringScaleLayer { scale },
    ) { expandable ->
        Ios27GlassSurface(
            cornerRadius = Ios27Tokens.CcModuleCorner,
            modifier =
                Modifier.fillMaxSize()
                    .combinedClickable(
                        interactionSource = interactionSource,
                        indication = null,
                        enabled = !isUnavailable,
                        onClick = {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            if (uiState?.handlesToggleClick == true) {
                                tile?.toggleClick()
                            } else {
                                tile?.mainClick(expandable)
                            }
                        },
                        onLongClick = {
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            tile?.settingsClick(expandable)
                        },
                    ),
            contentAlignment = Alignment.CenterStart,
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp),
                horizontalArrangement = Arrangement.spacedBy(14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier =
                        Modifier.size(46.dp)
                            .clip(CircleShape)
                            .background(circleBg),
                    contentAlignment = Alignment.Center,
                ) {
                    Ios27SymbolIcon(
                        symbol = if (isActive) symbol else inactiveSymbol,
                        tint = Color.White.copy(alpha = if (isUnavailable) 0.45f else 1f),
                        contentDescription = title,
                        modifier = Modifier.size(22.dp),
                    )
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = title,
                        color = Color.White.copy(alpha = if (isUnavailable) 0.55f else 1f),
                        fontSize = 15.5.sp,
                        fontFamily = Ios27Fonts.sfuiSemiBold,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = subtitle,
                        color = Color(0x99FFFFFF),
                        fontSize = 13.5.sp,
                        fontFamily = Ios27Fonts.sfuiRegular,
                        fontWeight = FontWeight.Normal,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun Ios27ConnectivitySquareCard(
    tile: TileViewModel?,
    fallbackTitle: String,
    symbol: Ios27Symbol,
    activeCircleColor: Color,
    fixedTitle: String? = null,
    modifier: Modifier = Modifier,
) {
    val resources = LocalResources.current
    val haptic = LocalHapticFeedback.current
    val uiState by
        produceState(tile?.currentState?.toUiState(resources), tile, resources) {
            val t = tile ?: return@produceState
            t.state.collect { value = it.toUiState(resources) }
        }
    val isActive = uiState?.visualState == Tile.STATE_ACTIVE
    val isUnavailable = tile == null || uiState?.visualState == Tile.STATE_UNAVAILABLE

    val circleBg by
        animateColorAsState(
            targetValue = if (isActive) activeCircleColor else Color(0x28FFFFFF),
            animationSpec = Ios27Tokens.ColorSpring,
            label = "Ios27ConnSqBg",
        )
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val scale by
        animateFloatAsState(
            targetValue = if (pressed) 1.025f else 1f,
            animationSpec =
                if (pressed) Ios27Tokens.PressDownSpring else Ios27Tokens.PressReleaseSpring,
            label = "Ios27ConnSqScale",
        )

    val rawLabel = uiState?.label?.takeIf { it.isNotBlank() }
    val rawSecondary = uiState?.secondaryLabel?.takeIf { it.isNotBlank() }
    val title = fixedTitle ?: rawLabel ?: fallbackTitle
    val subtitle =
        when {
            fixedTitle != null &&
                rawLabel != null &&
                !rawLabel.equals(fixedTitle, ignoreCase = true) &&
                !rawLabel.equals(fallbackTitle, ignoreCase = true) &&
                !rawLabel.equals("Internet", ignoreCase = true) &&
                !rawLabel.equals("Mobile data", ignoreCase = true) -> rawLabel
            rawSecondary != null -> rawSecondary
            isUnavailable -> "Off"
            isActive -> "On"
            else -> "Off"
        }

    Expandable(
        color = Color.Transparent,
        shape = RoundedCornerShape(Ios27Tokens.CcMediumModuleCorner),
        modifier = modifier.height(Ios27Tokens.CcSliderHeight).yasSpringScaleLayer { scale },
    ) { expandable ->
        Ios27GlassSurface(
            cornerRadius = Ios27Tokens.CcMediumModuleCorner,
            modifier =
                Modifier.fillMaxSize()
                    .combinedClickable(
                        interactionSource = interactionSource,
                        indication = null,
                        enabled = !isUnavailable,
                        onClick = {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            if (uiState?.handlesToggleClick == true) {
                                tile?.toggleClick()
                            } else {
                                tile?.mainClick(expandable)
                            }
                        },
                        onLongClick = {
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            tile?.settingsClick(expandable)
                        },
                    ),
            contentAlignment = Alignment.TopStart,
        ) {
            Column(
                modifier = Modifier.fillMaxSize().padding(16.dp),
                verticalArrangement = Arrangement.SpaceBetween,
            ) {
                Box(
                    modifier =
                        Modifier.size(46.dp)
                            .clip(CircleShape)
                            .background(circleBg),
                    contentAlignment = Alignment.Center,
                ) {
                    Ios27SymbolIcon(
                        symbol = symbol,
                        tint = Color.White.copy(alpha = if (isUnavailable) 0.45f else 1f),
                        contentDescription = title,
                        modifier = Modifier.size(22.dp),
                    )
                }

                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = title,
                        color = Color.White.copy(alpha = if (isUnavailable) 0.55f else 1f),
                        fontSize = 15.5.sp,
                        fontFamily = Ios27Fonts.sfuiSemiBold,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(3.dp),
                    ) {
                        Text(
                            text = subtitle,
                            color = Color(0x99FFFFFF),
                            fontSize = 13.sp,
                            fontFamily = Ios27Fonts.sfuiRegular,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        Ios27SymbolIcon(
                            symbol = Ios27Symbol.CHEVRON_UP_CHEVRON_DOWN,
                            tint = Color(0x80FFFFFF),
                            modifier = Modifier.size(12.dp),
                        )
                    }
                }
            }
        }
    }
}

// ── Secondary Detail & Gallery Overlay Host ──────────────────────────────────

@Composable
private fun Ios27CcOverlayHost(
    overlay: Ios27CcDetailOverlay,
    sourceRect: Rect?,
    allTiles: List<TileViewModel>,
    focusTile: TileViewModel?,
    selectedFocusMode: Ios27FocusMode,
    onSelectFocusMode: (Ios27FocusMode) -> Unit,
    hiddenSpecs: Set<String>,
    brightnessViewModel: BrightnessSliderViewModel,
    volumeInteractor: YasControlCenterVolumeInteractor,
    mediaInteractor: YasControlCenterMediaInteractor,
    onStatusToast: (String) -> Unit,
    onRestoreOrToggleTile: (TileViewModel) -> Unit,
    onDismiss: () -> Unit,
) {
    when (overlay) {
        Ios27CcDetailOverlay.FLASHLIGHT -> {
            Ios27CcFlashlightDetailOverlay(
                onDismiss = onDismiss,
                sourceRect = sourceRect,
                modifier = Modifier.fillMaxSize(),
            )
        }
        Ios27CcDetailOverlay.TIMER -> {
            Ios27CcTimerDetailOverlay(
                onDismiss = onDismiss,
                onStatusToast = onStatusToast,
                modifier = Modifier.fillMaxSize(),
            )
        }
        Ios27CcDetailOverlay.CONNECTIVITY -> {
            Ios27CcConnectivityDetailOverlay(
                tiles = allTiles,
                onDismiss = onDismiss,
                sourceRect = sourceRect,
                modifier = Modifier.fillMaxSize(),
            )
        }
        Ios27CcDetailOverlay.MEDIA -> {
            val mediaState by
                mediaInteractor.state.collectAsStateWithLifecycle(initialValue = YasMediaUiState())
            Ios27CcMediaDetailOverlay(
                mediaState = mediaState,
                mediaInteractor = mediaInteractor,
                onDismiss = onDismiss,
                sourceRect = sourceRect,
                modifier = Modifier.fillMaxSize(),
            )
        }
        Ios27CcDetailOverlay.BRIGHTNESS -> {
            Ios27CcBrightnessDetailOverlay(
                brightnessViewModel = brightnessViewModel,
                tiles = allTiles,
                onDismiss = onDismiss,
                sourceRect = sourceRect,
                modifier = Modifier.fillMaxSize(),
            )
        }
        Ios27CcDetailOverlay.VOLUME -> {
            val volumeState by
                volumeInteractor.state.collectAsStateWithLifecycle(initialValue = YasVolumeUiState())
            Ios27CcVolumeDetailOverlay(
                volumeState = volumeState,
                volumeInteractor = volumeInteractor,
                onDismiss = onDismiss,
                sourceRect = sourceRect,
                modifier = Modifier.fillMaxSize(),
            )
        }
        Ios27CcDetailOverlay.FOCUS -> {
            Ios27CcFocusDetailOverlay(
                focusTile = focusTile,
                selectedMode = selectedFocusMode,
                onSelectMode = onSelectFocusMode,
                onDismiss = onDismiss,
                sourceRect = sourceRect,
                modifier = Modifier.fillMaxSize(),
            )
        }
        Ios27CcDetailOverlay.ADD_CONTROL -> {
            val galleryTiles =
                remember(allTiles, hiddenSpecs) {
                    val hiddenFirst = allTiles.filter { it.spec.spec.lowercase() in hiddenSpecs }
                    val rest = allTiles.filterNot { it.spec.spec.lowercase() in hiddenSpecs }
                    hiddenFirst + rest
                }
            Ios27CcAddControlGalleryOverlay(
                availableTiles = galleryTiles,
                onAddTile = onRestoreOrToggleTile,
                onDismiss = onDismiss,
                modifier = Modifier.fillMaxSize(),
            )
        }
        Ios27CcDetailOverlay.NONE -> Unit
    }
}

@Composable
private fun Modifier.ios27PageRowSpringLayer(
    rowIndex: Int,
    centerRow: Float = 2f,
    spreadDp: Dp = 15.dp,
): Modifier {
    val pageVel = LocalIos27PageVelocity.current
    val overStretch = LocalIos27OverPullStretch.current
    return this.graphicsLayer {
        val v = pageVel()
        val s = overStretch()
        val vMag = abs(v)
        val spreadPx =
            ((rowIndex - centerRow) * spreadDp.toPx() * v) +
                (rowIndex * 14.dp.toPx() * s)
        val lagPx = if (rowIndex == 2 && centerRow == 2f) 18.dp.toPx() * v else 0f
        if (spreadPx != 0f || lagPx != 0f || vMag > 0.002f || s != 0f) {
            translationY = spreadPx + lagPx
            scaleX = (1f - 0.025f * vMag - 0.02f * s).coerceIn(0.94f, 1.03f)
            scaleY = (1f + 0.035f * vMag + 0.02f * s).coerceIn(0.97f, 1.06f)
            transformOrigin = TransformOrigin(0.5f, 0.5f)
        }
    }
}

/**
 * Exact baked Apple `CCUIOverlayStatusBarPresentationProvider` (`0x22658a92c`: `delay = row * 25 ms`)
 * staggered pull-down cascade + `CCUIFluidPagingSettings` (`0x2265ad4cc`) velocity row spread:
 * evaluated strictly inside `graphicsLayer` -> 0 recompositions at 120 Hz.
 */
@Composable
private fun Modifier.ios27PullCascadeLayer(
    revealProvider: () -> Float,
    rowIndex: Int,
): Modifier {
    val overPullStretch = LocalIos27OverPullStretch.current
    val pageVel = LocalIos27PageVelocity.current
    return this.graphicsLayer {
        val raw = revealProvider().coerceIn(0f, 1f)
        // Baked CCUIOverlayStatusBarPresentationProvider (0x22658a92c, 04_control_center_pull.mp4):
        // top `+`/`⏻` header (rowIndex == 0) fades in late (0.45..1.0) once CC lands, while
        // module rows cascade smoothly down with 25 ms per-row stagger!
        val p =
            if (rowIndex == 0) {
                ((raw - 0.42f) / 0.58f).coerceIn(0f, 1f)
            } else {
                val lag = (rowIndex * 0.055f).coerceAtMost(0.26f)
                ((raw - lag) / (1f - lag).coerceAtLeast(0.1f)).coerceIn(0f, 1f)
            }
        val inv = 1f - p
        val eased = 1f - inv * inv * inv
        alpha = eased

        // Exact baked CCUIInvokeSettings (0x2265aab3c & 0x2265aabe8) + CCUIFluidPagingSettings:
        // Per-row elastic spread = 15.0 pt (15.6 dp) * stretch + velocity spread during paging!
        val stretch = if (rowIndex > 0) overPullStretch() else 0f
        val vel = if (rowIndex > 0) pageVel() else 0f
        val velMag = abs(vel)
        val pullSpreadPx =
            if (rowIndex > 0 && (stretch != 0f || velMag > 0.002f)) {
                rowIndex * 15.6.dp.toPx() * stretch + (rowIndex - 2.5f) * 13.dp.toPx() * vel
            } else {
                0f
            }
        translationY = -(1f - eased) * ((12f + rowIndex * 20f).dp.toPx()) + pullSpreadPx
        val s = (0.95f - rowIndex * 0.018f).coerceAtLeast(0.86f)
        val curScale = s + (1f - s) * eased
        scaleX = curScale * (1f - 0.02f * stretch - 0.025f * velMag).coerceIn(0.94f, 1.03f)
        scaleY = curScale * (1f + 0.02f * stretch + 0.030f * velMag).coerceIn(0.97f, 1.05f)
        transformOrigin = TransformOrigin(0.5f, 0f)
    }
}

/**
 * 1:1 Apple iOS 27.2.1 (`24B156`) Left-Swipe Cover Sheet Curtain
 * (`SpringBoard:SBCoverSheetSlidingViewController` `0x226e79220` + `_setCornerRounded:` `0x226e7d558`):
 *
 * Pulling down from top-left slides down the **ACTUAL FULL LOCK SCREEN** over Home/Apps as a
 * continuous `48 dp` (`displayCornerRadius`) rounded-bottom glass curtain:
 * 1. Full-bleed Lock Screen Wallpaper (`Ios27ClockBackdrop.snapshot.bitmap`, center-cropped).
 * 2. Real HWUI AGSL `YAS_GLASS_IOS27` Liquid Glass Clock (`Ios27GlassClockDesign.drawLarge`)
 *    refracting the live wallpaper (pixel-identical to the Lock Screen clock!).
 * 3. Foreground Depth Subject cutout (`snapshot.subjectBitmap`) composited in front of the
 *    lower clock digits whenever depth wallpaper is enabled.
 * 4. Localized `SFUI SemiBold` date header (`Thu Dec 24`) + top-right Control Center grabber pill.
 * 5. Live bottom `60.5 dp` HWUI AGSL Refractive Glass Flashlight & Camera discs + Home Indicator
 *    (`Ios27BottomActions`) + delicate curved-corner glass rim during pull-down motion.
 *
 * Because `qs_frame` renders behind `NotificationStackScrollLayout` in `status_bar_expanded.xml`,
 * Android's live notifications float naturally over the Lock Screen wallpaper right below the Clock.
 */
@Composable
private fun Ios27CoverSheetNotificationOverlay(
    viewModel: QSFragmentComposeViewModel,
    flashlightController: FlashlightController,
    activityStarter: ActivityStarter,
    statusTopDp: Dp,
    swipeToNotifPositiveX: Boolean,
    isRtl: Boolean,
    containerWidthPx: Float,
    containerHeightPx: Float,
) {
    val context = LocalContext.current
    val density = LocalDensity.current
    val hostView = LocalView.current
    val backdropState = rememberIos27BackdropSnapshot()

    var nowDate by remember { mutableStateOf(Date()) }
    var dateText by remember { mutableStateOf(formatIos27CoverSheetDate()) }
    var flashlightActive by remember { mutableStateOf(flashlightController.isEnabled) }

    DisposableEffect(context) {
        nowDate = Date()
        dateText = formatIos27CoverSheetDate()
        val receiver =
            object : BroadcastReceiver() {
                override fun onReceive(ctx: Context?, intent: Intent?) {
                    nowDate = Date()
                    dateText = formatIos27CoverSheetDate()
                }
            }
        val filter =
            IntentFilter().apply {
                addAction(Intent.ACTION_TIME_TICK)
                addAction(Intent.ACTION_TIME_CHANGED)
                addAction(Intent.ACTION_DATE_CHANGED)
                addAction(Intent.ACTION_TIMEZONE_CHANGED)
                addAction(Intent.ACTION_LOCALE_CHANGED)
            }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            context.registerReceiver(receiver, filter)
        }
        onDispose { runCatching { context.unregisterReceiver(receiver) } }
    }

    DisposableEffect(flashlightController) {
        flashlightActive = flashlightController.isEnabled
        val cb =
            object : FlashlightController.FlashlightListener {
                override fun onFlashlightChanged(enabled: Boolean) {
                    flashlightActive = enabled
                }
                override fun onFlashlightError() {}
                override fun onFlashlightAvailabilityChanged(available: Boolean) {}
            }
        flashlightController.addCallback(cb)
        onDispose { flashlightController.removeCallback(cb) }
    }

    val coverSheetCallbacks =
        remember(flashlightController, activityStarter) {
            YasLockscreenCallbacks(
                onToggleFlashlight = {
                    if (flashlightController.isAvailable) {
                        flashlightController.setFlashlight(!flashlightController.isEnabled)
                    }
                },
                onLaunchCamera = {
                    val intent =
                        Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA_SECURE)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                    activityStarter.startActivity(intent, /* dismissShade= */ true)
                },
            )
        }

    val bmpPaint = remember { AndroidPaint(AndroidPaint.FILTER_BITMAP_FLAG) }
    val srcRect = remember { AndroidRect() }
    val dstRect = remember { AndroidRectF() }
    val defaultClockColors =
        remember {
            ClockColors(
                main = 0xFFFFFFFF.toInt(),
                accent = 0xFFDCE8FF.toInt(),
                muted = 0xCCFFFFFF.toInt(),
                container = 0x33000000,
                onContainer = 0xFFFFFFFF.toInt(),
                mainEnd = 0xFFFFFFFF.toInt(),
            )
        }
    val clockStyle = remember { ClockStyle(weight = 620f, width = 100f) }

    var rootWinX by remember { mutableFloatStateOf(0f) }
    var rootWinY by remember { mutableFloatStateOf(0f) }
    // Exact baked CoverSheetKit CSProminentLayoutController (EXACT_LAYOUTS_AND_METRICS.md §2.1):
    // Date at statusTop + 34dp, Date->Clock gap = 17.1dp, Clock cap height = 87.9dp (~96dp box)!
    val dateTopPadding = statusTopDp + 34.dp
    val clockTopPadding = dateTopPadding + 36.dp
    val clockTopPaddingPx = with(density) { clockTopPadding.toPx() }

    // Continuous 120 Hz Cover Sheet reveal fraction [0..1] (0 when CC is pulling/open)
    val coverSheetProgress: () -> Float = {
        YasKacaState.gestureStateRevision.intValue
        val onKg = viewModel.statusBarState == StatusBarState.KEYGUARD
        val isHorizontalSwitch = !onKg && YasKacaState.isHorizontalSwitching
        val rawQsP = viewModel.expansionState.progress
        val qsP = if (rawQsP.isFinite()) rawQsP.coerceIn(0f, 1f) else 0f
        val rawPanelP = viewModel.panelExpansionFraction
        val panelP = if (rawPanelP.isFinite()) rawPanelP.coerceIn(0f, 1f) else 0f
        val blockedByCcPull =
            !isHorizontalSwitch &&
                (qsP > 0.05f || (YasKacaState.isPullingControlCenter && panelP < 0.35f))
        if (onKg || blockedByCcPull || panelP <= 0.004f) {
            0f
        } else if (isHorizontalSwitch) {
            (1f - ((qsP - 0.06f) / 0.78f).coerceIn(0f, 1f)) * (panelP / 0.25f).coerceIn(0f, 1f)
        } else {
            panelP.coerceIn(0f, 1f)
        }
    }

    // Boolean gate flips at most twice per gesture (start/end): 0 recompositions at 120 Hz,
    // and guarantees 0 hit-test interference with Control Center or collapsed shade.
    val coverSheetActive by remember(viewModel) {
        derivedStateOf { coverSheetProgress() > 0.004f }
    }
    if (!coverSheetActive) return

    // Exact baked CrossFadeOnTouchUp (0x226709238: panelWallpaper = NO, trackingWallpaper = NO)
    // verified frame-by-frame against `02_coversheet_motion.mp4` (`down_15fps.png` & `up_15fps.png`):
    // - Pull-down (`p: 0.00..0.96` before settle): Lock Screen wallpaper alpha = 0.0f! The sliding
    //   48dp rounded-bottom sheet is a CRYSTAL-CLEAR refractive Liquid Glass curtain gliding down
    //   over the sharp live Home Screen/App (`panelWallpaper = NO`).
    // - Touch-Up / Settle (`p >= 0.96`): Lock Screen wallpaper + Depth Subject cross-fade in
    //   0.0f -> 1.0f over 240ms in a **100% STATIONARY** layer (`translationY = 0`, NEVER moves!).
    // - Swipe-Up Dismiss (`p: 1.00 -> 0.00` after settle):
    //     * `p = 1.00 -> 0.36`: Lock Screen wallpaper stays **100% STATIONARY** at `translationY = 0`
    //       (`wallAlpha = 1.0f`) while ONLY the clear refractive Liquid Glass curtain (`48 dp`
    //       rounded bottom corners + 90° RGB chromatic prism + Clock/Date/Discs/Home Indicator)
    //       glides UP across it (`up_15fps.png` Frames 5–10 & `media_1798086697004_a13e6cce.png`)!
    //     * `p = 0.36 -> 0.12`: Stationary Lock Screen wallpaper gracefully cross-fades OUT
    //       (`1.0 -> 0.0`) revealing the live Home Screen/App underneath as the clear glass curtain
    //       finishes lifting off the top (`up_15fps.png` Frames 10–12)!
    val isCoverSheetSettled by remember(viewModel) {
        derivedStateOf { coverSheetProgress() >= 0.96f }
    }
    val isCoverSheetCollapsed by remember(viewModel) {
        derivedStateOf { coverSheetProgress() <= 0.02f }
    }
    val wallpaperCrossfade = remember { Animatable(0f) }
    LaunchedEffect(isCoverSheetSettled, isCoverSheetCollapsed) {
        when {
            isCoverSheetSettled && wallpaperCrossfade.targetValue < 0.5f -> {
                wallpaperCrossfade.animateTo(
                    targetValue = 1f,
                    animationSpec = androidx.compose.animation.core.tween(durationMillis = 240),
                )
            }
            isCoverSheetCollapsed && wallpaperCrossfade.value > 0f -> {
                wallpaperCrossfade.snapTo(0f)
            }
        }
    }
    val resolveWallpaperAlpha: (Float) -> Float = { p ->
        val settled = wallpaperCrossfade.value.coerceIn(0f, 1f)
        if (p <= 0.02f || settled <= 0.002f) {
            0f
        } else {
            // Smooth cross-fade back to live Home Screen/App over p = 0.36 -> 0.12 on swipe-up
            // (`up_15fps.png` Frames 10-12) while staying solid & stationary across p = 1.00 -> 0.36!
            val dismissFade = ((p - 0.12f) / 0.24f).coerceIn(0f, 1f)
            (settled * dismissFade).coerceIn(0f, 1f)
        }
    }
    val resolveClockMorph: (Float) -> Float = { p ->
        // Per-frame audit of 02_coversheet_pull.mp4 (t=0.976..1.558): Date + Clock are ALREADY
        // visible on the clear glass curtain as it pulls down (not hidden until 0.70!).
        (p / 0.22f).coerceIn(0f, 1f)
    }

    val useLightGlass = backdropState.value?.useLightGlass == true
    val coverSheetChromeState =
        remember(useLightGlass, flashlightActive) {
            YasLockscreenChromeState(
                config = YasLockscreenConfig(style = YasLockscreenStyles.IOS27, homeIndicator = true),
                useLightGlass = useLightGlass,
                isLocked = false,
                flashlightActive = flashlightActive,
            )
        }

    // Root stationary container (`translationY = 0` ALWAYS): tracks display-locked window coords
    // and hosts Layer 1 (STATIONARY Lock Screen Wallpaper) behind Layer 2 (SLIDING Glass Curtain).
    Box(
        modifier =
            Modifier.fillMaxSize()
                .onGloballyPositioned { coords ->
                    if (coords.isAttached) {
                        val pos = coords.positionInWindow()
                        if (pos.x != rootWinX) rootWinX = pos.x
                        if (pos.y != rootWinY) rootWinY = pos.y
                    }
                }
                .drawBehind {
                    // ── LAYER 1 (STATIONARY, `panelWallpaper = NO`, `trackingWallpaper = NO`) ──
                    // Lock Screen wallpaper NEVER lifts up with the curtain! It cross-fades in place
                    // at translationY = 0 on touch-up, stays rock-steady while the clear refractive
                    // glass curtain glides up over it, and fades smoothly out over p = 0.36 -> 0.12.
                    val p = coverSheetProgress()
                    if (p <= 0.004f) return@drawBehind
                    val wallAlpha = resolveWallpaperAlpha(p)
                    if (wallAlpha > 0.004f) {
                        val snap = backdropState.value?.takeIf { !it.bitmap.isRecycled }
                        if (snap != null) {
                            drawIntoCanvas { canvas ->
                                val native = canvas.nativeCanvas
                                srcRect.set(0, 0, snap.width, snap.height)
                                dstRect.set(0f, 0f, size.width, size.height)
                                bmpPaint.alpha = (wallAlpha * 255f).toInt().coerceIn(0, 255)
                                native.drawBitmap(snap.bitmap, srcRect, dstRect, bmpPaint)
                                bmpPaint.alpha = 255
                            }
                        }
                    }
                },
    ) {
        // ── LAYER 2 (SLIDING LIQUID GLASS CURTAIN — `translationY = -(1 - p) * H`) ──
        // Pure transparent optical Liquid Glass sheet + Clock + Date + Bottom Torch/Camera Discs +
        // Home Indicator (ZERO opaque wallpaper inside this translating layer!).
        Box(
            modifier =
                Modifier.fillMaxSize().graphicsLayer {
                    YasKacaState.gestureStateRevision.intValue
                    val onKg = viewModel.statusBarState == StatusBarState.KEYGUARD
                    val isHorizontalSwitch = !onKg && YasKacaState.isHorizontalSwitching
                    val rawQsP = viewModel.expansionState.progress
                    val qsP = if (rawQsP.isFinite()) rawQsP.coerceIn(0f, 1f) else 0f
                    val p = coverSheetProgress()
                    if (p <= 0.004f) {
                        alpha = 0f
                        return@graphicsLayer
                    }
                    if (isHorizontalSwitch) {
                        val travel = (containerWidthPx * 0.44f).coerceAtLeast(1f)
                        val exitSign = if (swipeToNotifPositiveX) -1f else 1f
                        alpha = p
                        translationX = qsP * exitSign * travel
                        translationY = 0f
                        clip = false
                    } else {
                        alpha = (p / 0.06f).coerceIn(0f, 1f)
                        translationX = 0f
                        val h = containerHeightPx.coerceAtLeast(size.height).coerceAtLeast(1f)
                        translationY = -(1f - p) * h
                        clip = false
                    }
                },
        ) {
            // 100% AGSL live-refractive Cover Sheet glass curtain (`CSCoverSheetSDFEdgeBackdropView`,
            // `cs_pull/f_014.jpg`, `02_coversheet_motion.mp4`, `media_1798086697004_a13e6cce.png`):
            // refracts the STATIONARY backdrop underneath (live Home/App on pull-down, stationary
            // Lock Screen wallpaper -> live Home/App on swipe-up dismiss) with 48 dp continuous
            // squircle bottom corners + 90° RGB chromatic prism + 12 dp floating drop shadow!
            Ios27CoverSheetGlassCurtain(
                liftPxProvider = {
                    val p = coverSheetProgress()
                    val h = containerHeightPx.coerceAtLeast(1f)
                    if (p in 0.005f..0.995f) (1f - p) * h else 0f
                },
                rootWinXProvider = { rootWinX },
                rootWinYProvider = { rootWinY },
                rootHeightPxProvider = { containerHeightPx },
                useLightGlass = useLightGlass,
                wallpaperMixProvider = { resolveWallpaperAlpha(coverSheetProgress()) },
                applySelfTranslation = false,
                fullSheetRefract = true,
                modifier = Modifier.fillMaxSize(),
            )
            // Real HWUI AGSL YAS_GLASS_IOS27 Liquid Glass Clock — rides cleanly with the glass curtain
            val is24h = DateFormat.is24HourFormat(context)
            val clockTime =
                remember(nowDate, is24h) {
                    ClockTime(nowDate, TimeZone.getDefault(), is24h, Locale.getDefault())
                }
            Box(
                modifier =
                    Modifier.align(Alignment.TopCenter)
                        .padding(top = clockTopPadding)
                        .fillMaxWidth(0.72f)
                        .height(96.dp)
                        .graphicsLayer {
                            val cm = resolveClockMorph(coverSheetProgress())
                            alpha = cm
                            val s = 0.66f + 0.34f * cm
                            scaleX = s
                            scaleY = s
                            translationY = -(1f - cm) * 28.dp.toPx()
                            transformOrigin = TransformOrigin(0.5f, 0f)
                        }
                        .drawBehind {
                            val p = coverSheetProgress()
                            if (p <= 0.004f || resolveClockMorph(p) <= 0.004f) return@drawBehind
                            val screenW =
                                (hostView.rootView.width.takeIf { it > 1 }
                                        ?: containerWidthPx.toInt())
                                    .coerceAtLeast(1)
                                    .toFloat()
                            val screenH =
                                (hostView.rootView.height.takeIf { it > 1 }
                                        ?: containerHeightPx.toInt())
                                    .coerceAtLeast(1)
                                    .toFloat()
                            val localClockX = ((screenW - size.width) * 0.5f).coerceAtLeast(0f)
                            val frame =
                                ClockFrame(
                                    time = clockTime,
                                    previous = null,
                                    change = 1f,
                                    style = clockStyle,
                                    colors = defaultClockColors,
                                    doze = 0f,
                                    isLarge = true,
                                    density = density.density,
                                    screenX = localClockX,
                                    screenY = clockTopPaddingPx,
                                    screenWidth = screenW,
                                    screenHeight = screenH,
                                )
                            drawIntoCanvas { canvas ->
                                Ios27GlassClockDesign.drawLarge(
                                    canvas = canvas.nativeCanvas,
                                    frame = frame,
                                    width = size.width,
                                    height = size.height,
                                )
                            }
                        },
            )

            // Exact baked SpringBoardFoundation `coverSheetStatusBarFeatherBlur` (`blurRadius = 3 pt`,
            // `variableBlurInputMaskName = "sb_blur_notch"`): smoothly feathers content behind the
            // top status bar band as Cover Sheet / Notification Center pulls down or scrolls.
            Box(
                modifier =
                    Modifier.align(Alignment.TopCenter)
                        .fillMaxWidth()
                        .height(statusTopDp + 24.dp)
                        .ios27AgslStatusBarFeather(
                            strengthProvider = { coverSheetProgress() },
                            blurRadius = 3.dp,
                            useLightGlass = useLightGlass,
                            darkScrimAlpha = if (useLightGlass) 0.14f else 0.22f,
                        ),
            )

            // Top-right Control Center grabber pill (`02_lockscreen_coversheet.png`, reveals >= 0.80)
            Box(
                modifier =
                    Modifier.align(Alignment.TopEnd)
                        .padding(top = Ios27Tokens.CcGrabberTopInset, end = 28.dp)
                        .size(width = Ios27Tokens.CcGrabberWidth, height = Ios27Tokens.CcGrabberHeight)
                        .graphicsLayer {
                            val p = coverSheetProgress()
                            alpha = ((p - 0.78f) / 0.22f).coerceIn(0f, 1f)
                        }
                        .clip(CircleShape)
                        .background(if (useLightGlass) Color(0x47141414) else Color(0x47FFFFFF)),
            )

            // Centered Cover Sheet Date (`Thu Dec 24`, morphs in cleanly alongside the Clock)
            Text(
                text = dateText,
                style =
                    TextStyle(
                        fontFamily = Ios27Fonts.sfuiSemiBold,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 20.sp,
                        letterSpacing = (-0.2).sp,
                        color = if (useLightGlass) Color(0xE6141414) else Color(0xF0FFFFFF),
                        shadow =
                            Shadow(
                                color = if (useLightGlass) Color(0x20FFFFFF) else Color(0x40000000),
                                offset = Offset(0f, 1.5f),
                                blurRadius = 4f,
                            ),
                    ),
                maxLines = 1,
                modifier =
                    Modifier.align(Alignment.TopCenter)
                        .padding(top = dateTopPadding)
                        .graphicsLayer {
                            val cm = resolveClockMorph(coverSheetProgress())
                            alpha = cm
                            translationY = -(1f - cm) * 18.dp.toPx()
                        },
            )

            // Bottom Lock Screen Flashlight & Camera Discs + Home Indicator riding cleanly on the
            // live-refracting AGSL glass curtain from p = 0.00..1.00!
            Ios27BottomActions(
                state = coverSheetChromeState,
                callbacks = coverSheetCallbacks,
                wallpaperMixProvider = { resolveWallpaperAlpha(coverSheetProgress()) },
                modifier = Modifier.align(Alignment.BottomCenter),
            )
        }

        // ── LAYER 1.5 (STATIONARY DEPTH SUBJECT CUTOUT — NEVER LIFTS UP WITH CURTAIN!) ──
        // Sits stationary over the settled Clock (`p >= 0.98`) to preserve 1:1 Lock Screen depth
        // masking, and gracefully releases over `p: 0.99 -> 0.91` the moment the user lifts the
        // glass curtain so the Depth Subject stays grounded with the stationary wallpaper.
        Box(
            modifier =
                Modifier.fillMaxSize().drawBehind {
                    val p = coverSheetProgress()
                    val wallAlpha = resolveWallpaperAlpha(p)
                    val depthMaskFade = ((p - 0.91f) / 0.08f).coerceIn(0f, 1f)
                    val alpha = wallAlpha * depthMaskFade
                    if (alpha <= 0.004f) return@drawBehind
                    val snap = backdropState.value
                    val subj = snap?.subjectBitmap?.takeIf { !it.isRecycled } ?: return@drawBehind
                    val bounds = snap.subjectBounds ?: return@drawBehind
                    drawIntoCanvas { canvas ->
                        srcRect.set(0, 0, subj.width, subj.height)
                        dstRect.set(
                            bounds.left * size.width,
                            bounds.top * size.height,
                            bounds.right * size.width,
                            bounds.bottom * size.height,
                        )
                        bmpPaint.alpha = (alpha * 255f).toInt().coerceIn(0, 255)
                        canvas.nativeCanvas.drawBitmap(subj, srcRect, dstRect, bmpPaint)
                        bmpPaint.alpha = 255
                    }
                },
        )
    }
}

private fun formatIos27CoverSheetDate(): String {
    val locale = Locale.getDefault()
    val today = LocalDate.now()
    val pattern =
        runCatching { DateFormat.getBestDateTimePattern(locale, "EEE MMM d") }
            .getOrNull()
            ?.takeIf { it.isNotBlank() }
            ?: "EEE MMM d"
    val formatted =
        runCatching { DateTimeFormatter.ofPattern(pattern, locale).format(today) }
            .getOrElse { DateTimeFormatter.ofPattern("EEE MMM d", locale).format(today) }
    return formatted.replace(",", "").replace(Regex("\\s{2,}"), " ").trim()
}
