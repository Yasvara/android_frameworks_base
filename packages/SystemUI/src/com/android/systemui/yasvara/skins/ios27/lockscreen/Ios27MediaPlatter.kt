/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.yasvara.skins.ios27.lockscreen

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Icon
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.FastForward
import androidx.compose.material.icons.rounded.FastRewind
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.android.systemui.yasvara.qs.hyperos4.YasControlCenterMediaInteractor
import com.android.systemui.yasvara.qs.hyperos4.YasMediaUiState
import com.android.systemui.yasvara.skins.ios27.Ios27GlassCircleButton
import com.android.systemui.yasvara.skins.ios27.Ios27GlassSurface
import com.android.systemui.yasvara.skins.ios27.Ios27Tokens
import com.android.systemui.yasvara.skins.ios27.core.ios27AgslControlCenterTile
import com.android.systemui.yasvara.skins.ios27.core.ios27AgslControlSlider
import kotlin.math.roundToLong
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

// Exact iOS 27.2.1 PosterKit / MediaControls spring specs for Dp/IntSize channels.
private val PosterDpSpring =
    spring<Dp>(
        dampingRatio = Ios27Tokens.PosterSpring.dampingRatio,
        stiffness = Ios27Tokens.PosterSpring.stiffness,
    )
private val PosterSizeSpring =
    spring<IntSize>(
        dampingRatio = Ios27Tokens.PosterSpring.dampingRatio,
        stiffness = Ios27Tokens.PosterSpring.stiffness,
    )
private val HudDpSpring =
    spring<Dp>(
        dampingRatio = Ios27Tokens.HudSpring.dampingRatio,
        stiffness = Ios27Tokens.HudSpring.stiffness,
    )

private val CompactArtSize = 52.dp
private val ExpandedArtSize = 240.dp
private val CompactArtCorner = 12.dp
private val ExpandedArtCorner = 20.dp
private const val ARTWORK_FALLBACK_PX = 256

/**
 * 1:1 Apple iOS 27.2.1 (`24B156`) Lock Screen Now Playing Liquid Glass platter
 * (`MediaControls.framework` + `PosterKit.framework`) bound to live [YasMediaUiState] &
 * [YasControlCenterMediaInteractor].
 *
 * Features:
 * - Safe zero-recomposition `Icon` artwork decoding with sleek Liquid Glass music-note fallback.
 * - Tap-artwork-to-expand spring morph (`52 dp / r=12 dp` compact <-> `240 dp / r=20 dp` cover)
 *   driven by `Ios27Tokens.PosterSpring` (`k=300, c=24, m=1`).
 * - Interactive Liquid Glass capsule scrubber (`4.5 dp` -> `8.5 dp` via `Ios27Tokens.HudSpring`)
 *   with tabular-numeral elapsed (`m:ss`) & remaining (`-m:ss`) timestamps.
 * - Transport controls driven by Apple's baked `.caml` springs:
 *   `MediaSnapSpring` (`k=845.74, c=58.16, m=1`) + `MediaMorphSpring` (`k=300, c=30, m=2`) for
 *   Play/Pause and `SkipKickSpring` (`k=209.15, c=13.79, m=1`) overshoot kick for Prev/Next.
 */
@Composable
fun Ios27MediaPlatter(
    mediaState: YasMediaUiState,
    mediaInteractor: YasControlCenterMediaInteractor,
    useLightGlass: Boolean,
    modifier: Modifier = Modifier,
) {
    Ios27MediaPlatterImpl(
        mediaState = mediaState,
        useLightGlass = useLightGlass,
        onTogglePlayPause = { mediaInteractor.togglePlayPause(mediaState) },
        onSkipPrevious = { mediaInteractor.skipPrevious(mediaState) },
        onSkipNext = { mediaInteractor.skipNext(mediaState) },
        onSeekTo = { targetMs -> mediaInteractor.seekTo(mediaState, targetMs) },
        onOpenPlayerApp = { mediaInteractor.openPlayerApp(mediaState) },
        onOpenOutputSwitcher = { mediaInteractor.openOutputSwitcher(mediaState) },
        modifier = modifier,
    )
}

