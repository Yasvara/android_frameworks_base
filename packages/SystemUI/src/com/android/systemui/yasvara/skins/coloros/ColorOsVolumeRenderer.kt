/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.yasvara.skins.coloros

import android.graphics.Rect
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.SpringSpec
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitVerticalTouchSlopOrCancellation
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.systemGestureExclusion
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.VolumeOff
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.Alarm
import androidx.compose.material.icons.rounded.BluetoothAudio
import androidx.compose.material.icons.rounded.Call
import androidx.compose.material.icons.rounded.MoreHoriz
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect as ComposeRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.android.systemui.plugins.VolumeDialogController
import com.android.systemui.yasvara.qs.LocalYasBlurRegionCollector
import com.android.systemui.yasvara.qs.YasBlurRegionHost
import com.android.systemui.yasvara.qs.yasGlassRegion
import com.android.systemui.yasvara.skin.LocalYasSkinTokens
import com.android.systemui.yasvara.skin.YasVolumeRenderer
import com.android.systemui.yasvara.theme.YasKacaState
import javax.inject.Inject
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Lazy-bound 1:1 ColorOS 16 (`COS_CPH2841`) Volume Dialog renderer (zero-relayout fixed
 * MATCH_PARENT host):
 * - Collapsed: Exact `46×180dp` (`23dp` full-pill radius) MixColor glass capsule + top Ringer +
 *   bottom `...` expand circle, `3000ms` auto-dismiss timeout.
 * - Expanded: Full-screen blurred Aquamorphic overlay with top `"Volume"` emblem, tall `110×260dp`
 *   pill slider, stream selector pills (`Media`, `Ring`, `Alarm`), bottom `Silent mode` circle,
 *   and `5000ms` auto-dismiss timeout.
 * - Zero-recomposition animations: key-press slim/nudge spring (`450ms`, COUI `dampingRatio = 0.9f`,
 *   `response = 0.1f`) and overscroll deform (`top = 18px`, `bottom = 9px`, `width = 4.7px`)
 *   evaluated strictly in `graphicsLayer` and `drawWithContent`.
 */
