/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.yasvara.volume

import android.app.NotificationManager
import android.graphics.Rect
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.HapticFeedbackConstants
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitVerticalTouchSlopOrCancellation
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.VolumeOff
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.Alarm
import androidx.compose.material.icons.rounded.Bedtime
import androidx.compose.material.icons.rounded.BluetoothAudio
import androidx.compose.material.icons.rounded.Call
import androidx.compose.material.icons.rounded.MoreHoriz
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.NotificationsActive
import androidx.compose.material.icons.rounded.NotificationsOff
import androidx.compose.material.icons.rounded.Vibration
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect as ComposeRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.android.systemui.plugins.VolumeDialogController
import com.android.systemui.yasvara.qs.LocalYasBlurRegionCollector
import com.android.systemui.yasvara.qs.hyperos4.volumeIconFor
import com.android.systemui.yasvara.qs.YasBlurRegionHost
import com.android.systemui.yasvara.qs.yasGlassRegion
import com.android.systemui.yasvara.skin.DEFAULT_HYPEROS4_TOKENS
import com.android.systemui.yasvara.skin.LocalYasSkinTokens
import com.android.systemui.yasvara.skin.YasVolumeRenderer
import com.android.systemui.yasvara.theme.YasKacaState
import javax.inject.Inject
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Lazy-bound 1:1 HyperOS 4 Volume Dialog renderer (zero-relayout fixed MATCH_PARENT host). */
class HyperOs4VolumeRenderer @Inject constructor() : YasVolumeRenderer {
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
        CompositionLocalProvider(LocalYasSkinTokens provides DEFAULT_HYPEROS4_TOKENS) {
            HyperOs4VolumeDialogScreen(
                controller = controller,
                visible = visible,
                onLeft = onLeft,
                onUserInteraction = onUserInteraction,
                onDismissRequest = onDismissRequest,
                onTouchableBoundsChanged = onTouchableBoundsChanged,
                modifier = modifier,
            )
        }
    }
}

@Immutable
data class VolumeStreamSnapshot(
    val stream: Int,
    val level: Int,
    val min: Int,
    val max: Int,
    val muted: Boolean,
    val routedToBluetooth: Boolean = false,
) {
    val fraction: Float
        get() {
            val span = (max - min).coerceAtLeast(1)
            return ((level - min).toFloat() / span.toFloat()).coerceIn(0f, 1f)
        }
}

@Immutable
private data class HyperVolumeDialogSnapshot(
    val activeStream: Int = AudioManager.STREAM_MUSIC,
    val music: VolumeStreamSnapshot = VolumeStreamSnapshot(AudioManager.STREAM_MUSIC, 7, 0, 15, false),
    val ring: VolumeStreamSnapshot = VolumeStreamSnapshot(AudioManager.STREAM_RING, 4, 0, 7, false),
    val alarm: VolumeStreamSnapshot = VolumeStreamSnapshot(AudioManager.STREAM_ALARM, 5, 0, 7, false),
    val call: VolumeStreamSnapshot? = null,
    val ringerMode: Int = AudioManager.RINGER_MODE_NORMAL,
    val zenMode: Int = Settings.Global.ZEN_MODE_OFF,
) {
    val primaryStream: VolumeStreamSnapshot
        get() =
            when (activeStream) {
                AudioManager.STREAM_RING -> ring
                AudioManager.STREAM_ALARM -> alarm
                AudioManager.STREAM_VOICE_CALL -> call ?: music
                else -> music
            }
}

private object HyperVolTokens {
    // Clean-room metrics from OS4.0.4.0.XOLCNXM (`deep-re-gestures-dialogs-templates.md`)
    val ColumnWidth = 58.dp
    val ColumnHeight = 172.dp
    val ColumnHeightExpanded = 170.dp
    val ColumnCornerCollapsed = 18.dp
    val ColumnCornerExpanded = 20.dp
    val PanelCorner = 32.dp
    val ExpandPillWidth = 58.dp
    val ExpandPillHeight = 41.dp
    val SidePillWidth = 54.dp
    val SidePillHeight = 36.dp
    val RowButtonSize = 56.dp
    val IconSize = 26.dp

    const val TimeoutCollapsedMs = 2000L
    const val TimeoutExpandedMs = 5000L
    const val OverscrollFriction = 5.0f

    val AccentBlue = Color(0xFF2672FF)
    val AccentRing = Color(0xFF2672FF)
    val AccentAlarm = Color(0xFF2672FF)
    val AccentMuted = Color(0xFFFF4F3F)
    val AccentDnd = Color(0xFF7767F9)

    val TrackGlass = Color(0x36000000)
    val TrackSolid = Color(0xCC1C2028)
    val FillWhite = Color(0xF5FFFFFF)
    val PanelGlass = Color(0x4012151C)
    val PanelSolid = Color(0xEB151820)
    val RowSurface = Color(0x30000000)
    val Border = Color(0x52FFFFFF)
    val ActiveBorder = Color(0x88FFFFFF)

    // Exact HyperOS 4 Folme spring equivalents:
    // Fill: (0.9, 0.2) -> k=987, EnterX: (0.95, 0.25) -> k=631.7, EnterScale: (0.95, 0.15) -> k=1754.6
    val FillSpring = spring<Float>(dampingRatio = 0.9f, stiffness = 987f)
    val EnterXSpring = spring<Float>(dampingRatio = 0.95f, stiffness = 631.7f)
    val ExitXSpring = spring<Float>(dampingRatio = 0.95f, stiffness = 438.6f)
    val EnterScaleSpring = spring<Float>(dampingRatio = 0.95f, stiffness = 1754.6f)
    val ExpandSpring = spring<Float>(dampingRatio = 0.82f, stiffness = 246.7f)
    val CollapseSpring = spring<Float>(dampingRatio = 0.90f, stiffness = 438.6f)
}