/**
 * Preview / standalone overload for iOS 27 Lock Screen Now Playing Liquid Glass platter when no
 * live [YasControlCenterMediaInteractor] is wired.
 */
@Composable
fun Ios27MediaPlatter(
    useLightGlass: Boolean,
    modifier: Modifier = Modifier,
) {
    Ios27MediaPlatterImpl(
        mediaState =
            YasMediaUiState(
                hasMedia = false,
                title = "Not Playing",
                artist = "Now Playing",
            ),
        useLightGlass = useLightGlass,
        onTogglePlayPause = {},
        onSkipPrevious = {},
        onSkipNext = {},
        onSeekTo = {},
        onOpenPlayerApp = {},
        onOpenOutputSwitcher = {},
        modifier = modifier,
    )
}

@Composable
private fun Ios27MediaPlatterImpl(
    mediaState: YasMediaUiState,
    useLightGlass: Boolean,
    onTogglePlayPause: () -> Unit,
    onSkipPrevious: () -> Unit,
    onSkipNext: () -> Unit,
    onSeekTo: (Long) -> Unit,
    onOpenPlayerApp: () -> Unit,
    onOpenOutputSwitcher: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val haptic = LocalHapticFeedback.current
    val primary = if (useLightGlass) Color(0xFF141414) else Color.White
    val secondary = primary.copy(alpha = 0.68f)
    val timestampColor = primary.copy(alpha = 0.58f)

    // Decode artwork once per Icon instance with zero allocation on recomposition.
    val artworkBitmap =
        remember(mediaState.artwork) { decodeArtworkBitmap(mediaState.artwork, context) }

    var expanded by remember { mutableStateOf(false) }
    val artworkSize by
        animateDpAsState(
            targetValue = if (expanded) ExpandedArtSize else CompactArtSize,
            animationSpec = PosterDpSpring,
            label = "Ios27MediaArtSize",
        )
    val artworkCorner by
        animateDpAsState(
            targetValue = if (expanded) ExpandedArtCorner else CompactArtCorner,
            animationSpec = PosterDpSpring,
            label = "Ios27MediaArtCorner",
        )

    // Live position ticker while playing so elapsed/remaining advance smoothly every second.
    val durationMs = mediaState.durationMs.coerceAtLeast(0L)
    var livePositionMs by
        remember(mediaState.positionMs, mediaState.durationMs, mediaState.title) {
            mutableLongStateOf(mediaState.positionMs.coerceIn(0L, durationMs.coerceAtLeast(0L)))
        }
    var isScrubbing by remember { mutableStateOf(false) }
    var scrubFraction by remember { mutableFloatStateOf(0f) }

    LaunchedEffect(mediaState.isPlaying, mediaState.positionMs, durationMs) {
        livePositionMs =
            if (durationMs > 0L) mediaState.positionMs.coerceIn(0L, durationMs) else 0L
        if (!mediaState.isPlaying || durationMs <= 0L) return@LaunchedEffect
        while (true) {
            delay(1000L)
            if (!isScrubbing) {
                livePositionMs = (livePositionMs + 1000L).coerceAtMost(durationMs)
            }
        }
    }

    val displayFraction =
        when {
            durationMs <= 0L -> 0f
            isScrubbing -> scrubFraction.coerceIn(0f, 1f)
            else -> (livePositionMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f)
        }
    val displayPositionMs =
        if (durationMs > 0L) (displayFraction * durationMs).roundToLong().coerceIn(0L, durationMs)
        else 0L
    val remainingMs = (durationMs - displayPositionMs).coerceAtLeast(0L)

    val titleText =
        when {
            mediaState.title.isNotBlank() -> mediaState.title
            mediaState.hasMedia -> mediaState.appName.ifBlank { "Now Playing" }
            else -> "Not Playing"
        }
    val subtitleText =
        when {
            mediaState.artist.isNotBlank() -> mediaState.artist
            mediaState.appName.isNotBlank() -> mediaState.appName
            mediaState.deviceName.isNotBlank() -> mediaState.deviceName
            else -> ""
        }

    val toggleExpanded = {
        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        expanded = !expanded
    }

    Ios27GlassSurface(
        cornerRadius = Ios27Tokens.MediaPlatterCorner,
        useLightGlass = useLightGlass,
        modifier = modifier.fillMaxWidth().padding(horizontal = 14.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        Column(
            modifier =
                Modifier.fillMaxWidth()
                    .animateContentSize(animationSpec = PosterSizeSpring)
                    .padding(horizontal = 18.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (expanded) {
                // Expanded Full-Art Cover Card: centered 240 dp artwork above title + AirPlay row.
                Box(
                    modifier = Modifier.fillMaxWidth(),
                    contentAlignment = Alignment.Center,
                ) {
                    MediaArtworkBox(
                        bitmap = artworkBitmap,
                        size = artworkSize,
                        cornerRadius = artworkCorner,
                        useLightGlass = useLightGlass,
                        primary = primary,
                        onClick = toggleExpanded,
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TrackMetadataColumn(
                        title = titleText,
                        subtitle = subtitleText,
                        primary = primary,
                        secondary = secondary,
                        enabled = mediaState.hasMedia,
                        onClick = onOpenPlayerApp,
                        modifier = Modifier.weight(1f),
                    )
                    AirPlayOutputButton(
                        useLightGlass = useLightGlass,
                        primary = primary,
                        onClick = onOpenOutputSwitcher,
                    )
                }
            } else {
                // Compact Header Row: 52 dp artwork + title/artist + 32 dp circular AirPlay button.
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    MediaArtworkBox(
                        bitmap = artworkBitmap,
                        size = artworkSize,
                        cornerRadius = artworkCorner,
                        useLightGlass = useLightGlass,
                        primary = primary,
                        onClick = toggleExpanded,
                    )
                    TrackMetadataColumn(
                        title = titleText,
                        subtitle = subtitleText,
                        primary = primary,
                        secondary = secondary,
                        enabled = mediaState.hasMedia,
                        onClick = onOpenPlayerApp,
                        modifier = Modifier.weight(1f),
                    )
                    AirPlayOutputButton(
                        useLightGlass = useLightGlass,
                        primary = primary,
                        onClick = onOpenOutputSwitcher,
                    )
                }
            }

            // Interactive Liquid Glass Scrubber + Tabular Timestamps.
            Ios27LiquidGlassScrubber(
                fraction = displayFraction,
                durationMs = durationMs,
                positionMs = displayPositionMs,
                remainingMs = remainingMs,
                isScrubbing = isScrubbing,
                useLightGlass = useLightGlass,
                timestampColor = timestampColor,
                onScrubStart = { startFrac ->
                    isScrubbing = true
                    scrubFraction = startFrac
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                },
                onScrubChange = { nextFrac -> scrubFraction = nextFrac },
                onScrubEnd = { finalFrac ->
                    isScrubbing = false
                    if (durationMs > 0L) {
                        val targetMs = (finalFrac * durationMs).roundToLong().coerceIn(0L, durationMs)
                        livePositionMs = targetMs
                        onSeekTo(targetMs)
                    }
                },
                onScrubCancel = { isScrubbing = false },
            )

            // Transport Controls: Prev (30 dp), Play/Pause (38 dp), Next (30 dp).
            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 2.dp),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                SkipTransportButton(
                    icon = Icons.Rounded.FastRewind,
                    contentDescription = "Previous",
                    kickDirection = -1f,
                    tint = primary.copy(alpha = if (mediaState.hasMedia) 0.96f else 0.42f),
                    enabled = mediaState.hasMedia,
                    onClick = {
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onSkipPrevious()
                    },
                )
                PlayPauseTransportButton(
                    isPlaying = mediaState.isPlaying,
                    tint = primary.copy(alpha = if (mediaState.hasMedia) 1f else 0.48f),
                    enabled = mediaState.hasMedia,
                    onClick = {
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onTogglePlayPause()
                    },
                )
                SkipTransportButton(
                    icon = Icons.Rounded.FastForward,
                    contentDescription = "Next",
                    kickDirection = 1f,
                    tint = primary.copy(alpha = if (mediaState.hasMedia) 0.96f else 0.42f),
                    enabled = mediaState.hasMedia,
                    onClick = {
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onSkipNext()
                    },
                )
            }
        }
    }
}

