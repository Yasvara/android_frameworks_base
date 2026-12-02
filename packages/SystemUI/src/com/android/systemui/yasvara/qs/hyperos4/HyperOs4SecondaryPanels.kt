/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.yasvara.qs.hyperos4

import android.app.NotificationManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.service.quicksettings.Tile
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.basicMarquee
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
import androidx.compose.material.icons.rounded.BrightnessAuto
import androidx.compose.material.icons.rounded.BrightnessHigh
import androidx.compose.material.icons.rounded.Contrast
import androidx.compose.material.icons.rounded.FlashlightOff
import androidx.compose.material.icons.rounded.FlashlightOn
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.NotificationsActive
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.PowerSettingsNew
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.SkipPrevious
import androidx.compose.material.icons.rounded.Smartphone
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material3.Icon
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.android.systemui.qs.panels.ui.viewmodel.TileViewModel
import com.android.systemui.qs.panels.ui.viewmodel.toUiState
import com.android.systemui.yasvara.qs.LocalYasBlurRegionCollector
import com.android.systemui.yasvara.qs.yasGlassRegion
import com.android.systemui.yasvara.skin.LocalYasSkinTokens
import com.android.systemui.yasvara.ui.YasFillSlider
import com.android.systemui.yasvara.volume.HyperOs4VolumeExpandedSheet
import com.android.systemui.yasvara.volume.VolumeStreamSnapshot

/**
 * True Source-Rect -> Target-Rect Folme/COUI shared-bounds morph host (`DetailPanelAnimator`):
 * Physically expands the secondary sheet directly OUT OF the pressed Brightness slider, Volume
 * slider, or Media card's exact screen [sourceBounds] using `SIZE spring(0.82f, 246.7f)` &
 * `POS spring(0.90f, 438.6f)`, and shrinks smoothly right back into [sourceBounds] on dismiss!
 * Runs 100% in `graphicsLayer` (0 recompositions per frame at 120 Hz).
 *
 * IMPORTANT: [content] MUST render ONLY the floating card (wrap-content, NOT `fillMaxSize()`),
 * so `targetBounds` equals the actual centered card rect and the white bar / card physically
 * morphs from [sourceBounds] to center screen.
 */
@Composable
fun YasSourceRectMorphContainer(
    sourceBounds: Rect?,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    backdropColor: Color = Color(0x52000000),
    content: @Composable (sizeProgress: () -> Float, requestDismiss: () -> Unit) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val sizeProgress = remember { Animatable(0f) }
    val posProgress = remember { Animatable(0f) }
    var targetBounds by remember { mutableStateOf<Rect?>(null) }
    var dismissing by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        launch { sizeProgress.animateTo(1f, spring(dampingRatio = 0.82f, stiffness = 246.7f)) }
        launch { posProgress.animateTo(1f, spring(dampingRatio = 0.90f, stiffness = 438.6f)) }
    }

    fun triggerDismiss() {
        if (dismissing) return
        dismissing = true
        scope.launch {
            launch { sizeProgress.animateTo(0f, spring(dampingRatio = 0.90f, stiffness = 438.6f)) }
            posProgress.animateTo(0f, spring(dampingRatio = 0.90f, stiffness = 438.6f))
            onDismiss()
        }
    }

    Box(
        modifier =
            modifier
                .fillMaxSize()
                .graphicsLayer { alpha = posProgress.value.coerceIn(0f, 1f) }
                .background(backdropColor)
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = { triggerDismiss() },
                ),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier =
                Modifier.onGloballyPositioned { coords ->
                        if (targetBounds == null && coords.size.width > 0 && coords.size.height > 0) {
                            targetBounds = coords.boundsInRoot()
                        }
                    }
                    .graphicsLayer {
                        val sp = sizeProgress.value.coerceIn(0f, 1.08f)
                        val pp = posProgress.value.coerceIn(0f, 1f)
                        val from = sourceBounds
                        val to = targetBounds
                        if (from != null && to != null && to.width > 1f && to.height > 1f) {
                            val startSx = (from.width / to.width).coerceIn(0.18f, 1f)
                            val startSy = (from.height / to.height).coerceIn(0.18f, 1f)
                            scaleX = startSx + (1f - startSx) * sp
                            scaleY = startSy + (1f - startSy) * sp
                            translationX = (from.center.x - to.center.x) * (1f - pp)
                            translationY = (from.center.y - to.center.y) * (1f - pp)
                        } else {
                            val s = 0.78f + 0.22f * sp
                            scaleX = s
                            scaleY = s
                        }
                        alpha = (pp * 2.2f).coerceIn(0f, 1f)
                    }
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = {},
                    )
        ) {
            content({ sizeProgress.value }) { triggerDismiss() }
        }
    }
}

/**
 * 1:1 HyperOS 4 Brightness Secondary Panel (`BrightnessPanelController` — Photo 1 right):
 * Centered `328dp`, `r=36dp` Kaca Liquid Glass sheet (hosted inside [YasSourceRectMorphContainer])
 * containing an enlarged `88×195dp` white-fill brightness slider + 3 labeled circular quick tiles
 * (`Auto brightness`, `Dark mode`, `Reading mode`) with `BrightnessPanelAnimator` reveal curve.
 */