private val TIMER_PRESETS = listOf("Slide to set timer", "30 min", "1 hour", "2 hours", "8 hours")

@Composable
fun HyperOs4VolumeDialogScreen(
    controller: VolumeDialogController,
    visible: Boolean,
    onLeft: Boolean,
    onUserInteraction: () -> Unit,
    onDismissRequest: () -> Unit,
    onTouchableBoundsChanged: (Rect?) -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()
    val mainHandler = remember { Handler(Looper.getMainLooper()) }
    var snapshot by remember { mutableStateOf(HyperVolumeDialogSnapshot()) }
    var expanded by remember { mutableStateOf(false) }
    var collapsedCapsuleBounds by remember { mutableStateOf<ComposeRect?>(null) }
    var silentTimerIdx by remember { mutableIntStateOf(0) }
    var dndTimerIdx by remember { mutableIntStateOf(0) }
    var interactionNonce by remember { mutableIntStateOf(0) }

    fun notifyInteraction() {
        interactionNonce++
        onUserInteraction()
    }

    // True capsule -> centered sheet Folme morph (`VolumeExpandCollapsedAnimator`):
    // SIZE spring(0.82, 0.40) -> k=246.7; POS spring(0.90, 0.30) -> k=438.6
    val expandSizeProgress = remember { Animatable(0f) }
    val expandPosProgress = remember { Animatable(0f) }
    val slideProgress = remember { Animatable(0f) }
    val scaleProgress = remember { Animatable(0.84f) }
    val silentBtnProgress = remember { Animatable(0f) }
    val dndBtnProgress = remember { Animatable(0f) }

    val notificationManager = remember(context) {
        context.getSystemService(NotificationManager::class.java)
    }

    DisposableEffect(controller) {
        val callback =
            object : VolumeDialogController.Callbacks {
                override fun onStateChanged(state: VolumeDialogController.State?) {
                    if (state != null) {
                        snapshot = state.toSnapshot()
                    }
                }

                override fun onShowRequested(
                    reason: Int,
                    keyguardLocked: Boolean,
                    lockTaskModeState: Int,
                ) {}

                override fun onDismissRequested(reason: Int) {}
                override fun onLayoutDirectionChanged(layoutDirection: Int) {}
                override fun onConfigurationChanged() {}
                override fun onShowVibrateHint() {}
                override fun onShowSilentHint() {}
                override fun onScreenOff() {}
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
                    notifyInteraction()
                    scope.launch {
                        scaleProgress.snapTo(1.045f)
                        scaleProgress.animateTo(1f, HyperVolTokens.EnterScaleSpring)
                    }
                }
            }
        controller.addCallback(callback, mainHandler)
        controller.getState()
        onDispose { controller.removeCallback(callback) }
    }

    // Zero-relayout Folme entrance/exit + staggered bottom pills (30ms / 50ms)

    LaunchedEffect(visible) {
        if (visible) {
            launch { slideProgress.animateTo(1f, HyperVolTokens.EnterXSpring) }
            launch { scaleProgress.animateTo(1f, HyperVolTokens.EnterScaleSpring) }
            launch {
                delay(30L)
                silentBtnProgress.animateTo(1f, HyperVolTokens.EnterXSpring)
            }
            launch {
                delay(50L)
                dndBtnProgress.animateTo(1f, HyperVolTokens.EnterXSpring)
            }
        } else {
            expanded = false
            launch { expandSizeProgress.snapTo(0f) }
            launch { expandPosProgress.snapTo(0f) }
            launch { slideProgress.animateTo(0f, HyperVolTokens.ExitXSpring) }
            launch { scaleProgress.animateTo(0.86f, HyperVolTokens.ExitXSpring) }
            launch { silentBtnProgress.animateTo(0f, HyperVolTokens.ExitXSpring) }
            launch { dndBtnProgress.animateTo(0f, HyperVolTokens.ExitXSpring) }
        }
    }

    // Drive capsule -> centered sheet Folme morph when `expanded` toggles.
    LaunchedEffect(expanded) {
        if (expanded) {
            onTouchableBoundsChanged(null)
            launch { expandSizeProgress.animateTo(1f, HyperVolTokens.ExpandSpring) }
            launch { expandPosProgress.animateTo(1f, HyperVolTokens.CollapseSpring) }
        } else {
            launch { expandSizeProgress.animateTo(0f, HyperVolTokens.CollapseSpring) }
            launch { expandPosProgress.animateTo(0f, HyperVolTokens.CollapseSpring) }
        }
    }

    // Exact HyperOS 4 timeout alignment: 2000ms collapsed, 5000ms expanded.
    LaunchedEffect(visible, expanded, interactionNonce) {
        if (!visible) return@LaunchedEffect
        val timeoutMs =
            if (expanded) HyperVolTokens.TimeoutExpandedMs else HyperVolTokens.TimeoutCollapsedMs
        if (expanded) {
            delay(2500L)
            onUserInteraction()
            delay(timeoutMs - 2500L)
        } else {
            delay(timeoutMs)
        }
        onDismissRequest()
    }

    val isGlass = YasKacaState.isGlassSurface
    val standaloneRadiusPx = with(density) { 44.dp.roundToPx() }
    val slideOffsetPx = with(density) { 94.dp.toPx() } * if (onLeft) -1f else 1f

    fun setStreamFraction(stream: VolumeStreamSnapshot, fraction: Float) {
        val level =
            (stream.min + (stream.max - stream.min) * fraction.coerceIn(0f, 1f))
                .roundToInt()
                .coerceIn(stream.min, stream.max)
        controller.setActiveStream(stream.stream, false)
        controller.setStreamVolume(stream.stream, level, false)
        notifyInteraction()
    }

    fun toggleSilentMode() {
        val next =
            if (snapshot.ringerMode == AudioManager.RINGER_MODE_SILENT) {
                AudioManager.RINGER_MODE_NORMAL
            } else {
                AudioManager.RINGER_MODE_SILENT
            }
        controller.setRingerMode(next, false)
        if (next == AudioManager.RINGER_MODE_NORMAL) silentTimerIdx = 0
        notifyInteraction()
    }

    fun toggleDndMode() {
        val isDnd = snapshot.zenMode != Settings.Global.ZEN_MODE_OFF
        val target =
            if (isDnd) {
                NotificationManager.INTERRUPTION_FILTER_ALL
            } else {
                NotificationManager.INTERRUPTION_FILTER_PRIORITY
            }
        runCatching { notificationManager?.setInterruptionFilter(target) }
        val newZen = if (isDnd) Settings.Global.ZEN_MODE_OFF else Settings.Global.ZEN_MODE_IMPORTANT_INTERRUPTIONS
        snapshot = snapshot.copy(zenMode = newZen)
        if (isDnd) dndTimerIdx = 0
        notifyInteraction()
    }

    YasBlurRegionHost(
        enabled = isGlass,
        visible = { slideProgress.value > 0.02f },
        hostAlpha = { slideProgress.value },
        standaloneRadiusPx = standaloneRadiusPx,
    ) {
        val hasGlass = LocalYasBlurRegionCollector.current != null

        Box(
            modifier =
                modifier
                    .fillMaxSize()
                    .then(
                        if (expanded) {
                            Modifier.clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null,
                                onClick = {
                                    scope.launch {
                                        launch {
                                            expandSizeProgress.animateTo(
                                                0f,
                                                HyperVolTokens.CollapseSpring,
                                            )
                                        }
                                        expandPosProgress.animateTo(
                                            0f,
                                            HyperVolTokens.CollapseSpring,
                                        )
                                        expanded = false
                                        onDismissRequest()
                                    }
                                },
                            )
                        } else {
                            Modifier
                        }
                    )
        ) {
            // Zero-recomposition expanded backdrop scrim driven purely in graphicsLayer.
            Box(
                modifier =
                    Modifier.fillMaxSize()
                        .graphicsLayer {
                            alpha = (expandPosProgress.value * 0.28f).coerceIn(0f, 0.28f)
                        }
                        .background(Color.Black)
            )
            if (!expanded) {
                // Un-translated outer anchor computes steady-state touchable Rect ONCE (0 relayouts
                // during 120 Hz Folme slide/scale animation!).
                Box(
                    modifier =
                        Modifier.align(if (onLeft) Alignment.CenterStart else Alignment.CenterEnd)
                            .padding(horizontal = 14.dp)
                            .onGloballyPositioned { coords ->
                                if (!expanded) {
                                    val b = coords.boundsInWindow()
                                    if (b.width > 1f && b.height > 1f) {
                                        onTouchableBoundsChanged(
                                            Rect(
                                                b.left.toInt() - 12,
                                                b.top.toInt() - 12,
                                                b.right.toInt() + 12,
                                                b.bottom.toInt() + 12,
                                            )
                                        )
                                    }
                                }
                            }
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                        modifier =
                            Modifier.graphicsLayer {
                                alpha = slideProgress.value.coerceIn(0f, 1f)
                                translationX = (1f - slideProgress.value) * slideOffsetPx
                                val s = scaleProgress.value.coerceIn(0.8f, 1.05f)
                                scaleX = s
                                scaleY = s
                            },
                    ) {
                        // Top "..." Expand pill (`58×41dp`, expands inline)
                        VolumeGlassPillButton(
                            icon = Icons.Rounded.MoreHoriz,
                            contentDescription = "Expand volume panel",
                            width = HyperVolTokens.ExpandPillWidth,
                            height = HyperVolTokens.ExpandPillHeight,
                            tint = Color.White,
                            active = false,
                            hasGlass = hasGlass,
                            onClick = {
                                expanded = true
                                notifyInteraction()
                            },
                        )

                        // Active stream frosted vertical capsule (`58×172dp`, `r=18dp` collapsed)
                        val primary = snapshot.primaryStream
                        HyperVolumeCapsuleSlider(
                            stream = primary,
                            width = HyperVolTokens.ColumnWidth,
                            height = HyperVolTokens.ColumnHeight,
                            cornerRadius = HyperVolTokens.ColumnCornerCollapsed,
                            hasGlass = hasGlass,
                            onFractionChange = { f -> setStreamFraction(primary, f) },
                            onInteraction = ::notifyInteraction,
                            modifier =
                                Modifier.onGloballyPositioned { coords ->
                                    if (!expanded && coords.size.width > 0 && coords.size.height > 0) {
                                        collapsedCapsuleBounds = coords.boundsInRoot()
                                    }
                                },
                        )

                        // Stacked Silent pill (`54×36dp`, 30ms staggered Folme enter)
                        val isSilent = snapshot.ringerMode == AudioManager.RINGER_MODE_SILENT
                        val isVibrate = snapshot.ringerMode == AudioManager.RINGER_MODE_VIBRATE
                        VolumeGlassPillButton(
                            icon =
                                when {
                                    isSilent -> Icons.Rounded.NotificationsOff
                                    isVibrate -> Icons.Rounded.Vibration
                                    else -> Icons.Rounded.NotificationsActive
                                },
                            contentDescription = "Silent mode",
                            width = HyperVolTokens.SidePillWidth,
                            height = HyperVolTokens.SidePillHeight,
                            tint = if (isSilent) HyperVolTokens.AccentMuted else Color.White,
                            active = isSilent,
                            hasGlass = hasGlass,
                            onClick = { toggleSilentMode() },
                            modifier =
                                Modifier.graphicsLayer {
                                    val p = silentBtnProgress.value.coerceIn(0f, 1f)
                                    alpha = p
                                    translationX = (1f - p) * slideOffsetPx * 0.45f
                                },
                        )

                        // Stacked DND pill (`54×36dp`, 50ms staggered Folme enter)
                        val isDnd = snapshot.zenMode != Settings.Global.ZEN_MODE_OFF
                        VolumeGlassPillButton(
                            icon = Icons.Rounded.Bedtime,
                            contentDescription = "Do Not Disturb",
                            width = HyperVolTokens.SidePillWidth,
                            height = HyperVolTokens.SidePillHeight,
                            tint = if (isDnd) HyperVolTokens.AccentDnd else Color.White,
                            active = isDnd,
                            hasGlass = hasGlass,
                            onClick = { toggleDndMode() },
                            modifier =
                                Modifier.graphicsLayer {
                                    val p = dndBtnProgress.value.coerceIn(0f, 1f)
                                    alpha = p
                                    translationX = (1f - p) * slideOffsetPx * 0.45f
                                },
                        )
                    }
                }
            } else {
                // Expanded 1:1 HyperOS 4 Sheet (centered, 252dp/306dp, r=32dp — Photo 3 right!)
                val streams =
                    buildList {
                        add(snapshot.music)
                        add(snapshot.ring)
                        add(snapshot.alarm)
                        if (snapshot.activeStream == AudioManager.STREAM_VOICE_CALL &&
                            snapshot.call != null
                        ) {
                            add(snapshot.call!!)
                        }
                    }
                Box(
                    modifier =
                        Modifier.align(Alignment.Center)
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null,
                                onClick = {},
                            )
                ) {
                    HyperOs4VolumeExpandedSheet(
                        streams = streams,
                        isSilent = snapshot.ringerMode == AudioManager.RINGER_MODE_SILENT,
                        isDnd = snapshot.zenMode != Settings.Global.ZEN_MODE_OFF,
                        silentTimerIdx = silentTimerIdx,
                        dndTimerIdx = dndTimerIdx,
                        hasGlass = hasGlass,
                        expandProgress = { expandSizeProgress.value },
                        posProgress = { expandPosProgress.value },
                        sourceSliderBounds = collapsedCapsuleBounds,
                        onStreamChange = { st, f -> setStreamFraction(st, f) },
                        onToggleSilent = { toggleSilentMode() },
                        onSilentTimerChange = { idx ->
                            silentTimerIdx = idx
                            if (idx > 0 && snapshot.ringerMode != AudioManager.RINGER_MODE_SILENT) {
                                controller.setRingerMode(AudioManager.RINGER_MODE_SILENT, false)
                            } else if (idx == 0 && snapshot.ringerMode == AudioManager.RINGER_MODE_SILENT) {
                                controller.setRingerMode(AudioManager.RINGER_MODE_NORMAL, false)
                            }
                            notifyInteraction()
                        },
                        onToggleDnd = { toggleDndMode() },
                        onDndTimerChange = { idx ->
                            dndTimerIdx = idx
                            val target =
                                if (idx > 0) NotificationManager.INTERRUPTION_FILTER_PRIORITY
                                else NotificationManager.INTERRUPTION_FILTER_ALL
                            runCatching { notificationManager?.setInterruptionFilter(target) }
                            snapshot =
                                snapshot.copy(
                                    zenMode =
                                        if (idx > 0) Settings.Global.ZEN_MODE_IMPORTANT_INTERRUPTIONS
                                        else Settings.Global.ZEN_MODE_OFF
                                )
                            notifyInteraction()
                        },
                        onInteraction = ::notifyInteraction,
                    )
                }
            }
        }
    }
}