@Composable
private fun MediaArtworkBox(
    bitmap: ImageBitmap?,
    size: Dp,
    cornerRadius: Dp,
    useLightGlass: Boolean,
    primary: Color,
    onClick: () -> Unit,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val pressScale by
        animateFloatAsState(
            targetValue = if (pressed) 0.95f else 1f,
            animationSpec =
                if (pressed) Ios27Tokens.PressDownSpring else Ios27Tokens.PosterSpring,
            label = "Ios27MediaArtPress",
        )
    val shape = RoundedCornerShape(cornerRadius)
    val fallbackBg =
        if (useLightGlass) Color(0x26000000) else Color(0x24FFFFFF)

    Box(
        modifier =
            Modifier.size(size)
                .graphicsLayer {
                    scaleX = pressScale
                    scaleY = pressScale
                }
                .ios27AgslControlCenterTile(
                    cornerRadius = cornerRadius,
                    useLightGlass = useLightGlass,
                    tint = fallbackBg,
                    forceStandalone = true,
                )
                .clip(shape)
                .clickable(
                    interactionSource = interactionSource,
                    indication = null,
                    onClick = onClick,
                ),
        contentAlignment = Alignment.Center,
    ) {
        if (bitmap != null) {
            Image(
                bitmap = bitmap,
                contentDescription = "Album artwork",
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            Icon(
                imageVector = Icons.Rounded.MusicNote,
                contentDescription = "Album artwork placeholder",
                tint = primary.copy(alpha = 0.65f),
                modifier = Modifier.size((size * 0.42f).coerceIn(24.dp, 68.dp)),
            )
        }
    }
}

@Composable
private fun TrackMetadataColumn(
    title: String,
    subtitle: String,
    primary: Color,
    secondary: Color,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier =
            modifier.clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                enabled = enabled,
                onClick = onClick,
            ),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(
            text = title,
            color = primary,
            fontSize = 15.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.basicMarquee(iterations = 1),
        )
        if (subtitle.isNotBlank()) {
            Text(
                text = subtitle,
                color = secondary,
                fontSize = 13.sp,
                fontWeight = FontWeight.Normal,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.basicMarquee(iterations = 1),
            )
        }
    }
}