@Composable
fun HyperOs4BrightnessSecondaryOverlay(
    brightnessFraction: Float,
    brightnessAuto: Boolean,
    allTiles: List<TileViewModel>,
    sourceBounds: Rect? = null,
    onBrightnessDragging: (Float) -> Unit,
    onBrightnessStopped: (Float) -> Unit,
    onAutoBrightnessToggle: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = LocalYasSkinTokens.current
    val resources = LocalResources.current
    val hasGlass = LocalYasBlurRegionCollector.current != null
    val scope = rememberCoroutineScope()
    val sizeProgress = remember { Animatable(0f) }
    val posProgress = remember { Animatable(0f) }
    var sheetBounds by remember { mutableStateOf<Rect?>(null) }
    var sliderBounds by remember { mutableStateOf<Rect?>(null) }
    var dismissing by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        launch { sizeProgress.animateTo(1f, spring(dampingRatio = 0.82f, stiffness = 246.7f)) }
        launch { posProgress.animateTo(1f, spring(dampingRatio = 0.90f, stiffness = 438.6f)) }
    }

    fun triggerDismiss() {
        if (dismissing) return
        dismissing = true
        scope.launch {
            launch { sizeProgress.animateTo(0f, spring(dampingRatio = 0.90f, stiffness = 438.6f)) }
            posProgress.animateTo(0f, spring(dampingRatio = 0.90f, stiffness = 438.6f))
            onDismiss()
        }
    }

    val darkTile = remember(allTiles) {
        allTiles.firstOrNull { it.spec.spec.equals("dark", ignoreCase = true) }
    }
    val nightTile = remember(allTiles) {
        allTiles.firstOrNull {
            it.spec.spec.equals("night", ignoreCase = true) ||
                it.spec.spec.equals("reading_mode", ignoreCase = true)
        }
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

    val sheetShape = RoundedCornerShape(36.dp)
    Box(modifier = modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        // Independent backdrop scrim so the morphing vertical slider stays at alpha=1.0 from frame 0!
        Box(
            modifier =
                Modifier.fillMaxSize()
                    .graphicsLayer { alpha = posProgress.value.coerceIn(0f, 1f) }
                    .background(Color(0x52000000))
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = { triggerDismiss() },
                    )
        )

        Box(
            modifier =
                Modifier.width(328.dp)
                    .onGloballyPositioned { coords ->
                        if (sheetBounds == null && coords.size.width > 0 && coords.size.height > 0) {
                            sheetBounds = coords.boundsInRoot()
                        }
                    }
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = {},
                    )
        ) {
            // Glass sheet container expands around the slider (NEVER squashes the slider!)
            Box(
                modifier =
                    Modifier.matchParentSize()
                        .graphicsLayer {
                            val sp = sizeProgress.value.coerceIn(0f, 1.08f)
                            val pp = posProgress.value.coerceIn(0f, 1f)
                            val from = sourceBounds
                            val to = sheetBounds
                            if (from != null && to != null && to.width > 1f && to.height > 1f) {
                                val sx = (from.width / to.width).coerceIn(0.20f, 1f)
                                val sy = (from.height / to.height).coerceIn(0.32f, 1f)
                                scaleX = sx + (1f - sx) * sp
                                scaleY = sy + (1f - sy) * sp
                                translationX = (from.center.x - to.center.x) * (1f - pp)
                                translationY = (from.center.y - to.center.y) * (1f - pp)
                            }
                            alpha = ((sp - 0.12f) / 0.88f).coerceIn(0f, 1f)
                        }
                        .yasGlassRegion(cornerRadius = 36.dp)
                        .clip(sheetShape)
                        .background(if (hasGlass) Color(0x45141720) else Color(0xEC161922))
                        .border(1.dp, tokens.luminousBorder, sheetShape)
            )

            Column(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 22.dp, vertical = 26.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(24.dp),
            ) {
                // Exact HyperOS 4 `BrightnessPanelAnimator`: vertical slider physically morphs
                // directly out of `sourceBounds` -> `88×195dp` at alpha=1.0 + `SCALE_SLIDER` 0.94->1!
                YasFillSlider(
                    fraction = brightnessFraction,
                    icon = brightnessIconFor(brightnessFraction, brightnessAuto),
                    activeIconTint = tokens.brightnessIconTint,
                    contentDescription = "Display brightness",
                    orientation = Orientation.Vertical,
                    cornerRadius = 24.dp,
                    onValueChange = onBrightnessDragging,
                    onValueChangeFinished = onBrightnessStopped,
                    onIconClick = onAutoBrightnessToggle,
                    modifier =
                        Modifier.width(88.dp)
                            .height(195.dp)
                            .onGloballyPositioned { coords ->
                                if (sliderBounds == null &&
                                    coords.size.width > 0 &&
                                    coords.size.height > 0
                                ) {
                                    sliderBounds = coords.boundsInRoot()
                                }
                            }
                            .graphicsLayer {
                                val sp = sizeProgress.value.coerceIn(0f, 1.08f)
                                val pp = posProgress.value.coerceIn(0f, 1f)
                                val rebound = 0.94f + 0.06f * sp.coerceIn(0f, 1f)
                                val from = sourceBounds
                                val to = sliderBounds
                                if (from != null && to != null && to.width > 1f && to.height > 1f) {
                                    val sx = (from.width / to.width).coerceIn(0.40f, 1.40f)
                                    val sy = (from.height / to.height).coerceIn(0.40f, 1.40f)
                                    scaleX = (sx + (1f - sx) * sp) * rebound
                                    scaleY = (sy + (1f - sy) * sp) * rebound
                                    translationX = (from.center.x - to.center.x) * (1f - pp)
                                    translationY = (from.center.y - to.center.y) * (1f - pp)
                                } else {
                                    scaleX = rebound
                                    scaleY = rebound
                                }
                            },
                )

                Row(
                    modifier =
                        Modifier.fillMaxWidth().graphicsLayer {
                            // Quick tiles reveal: clamp((size - 0.20) * 1.25, 0, 1)
                            val a = ((sizeProgress.value - 0.20f) * 1.25f).coerceIn(0f, 1f)
                            alpha = a
                            val s = 0.88f + 0.12f * a
                            scaleX = s
                            scaleY = s
                        },
                    horizontalArrangement = Arrangement.SpaceEvenly,
                    verticalAlignment = Alignment.Top,
                ) {
                    SecondaryQuickCircle(
                        icon = Icons.Rounded.BrightnessAuto,
                        label = "Auto brightness",
                        active = brightnessAuto,
                        activeTint = tokens.brightnessIconTint,
                        onClick = onAutoBrightnessToggle,
                        modifier = Modifier.weight(1f),
                    )
                    SecondaryQuickCircle(
                        icon = Icons.Rounded.Contrast,
                        label = "Dark mode",
                        active = darkActive,
                        activeTint = tokens.accentBlue,
                        enabled = darkTile != null,
                        onClick = { darkTile?.mainClick(null) },
                        modifier = Modifier.weight(1f),
                    )
                    SecondaryQuickCircle(
                        icon = Icons.Rounded.Visibility,
                        label = "Reading mode",
                        active = nightActive,
                        activeTint = tokens.brightnessIconTint,
                        enabled = nightTile != null,
                        onClick = { nightTile?.mainClick(null) },
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

/**
 * 1:1 HyperOS 4 Volume Secondary Panel (`VolumePanelAnimator` — Photo 3 right):
 * Column 0 (Media Volume) physically morphs directly out of [sourceBounds] at alpha=1.0 while
 * extra columns (Ring, Alarm) emerge horizontally from behind Column 0 (`node = 0.30, 0.50`) and
 * the glass sheet expands smoothly around them!
 */
@Composable
fun HyperOs4VolumeSecondaryOverlay(
    volumeState: YasVolumeUiState,
    volumeInteractor: YasControlCenterVolumeInteractor,
    sourceBounds: Rect? = null,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val hasGlass = LocalYasBlurRegionCollector.current != null
    val scope = rememberCoroutineScope()
    val sizeProgress = remember { Animatable(0f) }
    val posProgress = remember { Animatable(0f) }
    var dismissing by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        launch { sizeProgress.animateTo(1f, spring(dampingRatio = 0.82f, stiffness = 246.7f)) }
        launch { posProgress.animateTo(1f, spring(dampingRatio = 0.90f, stiffness = 438.6f)) }
    }

    fun triggerDismiss() {
        if (dismissing) return
        dismissing = true
        scope.launch {
            launch { sizeProgress.animateTo(0f, spring(dampingRatio = 0.90f, stiffness = 438.6f)) }
            posProgress.animateTo(0f, spring(dampingRatio = 0.90f, stiffness = 438.6f))
            onDismiss()
        }
    }

    val nm = remember(context) { context.getSystemService(NotificationManager::class.java) }
    var isDnd by remember {
        mutableStateOf(
            runCatching {
                    nm?.currentInterruptionFilter != NotificationManager.INTERRUPTION_FILTER_ALL
                }
                .getOrDefault(false)
        )
    }
    var silentTimerIdx by remember { mutableIntStateOf(0) }
    var dndTimerIdx by remember { mutableIntStateOf(0) }

    val streams =
        remember(volumeState) {
            listOf(
                VolumeStreamSnapshot(
                    stream = AudioManager.STREAM_MUSIC,
                    level = volumeState.musicLevel,
                    min = volumeState.musicMin,
                    max = volumeState.musicMax,
                    muted = volumeState.musicMuted,
                ),
                VolumeStreamSnapshot(
                    stream = AudioManager.STREAM_RING,
                    level = volumeState.ringLevel,
                    min = 0,
                    max = volumeState.ringMax,
                    muted = volumeState.ringerMode == AudioManager.RINGER_MODE_SILENT,
                ),
                VolumeStreamSnapshot(
                    stream = AudioManager.STREAM_ALARM,
                    level = volumeState.alarmLevel,
                    min = 0,
                    max = volumeState.alarmMax,
                    muted = volumeState.alarmFraction <= 0.01f,
                ),
            )
        }

    Box(modifier = modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Box(
            modifier =
                Modifier.fillMaxSize()
                    .graphicsLayer { alpha = posProgress.value.coerceIn(0f, 1f) }
                    .background(Color(0x52000000))
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = { triggerDismiss() },
                    )
        )

        HyperOs4VolumeExpandedSheet(
            streams = streams,
            isSilent = volumeState.ringerMode == AudioManager.RINGER_MODE_SILENT,
            isDnd = isDnd,
            silentTimerIdx = silentTimerIdx,
            dndTimerIdx = dndTimerIdx,
            hasGlass = hasGlass,
            expandProgress = { sizeProgress.value },
            posProgress = { posProgress.value },
            sourceSliderBounds = sourceBounds,
            onStreamChange = { st, f ->
                volumeInteractor.setStreamFraction(st.stream, f, st.min, st.max)
            },
            onToggleSilent = {
                val next =
                    if (volumeState.ringerMode == AudioManager.RINGER_MODE_SILENT) {
                        AudioManager.RINGER_MODE_NORMAL
                    } else {
                        AudioManager.RINGER_MODE_SILENT
                    }
                volumeInteractor.setRingerMode(next)
            },
            onSilentTimerChange = { idx ->
                silentTimerIdx = idx
                volumeInteractor.setRingerMode(
                    if (idx > 0) AudioManager.RINGER_MODE_SILENT
                    else AudioManager.RINGER_MODE_NORMAL
                )
            },
            onToggleDnd = {
                val next = !isDnd
                runCatching {
                    nm?.setInterruptionFilter(
                        if (next) NotificationManager.INTERRUPTION_FILTER_PRIORITY
                        else NotificationManager.INTERRUPTION_FILTER_ALL
                    )
                }
                isDnd = next
            },
            onDndTimerChange = { idx ->
                dndTimerIdx = idx
                val next = idx > 0
                runCatching {
                    nm?.setInterruptionFilter(
                        if (next) NotificationManager.INTERRUPTION_FILTER_PRIORITY
                        else NotificationManager.INTERRUPTION_FILTER_ALL
                    )
                }
                isDnd = next
            },
            onInteraction = {},
            modifier =
                Modifier.clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = {},
                ),
        )
    }
}

/**
 * 1:1 ColorOS 16 Brightness Secondary Overlay (`OplusQsSliderDetailAnimationManager` — Photo 1 left!):
 * Full-screen dimmed/blurred overlay where the vertical white pill slider (`110×260dp`, `r=55dp`)
 * PHYSICALLY morphs directly out of [sourceBounds] into center screen (`COUI b=0.18, r=0.40`),
 * while top icon+title & bottom 3 circular toggles fade in after `84ms` (`COUI b=0.18, r=0.20`).
 */
@Composable
fun ColorOsBrightnessSecondaryOverlay(
    brightnessFraction: Float,
    brightnessAuto: Boolean,
    allTiles: List<TileViewModel>,
    sourceBounds: Rect? = null,
    onBrightnessDragging: (Float) -> Unit,
    onBrightnessStopped: (Float) -> Unit,
    onAutoBrightnessToggle: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = LocalYasSkinTokens.current
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    val sliderMorph = remember { Animatable(0f) }
    val detailFade = remember { Animatable(0f) }
    var targetSliderBounds by remember { mutableStateOf<Rect?>(null) }
    var dismissing by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        launch { sliderMorph.animateTo(1f, spring(dampingRatio = 0.82f, stiffness = 246.7f)) }
        launch {
            kotlinx.coroutines.delay(84L)
            detailFade.animateTo(1f, spring(dampingRatio = 0.82f, stiffness = 987.0f))
        }
    }

    fun triggerDismiss() {
        if (dismissing) return
        dismissing = true
        scope.launch {
            launch { detailFade.animateTo(0f, spring(dampingRatio = 0.90f, stiffness = 987.0f)) }
            sliderMorph.animateTo(0f, spring(dampingRatio = 0.90f, stiffness = 438.6f))
            onDismiss()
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

    Box(modifier = modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        // Independent backdrop dim so the morphing vertical white pill stays alpha=1.0 on frame 0!
        Box(
            modifier =
                Modifier.fillMaxSize()
                    .graphicsLayer { alpha = sliderMorph.value.coerceIn(0f, 1f) }
                    .background(Color(0x780A0D14))
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = { triggerDismiss() },
                    )
        )
        Column(
            modifier =
                Modifier.fillMaxWidth()
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = {},
                    )
                    .padding(horizontal = 28.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(26.dp),
        ) {
            Column(
                modifier =
                    Modifier.graphicsLayer {
                        val a = detailFade.value.coerceIn(0f, 1f)
                        alpha = a
                        translationY = (1f - a) * 14.dp.toPx()
                    },
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.BrightnessHigh,
                    contentDescription = null,
                    tint = Color.White,
                    modifier = Modifier.size(34.dp),
                )
                Text(
                    text = "Brightness",
                    color = Color.White,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Medium,
                )
            }

            // Huge vertical white pill physically morphs from sourceBounds -> center!
            YasFillSlider(
                fraction = brightnessFraction,
                icon = brightnessIconFor(brightnessFraction, brightnessAuto),
                activeIconTint = tokens.brightnessIconTint,
                contentDescription = "Display brightness",
                orientation = Orientation.Vertical,
                cornerRadius = 55.dp,
                onValueChange = onBrightnessDragging,
                onValueChangeFinished = onBrightnessStopped,
                modifier =
                    Modifier.width(110.dp)
                        .height(260.dp)
                        .onGloballyPositioned { coords ->
                            if (targetSliderBounds == null &&
                                coords.size.width > 0 &&
                                coords.size.height > 0
                            ) {
                                targetSliderBounds = coords.boundsInRoot()
                            }
                        }
                        .graphicsLayer {
                            val p = sliderMorph.value.coerceIn(0f, 1.08f)
                            val from = sourceBounds
                            val to = targetSliderBounds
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

            Spacer(modifier = Modifier.height(6.dp))

            Row(
                modifier =
                    Modifier.fillMaxWidth().graphicsLayer {
                        val a = detailFade.value.coerceIn(0f, 1f)
                        alpha = a
                        translationY = (1f - a) * (-14.dp.toPx())
                    },
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.Top,
            ) {
                SecondaryQuickCircle(
                    icon = Icons.Rounded.BrightnessAuto,
                    label = "Auto brightness",
                    status = if (brightnessAuto) "On" else "Off",
                    active = brightnessAuto,
                    activeTint = tokens.accentBlue,
                    onClick = onAutoBrightnessToggle,
                    modifier = Modifier.weight(1f),
                )
                SecondaryQuickCircle(
                    icon = Icons.Rounded.Contrast,
                    label = "Dark mode",
                    status = if (darkActive) "On" else "Off",
                    active = darkActive,
                    activeTint = tokens.accentBlue,
                    enabled = darkTile != null,
                    onClick = { darkTile?.mainClick(null) },
                    modifier = Modifier.weight(1f),
                )
                SecondaryQuickCircle(
                    icon = Icons.Rounded.Visibility,
                    label = "Eye comfort",
                    status = if (nightActive) "On" else "Off",
                    active = nightActive,
                    activeTint = tokens.brightnessIconTint,
                    enabled = nightTile != null,
                    onClick = { nightTile?.mainClick(null) },
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

/**
 * 1:1 ColorOS 16 Volume Secondary Overlay (`OplusQsSliderDetailAnimationManager` — Photo 3 left!):
 * Full-screen dimmed/blurred overlay where the huge `110×260dp` vertical white pill slider morphs
 * directly from [sourceBounds] into center screen (`COUI b=0.18, r=0.40`).
 */
@Composable
fun ColorOsVolumeSecondaryOverlay(
    volumeState: YasVolumeUiState,
    volumeInteractor: YasControlCenterVolumeInteractor,
    sourceBounds: Rect? = null,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = LocalYasSkinTokens.current
    val scope = rememberCoroutineScope()
    val sliderMorph = remember { Animatable(0f) }
    val detailFade = remember { Animatable(0f) }
    var targetSliderBounds by remember { mutableStateOf<Rect?>(null) }
    var dismissing by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        launch { sliderMorph.animateTo(1f, spring(dampingRatio = 0.82f, stiffness = 246.7f)) }
        launch {
            kotlinx.coroutines.delay(84L)
            detailFade.animateTo(1f, spring(dampingRatio = 0.82f, stiffness = 987.0f))
        }
    }

    fun triggerDismiss() {
        if (dismissing) return
        dismissing = true
        scope.launch {
            launch { detailFade.animateTo(0f, spring(dampingRatio = 0.90f, stiffness = 987.0f)) }
            sliderMorph.animateTo(0f, spring(dampingRatio = 0.90f, stiffness = 438.6f))
            onDismiss()
        }
    }

    val isSilent = volumeState.ringerMode == AudioManager.RINGER_MODE_SILENT
    Box(modifier = modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Box(
            modifier =
                Modifier.fillMaxSize()
                    .graphicsLayer { alpha = sliderMorph.value.coerceIn(0f, 1f) }
                    .background(Color(0x780A0D14))
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = { triggerDismiss() },
                    )
        )
        Column(
            modifier =
                Modifier.clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = {},
                )
                    .padding(horizontal = 28.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(26.dp),
        ) {
            Column(
                modifier =
                    Modifier.graphicsLayer {
                        val a = detailFade.value.coerceIn(0f, 1f)
                        alpha = a
                        translationY = (1f - a) * 14.dp.toPx()
                    },
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector =
                        if (volumeState.musicMuted) Icons.AutoMirrored.Rounded.VolumeOff
                        else Icons.AutoMirrored.Rounded.VolumeUp,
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

            YasFillSlider(
                fraction = volumeState.musicFraction,
                icon = volumeIconFor(volumeState.musicFraction, volumeState.musicMuted),
                activeIconTint = tokens.volumeIconTint,
                contentDescription = "Media volume",
                orientation = Orientation.Vertical,
                cornerRadius = 55.dp,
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
                    Modifier.width(110.dp)
                        .height(260.dp)
                        .onGloballyPositioned { coords ->
                            if (targetSliderBounds == null &&
                                coords.size.width > 0 &&
                                coords.size.height > 0
                            ) {
                                targetSliderBounds = coords.boundsInRoot()
                            }
                        }
                        .graphicsLayer {
                            val p = sliderMorph.value.coerceIn(0f, 1.08f)
                            val from = sourceBounds
                            val to = targetSliderBounds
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

            Spacer(modifier = Modifier.height(6.dp))

            SecondaryQuickCircle(
                icon =
                    if (isSilent) Icons.AutoMirrored.Rounded.VolumeOff
                    else Icons.Rounded.NotificationsActive,
                label = "Silent mode",
                status = if (isSilent) "On" else "Off",
                active = isSilent,
                activeTint = tokens.accentBlue,
                onClick = {
                    volumeInteractor.setRingerMode(
                        if (isSilent) AudioManager.RINGER_MODE_NORMAL
                        else AudioManager.RINGER_MODE_SILENT
                    )
                },
                modifier =
                    Modifier.graphicsLayer {
                        val a = detailFade.value.coerceIn(0f, 1f)
                        alpha = a
                        translationY = (1f - a) * (-14.dp.toPx())
                    },
            )
        }
    }
}

/**
 * 1:1 HyperOS 4 Expanded Media Secondary Sheet (`MediaPanelController` / `media_panel.xml`):
 * Centered `332dp`, `r=36dp` Kaca Liquid Glass sheet (hosted inside [YasSourceRectMorphContainer])
 * with `76dp` album art, track title/artist, Prev/Play-Pause/Next controls, live seekbar +
 * timestamps, horizontal white-fill `YasFillSlider` media volume bar, and full-width white
 * `"This device"` audio output switcher pill!
 */
@Composable
fun HyperOs4MediaSecondaryOverlay(
    mediaState: YasMediaUiState,
    mediaInteractor: YasControlCenterMediaInteractor,
    volumeState: YasVolumeUiState,
    volumeInteractor: YasControlCenterVolumeInteractor,
    onDismiss: () -> Unit,
    morphProgress: () -> Float = { 1f },
    modifier: Modifier = Modifier,
) {
    val tokens = LocalYasSkinTokens.current
    val context = LocalContext.current
    val hasGlass = LocalYasBlurRegionCollector.current != null
    val sheetShape = RoundedCornerShape(36.dp)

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
                        val bmp = Bitmap.createBitmap(240, 240, Bitmap.Config.ARGB_8888)
                        val canvas = Canvas(bmp)
                        drawable.setBounds(0, 0, 240, 240)
                        drawable.draw(canvas)
                        bmp.asImageBitmap()
                    }
                    .getOrNull()
            }
    }

    val duration = mediaState.durationMs.coerceAtLeast(0L)
    var seekFrac by
        remember(mediaState.positionMs, duration) {
            mutableFloatStateOf(
                if (duration > 0L) (mediaState.positionMs.toFloat() / duration.toFloat()).coerceIn(0f, 1f)
                else 0f
            )
        }

    fun formatMs(ms: Long): String {
        val totalSec = (ms / 1000L).coerceAtLeast(0L)
        val mins = totalSec / 60L
        val secs = totalSec % 60L
        return String.format("%02d:%02d", mins, secs)
    }

    Column(
        modifier =
            modifier
                .width(332.dp)
                .yasGlassRegion(cornerRadius = 36.dp)
                .clip(sheetShape)
                .background(if (hasGlass) Color(0x45161A24) else Color(0xEE181C24))
                .border(1.dp, tokens.luminousBorder, sheetShape)
                .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
            // Top: 76dp Album Art + Title/Artist + Prev / Play-Pause / Next
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier =
                        Modifier.size(76.dp)
                            .clip(RoundedCornerShape(18.dp))
                            .background(Color(0x30FFFFFF))
                            .clickable(enabled = mediaState.hasMedia) {
                                mediaInteractor.openPlayerApp(mediaState)
                                onDismiss()
                            },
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
                            tint = Color(0xCCFFFFFF),
                            modifier = Modifier.size(34.dp),
                        )
                    }
                }

                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = mediaState.title.ifBlank { "Not playing" },
                            color = Color.White,
                            fontSize = 17.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.basicMarquee(iterations = 1),
                        )
                        Text(
                            text =
                                mediaState.artist.ifBlank {
                                    mediaState.appName.ifBlank { "No active media" }
                                },
                            color = Color(0xB3FFFFFF),
                            fontSize = 13.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.basicMarquee(iterations = 1),
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.SkipPrevious,
                            contentDescription = "Previous",
                            tint = Color.White.copy(alpha = if (mediaState.hasMedia) 1f else 0.4f),
                            modifier =
                                Modifier.size(28.dp)
                                    .clickable(enabled = mediaState.hasMedia) {
                                        mediaInteractor.skipPrevious(mediaState)
                                    },
                        )
                        Icon(
                            imageVector =
                                if (mediaState.isPlaying) Icons.Rounded.Pause
                                else Icons.Rounded.PlayArrow,
                            contentDescription = if (mediaState.isPlaying) "Pause" else "Play",
                            tint = Color.White.copy(alpha = if (mediaState.hasMedia) 1f else 0.4f),
                            modifier =
                                Modifier.size(34.dp)
                                    .clickable(enabled = mediaState.hasMedia) {
                                        mediaInteractor.togglePlayPause(mediaState)
                                    },
                        )
                        Icon(
                            imageVector = Icons.Rounded.SkipNext,
                            contentDescription = "Next",
                            tint = Color.White.copy(alpha = if (mediaState.hasMedia) 1f else 0.4f),
                            modifier =
                                Modifier.size(28.dp)
                                    .clickable(enabled = mediaState.hasMedia) {
                                        mediaInteractor.skipNext(mediaState)
                                    },
                        )
                    }
                }
            }

            // Middle: Seekbar + Elapsed / Total Timestamps
            Column(
                modifier =
                    Modifier.graphicsLayer {
                        alpha = ((morphProgress() - 0.15f) * 1.18f).coerceIn(0f, 1f)
                    },
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Slider(
                    value = seekFrac,
                    enabled = duration > 0L,
                    onValueChange = { seekFrac = it },
                    onValueChangeFinished = {
                        if (duration > 0L) {
                            mediaInteractor.seekTo(mediaState, (seekFrac * duration).toLong())
                        }
                    },
                    colors =
                        SliderDefaults.colors(
                            thumbColor = Color.White,
                            activeTrackColor = Color.White,
                            inactiveTrackColor = Color(0x38FFFFFF),
                        ),
                    modifier = Modifier.fillMaxWidth().height(24.dp),
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = formatMs((seekFrac * duration).toLong()),
                        color = Color(0xB3FFFFFF),
                        fontSize = 11.5.sp,
                    )
                    Text(
                        text = formatMs(duration),
                        color = Color(0xB3FFFFFF),
                        fontSize = 11.5.sp,
                    )
                }
            }

            // Horizontal white-fill media volume pill (`40dp` tall, `r=20dp`, 0 recomps!)
            YasFillSlider(
                fraction = volumeState.musicFraction,
                icon = volumeIconFor(volumeState.musicFraction, volumeState.musicMuted),
                activeIconTint = Color(0xFF222222),
                contentDescription = "Media volume",
                orientation = Orientation.Horizontal,
                cornerRadius = 20.dp,
                iconSize = 20.dp,
                isMutedOrInactive = volumeState.musicMuted,
                onValueChange = { f ->
                    volumeInteractor.setStreamFraction(
                        AudioManager.STREAM_MUSIC,
                        f,
                        volumeState.musicMin,
                        volumeState.musicMax,
                    )
                },
                modifier = Modifier.fillMaxWidth().height(42.dp),
            )

            // Bottom output switcher white pill (`"This device"` — 1:1 HyperOS 4!)
            val devicePillShape = RoundedCornerShape(20.dp)
            Row(
                modifier =
                    Modifier.fillMaxWidth()
                        .height(56.dp)
                        .clip(devicePillShape)
                        .background(Color(0xF5FFFFFF))
                        .clickable {
                            onDismiss()
                            mediaInteractor.openOutputSwitcher(mediaState)
                        }
                        .padding(horizontal = 18.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    imageVector = Icons.Rounded.Smartphone,
                    contentDescription = "Audio output",
                    tint = tokens.accentBlue,
                    modifier = Modifier.size(22.dp),
                )
                Text(
                    text = mediaState.deviceName.ifBlank { "This device" },
                    color = Color(0xFF111111),
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
}

@Composable
private fun SecondaryQuickCircle(
    icon: ImageVector,
    label: String,
    active: Boolean,
    activeTint: Color,
    status: String? = null,
    enabled: Boolean = true,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = LocalYasSkinTokens.current
    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(
            modifier =
                Modifier.size(56.dp)
                    .yasGlassRegion(cornerRadius = 28.dp)
                    .clip(CircleShape)
                    .background(
                        when {
                            !enabled -> Color(0x20000000)
                            active -> Color(0xF5FFFFFF)
                            else -> Color(0x36000000)
                        }
                    )
                    .border(
                        0.75.dp,
                        if (active) tokens.activeBorder else tokens.luminousBorder,
                        CircleShape,
                    )
                    .clickable(enabled = enabled, onClick = onClick),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = label,
                tint =
                    when {
                        !enabled -> Color(0x66FFFFFF)
                        active -> activeTint
                        else -> Color.White
                    },
                modifier = Modifier.size(24.dp),
            )
        }
        Text(
            text = label,
            color = Color(0xE6FFFFFF),
            fontSize = 11.5.sp,
            fontWeight = FontWeight.Medium,
            textAlign = TextAlign.Center,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        if (status != null) {
            Text(
                text = status,
                color = Color(0x99FFFFFF),
                fontSize = 11.sp,
                maxLines = 1,
            )
        }
    }
}