class ColorOsVolumeRenderer @Inject constructor() : YasVolumeRenderer {
    companion object {
        const val TIMEOUT_COLLAPSED_MS: Long = 3000L
        const val TIMEOUT_EXPANDED_MS: Long = 5000L
    }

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
        CompositionLocalProvider(LocalYasSkinTokens provides COLOROS_TOKENS) {
            ColorOsVolumeDialogScreen(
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

private fun couiSpring(dampingRatio: Float, response: Float): SpringSpec<Float> {
    val omega = (2.0 * PI / response.toDouble()).toFloat()
    return spring(dampingRatio = dampingRatio, stiffness = omega * omega)
}

/**
 * Dual-layer MixColor glass fill + `#D8FFFFFF`/`#C4FFFFFF` specular rim border rendered purely
 * in draw phase (zero recomposition).
 */
private fun Modifier.colorOsMixColorGlass(
    cornerRadius: Dp,
    hasGlass: Boolean,
    activeSurface: Boolean = false,
): Modifier =
    this.drawWithContent {
        val radiusPx = cornerRadius.toPx().coerceAtMost(size.minDimension * 0.5f)
        val cr = CornerRadius(radiusPx, radiusPx)
        // Layer 1: Base translucent MixColor body
        val baseColor =
            when {
                activeSurface -> Color(0xF2FFFFFF)
                hasGlass -> Color(0x361B2230)
                else -> Color(0xCC1C222D)
            }
        drawRoundRect(color = baseColor, cornerRadius = cr)

        // Layer 2: MixColor luminous glass sheen overlay
        if (!activeSurface) {
            drawRoundRect(
                brush =
                    Brush.verticalGradient(
                        0.0f to Color(0x2EFFFFFF),
                        0.45f to Color(0x10FFFFFF),
                        1.0f to Color(0x1CFFFFFF),
                    ),
                cornerRadius = cr,
            )
        }

        drawContent()

        // Specular rim border (#D8FFFFFF top-left catchlight -> #C4FFFFFF bottom-right rim)
        val strokePx = 1.dp.toPx()
        val halfStroke = strokePx * 0.5f
        val rimBrush =
            Brush.linearGradient(
                0.0f to Color(0xD8FFFFFF),
                0.48f to Color(0x3DFFFFFF),
                1.0f to Color(0xC4FFFFFF),
                start = Offset.Zero,
                end = Offset(size.width, size.height),
            )
        drawRoundRect(
            brush = rimBrush,
            topLeft = Offset(halfStroke, halfStroke),
            size = Size((size.width - strokePx).coerceAtLeast(0f), (size.height - strokePx).coerceAtLeast(0f)),
            cornerRadius = CornerRadius((radiusPx - halfStroke).coerceAtLeast(0f)),
            style = Stroke(width = strokePx),
        )
    }

@Immutable
private data class CosStreamState(
    val stream: Int,
    val label: String,
    val level: Int,
    val min: Int,
    val max: Int,
    val muted: Boolean,
    val routedToBt: Boolean = false,
) {
    val fraction: Float
        get() = ((level - min).toFloat() / (max - min).coerceAtLeast(1).toFloat()).coerceIn(0f, 1f)
}

@Immutable
private data class CosVolumeSnapshot(
    val activeStream: Int = AudioManager.STREAM_MUSIC,
    val music: CosStreamState = CosStreamState(AudioManager.STREAM_MUSIC, "Media", 7, 0, 15, false),
    val ring: CosStreamState = CosStreamState(AudioManager.STREAM_RING, "Ring", 4, 0, 7, false),
    val alarm: CosStreamState = CosStreamState(AudioManager.STREAM_ALARM, "Alarm", 5, 0, 7, false),
    val call: CosStreamState? = null,
    val ringerMode: Int = AudioManager.RINGER_MODE_NORMAL,
) {
    fun streamFor(id: Int): CosStreamState =
        when (id) {
            AudioManager.STREAM_RING -> ring
            AudioManager.STREAM_ALARM -> alarm
            AudioManager.STREAM_VOICE_CALL -> call ?: music
            else -> music
        }
}

@Composable
private fun ColorOsVolumeDialogScreen(
    controller: VolumeDialogController,
    visible: Boolean,
    onLeft: Boolean,
    onUserInteraction: () -> Unit,
    onDismissRequest: () -> Unit,
    onTouchableBoundsChanged: (Rect?) -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = LocalYasSkinTokens.current
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()
    val mainHandler = remember { Handler(Looper.getMainLooper()) }

    val currentOnUserInteraction by rememberUpdatedState(onUserInteraction)
    val currentOnDismissRequest by rememberUpdatedState(onDismissRequest)

    var snapshot by remember { mutableStateOf(CosVolumeSnapshot()) }
    var expanded by remember { mutableStateOf(false) }
    var selectedExpandedStream by remember { mutableIntStateOf(AudioManager.STREAM_MUSIC) }
    var isSliderDragging by remember { mutableStateOf(false) }
    var interactionEpoch by remember { mutableIntStateOf(0) }
    var collapsedPillBounds by remember { mutableStateOf<ComposeRect?>(null) }
    var expandedPillBounds by remember { mutableStateOf<ComposeRect?>(null) }

    val appear = remember { Animatable(0f) }
    val scrimAlphaAnim = remember { Animatable(0f) }
    val expandSliderMorph = remember { Animatable(0f) }
    val expandDetailFade = remember { Animatable(0f) }
    // Key-press slim/nudge spring [0f..1f] and overscroll deform [-1f..+1f] (+1 = top, -1 = bottom)
    val keyNudge = remember { Animatable(0f) }
    val keyOverscroll = remember { Animatable(0f) }
    val keyPressSpring = remember { couiSpring(dampingRatio = 0.9f, response = 0.1f) }
    var keyPressJob by remember { mutableStateOf<Job?>(null) }
    var keyOverscrollJob by remember { mutableStateOf<Job?>(null) }

    fun markInteraction() {
        interactionEpoch += 1
        currentOnUserInteraction()
    }

    DisposableEffect(controller) {
        val cb =
            object : VolumeDialogController.Callbacks {
                override fun onStateChanged(state: VolumeDialogController.State?) {
                    if (state != null) {
                        val next = state.toCosSnapshot()
                        snapshot = next
                        if (!expanded) {
                            selectedExpandedStream = next.activeStream
                        }
                    }
                }

                override fun onShowRequested(r: Int, k: Boolean, l: Int) {}
                override fun onDismissRequested(r: Int) {}
                override fun onLayoutDirectionChanged(d: Int) {}
                override fun onConfigurationChanged() {}
                override fun onShowVibrateHint() {}
                override fun onShowSilentHint() {}
                override fun onScreenOff() {}
                override fun onShowSafetyWarning(f: Int) {}
                override fun onAccessibilityModeChanged(s: Boolean?) {}
                override fun onCaptionComponentStateChanged(e: Boolean?, t: Boolean?) {}
                override fun onCaptionEnabledStateChanged(e: Boolean?, c: Boolean?) {}
                override fun onShowCsdWarning(w: Int, d: Int) {}
                override fun onVolumeChangedFromKey() {
                    markInteraction()
                    keyPressJob?.cancel()
                    keyPressJob =
                        scope.launch {
                            keyNudge.animateTo(1f, keyPressSpring)
                            delay(450L)
                            keyNudge.animateTo(0f, keyPressSpring)
                        }
                    val active = snapshot.streamFor(snapshot.activeStream)
                    val boundaryDir =
                        when {
                            active.level >= active.max -> 1f
                            active.level <= active.min -> -1f
                            else -> 0f
                        }
                    if (boundaryDir != 0f) {
                        keyOverscrollJob?.cancel()
                        keyOverscrollJob =
                            scope.launch {
                                keyOverscroll.animateTo(boundaryDir, keyPressSpring)
                                keyOverscroll.animateTo(0f, keyPressSpring)
                            }
                    }
                }
            }
        controller.addCallback(cb, mainHandler)
        controller.getState()
        onDispose { controller.removeCallback(cb) }
    }

    // Timeout alignment: 3000ms collapsed, 5000ms expanded; paused while dragging.
    LaunchedEffect(visible, expanded, interactionEpoch, isSliderDragging) {
        if (!visible) return@LaunchedEffect
        if (isSliderDragging) {
            while (true) {
                delay(1500L)
                currentOnUserInteraction()
            }
        }
        val targetTimeoutMs =
            if (expanded) {
                ColorOsVolumeRenderer.TIMEOUT_EXPANDED_MS
            } else {
                ColorOsVolumeRenderer.TIMEOUT_COLLAPSED_MS
            }
        if (expanded) {
            // Keep host dialog alive past AOSP's 3s default so expanded view honors full 5000ms.
            delay(2500L)
            currentOnUserInteraction()
            delay((targetTimeoutMs - 2500L).coerceAtLeast(0L))
        } else {
            delay(targetTimeoutMs)
        }
        currentOnDismissRequest()
    }

    LaunchedEffect(visible) {
        if (visible) {
            interactionEpoch += 1
            appear.animateTo(1f, spring(dampingRatio = 0.88f, stiffness = 460f))
        } else {
            expanded = false
            launch { expandSliderMorph.snapTo(0f) }
            launch { expandDetailFade.snapTo(0f) }
            launch { scrimAlphaAnim.animateTo(0f, tween(160)) }
            appear.animateTo(0f, tween(160))
        }
    }

    LaunchedEffect(expanded, visible) {
        scrimAlphaAnim.animateTo(
            targetValue = if (expanded && visible) 0.48f else 0f,
            animationSpec = tween(220),
        )
    }

    LaunchedEffect(expanded) {
        if (expanded) {
            onTouchableBoundsChanged(null)
            launch { expandSliderMorph.animateTo(1f, spring(dampingRatio = 0.82f, stiffness = 246.7f)) }
            launch {
                delay(84L)
                expandDetailFade.animateTo(1f, spring(dampingRatio = 0.82f, stiffness = 987.0f))
            }
        } else {
            launch { expandDetailFade.animateTo(0f, spring(dampingRatio = 0.90f, stiffness = 987.0f)) }
            launch { expandSliderMorph.animateTo(0f, spring(dampingRatio = 0.85f, stiffness = 360.0f)) }
        }
    }

    val slideOffsetPx = with(density) { 80.dp.toPx() } * if (onLeft) -1f else 1f
    val standaloneRadiusPx = with(density) { 44.dp.roundToPx() }

    fun setFraction(st: CosStreamState, f: Float) {
        val level = (st.min + (st.max - st.min) * f.coerceIn(0f, 1f)).roundToInt().coerceIn(st.min, st.max)
        controller.setActiveStream(st.stream, false)
        controller.setStreamVolume(st.stream, level, false)
        markInteraction()
    }

    fun toggleSilent() {
        val next =
            if (snapshot.ringerMode == AudioManager.RINGER_MODE_SILENT) {
                AudioManager.RINGER_MODE_NORMAL
            } else {
                AudioManager.RINGER_MODE_SILENT
            }
        controller.setRingerMode(next, false)
        markInteraction()
    }

    fun iconFor(st: CosStreamState): ImageVector =
        when {
            st.muted || st.fraction <= 0.01f -> Icons.AutoMirrored.Rounded.VolumeOff
            st.stream == AudioManager.STREAM_RING -> Icons.Rounded.NotificationsActive
            st.stream == AudioManager.STREAM_ALARM -> Icons.Rounded.Alarm
            st.stream == AudioManager.STREAM_VOICE_CALL -> Icons.Rounded.Call
            st.routedToBt -> Icons.Rounded.BluetoothAudio
            else -> Icons.AutoMirrored.Rounded.VolumeUp
        }

    YasBlurRegionHost(
        enabled = YasKacaState.isGlassSurface,
        visible = { appear.value > 0.02f },
        hostAlpha = { appear.value },
        standaloneRadiusPx = standaloneRadiusPx,
    ) {
        val hasGlass = LocalYasBlurRegionCollector.current != null

        Box(
            modifier =
                modifier
                    .fillMaxSize()
                    .drawBehind {
                        val a = scrimAlphaAnim.value
                        if (a > 0.001f) {
                            drawRect(Color.Black.copy(alpha = a))
                        }
                    }
                    .then(
                        if (expanded) {
                            Modifier.clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null,
                                onClick = {
                                    scope.launch {
                                        launch {
                                            expandDetailFade.animateTo(
                                                0f,
                                                spring(dampingRatio = 0.90f, stiffness = 987.0f),
                                            )
                                        }
                                        expandSliderMorph.animateTo(
                                            0f,
                                            spring(dampingRatio = 0.90f, stiffness = 438.6f),
                                        )
                                        expanded = false
                                        currentOnDismissRequest()
                                    }
                                },
                            )
                        } else {
                            Modifier
                        }
                    )
        ) {
            if (!expanded) {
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
                                alpha = appear.value.coerceIn(0f, 1f)
                                translationX = (1f - appear.value) * slideOffsetPx
                            },
                    ) {
                        val isSilent = snapshot.ringerMode == AudioManager.RINGER_MODE_SILENT
                        val ringerIcon =
                            when (snapshot.ringerMode) {
                                AudioManager.RINGER_MODE_SILENT -> Icons.Rounded.NotificationsOff
                                AudioManager.RINGER_MODE_VIBRATE -> Icons.Rounded.Vibration
                                else -> Icons.Rounded.NotificationsActive
                            }
                        CosCircleBtn(
                            icon = ringerIcon,
                            desc = "Silent mode",
                            active = isSilent,
                            activeTint = tokens.accentRed,
                            hasGlass = hasGlass,
                            onClick = { toggleSilent() },
                        )

                        val primary = snapshot.streamFor(snapshot.activeStream)
                        ColorOsVolumePillSlider(
                            fraction = primary.fraction,
                            icon = iconFor(primary),
                            activeIconTint = tokens.accentBlue,
                            contentDescription = primary.label,
                            cornerRadius = 23.dp,
                            iconSize = 22.dp,
                            isMutedOrInactive = primary.muted,
                            hasGlass = hasGlass,
                            onLeft = onLeft,
                            keyNudgeProvider = { keyNudge.value },
                            keyOverscrollProvider = { keyOverscroll.value },
                            onValueChange = { f -> setFraction(primary, f) },
                            onInteraction = { markInteraction() },
                            onDragActiveChanged = { dragging -> isSliderDragging = dragging },
                            modifier =
                                Modifier.width(46.dp)
                                    .height(180.dp)
                                    .onGloballyPositioned { coords ->
                                        if (!expanded &&
                                            coords.size.width > 0 &&
                                            coords.size.height > 0
                                        ) {
                                            collapsedPillBounds = coords.boundsInRoot()
                                        }
                                    },
                        )

                        CosCircleBtn(
                            icon = Icons.Rounded.MoreHoriz,
                            desc = "Expand volume",
                            active = false,
                            activeTint = Color.White,
                            hasGlass = hasGlass,
                            onClick = {
                                selectedExpandedStream = snapshot.activeStream
                                expanded = true
                                markInteraction()
                            },
                        )
                    }
                }
            } else {
                val current = snapshot.streamFor(selectedExpandedStream)
                val isSilent = snapshot.ringerMode == AudioManager.RINGER_MODE_SILENT
                Column(
                    modifier =
                        Modifier.align(Alignment.Center)
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null,
                                onClick = {},
                            )
                            .padding(horizontal = 24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(22.dp),
                ) {
                    Column(
                        modifier =
                            Modifier.graphicsLayer {
                                val a = expandDetailFade.value.coerceIn(0f, 1f)
                                alpha = a
                                translationY = (1f - a) * 14.dp.toPx()
                            },
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(
                            imageVector = iconFor(current),
                            contentDescription = null,
                            tint = Color.White,
                            modifier = Modifier.size(34.dp),
                        )
                        Text(
                            text = "Volume",
                            color = Color.White,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Medium,
                        )
                    }

                    ColorOsVolumePillSlider(
                        fraction = current.fraction,
                        icon = iconFor(current),
                        activeIconTint = tokens.accentBlue,
                        contentDescription = current.label,
                        cornerRadius = 55.dp,
                        iconSize = 26.dp,
                        isMutedOrInactive = current.muted,
                        hasGlass = hasGlass,
                        onLeft = onLeft,
                        keyNudgeProvider = { keyNudge.value },
                        keyOverscrollProvider = { keyOverscroll.value },
                        onValueChange = { f -> setFraction(current, f) },
                        onInteraction = { markInteraction() },
                        onDragActiveChanged = { dragging -> isSliderDragging = dragging },
                        modifier =
                            Modifier.width(110.dp)
                                .height(260.dp)
                                .onGloballyPositioned { coords ->
                                    if (expandedPillBounds == null &&
                                        coords.size.width > 0 &&
                                        coords.size.height > 0
                                    ) {
                                        expandedPillBounds = coords.boundsInRoot()
                                    }
                                }
                                .graphicsLayer {
                                    val p = expandSliderMorph.value.coerceIn(0f, 1.08f)
                                    val from = collapsedPillBounds
                                    val to = expandedPillBounds
                                    if (from != null &&
                                        to != null &&
                                        to.width > 1f &&
                                        to.height > 1f
                                    ) {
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

                    // Stream selector pills (Media / Ring / Alarm)
                    Row(
                        modifier =
                            Modifier.graphicsLayer {
                                val a = expandDetailFade.value.coerceIn(0f, 1f)
                                alpha = a
                                translationY = (1f - a) * (-12.dp.toPx())
                            },
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        listOf(snapshot.music, snapshot.ring, snapshot.alarm).forEach { st ->
                            val sel = st.stream == selectedExpandedStream
                            val pillShape = RoundedCornerShape(16.dp)
                            Box(
                                modifier =
                                    Modifier.clip(pillShape)
                                        .colorOsMixColorGlass(
                                            cornerRadius = 16.dp,
                                            hasGlass = hasGlass,
                                            activeSurface = sel,
                                        )
                                        .clickable {
                                            selectedExpandedStream = st.stream
                                            markInteraction()
                                        }
                                        .padding(horizontal = 14.dp, vertical = 7.dp)
                            ) {
                                Text(
                                    text = st.label,
                                    color = if (sel) Color(0xFF111111) else Color.White,
                                    fontSize = 12.5.sp,
                                    fontWeight = FontWeight.Medium,
                                )
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(6.dp))

                    // Bottom circular Silent mode button
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Box(
                            modifier =
                                Modifier.size(56.dp)
                                    .yasGlassRegion(cornerRadius = 28.dp)
                                    .clip(CircleShape)
                                    .colorOsMixColorGlass(
                                        cornerRadius = 28.dp,
                                        hasGlass = hasGlass,
                                        activeSurface = isSilent,
                                    )
                                    .clickable { toggleSilent() },
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector =
                                    if (isSilent) Icons.AutoMirrored.Rounded.VolumeOff
                                    else Icons.Rounded.NotificationsActive,
                                contentDescription = "Silent mode",
                                tint = if (isSilent) tokens.accentBlue else Color.White,
                                modifier = Modifier.size(24.dp),
                            )
                        }
                        Text(
                            text = "Silent mode",
                            color = Color.White,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                        )
                        Text(
                            text = if (isSilent) "On" else "Off",
                            color = Color(0x99FFFFFF),
                            fontSize = 11.sp,
                        )
                    }
                }
            }
        }
    }
}

/**
 * Zero-recomposition ColorOS 16 vertical volume pill slider with:
 * - Dual-layer MixColor glass + `#D8FFFFFF`/`#C4FFFFFF` specular rim border.
 * - Key-press slim/nudge spring (`COUISpring(dampingRatio = 0.9f, response = 0.1f)`).
 * - Exact overscroll deform (`top = 18px`, `bottom = 9px`, `width = 4.7px`) driven strictly in
 *   `graphicsLayer` and `drawWithContent`.
 */
@Composable
private fun ColorOsVolumePillSlider(
    fraction: Float,
    icon: ImageVector,
    activeIconTint: Color,
    contentDescription: String,
    cornerRadius: Dp,
    iconSize: Dp,
    isMutedOrInactive: Boolean,
    hasGlass: Boolean,
    onLeft: Boolean,
    keyNudgeProvider: () -> Float,
    keyOverscrollProvider: () -> Float,
    onValueChange: (Float) -> Unit,
    onInteraction: () -> Unit,
    onDragActiveChanged: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = LocalYasSkinTokens.current
    val haptics = LocalHapticFeedback.current
    val hostView = LocalView.current
    val scope = rememberCoroutineScope()

    val currentOnValueChange by rememberUpdatedState(onValueChange)
    val currentOnInteraction by rememberUpdatedState(onInteraction)
    val currentOnDragActiveChanged by rememberUpdatedState(onDragActiveChanged)

    var isDragging by remember { mutableStateOf(false) }
    var lastDragEndMs by remember { mutableStateOf(0L) }
    val animatedFraction = remember { Animatable(fraction.coerceIn(0f, 1f)) }
    val dragOverscroll = remember { Animatable(0f) } // +1f = top (max), -1f = bottom (min)
    val pressScale = remember { Animatable(1f) }
    val couiDeformSpring = remember { couiSpring(dampingRatio = 0.9f, response = 0.1f) }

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

    val shape = RoundedCornerShape(cornerRadius)
    val fillColor = if (hasGlass) tokens.sliderFillGlass else tokens.sliderFill
    val displayedTint = if (isMutedOrInactive) tokens.inactiveIconTint else activeIconTint

    Box(
        modifier =
            modifier
                .systemGestureExclusion()
                .graphicsLayer {
                    val w = size.width.coerceAtLeast(1f)
                    val h = size.height.coerceAtLeast(1f)
                    val ps = pressScale.value.coerceIn(0.90f, 1.04f)
                    val nudge = keyNudgeProvider().coerceIn(0f, 1f)
                    val totalOverscroll =
                        (dragOverscroll.value + keyOverscrollProvider()).coerceIn(-1f, 1f)

                    // Exact ColorOS 16 overscroll deform: top = 18px, bottom = 9px, width = 4.7px
                    var deformScaleX = 1f
                    var deformScaleY = 1f
                    var deformTransY = 0f
                    if (totalOverscroll > 0f) {
                        deformScaleY = (h + 18f * totalOverscroll) / h
                        deformScaleX = ((w - 4.7f * totalOverscroll) / w).coerceAtLeast(0.80f)
                        deformTransY = -(18f * 0.5f) * totalOverscroll
                    } else if (totalOverscroll < 0f) {
                        val mag = -totalOverscroll
                        deformScaleY = (h + 9f * mag) / h
                        deformScaleX = ((w - 4.7f * mag) / w).coerceAtLeast(0.80f)
                        deformTransY = (9f * 0.5f) * mag
                    }

                    // Key-press slim/nudge feedback
                    val keySlimScaleX = ((w - 4.7f * 0.5f * nudge) / w).coerceAtLeast(0.85f)
                    val keyNudgeTransX = (if (onLeft) 1f else -1f) * 3.dp.toPx() * nudge

                    scaleX = ps * deformScaleX * keySlimScaleX
                    scaleY = ps * deformScaleY
                    translationX = keyNudgeTransX
                    translationY = deformTransY
                }
                .yasGlassRegion(cornerRadius = cornerRadius)
                .clip(shape)
                .colorOsMixColorGlass(cornerRadius = cornerRadius, hasGlass = hasGlass)
                .pointerInput(Unit) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        YasKacaState.isSliderDragging = true
                        currentOnDragActiveChanged(true)
                        hostView.parent?.requestDisallowInterceptTouchEvent(true)
                        scope.launch {
                            pressScale.animateTo(0.96f, couiSpring(0.82f, 0.13f))
                        }
                        try {
                            currentOnInteraction()
                            val startPos = down.position
                            val spanPx = size.height.toFloat().coerceAtLeast(1f)
                            val dragStart =
                                awaitVerticalTouchSlopOrCancellation(down.id) { c, _ ->
                                    c.consume()
                                }
                            if (dragStart == null) {
                                val target = (1f - (startPos.y / spanPx)).coerceIn(0f, 1f)
                                scope.launch {
                                    animatedFraction.animateTo(
                                        target,
                                        spring(dampingRatio = 0.80f, stiffness = 480f),
                                    )
                                }
                                currentOnValueChange(target)
                                return@awaitEachGesture
                            }

                            isDragging = true
                            scope.launch {
                                pressScale.animateTo(1f, couiSpring(0.90f, 0.18f))
                            }
                            var rawFraction = animatedFraction.value
                            var currentClamped = rawFraction.coerceIn(0f, 1f)
                            while (true) {
                                val event = awaitPointerEvent()
                                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                if (!change.pressed) break
                                val delta = -change.positionChange().y
                                change.consume()
                                if (delta != 0f) {
                                    currentOnInteraction()
                                    rawFraction += delta / spanPx
                                    val clamped = rawFraction.coerceIn(0f, 1f)
                                    if (clamped != currentClamped) {
                                        if ((clamped == 0f || clamped == 1f) &&
                                            currentClamped > 0f &&
                                            currentClamped < 1f
                                        ) {
                                            haptics.performHapticFeedback(
                                                HapticFeedbackType.TextHandleMove
                                            )
                                        }
                                        currentClamped = clamped
                                        scope.launch { animatedFraction.snapTo(clamped) }
                                        currentOnValueChange(clamped)
                                    }
                                    val excess =
                                        when {
                                            rawFraction > 1f ->
                                                ((rawFraction - 1f) / 0.30f).coerceIn(0f, 1f)
                                            rawFraction < 0f ->
                                                -((-rawFraction) / 0.30f).coerceIn(0f, 1f)
                                            else -> 0f
                                        }
                                    if (excess != 0f || dragOverscroll.value != 0f) {
                                        scope.launch { dragOverscroll.snapTo(excess) }
                                    }
                                }
                            }
                        } finally {
                            lastDragEndMs = System.currentTimeMillis()
                            isDragging = false
                            YasKacaState.isSliderDragging = false
                            currentOnDragActiveChanged(false)
                            hostView.parent?.requestDisallowInterceptTouchEvent(false)
                            if (dragOverscroll.value != 0f) {
                                scope.launch { dragOverscroll.animateTo(0f, couiDeformSpring) }
                            }
                            scope.launch {
                                pressScale.animateTo(1f, couiSpring(0.90f, 0.18f))
                            }
                        }
                    }
                },
    ) {
        // Pure draw-phase fill (zero recomposition during drag/key-press)
        Canvas(modifier = Modifier.fillMaxSize()) {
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

        // Dual-icon graphicsLayer crossfade so crossing 20% threshold causes zero recomposition
        Box(
            modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 14.dp).size(iconSize),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = contentDescription,
                tint = Color.White.copy(alpha = 0.88f),
                modifier =
                    Modifier.fillMaxSize().graphicsLayer {
                        val showLight = animatedFraction.value < 0.20f && !isMutedOrInactive
                        alpha = if (showLight) 1f else 0f
                    },
            )
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = displayedTint,
                modifier =
                    Modifier.fillMaxSize().graphicsLayer {
                        val showLight = animatedFraction.value < 0.20f && !isMutedOrInactive
                        alpha = if (showLight) 0f else 1f
                    },
            )
        }
    }
}