/**
 * 1:1 HyperOS 4 Expanded Volume Sheet (`258dp` 3-stream / `306dp` 4-stream, `r=32dp` in VolumeDialog,
 * or `328x403dp`, `76/60x195dp`, `r=36dp` in Control Center Volume Secondary Sheet).
 * Shared between VolumeDialog expanded state AND Control Center Volume Secondary Panel!
 */
@Composable
fun HyperOs4VolumeExpandedSheet(
    streams: List<VolumeStreamSnapshot>,
    isSilent: Boolean,
    isDnd: Boolean,
    silentTimerIdx: Int,
    dndTimerIdx: Int,
    hasGlass: Boolean,
    onStreamChange: (VolumeStreamSnapshot, Float) -> Unit,
    onToggleSilent: () -> Unit,
    onSilentTimerChange: (Int) -> Unit,
    onToggleDnd: () -> Unit,
    onDndTimerChange: (Int) -> Unit,
    onInteraction: () -> Unit,
    expandProgress: () -> Float = { 1f },
    posProgress: () -> Float = expandProgress,
    sourceSliderBounds: androidx.compose.ui.geometry.Rect? = null,
    fromControlCenter: Boolean = false,
    modifier: Modifier = Modifier,
    sheetWidth: Dp? = null,
    sheetHeight: Dp? = null,
    columnWidth: Dp? = null,
    columnHeight: Dp = HyperVolTokens.ColumnHeightExpanded,
    panelCorner: Dp = HyperVolTokens.PanelCorner,
    panelFallbackBg: Color = HyperVolTokens.PanelSolid,
) {
    val resolvedSheetWidth = sheetWidth ?: if (streams.size >= 4) 306.dp else 258.dp
    val resolvedColWidth = columnWidth ?: if (streams.size >= 4) 58.dp else 66.dp
    val panelShape = RoundedCornerShape(panelCorner)
    val panelBg = if (hasGlass) HyperVolTokens.PanelGlass else panelFallbackBg
    var sheetBounds by remember { mutableStateOf<androidx.compose.ui.geometry.Rect?>(null) }
    var col0Bounds by remember { mutableStateOf<androidx.compose.ui.geometry.Rect?>(null) }

    Box(
        modifier =
            modifier
                .width(resolvedSheetWidth)
                .then(if (sheetHeight != null) Modifier.height(sheetHeight) else Modifier)
                .onGloballyPositioned { coords ->
                    if (sheetBounds == null && coords.size.width > 0 && coords.size.height > 0) {
                        sheetBounds = coords.boundsInRoot()
                    }
                }
    ) {
        // Sheet glass backdrop morphs smoothly from sourceSliderBounds -> full sheet bounds
        // WITHOUT squashing Column 0 (exact HyperOS 4 `VolumePanelAnimator` geometry!).
        Box(
            modifier =
                Modifier.matchParentSize()
                    .graphicsLayer {
                        val rawSp = expandProgress()
                        val rawPp = posProgress()
                        val sp = if (rawSp.isFinite()) rawSp.coerceIn(0f, 1.08f) else 0f
                        val pp = if (rawPp.isFinite()) rawPp.coerceIn(0f, 1f) else 0f
                        val from = sourceSliderBounds
                        val to = sheetBounds
                        if (from != null && to == null) {
                            alpha = 0f
                            return@graphicsLayer
                        }
                        if (from != null && to != null && to.width > 1f && to.height > 1f) {
                            val sx = (from.width / to.width).coerceIn(0.22f, 1f)
                            val sy = (from.height / to.height).coerceIn(0.32f, 1f)
                            scaleX = sx + (1f - sx) * sp
                            scaleY = sy + (1f - sy) * sp
                            translationX = (from.center.x - to.center.x) * (1f - pp)
                            translationY = (from.center.y - to.center.y) * (1f - pp)
                            alpha = ((sp - 0.12f) / 0.88f).coerceIn(0f, 1f)
                        }
                    }
                    .yasGlassRegion(cornerRadius = panelCorner)
                    .clip(panelShape)
                    .background(panelBg)
                    .border(1.dp, HyperVolTokens.Border, panelShape)
        )

        Column(
            modifier =
                Modifier.fillMaxWidth()
                    .then(if (sheetHeight != null) Modifier.height(sheetHeight) else Modifier)
                    .padding(horizontal = 18.dp, vertical = 20.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement =
                if (sheetHeight != null) Arrangement.SpaceBetween else Arrangement.spacedBy(12.dp),
        ) {
            // Multi-stream vertical frosted capsules (Media, Ring, Alarm, [Call]):
            // Exact HyperOS 4 `VolumePanelAnimator`:
            // - Col 0 physically morphs directly from `sourceSliderBounds` at alpha=1.0!
            // - Col 1/2/3 emerge horizontally out from behind Col 0 at node = 0.30, 0.50, 0.60!
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement =
                    if (streams.size >= 4) Arrangement.SpaceBetween
                    else Arrangement.spacedBy(14.dp, Alignment.CenterHorizontally),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                streams.forEachIndexed { idx, st ->
                    val node =
                        when (idx) {
                            0 -> 0f
                            1 -> 0.30f
                            2 -> 0.50f
                            else -> (0.60f + (idx - 3) * 0.10f).coerceAtMost(0.80f)
                        }
                    HyperVolumeCapsuleSlider(
                        stream = st,
                        width = resolvedColWidth,
                        height = columnHeight,
                        cornerRadius = HyperVolTokens.ColumnCornerExpanded,
                        hasGlass = hasGlass,
                        tintFlipThreshold = if (idx == 0) 0.12f else 0.22f,
                        iconScaleProvider =
                            if (idx == 0) {
                                {
                                    val rawSp = expandProgress()
                                    val sp = if (rawSp.isFinite()) rawSp.coerceIn(0f, 1.08f) else 1f
                                    val targetIconMult =
                                        if (fromControlCenter) {
                                            val p = sp.coerceIn(0f, 1f)
                                            (34f / 26f) + (1f - 34f / 26f) * p
                                        } else {
                                            1f
                                        }
                                    val from = sourceSliderBounds
                                    val to = col0Bounds
                                    if (from != null && to != null && to.width > 1f && to.height > 1f) {
                                        val sx = (from.width / to.width).coerceIn(0.40f, 1.40f)
                                        val sy = (from.height / to.height).coerceIn(0.40f, 1.40f)
                                        val curSx = (sx + (1f - sx) * sp).coerceAtLeast(0.25f)
                                        val curSy = (sy + (1f - sy) * sp).coerceAtLeast(0.25f)
                                        Pair(targetIconMult / curSx, targetIconMult / curSy)
                                    } else {
                                        val rebound = (0.94f + 0.06f * sp.coerceIn(0f, 1f)).coerceAtLeast(0.25f)
                                        Pair(targetIconMult / rebound, targetIconMult / rebound)
                                    }
                                }
                            } else {
                                null
                            },
                        onFractionChange = { f -> onStreamChange(st, f) },
                        onInteraction = onInteraction,
                        modifier =
                            Modifier.then(
                                    if (idx == 0) {
                                        Modifier.onGloballyPositioned { coords ->
                                            if (col0Bounds == null &&
                                                coords.size.width > 0 &&
                                                coords.size.height > 0
                                            ) {
                                                col0Bounds = coords.boundsInRoot()
                                            }
                                        }
                                    } else {
                                        Modifier
                                    }
                                )
                                .graphicsLayer {
                                    val rawSp = expandProgress()
                                    val sp = if (rawSp.isFinite()) rawSp.coerceIn(0f, 1.08f) else 1f
                                    val rawPp = posProgress()
                                    val pp = if (rawPp.isFinite()) rawPp.coerceIn(0f, 1f) else 1f
                                    if (idx == 0) {
                                        val from = sourceSliderBounds
                                        val to = col0Bounds
                                        if (from != null && to == null) {
                                            alpha = 0f
                                            return@graphicsLayer
                                        }
                                        if (from != null && to != null && to.width > 1f && to.height > 1f) {
                                            val sx = (from.width / to.width).coerceIn(0.40f, 1.40f)
                                            val sy = (from.height / to.height).coerceIn(0.40f, 1.40f)
                                            val curSx = sx + (1f - sx) * sp
                                            val curSy = sy + (1f - sy) * sp
                                            val tx = (from.center.x - to.center.x) * (1f - pp)
                                            val ty = (from.center.y - to.center.y) * (1f - pp)
                                            scaleX = if (curSx.isFinite()) curSx else 1f
                                            scaleY = if (curSy.isFinite()) curSy else 1f
                                            translationX = if (tx.isFinite()) tx else 0f
                                            translationY = if (ty.isFinite()) ty else 0f
                                        } else {
                                            val rebound = 0.94f + 0.06f * sp.coerceIn(0f, 1f)
                                            val safeRebound = if (rebound.isFinite()) rebound else 1f
                                            scaleX = safeRebound
                                            scaleY = safeRebound
                                        }
                                    } else {
                                        val p = sp.coerceIn(0f, 1f)
                                        val a = ((p - node) / (1f - node)).coerceIn(0f, 1f)
                                        alpha = a
                                        val s = 0.60f + 0.40f * a
                                        scaleX = s
                                        scaleY = s
                                        translationX =
                                            -idx * (resolvedColWidth + 14.dp).toPx() * (1f - a) * 0.55f
                                    }
                                },
                    )
                }
            }

            // Row 1: Silent button (`56dp` circle) + "Slide to set timer" pill (`56dp` tall, `r=18dp`)
            HyperTimerToggleRow(
                icon =
                    if (isSilent) Icons.Rounded.NotificationsOff
                    else Icons.Rounded.NotificationsActive,
                contentDescription = "Silent mode",
                active = isSilent,
                activeTint = HyperVolTokens.AccentMuted,
                timerIndex = silentTimerIdx,
                onToggle = onToggleSilent,
                onTimerIndexChange = onSilentTimerChange,
                modifier =
                    Modifier.graphicsLayer {
                        val a = ((expandProgress() - 0.18f) * 1.22f).coerceIn(0f, 1f)
                        alpha = a
                        scaleY = 0.85f + 0.15f * a
                    },
            )

            // Row 2: DND Moon button (`56dp` circle) + "Slide to set timer" pill (`56dp` tall, `r=18dp`)
            HyperTimerToggleRow(
                icon = Icons.Rounded.Bedtime,
                contentDescription = "Do Not Disturb",
                active = isDnd,
                activeTint = HyperVolTokens.AccentDnd,
                timerIndex = dndTimerIdx,
                onToggle = onToggleDnd,
                onTimerIndexChange = onDndTimerChange,
                modifier =
                    Modifier.graphicsLayer {
                        val a = ((expandProgress() - 0.28f) * 1.38f).coerceIn(0f, 1f)
                        alpha = a
                        scaleY = 0.85f + 0.15f * a
                    },
            )
        }
    }
}