@Composable
private fun AirPlayOutputButton(
    useLightGlass: Boolean,
    primary: Color,
    onClick: () -> Unit,
) {
    Ios27GlassCircleButton(
        size = 32.dp,
        onClick = onClick,
        useLightGlass = useLightGlass,
        pressScaleTarget = 0.88f,
    ) {
        Icon(
            imageVector = Icons.Rounded.GraphicEq,
            contentDescription = "Audio output",
            tint = primary.copy(alpha = 0.92f),
            modifier = Modifier.size(17.dp),
        )
    }
}

@Composable
private fun Ios27LiquidGlassScrubber(
    fraction: Float,
    durationMs: Long,
    positionMs: Long,
    remainingMs: Long,
    isScrubbing: Boolean,
    useLightGlass: Boolean,
    timestampColor: Color,
    onScrubStart: (Float) -> Unit,
    onScrubChange: (Float) -> Unit,
    onScrubEnd: (Float) -> Unit,
    onScrubCancel: () -> Unit,
) {
    val trackHeight by
        animateDpAsState(
            targetValue = if (isScrubbing) 8.5.dp else 4.5.dp,
            animationSpec = HudDpSpring,
            label = "Ios27ScrubberHeight",
        )
    val trackColor =
        if (useLightGlass) Color(0x3D000000) else Color.White.copy(alpha = 0.24f)
    val fillColor =
        if (useLightGlass) Color(0xD9141414) else Color.White.copy(alpha = if (isScrubbing) 0.98f else 0.86f)

    var trackWidthPx by remember { mutableIntStateOf(1) }
    var dragFraction by remember { mutableFloatStateOf(fraction) }
    val latestOnScrubStart by rememberUpdatedState(onScrubStart)
    val latestOnScrubChange by rememberUpdatedState(onScrubChange)
    val latestOnScrubEnd by rememberUpdatedState(onScrubEnd)
    val latestOnScrubCancel by rememberUpdatedState(onScrubCancel)

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        // Generous 24 dp vertical touch target housing the animated 4.5 dp -> 8.5 dp capsule track.
        Box(
            modifier =
                Modifier.fillMaxWidth()
                    .height(24.dp)
                    .onSizeChanged { trackWidthPx = it.width.coerceAtLeast(1) }
                    .pointerInput(durationMs) {
                        if (durationMs <= 0L) return@pointerInput
                        detectHorizontalDragGestures(
                            onDragStart = { offset ->
                                val startFrac = (offset.x / trackWidthPx.toFloat()).coerceIn(0f, 1f)
                                dragFraction = startFrac
                                latestOnScrubStart(startFrac)
                            },
                            onHorizontalDrag = { change, _ ->
                                change.consume()
                                val nextFrac =
                                    (change.position.x / trackWidthPx.toFloat()).coerceIn(0f, 1f)
                                dragFraction = nextFrac
                                latestOnScrubChange(nextFrac)
                            },
                            onDragEnd = { latestOnScrubEnd(dragFraction) },
                            onDragCancel = { latestOnScrubCancel() },
                        )
                    },
            contentAlignment = Alignment.Center,
        ) {
            Box(
                modifier =
                    Modifier.fillMaxWidth()
                        .height(trackHeight)
                        .ios27AgslControlSlider(
                            cornerRadius = trackHeight / 2,
                            progressProvider = { fraction.coerceIn(0f, 1f) },
                            maxLuminance = 0.94f,
                            useLightGlass = useLightGlass,
                            dragGlowProvider = { if (isScrubbing) 1f else 0f },
                            isHorizontal = true,
                            forceStandalone = true,
                        ),
            )
        }

        val tabularStyle =
            TextStyle(
                color = timestampColor,
                fontSize = 11.sp,
                fontWeight = FontWeight.Medium,
                fontFeatureSettings = "tnum",
            )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = if (durationMs > 0L) formatElapsed(positionMs) else "-:--",
                style = tabularStyle,
            )
            Text(
                text = if (durationMs > 0L) "-${formatElapsed(remainingMs)}" else "--:--",
                style = tabularStyle,
            )
        }
    }
}