@Composable
private fun CosCircleBtn(
    icon: ImageVector,
    desc: String,
    active: Boolean,
    activeTint: Color,
    hasGlass: Boolean,
    onClick: () -> Unit,
) {
    Box(
        modifier =
            Modifier.size(46.dp)
                .yasGlassRegion(cornerRadius = 23.dp)
                .clip(CircleShape)
                .colorOsMixColorGlass(
                    cornerRadius = 23.dp,
                    hasGlass = hasGlass,
                    activeSurface = active,
                )
                .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = desc,
            tint = if (active) activeTint else Color.White,
            modifier = Modifier.size(20.dp),
        )
    }
}

private fun VolumeDialogController.State.toCosSnapshot(): CosVolumeSnapshot {
    fun read(stream: Int, label: String, defMax: Int): CosStreamState {
        val s = states.get(stream)
        return CosStreamState(
            stream = stream,
            label = label,
            level = s?.level ?: 0,
            min = s?.levelMin ?: 0,
            max = (s?.levelMax ?: defMax).coerceAtLeast(1),
            muted = s?.muted == true || (s?.level ?: 0) <= (s?.levelMin ?: 0),
            routedToBt = s?.routedToBluetooth == true,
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
    return CosVolumeSnapshot(
        activeStream = resolvedActive,
        music = read(AudioManager.STREAM_MUSIC, "Media", 15),
        ring = read(AudioManager.STREAM_RING, "Ring", 7),
        alarm = read(AudioManager.STREAM_ALARM, "Alarm", 7),
        call = callRaw?.let { read(AudioManager.STREAM_VOICE_CALL, "Call", 7) },
        ringerMode = ringerModeInternal,
    )
}
