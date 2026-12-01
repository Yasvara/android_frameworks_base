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
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.VolumeOff
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.Alarm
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Rect as ComposeRect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.android.systemui.plugins.VolumeDialogController
import com.android.systemui.yasvara.qs.LocalYasBlurRegionCollector
import com.android.systemui.yasvara.qs.YasBlurRegionHost
import com.android.systemui.yasvara.qs.yasGlassRegion
import com.android.systemui.yasvara.skin.LocalYasSkinTokens
import com.android.systemui.yasvara.skin.YasVolumeRenderer
import com.android.systemui.yasvara.theme.YasKacaState
import com.android.systemui.yasvara.ui.YasFillSlider
import javax.inject.Inject
import kotlin.math.roundToInt
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Lazy-bound 1:1 ColorOS 16.1 (`COS_CPH2841`) Volume Dialog renderer (zero-relayout fixed
 * MATCH_PARENT host):
 * - Collapsed: Slim `52×176dp` full-pill capsule + top Ringer + bottom `...` expand circle.
 * - Expanded: Full-screen blurred Aquamorphic overlay with top `"Volume"` emblem, tall `110×260dp`
 *   pill slider, stream selector pills (`Media`, `Ring`, `Alarm`), and bottom `Silent mode` circle.
 */
class ColorOsVolumeRenderer @Inject constructor() : YasVolumeRenderer {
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
    var snapshot by remember { mutableStateOf(CosVolumeSnapshot()) }
    var expanded by remember { mutableStateOf(false) }
    var selectedExpandedStream by remember { mutableIntStateOf(AudioManager.STREAM_MUSIC) }
    var collapsedPillBounds by remember { mutableStateOf<ComposeRect?>(null) }
    var expandedPillBounds by remember { mutableStateOf<ComposeRect?>(null) }
    val expandSliderMorph = remember { Animatable(0f) }
    val expandDetailFade = remember { Animatable(0f) }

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
                override fun onVolumeChangedFromKey() {}
            }
        controller.addCallback(cb, mainHandler)
        controller.getState()
        onDispose { controller.removeCallback(cb) }
    }

    val appear = remember { Animatable(0f) }
    LaunchedEffect(visible) {
        if (visible) {
            appear.animateTo(1f, spring(dampingRatio = 0.88f, stiffness = 460f))
        } else {
            expanded = false
            launch { expandSliderMorph.snapTo(0f) }
            launch { expandDetailFade.snapTo(0f) }
            appear.animateTo(0f, tween(160))
        }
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
            launch { expandDetailFade.snapTo(0f) }
            launch { expandSliderMorph.snapTo(0f) }
        }
    }

    val scrimAlpha by
        animateFloatAsState(
            targetValue = if (expanded && visible) 0.48f else 0f,
            animationSpec = tween(220),
            label = "CosVolScrim",
        )

    val slideOffsetPx = with(density) { 80.dp.toPx() } * if (onLeft) -1f else 1f
    val standaloneRadiusPx = with(density) { 44.dp.roundToPx() }

    fun setFraction(st: CosStreamState, f: Float) {
        val level = (st.min + (st.max - st.min) * f.coerceIn(0f, 1f)).roundToInt().coerceIn(st.min, st.max)
        controller.setActiveStream(st.stream, false)
        controller.setStreamVolume(st.stream, level, false)
        onUserInteraction()
    }

    fun toggleSilent() {
        val next =
            if (snapshot.ringerMode == AudioManager.RINGER_MODE_SILENT) {
                AudioManager.RINGER_MODE_NORMAL
            } else {
                AudioManager.RINGER_MODE_SILENT
            }
        controller.setRingerMode(next, false)
        onUserInteraction()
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
                    .background(Color.Black.copy(alpha = scrimAlpha))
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
                                        onDismissRequest()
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
                        YasFillSlider(
                            fraction = primary.fraction,
                            icon = iconFor(primary),
                            activeIconTint = tokens.accentBlue,
                            contentDescription = primary.label,
                            orientation = Orientation.Vertical,
                            cornerRadius = 26.dp,
                            isMutedOrInactive = primary.muted,
                            onValueChange = { f -> setFraction(primary, f) },
                            modifier =
                                Modifier.width(52.dp)
                                    .height(176.dp)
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
                                onUserInteraction()
                            },
                        )
                    }
                }
            } else {
                // ColorOS 16 Full-Screen Blurred Overlay (Photo 3 left!)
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

                    // Tall full-pill ColorOS 16 slider (`110×260dp`, `r=55dp`) physically morphing
                    // from collapsed right-edge pill -> center screen (`COUI b=0.18, r=0.40`)!
                    YasFillSlider(
                        fraction = current.fraction,
                        icon = iconFor(current),
                        activeIconTint = tokens.accentBlue,
                        contentDescription = current.label,
                        orientation = Orientation.Vertical,
                        cornerRadius = 55.dp,
                        isMutedOrInactive = current.muted,
                        onValueChange = { f -> setFraction(current, f) },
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
                                        .background(if (sel) Color(0xEBFFFFFF) else Color(0x30FFFFFF))
                                        .border(0.75.dp, tokens.luminousBorder, pillShape)
                                        .clickable {
                                            selectedExpandedStream = st.stream
                                            onUserInteraction()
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

                    // Bottom circular Silent mode button (`On / Off` — exact Photo 3 left!)
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Box(
                            modifier =
                                Modifier.size(56.dp)
                                    .yasGlassRegion(cornerRadius = 28.dp)
                                    .clip(CircleShape)
                                    .background(if (isSilent) Color(0xF2FFFFFF) else Color(0x38000000))
                                    .border(0.75.dp, tokens.luminousBorder, CircleShape)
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

@Composable
private fun CosCircleBtn(
    icon: ImageVector,
    desc: String,
    active: Boolean,
    activeTint: Color,
    hasGlass: Boolean,
    onClick: () -> Unit,
) {
    val tokens = LocalYasSkinTokens.current
    val bg =
        when {
            active -> Color(0xF0FFFFFF)
            hasGlass -> Color(0x36000000)
            else -> Color(0xCC1C2026)
        }
    Box(
        modifier =
            Modifier.size(44.dp)
                .yasGlassRegion(cornerRadius = 22.dp)
                .clip(CircleShape)
                .background(bg)
                .border(0.75.dp, tokens.luminousBorder, CircleShape)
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