@Composable
private fun HyperTimerToggleRow(
    icon: ImageVector,
    contentDescription: String,
    active: Boolean,
    activeTint: Color,
    timerIndex: Int,
    onToggle: () -> Unit,
    onTimerIndexChange: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val haptic = LocalHapticFeedback.current
    val pillShape = RoundedCornerShape(18.dp)
    var dragAccum by remember { mutableFloatStateOf(0f) }

    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier =
                Modifier.size(HyperVolTokens.RowButtonSize)
                    .clip(CircleShape)
                    .background(if (active) HyperVolTokens.FillWhite else HyperVolTokens.RowSurface)
                    .border(
                        0.75.dp,
                        if (active) HyperVolTokens.ActiveBorder else HyperVolTokens.Border,
                        CircleShape,
                    )
                    .clickable {
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onToggle()
                    },
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = contentDescription,
                tint = if (active) activeTint else Color.White,
                modifier = Modifier.size(24.dp),
            )
        }

        // Scrubbable / tappable "Slide to set timer" segmented pill
        val progress = timerIndex.toFloat() / (TIMER_PRESETS.size - 1).toFloat()
        Box(
            modifier =
                Modifier.weight(1f)
                    .height(HyperVolTokens.RowButtonSize)
                    .clip(pillShape)
                    .background(HyperVolTokens.RowSurface)
                    .border(0.75.dp, HyperVolTokens.Border, pillShape)
                    .clickable {
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onTimerIndexChange((timerIndex + 1) % TIMER_PRESETS.size)
                    }
                    .pointerInput(timerIndex) {
                        detectHorizontalDragGestures(
                            onDragStart = { dragAccum = 0f },
                            onHorizontalDrag = { change, dragAmount ->
                                change.consume()
                                dragAccum += dragAmount
                                val stepPx = 42.dp.toPx()
                                if (abs(dragAccum) >= stepPx) {
                                    val delta = if (dragAccum > 0f) 1 else -1
                                    dragAccum = 0f
                                    val next = (timerIndex + delta).coerceIn(0, TIMER_PRESETS.lastIndex)
                                    if (next != timerIndex) {
                                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        onTimerIndexChange(next)
                                    }
                                }
                            },
                        )
                    },
            contentAlignment = Alignment.Center,
        ) {
            if (progress > 0f) {
                Canvas(modifier = Modifier.fillMaxSize()) {
                    drawRect(
                        color = Color(0x45FFFFFF),
                        size = Size(size.width * progress, size.height),
                    )
                }
            }
            Text(
                text = TIMER_PRESETS[timerIndex.coerceIn(0, TIMER_PRESETS.lastIndex)],
                color = if (timerIndex > 0) Color.White else Color(0xCCFFFFFF),
                fontSize = 13.5.sp,
                fontWeight = if (timerIndex > 0) FontWeight.SemiBold else FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun HyperVolumeCapsuleSlider(
    stream: VolumeStreamSnapshot,
    width: Dp,
    height: Dp,
    cornerRadius: Dp,
    hasGlass: Boolean,
    onFractionChange: (Float) -> Unit,
    onInteraction: () -> Unit,
    tintFlipThreshold: Float = 0.22f,
    iconScaleProvider: (() -> Pair<Float, Float>)? = null,
    modifier: Modifier = Modifier,
) {
    val haptic = LocalHapticFeedback.current
    val view = LocalView.current
    val scope = rememberCoroutineScope()
    val shape = RoundedCornerShape(cornerRadius)
    val trackColor = if (hasGlass) HyperVolTokens.TrackGlass else HyperVolTokens.TrackSolid

    var isDragging by remember { mutableStateOf(false) }
    // Folme fill spring (0.9, 0.2 -> k=987f) read strictly in draw phase for 0 recompositions.
    val animatedFill = remember(stream.stream) { Animatable(stream.fraction) }
    val overDragScaleY = remember { Animatable(1f) }
    val overDragOffsetY = remember { Animatable(0f) }

    LaunchedEffect(stream.fraction, isDragging) {
        if (!isDragging) {
            animatedFill.animateTo(stream.fraction.coerceIn(0f, 1f), HyperVolTokens.FillSpring)
        }
    }

    val isBelowIconThreshold by remember(tintFlipThreshold) {
        derivedStateOf { animatedFill.value < tintFlipThreshold }
    }
    val isMutedByFill by remember(stream.muted) {
        derivedStateOf { stream.muted || animatedFill.value <= 0.01f }
    }
    val icon = streamIconFor(stream, isMutedByFill)
    val accent =
        when {
            isMutedByFill -> HyperVolTokens.AccentMuted
            stream.stream == AudioManager.STREAM_RING -> HyperVolTokens.AccentRing
            stream.stream == AudioManager.STREAM_ALARM -> HyperVolTokens.AccentAlarm
            else -> HyperVolTokens.AccentBlue
        }

    Box(
        modifier =
            modifier
                .width(width)
                .height(height)
                .graphicsLayer {
                    scaleY = overDragScaleY.value
                    translationY = overDragOffsetY.value
                }
                .yasGlassRegion(cornerRadius = cornerRadius)
                .clip(shape)
                .background(trackColor)
                .border(1.dp, HyperVolTokens.Border, shape)
                .pointerInput(stream.stream, stream.min, stream.max) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        onInteraction()
                        val hPx = size.height.toFloat().coerceAtLeast(1f)
                        val startFrac = (1f - down.position.y / hPx).coerceIn(0f, 1f)
                        val drag = awaitVerticalTouchSlopOrCancellation(down.id) { change, _ ->
                            change.consume()
                        }
                        if (drag == null) {
                            scope.launch {
                                animatedFill.animateTo(startFrac, HyperVolTokens.FillSpring)
                            }
                            if (startFrac <= 0f || startFrac >= 1f) {
                                view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                            } else {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            }
                            onFractionChange(startFrac)
                            return@awaitEachGesture
                        }
                        isDragging = true
                        var pointerId = drag.id
                        var rawFraction = animatedFill.value
                        var lastStep = (rawFraction.coerceIn(0f, 1f) * 20f).roundToInt()
                        var lastBoundary =
                            when {
                                rawFraction <= 0f -> -1
                                rawFraction >= 1f -> 1
                                else -> 0
                            }
                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == pointerId } ?: break
                            if (!change.pressed) break
                            val dy = change.positionChange().y
                            if (abs(dy) > 0.1f) {
                                change.consume()
                                rawFraction -= dy / hPx
                                val clamped = rawFraction.coerceIn(0f, 1f)
                                scope.launch { animatedFill.snapTo(clamped) }

                                // Subtle min/max boundary tick when hitting 0% or 100%.
                                if (clamped <= 0f && lastBoundary != -1) {
                                    lastBoundary = -1
                                    view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                                } else if (clamped >= 1f && lastBoundary != 1) {
                                    lastBoundary = 1
                                    view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                                } else if (clamped in 0.02f..0.98f) {
                                    lastBoundary = 0
                                }

                                val step = (clamped * 20f).roundToInt()
                                if (step != lastStep) {
                                    lastStep = step
                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    onFractionChange(clamped)
                                }

                                // Overscroll friction (5.0f factor) driven purely in graphicsLayer.
                                if (rawFraction > 1f || rawFraction < 0f) {
                                    val excess = if (rawFraction > 1f) rawFraction - 1f else rawFraction
                                    val damped =
                                        (excess / HyperVolTokens.OverscrollFriction)
                                            .coerceIn(-0.14f, 0.14f)
                                    scope.launch {
                                        overDragScaleY.snapTo(1f + abs(damped) * 0.45f)
                                        overDragOffsetY.snapTo(-damped * hPx * 0.55f)
                                    }
                                } else if (overDragOffsetY.value != 0f || overDragScaleY.value != 1f) {
                                    scope.launch {
                                        overDragScaleY.snapTo(1f)
                                        overDragOffsetY.snapTo(0f)
                                    }
                                }
                            }
                        }
                        isDragging = false
                        onFractionChange(animatedFill.value.coerceIn(0f, 1f))
                        scope.launch {
                            overDragScaleY.animateTo(1f, spring(dampingRatio = 0.72f, stiffness = 420f))
                        }
                        scope.launch {
                            overDragOffsetY.animateTo(0f, spring(dampingRatio = 0.72f, stiffness = 420f))
                        }
                    }
                }
    ) {
        // Pure Draw-phase white bottom-to-top fill (0 recompositions during scrubbing & spring!)
        Canvas(modifier = Modifier.fillMaxSize()) {
            val fillH = size.height * animatedFill.value.coerceIn(0f, 1f)
            if (fillH > 0.5f) {
                drawRect(
                    color = HyperVolTokens.FillWhite,
                    topLeft = Offset(0f, size.height - fillH),
                    size = Size(size.width, fillH),
                )
            }
        }

        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = if (isBelowIconThreshold) Color.White.copy(alpha = 0.9f) else accent,
            modifier =
                Modifier.align(Alignment.BottomCenter)
                    .padding(bottom = 14.dp)
                    .then(
                        if (iconScaleProvider != null) {
                            Modifier.graphicsLayer {
                                val (sx, sy) = iconScaleProvider()
                                scaleX = if (sx.isFinite()) sx.coerceIn(0.2f, 4f) else 1f
                                scaleY = if (sy.isFinite()) sy.coerceIn(0.2f, 4f) else 1f
                                transformOrigin = TransformOrigin(0.5f, 1f)
                            }
                        } else {
                            Modifier
                        }
                    )
                    .size(HyperVolTokens.IconSize),
        )
    }
}