@Composable
private fun PlayPauseTransportButton(
    isPlaying: Boolean,
    tint: Color,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val scope = rememberCoroutineScope()
    val tapPulse = remember { Animatable(1f) }
    val pressScale by
        animateFloatAsState(
            targetValue = if (pressed) 0.84f else 1f,
            animationSpec =
                if (pressed) Ios27Tokens.MediaSnapSpring else Ios27Tokens.MediaMorphSpring,
            label = "Ios27PlayPressScale",
        )

    Box(
        modifier =
            Modifier.size(48.dp)
                .graphicsLayer {
                    val s = pressScale * tapPulse.value
                    scaleX = s
                    scaleY = s
                }
                .clip(CircleShape)
                .clickable(
                    interactionSource = interactionSource,
                    indication = null,
                    enabled = enabled,
                    onClick = {
                        scope.launch {
                            tapPulse.animateTo(0.86f, Ios27Tokens.MediaSnapSpring)
                            tapPulse.animateTo(1f, Ios27Tokens.MediaMorphSpring)
                        }
                        onClick()
                    },
                ),
        contentAlignment = Alignment.Center,
    ) {
        AnimatedContent(
            targetState = isPlaying,
            transitionSpec = {
                (fadeIn(Ios27Tokens.MediaSnapSpring) +
                    scaleIn(
                        initialScale = 0.72f,
                        animationSpec = Ios27Tokens.MediaMorphSpring,
                    )) togetherWith
                    (fadeOut(Ios27Tokens.MediaSnapSpring) +
                        scaleOut(
                            targetScale = 0.72f,
                            animationSpec = Ios27Tokens.MediaSnapSpring,
                        ))
            },
            label = "Ios27PlayPauseMorph",
        ) { playing ->
            Icon(
                imageVector = if (playing) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                contentDescription = if (playing) "Pause" else "Play",
                tint = tint,
                modifier = Modifier.size(38.dp),
            )
        }
    }
}