private data class YasTorchState(
    val cameraId: String? = null,
    val enabled: Boolean = false,
    val level: Int = 1,
    val maxLevel: Int = 1,
    val defaultLevel: Int = 1,
) {
    val fraction: Float
        get() =
            if (!enabled) 0f
            else if (maxLevel <= 1) 1f
            else (level.toFloat() / maxLevel.toFloat()).coerceIn(0f, 1f)
}

@Composable
private fun rememberYasTorchController(): Pair<YasTorchState, (Boolean, Int?) -> Unit> {
    val context = LocalContext.current
    val cm = remember(context) { context.getSystemService(CameraManager::class.java) }
    val mainHandler = remember { Handler(Looper.getMainLooper()) }

    val initialInfo =
        remember(cm) {
            runCatching {
                    val camId =
                        cm?.cameraIdList?.firstOrNull { id ->
                            val c = cm.getCameraCharacteristics(id)
                            c.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true &&
                                c.get(CameraCharacteristics.LENS_FACING) ==
                                    CameraCharacteristics.LENS_FACING_BACK
                        }
                            ?: cm?.cameraIdList?.firstOrNull { id ->
                                cm.getCameraCharacteristics(id)
                                    .get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
                            }
                    if (camId != null && cm != null) {
                        val c = cm.getCameraCharacteristics(camId)
                        val maxL =
                            (c.get(CameraCharacteristics.FLASH_INFO_STRENGTH_MAXIMUM_LEVEL) ?: 1)
                                .coerceAtLeast(1)
                        val defL =
                            (c.get(CameraCharacteristics.FLASH_INFO_STRENGTH_DEFAULT_LEVEL) ?: 1)
                                .coerceIn(1, maxL)
                        val curL =
                            runCatching { cm.getTorchStrengthLevel(camId) }.getOrDefault(defL)
                        YasTorchState(
                            cameraId = camId,
                            enabled = false,
                            level = curL.coerceIn(1, maxL),
                            maxLevel = maxL,
                            defaultLevel = defL,
                        )
                    } else {
                        YasTorchState()
                    }
                }
                .getOrDefault(YasTorchState())
        }

    var state by remember(initialInfo) { mutableStateOf(initialInfo) }

    DisposableEffect(cm, initialInfo.cameraId) {
        val targetId = initialInfo.cameraId
        if (cm == null || targetId == null) {
            onDispose {}
        } else {
            val cb =
                object : CameraManager.TorchCallback() {
                    override fun onTorchModeChanged(cameraId: String, enabled: Boolean) {
                        if (cameraId == targetId) {
                            val curL =
                                if (enabled && state.maxLevel > 1) {
                                    runCatching { cm.getTorchStrengthLevel(cameraId) }
                                        .getOrDefault(state.level)
                                        .coerceIn(1, state.maxLevel)
                                } else {
                                    state.level
                                }
                            state = state.copy(enabled = enabled, level = curL)
                        }
                    }

                    override fun onTorchStrengthLevelChanged(cameraId: String, newStrengthLevel: Int) {
                        if (cameraId == targetId) {
                            state =
                                state.copy(
                                    enabled = newStrengthLevel > 0,
                                    level = newStrengthLevel.coerceIn(1, state.maxLevel),
                                )
                        }
                    }
                }
            runCatching { cm.registerTorchCallback(cb, mainHandler) }
            onDispose { runCatching { cm.unregisterTorchCallback(cb) } }
        }
    }

    val applyTorch: (Boolean, Int?) -> Unit =
        remember(cm, initialInfo) {
            { enable, requestedLevel ->
                val id = initialInfo.cameraId
                if (cm != null && id != null) {
                    runCatching {
                        if (!enable) {
                            cm.setTorchMode(id, false)
                            state = state.copy(enabled = false)
                        } else if (initialInfo.maxLevel > 1) {
                            val lvl =
                                (requestedLevel ?: state.level)
                                    .coerceIn(1, initialInfo.maxLevel)
                            cm.turnOnTorchWithStrengthLevel(id, lvl)
                            state = state.copy(enabled = true, level = lvl)
                        } else {
                            cm.setTorchMode(id, true)
                            state = state.copy(enabled = true, level = 1)
                        }
                    }
                }
            }
        }

    return state to applyTorch
}