@Composable
private fun VolumeGlassPillButton(
    icon: ImageVector,
    contentDescription: String,
    width: Dp,
    height: Dp,
    tint: Color,
    active: Boolean,
    hasGlass: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(height / 2)
    val bg =
        when {
            active -> HyperVolTokens.FillWhite
            hasGlass -> HyperVolTokens.TrackGlass
            else -> HyperVolTokens.TrackSolid
        }
    Box(
        modifier =
            modifier
                .width(width)
                .height(height)
                .yasGlassRegion(cornerRadius = height / 2)
                .clip(shape)
                .background(bg)
                .border(0.75.dp, if (active) HyperVolTokens.ActiveBorder else HyperVolTokens.Border, shape)
                .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = tint,
            modifier = Modifier.size(20.dp),
        )
    }
}

private fun streamIconFor(stream: VolumeStreamSnapshot, muted: Boolean): ImageVector {
    if (muted) return Icons.AutoMirrored.Rounded.VolumeOff
    return when (stream.stream) {
        AudioManager.STREAM_RING -> Icons.Rounded.NotificationsActive
        AudioManager.STREAM_ALARM -> Icons.Rounded.Alarm
        AudioManager.STREAM_VOICE_CALL -> Icons.Rounded.Call
        else ->
            if (stream.routedToBluetooth) Icons.Rounded.BluetoothAudio
            else volumeIconFor(stream.fraction, muted)
    }
}