@Composable
private fun SkipTransportButton(
    icon: ImageVector,
    contentDescription: String,
    kickDirection: Float,
    tint: Color,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val scope = rememberCoroutineScope()
    val kickOffsetPx = remember { Animatable(0f) }
    val pressScale by
        animateFloatAsState(
            targetValue = if (pressed) 0.86f else 1f,
            animationSpec =
                if (pressed) Ios27Tokens.MediaSnapSpring else Ios27Tokens.MediaMorphSpring,
            label = "Ios27SkipPressScale",
        )

    Box(
        modifier =
            Modifier.size(44.dp)
                .graphicsLayer {
                    scaleX = pressScale
                    scaleY = pressScale
                    translationX = kickOffsetPx.value
                }
                .clip(CircleShape)
                .clickable(
                    interactionSource = interactionSource,
                    indication = null,
                    enabled = enabled,
                    onClick = {
                        scope.launch {
                            // Apple MediaControls/Skip.ca directional impulse -> SkipKickSpring overshoot settle.
                            kickOffsetPx.snapTo(kickDirection * 14f)
                            kickOffsetPx.animateTo(0f, Ios27Tokens.SkipKickSpring)
                        }
                        onClick()
                    },
                ),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = tint,
            modifier = Modifier.size(30.dp),
        )
    }
}

private fun decodeArtworkBitmap(icon: Icon?, context: android.content.Context): ImageBitmap? {
    if (icon == null) return null
    return runCatching {
            val drawable = icon.loadDrawable(context) ?: return@runCatching null
            if (drawable is BitmapDrawable) {
                val bmp = drawable.bitmap
                if (bmp != null && !bmp.isRecycled) {
                    return@runCatching bmp.asImageBitmap()
                }
            }
            val width =
                drawable.intrinsicWidth.takeIf { it > 0 }?.coerceAtMost(ARTWORK_FALLBACK_PX)
                    ?: ARTWORK_FALLBACK_PX
            val height =
                drawable.intrinsicHeight.takeIf { it > 0 }?.coerceAtMost(ARTWORK_FALLBACK_PX)
                    ?: ARTWORK_FALLBACK_PX
            val out = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(out)
            drawable.setBounds(0, 0, width, height)
            drawable.draw(canvas)
            out.asImageBitmap()
        }
        .getOrNull()
}

private fun formatElapsed(ms: Long): String {
    val totalSeconds = (ms / 1000L).coerceAtLeast(0L)
    val minutes = totalSeconds / 60L
    val seconds = totalSeconds % 60L
    return "$minutes:${seconds.toString().padStart(2, '0')}"
}