/**
 * 1:1 HyperOS 4 Flashlight Intensity Secondary Panel (`mi_flashlight_layout.xml`):
 * Centered `328dp`, `r=36dp` Kaca Liquid Glass sheet (hosted inside [YasSourceRectMorphContainer])
 * with warm-amber torch icon + intensity percentage, enlarged `92×210dp` vertical dimmable torch
 * slider (`CameraManager.turnOnTorchWithStrengthLevel`), and circular Power button!
 */
@Composable
fun HyperOs4FlashlightSecondaryOverlay(
    onDismiss: () -> Unit,
    morphProgress: () -> Float = { 1f },
    modifier: Modifier = Modifier,
) {
    val tokens = LocalYasSkinTokens.current
    val hasGlass = LocalYasBlurRegionCollector.current != null
    val (torch, applyTorch) = rememberYasTorchController()
    val sheetShape = RoundedCornerShape(36.dp)
    val warmAccent = Color(0xFFFFB74D)

    Column(
        modifier =
            modifier
                .width(328.dp)
                .yasGlassRegion(cornerRadius = 36.dp)
                .clip(sheetShape)
                .background(if (hasGlass) Color(0x45141720) else Color(0xEC161922))
                .border(1.dp, tokens.luminousBorder, sheetShape)
                .padding(horizontal = 24.dp, vertical = 26.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(20.dp),
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = "Flashlight",
                color = Color.White,
                fontSize = 18.sp,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                text =
                    when {
                        !torch.enabled -> "Off"
                        torch.maxLevel > 1 -> "${(torch.fraction * 100f).toInt()}%"
                        else -> "On"
                    },
                color = if (torch.enabled) warmAccent else Color(0x99FFFFFF),
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
            )
        }

        YasFillSlider(
            fraction = torch.fraction,
            icon = if (torch.enabled) Icons.Rounded.FlashlightOn else Icons.Rounded.FlashlightOff,
            activeIconTint = warmAccent,
            contentDescription = "Flashlight brightness",
            orientation = Orientation.Vertical,
            cornerRadius = 26.dp,
            isMutedOrInactive = !torch.enabled,
            onValueChange = { f ->
                if (f <= 0.04f) {
                    applyTorch(false, null)
                } else if (torch.maxLevel > 1) {
                    val lvl = kotlin.math.ceil(f * torch.maxLevel).toInt().coerceIn(1, torch.maxLevel)
                    applyTorch(true, lvl)
                } else {
                    applyTorch(true, 1)
                }
            },
            onIconClick = { applyTorch(!torch.enabled, null) },
            modifier =
                Modifier.width(92.dp).height(210.dp).graphicsLayer {
                    val p = morphProgress().coerceIn(0f, 1f)
                    val s = 0.94f + 0.06f * p
                    scaleX = s
                    scaleY = s
                },
        )

        SecondaryQuickCircle(
            icon = Icons.Rounded.PowerSettingsNew,
            label = if (torch.enabled) "Turn off" else "Turn on",
            active = torch.enabled,
            activeTint = warmAccent,
            onClick = { applyTorch(!torch.enabled, null) },
            modifier =
                Modifier.graphicsLayer {
                    val a = ((morphProgress() - 0.20f) * 1.25f).coerceIn(0f, 1f)
                    alpha = a
                },
        )
    }
}