private fun VolumeDialogController.State.toSnapshot(): HyperVolumeDialogSnapshot {
    fun readStream(stream: Int, defMax: Int): VolumeStreamSnapshot {
        val s = states.get(stream)
        return VolumeStreamSnapshot(
            stream = stream,
            level = s?.level ?: 0,
            min = s?.levelMin ?: 0,
            max = (s?.levelMax ?: defMax).coerceAtLeast(1),
            muted = s?.muted == true || (s?.level ?: 0) <= (s?.levelMin ?: 0),
            routedToBluetooth = s?.routedToBluetooth == true,
        )
    }
    val callRaw = states.get(AudioManager.STREAM_VOICE_CALL)
    val resolvedActive =
        when (activeStream) {
            AudioManager.STREAM_RING,
            AudioManager.STREAM_ALARM,
            AudioManager.STREAM_VOICE_CALL,
            AudioManager.STREAM_MUSIC -> activeStream
            else -> AudioManager.STREAM_MUSIC
        }
    return HyperVolumeDialogSnapshot(
        activeStream = resolvedActive,
        music = readStream(AudioManager.STREAM_MUSIC, 15),
        ring = readStream(AudioManager.STREAM_RING, 7),
        alarm = readStream(AudioManager.STREAM_ALARM, 7),
        call = callRaw?.let { readStream(AudioManager.STREAM_VOICE_CALL, 7) },
        ringerMode = ringerModeInternal,
        zenMode = zenMode,
    )
}