/**
 * 1:1 ColorOS 16 Flashlight Intensity Overlay (`oplus_qs_flashlight_secondary_view.xml`):
 * Full-screen dimmed/blurred Aquamorphic overlay with top `60dp` glowing torch icon + `"Flashlight"`,
 * tall `116×260dp` (`r=58dp`) vertical pill dimmable torch slider morphing directly from
 * [sourceBounds] (`COUI b=0.18, r=0.40`), and bottom circular Power button!
 */
@Composable
fun ColorOsFlashlightSecondaryOverlay(
    sourceBounds: Rect? = null,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    val (torch, applyTorch) = rememberYasTorchController()
    val sliderMorph = remember { Animatable(0f) }
    val detailFade = remember { Animatable(0f) }
    var targetSliderBounds by remember { mutableStateOf<Rect?>(null) }
    var dismissing by remember { mutableStateOf(false) }
    val warmAccent = Color(0xFFFFB74D)

    LaunchedEffect(Unit) {
        launch { sliderMorph.animateTo(1f, spring(dampingRatio = 0.82f, stiffness = 246.7f)) }
        launch {
            kotlinx.coroutines.delay(84L)
            detailFade.animateTo(1f, spring(dampingRatio = 0.82f, stiffness = 987.0f))
        }
    }

    fun triggerDismiss() {
        if (dismissing) return
        dismissing = true
        scope.launch {
            launch { detailFade.animateTo(0f, spring(dampingRatio = 0.90f, stiffness = 987.0f)) }
            sliderMorph.animateTo(0f, spring(dampingRatio = 0.90f, stiffness = 438.6f))
            onDismiss()
        }
    }

    Box(modifier = modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Box(
            modifier =
                Modifier.fillMaxSize()
                    .graphicsLayer { alpha = sliderMorph.value.coerceIn(0f, 1f) }
                    .background(Color(0x780A0D14))
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = { triggerDismiss() },
                    )
        )
        Column(
            modifier =
                Modifier.clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = {},
                    )
                    .padding(horizontal = 28.dp),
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
                    imageVector =
                        if (torch.enabled) Icons.Rounded.FlashlightOn
                        else Icons.Rounded.FlashlightOff,
                    contentDescription = null,
                    tint = if (torch.enabled) warmAccent else Color.White,
                    modifier = Modifier.size(42.dp),
                )
                Text(
                    text = "Flashlight",
                    color = Color.White,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Medium,
                )
                Text(
                    text =
                        when {
                            !torch.enabled -> "Off"
                            torch.maxLevel > 1 -> "Level ${torch.level} / ${torch.maxLevel}"
                            else -> "On"
                        },
                    color = Color(0xB3FFFFFF),
                    fontSize = 13.sp,
                )
            }

            YasFillSlider(
                fraction = torch.fraction,
                icon =
                    if (torch.enabled) Icons.Rounded.FlashlightOn
                    else Icons.Rounded.FlashlightOff,
                activeIconTint = warmAccent,
                contentDescription = "Flashlight brightness",
                orientation = Orientation.Vertical,
                cornerRadius = 58.dp,
                isMutedOrInactive = !torch.enabled,
                onValueChange = { f ->
                    if (f <= 0.04f) {
                        applyTorch(false, null)
                    } else if (torch.maxLevel > 1) {
                        val lvl =
                            kotlin.math.ceil(f * torch.maxLevel)
                                .toInt()
                                .coerceIn(1, torch.maxLevel)
                        applyTorch(true, lvl)
                    } else {
                        applyTorch(true, 1)
                    }
                },
                onIconClick = { applyTorch(!torch.enabled, null) },
                modifier =
                    Modifier.width(116.dp)
                        .height(260.dp)
                        .onGloballyPositioned { coords ->
                            if (targetSliderBounds == null &&
                                coords.size.width > 0 &&
                                coords.size.height > 0
                            ) {
                                targetSliderBounds = coords.boundsInRoot()
                            }
                        }
                        .graphicsLayer {
                            val p = sliderMorph.value.coerceIn(0f, 1.08f)
                            val from = sourceBounds
                            val to = targetSliderBounds
                            if (from != null && to != null && to.width > 1f && to.height > 1f) {
                                val sx = (from.width / to.width).coerceIn(0.25f, 1f)
                                val sy = (from.height / to.height).coerceIn(0.20f, 1f)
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

            SecondaryQuickCircle(
                icon = Icons.Rounded.PowerSettingsNew,
                label = "Flashlight",
                status = if (torch.enabled) "On" else "Off",
                active = torch.enabled,
                activeTint = warmAccent,
                onClick = { applyTorch(!torch.enabled, null) },
                modifier =
                    Modifier.graphicsLayer {
                        val a = detailFade.value.coerceIn(0f, 1f)
                        alpha = a
                        translationY = (1f - a) * (-14.dp.toPx())
                    },
            )
        }
    }
}
