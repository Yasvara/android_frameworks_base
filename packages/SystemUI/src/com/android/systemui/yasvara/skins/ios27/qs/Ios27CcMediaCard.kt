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
import android.graphics.Canvas
import android.graphics.drawable.Icon as AndroidIcon
import android.media.AudioManager
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.lerp
import androidx.compose.ui.unit.sp
import com.android.systemui.yasvara.qs.engine.YasQsKeyguardGuard
import com.android.systemui.yasvara.qs.hyperos4.YasControlCenterMediaInteractor
import com.android.systemui.yasvara.qs.hyperos4.YasMediaUiState
import com.android.systemui.yasvara.skins.ios27.Ios27Fonts
import com.android.systemui.yasvara.skins.ios27.Ios27GlassSurface
import com.android.systemui.yasvara.skins.ios27.Ios27Symbol
import com.android.systemui.yasvara.skins.ios27.Ios27SymbolIcon
import com.android.systemui.yasvara.skins.ios27.Ios27Tokens
import com.android.systemui.yasvara.skins.ios27.core.ios27AgslControlSlider
import com.android.systemui.yasvara.skins.ios27.core.ios27AgslDetailBackdrop
import com.android.systemui.yasvara.ui.yasSpringScaleLayer
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val VOLUME_CHANGED_ACTION = "android.media.VOLUME_CHANGED_ACTION"

@Composable
private fun rememberArtworkBitmap(icon: AndroidIcon?, sizePx: Int): ImageBitmap? {
    val context = LocalContext.current
    var bitmap by remember(icon, sizePx) { mutableStateOf<ImageBitmap?>(null) }
    LaunchedEffect(icon, sizePx) {
        if (icon == null) {
            bitmap = null
            return@LaunchedEffect
        }
        bitmap =
            withContext(Dispatchers.IO) {
                runCatching {
                        val drawable = icon.loadDrawable(context) ?: return@runCatching null
                        val bmp = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
                        val canvas = Canvas(bmp)
                        drawable.setBounds(0, 0, sizePx, sizePx)
                        drawable.draw(canvas)
                        bmp.asImageBitmap()
                    }
                    .getOrNull()
            }
    }
    return bitmap
}

private fun formatDurationMs(ms: Long): String {
    val totalSec = (ms / 1000L).coerceAtLeast(0L)
    val mins = totalSec / 60L
    val secs = totalSec % 60L
    return String.format("%d:%02d", mins, secs)
}

/**
 * 1:1 iOS 27.2.1 (`24B156`) 2×2 Now Playing Liquid Glass Platter
 * (`EXACT_LAYOUTS_AND_METRICS.md §1.5`, `ref/04_control_center_page1.png`):
 * - `155.9 dp` square (`Ios27Tokens.CcSliderHeight`), continuous `31.1 dp` corner radius
 *   (`Ios27Tokens.CcMediumModuleCorner`).
 * - Top row: `53.3 × 53.3 dp` rounded-square album artwork (`12.5 dp` radius, `Color(0x22FFFFFF)`,
 *   completely blank when `artwork == null`) + `40.6 dp` circular AirPlay routing button
 *   (`Color(0x1EFFFFFF)`, `Ios27Symbol.AIRPLAY_AUDIO` at `19.dp`).
 * - Middle: `"Not Playing"` (or track title) in `Ios27Fonts.sfuiSemiBold` `15.sp`; subtitle is
 *   omitted completely when `!mediaState.hasMedia` and shown in `Ios27Fonts.sfuiRegular` `12.5.sp`
 *   only during active media.
 * - Bottom: Genuine baked SF Symbols (`BACKWARD_FILL` `23.dp`, `PLAY_FILL`/`PAUSE_FILL` `26.dp`,
 *   `FORWARD_FILL` `23.dp`), dimmed `0.56f` prev/next and bright `0.95f` Play when idle.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun Ios27CcMediaPlatter(
    mediaState: YasMediaUiState,
    mediaInteractor: YasControlCenterMediaInteractor,
    editMode: Boolean,
    onExpandDetail: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val artwork = rememberArtworkBitmap(mediaState.artwork, sizePx = 192)
    val cardInteraction = remember { MutableInteractionSource() }
    val cardPressed by cardInteraction.collectIsPressedAsState()
    val cardScale by
        animateFloatAsState(
            targetValue = if (cardPressed && !editMode) 1.025f else 1f,
            animationSpec =
                if (cardPressed) Ios27Tokens.PressDownSpring else Ios27Tokens.PressReleaseSpring,
            label = "Ios27MediaCardScale",
        )

    val titleText =
        if (mediaState.hasMedia && mediaState.title.isNotBlank()) {
            mediaState.title
        } else {
            "Not Playing"
        }
    val subtitleText =
        if (mediaState.hasMedia) {
            mediaState.artist.takeIf { it.isNotBlank() }
                ?: mediaState.appName.takeIf { it.isNotBlank() }
        } else {
            null
        }

    Ios27GlassSurface(
        cornerRadius = Ios27Tokens.CcMediumModuleCorner,
        modifier =
            modifier
                .yasSpringScaleLayer { cardScale }
                .combinedClickable(
                    interactionSource = cardInteraction,
                    indication = null,
                    enabled = !editMode,
                    onClick = onExpandDetail,
                    onLongClick = onExpandDetail,
                ),
        contentAlignment = Alignment.Center,
    ) {
        // Subtle ambient artwork bloom behind the glass card when active media has cover art
        if (artwork != null) {
            Image(
                bitmap = artwork,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                alpha = 0.24f,
                modifier = Modifier.fillMaxSize(),
            )
            Box(
                modifier =
                    Modifier.fillMaxSize()
                        .background(
                            Brush.verticalGradient(
                                colors = listOf(Color(0x28000000), Color(0x7A000000))
                            )
                        )
            )
        }

        BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
            val side = minOf(maxWidth, maxHeight)
            val pad = (side * 0.09f).coerceIn(9.dp, 14.dp)
            val artSize = (side * 0.34f).coerceIn(36.dp, 53.3.dp)
            val airPlaySize = (side * 0.26f).coerceIn(28.dp, 40.6.dp)
            val transportBtn = (side * 0.23f).coerceIn(26.dp, 36.dp)
            val playBtn = (side * 0.245f).coerceIn(28.dp, 38.dp)
            val compactCard = side < 138.dp

            Column(
                modifier = Modifier.fillMaxSize().padding(pad),
                verticalArrangement = Arrangement.SpaceBetween,
            ) {
                // Top Row: Blank/artwork square + AirPlay button
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.Top,
                ) {
                    Box(
                        modifier =
                            Modifier.size(artSize)
                                .clip(RoundedCornerShape(if (compactCard) 9.dp else 12.5.dp))
                                .background(Color(0x22FFFFFF)),
                        contentAlignment = Alignment.Center,
                    ) {
                        if (artwork != null) {
                            Image(
                                bitmap = artwork,
                                contentDescription = titleText,
                                contentScale = ContentScale.Crop,
                                modifier = Modifier.fillMaxSize(),
                            )
                        }
                    }

                    AirPlayCircleButton(
                        size = airPlaySize,
                        iconSize = if (compactCard) 15.dp else 19.dp,
                        enabled = !editMode,
                        onClick = { mediaInteractor.openOutputSwitcher(mediaState) },
                    )
                }

                // Middle: Single-line "Not Playing" when idle; Title + Artist/App when active
                Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
                    Text(
                        text = titleText,
                        color = Color.White,
                        fontFamily = Ios27Fonts.sfuiSemiBold,
                        fontSize = if (compactCard) 13.sp else 15.sp,
                        lineHeight = if (compactCard) 15.sp else 18.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.basicMarquee(iterations = 1),
                    )
                    if (subtitleText != null) {
                        Text(
                            text = subtitleText,
                            color = Color.White.copy(alpha = 0.68f),
                            fontFamily = Ios27Fonts.sfuiRegular,
                            fontSize = if (compactCard) 11.sp else 12.5.sp,
                            lineHeight = if (compactCard) 12.5.sp else 14.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.basicMarquee(iterations = 1),
                        )
                    }
                }

                // Bottom: Baked SF Symbol transport controls
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Ios27TransportButton(
                        symbol = Ios27Symbol.BACKWARD_FILL,
                        contentDescription = "Previous",
                        buttonSize = transportBtn,
                        iconSize = if (compactCard) 17.dp else 23.dp,
                        enabled = mediaState.hasMedia && !editMode,
                        tintAlpha = if (mediaState.hasMedia) 0.94f else 0.56f,
                        useKickSpring = true,
                        onClick = { mediaInteractor.skipPrevious(mediaState) },
                    )

                    Ios27PlayPauseButton(
                        isPlaying = mediaState.isPlaying,
                        enabled = mediaState.hasMedia && !editMode,
                        buttonSize = playBtn,
                        iconSize = if (compactCard) 20.dp else 26.dp,
                        tintAlpha = 0.95f,
                        onClick = { mediaInteractor.togglePlayPause(mediaState) },
                    )

                    Ios27TransportButton(
                        symbol = Ios27Symbol.FORWARD_FILL,
                        contentDescription = "Next",
                        buttonSize = transportBtn,
                        iconSize = if (compactCard) 17.dp else 23.dp,
                        enabled = mediaState.hasMedia && !editMode,
                        tintAlpha = if (mediaState.hasMedia) 0.94f else 0.56f,
                        useKickSpring = true,
                        onClick = { mediaInteractor.skipNext(mediaState) },
                    )
                }
            }
        }
    }
}

/**
 * 1:1 iOS 27.2.1 Now Playing Expanded Detail Overlay (`ref/05_cc_media_detail.png`):
 * - Centered `widthIn(max = 360.dp)` borderless live-glass card (`Ios27GlassSurface`,
 *   `Ios27Tokens.CcExpandedCorner` = `39.5 dp`) with vertical scroll for landscape safety.
 * - Large rounded album artwork square (completely blank muted translucent square when idle).
 * - `"Not Playing"` single-line title when idle (never displays `"iPhone"` subtitle), or active
 *   title + artist/app subtitle alongside waveform/routing indicator.
 * - Interactive horizontal track scrubber (`-:--` / `--:--` when idle), large baked SF Symbol
 *   transport controls, live `AudioManager.STREAM_MUSIC` volume scrubber flanked by
 *   `SPEAKER_FILL` / `SPEAKER_WAVE_3_FILL`, and centered `AirPlay` capsule pill.
 */
@Composable
fun Ios27CcMediaDetailOverlay(
    mediaState: YasMediaUiState,
    mediaInteractor: YasControlCenterMediaInteractor,
    onDismiss: () -> Unit,
    sourceRect: Rect? = null,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val density = LocalDensity.current
    val artwork = rememberArtworkBitmap(mediaState.artwork, sizePx = 512)
    val scope = rememberCoroutineScope()
    val reveal = remember { Animatable(0f) }
    var dismissing by remember { mutableStateOf(false) }
    val openedAtMs = remember { android.os.SystemClock.uptimeMillis() }

    LaunchedEffect(Unit) {
        reveal.animateTo(1f, Ios27Tokens.PosterSpring)
    }

    fun triggerDismiss() {
        if (dismissing) return
        if (android.os.SystemClock.uptimeMillis() - openedAtMs < 280L) return
        dismissing = true
        scope.launch {
            reveal.animateTo(0f, Ios27Tokens.PressDownSpring)
            onDismiss()
        }
    }

    DisposableEffect(Unit) {
        YasQsKeyguardGuard.setSecondarySheetOpen(true)
        onDispose { YasQsKeyguardGuard.setSecondarySheetOpen(false) }
    }
    BackHandler(enabled = true) { triggerDismiss() }

    // Live media scrubber state
    val duration = mediaState.durationMs.coerceAtLeast(0L)
    var isScrubbing by remember { mutableStateOf(false) }
    var scrubFraction by remember { mutableFloatStateOf(0f) }
    var livePositionMs by remember(mediaState.positionMs, mediaState.token) {
        mutableStateOf(mediaState.positionMs.coerceAtLeast(0L))
    }

    LaunchedEffect(mediaState.positionMs, mediaState.isPlaying, duration) {
        livePositionMs = mediaState.positionMs.coerceAtLeast(0L)
        if (mediaState.isPlaying && duration > 0L) {
            while (true) {
                delay(500L)
                if (!isScrubbing) {
                    livePositionMs = (livePositionMs + 500L).coerceAtMost(duration)
                }
            }
        }
    }

    val activeFraction =
        if (isScrubbing) {
            scrubFraction
        } else if (duration > 0L) {
            (livePositionMs.toFloat() / duration.toFloat()).coerceIn(0f, 1f)
        } else {
            0f
        }

    val displayedPositionMs =
        if (duration > 0L) (activeFraction * duration).toLong() else 0L
    val remainingMs = (duration - displayedPositionMs).coerceAtLeast(0L)

    // Live STREAM_MUSIC volume synced with AudioManager
    val audioManager = remember(context) { context.getSystemService(AudioManager::class.java) }
    fun readVolumeFraction(): Float {
        val am = audioManager ?: return 0.5f
        return runCatching {
                val min = am.getStreamMinVolume(AudioManager.STREAM_MUSIC)
                val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(min + 1)
                val cur = am.getStreamVolume(AudioManager.STREAM_MUSIC)
                ((cur - min).toFloat() / (max - min).toFloat()).coerceIn(0f, 1f)
            }
            .getOrDefault(0.5f)
    }

    var isScrubbingVolume by remember { mutableStateOf(false) }
    var volumeFraction by remember { mutableFloatStateOf(readVolumeFraction()) }

    DisposableEffect(context, audioManager) {
        val receiver =
            object : BroadcastReceiver() {
                override fun onReceive(ctx: Context?, intent: Intent?) {
                    if (!isScrubbingVolume) {
                        volumeFraction = readVolumeFraction()
                    }
                }
            }
        runCatching {
            context.registerReceiver(
                receiver,
                IntentFilter(VOLUME_CHANGED_ACTION),
                Context.RECEIVER_NOT_EXPORTED,
            )
        }
        onDispose { runCatching { context.unregisterReceiver(receiver) } }
    }

    fun applyVolumeFraction(f: Float) {
        val clamped = f.coerceIn(0f, 1f)
        volumeFraction = clamped
        val am = audioManager ?: return
        runCatching {
            val min = am.getStreamMinVolume(AudioManager.STREAM_MUSIC)
            val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(min + 1)
            val target = (min + (max - min) * clamped).roundToInt().coerceIn(min, max)
            am.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0)
        }
    }

    val titleText =
        if (mediaState.hasMedia && mediaState.title.isNotBlank()) {
            mediaState.title
        } else {
            "Not Playing"
        }
    val subtitleText =
        if (mediaState.hasMedia) {
            mediaState.artist.takeIf { it.isNotBlank() }
                ?: mediaState.appName.takeIf { it.isNotBlank() }
        } else {
            null
        }
    val airPlayLabel =
        if (mediaState.hasMedia && mediaState.deviceName.isNotBlank()) {
            mediaState.deviceName
        } else {
            "AirPlay"
        }

    BoxWithConstraints(
        modifier = modifier.fillMaxSize(),
        contentAlignment = Alignment.TopStart,
    ) {
        val isCompactHeight = maxHeight < 560.dp
        val p = reveal.value.coerceIn(0f, 1.04f)
        val pClamped = p.coerceIn(0f, 1f)

        // True 1:1 Apple CCUIContentModuleContainerTransition shared-container bounds morph:
        // smoothly interpolates exact (x, y, width, height, cornerRadius) from the 2×2 Media card
        // (`155.9×155.9 dp`, `r = 31.1 dp`) to the centered expanded Media card (`328×516 dp`,
        // `r = 39.5 dp`) with ZERO non-uniform scaleX/scaleY text or icon squashing!
        val targetWidthDp =
            (maxWidth - Ios27Tokens.CcHorizontalMargin * 2f).coerceIn(280.dp, 352.dp)
        val targetHeightDp =
            if (isCompactHeight) (maxHeight - 40.dp).coerceIn(280.dp, 420.dp)
            else 516.dp.coerceAtMost(maxHeight - 88.dp)
        val targetLeftDp = (maxWidth - targetWidthDp) * 0.5f
        val targetTopDp = (maxHeight - targetHeightDp) * 0.5f

        val hasSource = sourceRect != null && sourceRect.width > 1f && sourceRect.height > 1f
        val startWidthDp =
            if (hasSource) with(density) { sourceRect!!.width.toDp() } else targetWidthDp * 0.88f
        val startHeightDp =
            if (hasSource) with(density) { sourceRect!!.height.toDp() } else targetHeightDp * 0.88f
        val startLeftDp =
            if (hasSource) with(density) { sourceRect!!.left.toDp() }
            else (maxWidth - startWidthDp) * 0.5f
        val startTopDp =
            if (hasSource) with(density) { sourceRect!!.top.toDp() }
            else (maxHeight - startHeightDp) * 0.5f

        val curWidthDp = lerp(startWidthDp, targetWidthDp, pClamped).coerceAtLeast(100.dp)
        val curHeightDp = lerp(startHeightDp, targetHeightDp, pClamped).coerceAtLeast(100.dp)
        val curLeftPx = with(density) { lerp(startLeftDp, targetLeftDp, pClamped).toPx() }
        val curTopPx = with(density) { lerp(startTopDp, targetTopDp, pClamped).toPx() }
        val curCornerDp = lerp(Ios27Tokens.CcMediumModuleCorner, Ios27Tokens.CcExpandedCorner, pClamped)
        val contentReveal = ((pClamped - 0.18f) / 0.82f).coerceIn(0f, 1f)

        // Pure translucent dim veil (NEVER opaque PASSCODE_BACKDROP!) so live SurfaceFlinger Kaca
        // ARCH_IOS27_GLASS shines vividly through the morphing Media card (`ref/05_cc_media_detail.png`)!
        Box(
            modifier =
                Modifier.fillMaxSize()
                    .graphicsLayer { alpha = pClamped * 0.22f }
                    .background(Color.Black)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = { triggerDismiss() },
                    ),
        )

        Ios27GlassSurface(
            cornerRadius = curCornerDp,
            modifier =
                Modifier.offset { IntOffset(curLeftPx.roundToInt(), curTopPx.roundToInt()) }
                    .size(width = curWidthDp, height = curHeightDp)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = {},
                    ),
            contentAlignment = Alignment.TopCenter,
        ) {
            if (artwork != null) {
                Image(
                    bitmap = artwork,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    alpha = 0.22f,
                    modifier = Modifier.matchParentSize(),
                )
                Box(
                    modifier =
                        Modifier.matchParentSize()
                            .background(
                                Brush.verticalGradient(
                                    colors = listOf(Color(0x28000000), Color(0x8C000000))
                                )
                            )
                )
            }

            Column(
                modifier =
                    Modifier.fillMaxSize()
                        .verticalScroll(rememberScrollState(), enabled = pClamped > 0.92f)
                        .padding(
                            horizontal = lerp(14.dp, 22.dp, pClamped),
                            vertical = lerp(14.dp, 22.dp, pClamped),
                        ),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(if (isCompactHeight) 12.dp else 16.dp),
            ) {
                // Shared-bounds Artwork Square smoothly growing from 53.3 dp -> full inner card width!
                val maxArtDp = (targetWidthDp - 44.dp).coerceAtMost(if (isCompactHeight) 156.dp else 284.dp)
                val curArtDp = lerp(53.3.dp, maxArtDp, pClamped)
                val curArtCorner = lerp(12.5.dp, 22.dp, pClamped)
                Box(
                    modifier =
                        Modifier.align(if (pClamped < 0.45f) Alignment.Start else Alignment.CenterHorizontally)
                            .size(curArtDp)
                            .clip(RoundedCornerShape(curArtCorner))
                            .background(Color(0x22FFFFFF))
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null,
                                enabled = mediaState.hasMedia,
                            ) {
                                mediaInteractor.openPlayerApp(mediaState)
                                triggerDismiss()
                            },
                    contentAlignment = Alignment.Center,
                ) {
                    if (artwork != null) {
                        Image(
                            bitmap = artwork,
                            contentDescription = titleText,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                }

                // Expanded controls reveal cleanly once container height clears compact 2×2 bounds
                Column(
                    modifier =
                        Modifier.fillMaxWidth()
                            .graphicsLayer { alpha = contentReveal },
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(if (isCompactHeight) 12.dp else 16.dp),
                ) {

                // Track Title (+ optional active subtitle) + waveform dots indicator
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Text(
                            text = titleText,
                            color = Color.White,
                            fontFamily = Ios27Fonts.sfuiSemiBold,
                            fontSize = 17.sp,
                            lineHeight = 20.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.basicMarquee(iterations = 1),
                        )
                        if (subtitleText != null) {
                            Text(
                                text = subtitleText,
                                color = Color.White.copy(alpha = 0.68f),
                                fontFamily = Ios27Fonts.sfuiRegular,
                                fontSize = 14.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.basicMarquee(iterations = 1),
                            )
                        }
                    }

                    // Subtle 6-dot waveform indicator matching ref/05_cc_media_detail.png
                    Row(
                        modifier =
                            Modifier.padding(start = 12.dp)
                                .clickable(
                                    interactionSource = remember { MutableInteractionSource() },
                                    indication = null,
                                    onClick = { mediaInteractor.openOutputSwitcher(mediaState) },
                                ),
                        horizontalArrangement = Arrangement.spacedBy(3.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        repeat(6) {
                            Box(
                                modifier =
                                    Modifier.size(2.6.dp)
                                        .clip(CircleShape)
                                        .background(
                                            Color.White.copy(
                                                alpha = if (mediaState.isPlaying) 0.82f else 0.48f
                                            )
                                        ),
                            )
                        }
                    }
                }

                // Interactive Horizontal Scrubber Track + Timestamps
                Ios27MediaScrubber(
                    fraction = activeFraction,
                    enabled = duration > 0L,
                    isScrubbing = isScrubbing,
                    elapsedLabel = if (duration > 0L) formatDurationMs(displayedPositionMs) else "-:--",
                    remainingLabel = if (duration > 0L) "-${formatDurationMs(remainingMs)}" else "--:--",
                    onScrubStart = { startFrac ->
                        isScrubbing = true
                        scrubFraction = startFrac
                    },
                    onScrubDelta = { nextFrac ->
                        scrubFraction = nextFrac
                    },
                    onScrubEnd = { finalFrac ->
                        isScrubbing = false
                        if (duration > 0L) {
                            val targetMs = (finalFrac * duration).toLong()
                            livePositionMs = targetMs
                            mediaInteractor.seekTo(mediaState, targetMs)
                        }
                    },
                )

                // Large Transport Controls Row (BACKWARD_FILL / PLAY_FILL|PAUSE_FILL / FORWARD_FILL)
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Ios27TransportButton(
                        symbol = Ios27Symbol.BACKWARD_FILL,
                        contentDescription = "Previous",
                        buttonSize = 48.dp,
                        iconSize = 30.dp,
                        enabled = mediaState.hasMedia,
                        tintAlpha = if (mediaState.hasMedia) 0.94f else 0.56f,
                        useKickSpring = true,
                        onClick = { mediaInteractor.skipPrevious(mediaState) },
                    )

                    Ios27PlayPauseButton(
                        isPlaying = mediaState.isPlaying,
                        enabled = mediaState.hasMedia,
                        buttonSize = 56.dp,
                        iconSize = 36.dp,
                        tintAlpha = 0.96f,
                        onClick = { mediaInteractor.togglePlayPause(mediaState) },
                    )

                    Ios27TransportButton(
                        symbol = Ios27Symbol.FORWARD_FILL,
                        contentDescription = "Next",
                        buttonSize = 48.dp,
                        iconSize = 30.dp,
                        enabled = mediaState.hasMedia,
                        tintAlpha = if (mediaState.hasMedia) 0.94f else 0.56f,
                        useKickSpring = true,
                        onClick = { mediaInteractor.skipNext(mediaState) },
                    )
                }

                // Live Volume Bar Row flanked by baked SPEAKER_FILL & SPEAKER_WAVE_3_FILL
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Ios27SymbolIcon(
                        symbol = Ios27Symbol.SPEAKER_FILL,
                        tint = Color.White.copy(alpha = 0.56f),
                        contentDescription = "Lower volume",
                        modifier = Modifier.size(15.dp),
                    )
                    Ios27MediaVolumeBar(
                        fraction = volumeFraction,
                        isScrubbing = isScrubbingVolume,
                        onScrubStart = { startFrac ->
                            isScrubbingVolume = true
                            applyVolumeFraction(startFrac)
                        },
                        onScrubDelta = { nextFrac -> applyVolumeFraction(nextFrac) },
                        onScrubEnd = { finalFrac ->
                            applyVolumeFraction(finalFrac)
                            isScrubbingVolume = false
                        },
                        modifier = Modifier.weight(1f),
                    )
                    Ios27SymbolIcon(
                        symbol = Ios27Symbol.SPEAKER_WAVE_3_FILL,
                        tint = Color.White.copy(alpha = 0.56f),
                        contentDescription = "Raise volume",
                        modifier = Modifier.size(18.dp),
                    )
                }

                // Bottom AirPlay Output Capsule Pill (matches ref/05_cc_media_detail.png)
                AirPlayCapsuleChip(
                    label = airPlayLabel,
                    onClick = { mediaInteractor.openOutputSwitcher(mediaState) },
                )
                }
            }
        }
    }
}

@Composable
private fun Ios27MediaScrubber(
    fraction: Float,
    enabled: Boolean,
    isScrubbing: Boolean,
    elapsedLabel: String,
    remainingLabel: String,
    onScrubStart: (Float) -> Unit,
    onScrubDelta: (Float) -> Unit,
    onScrubEnd: (Float) -> Unit,
) {
    var trackWidthPx by remember { mutableIntStateOf(1) }
    var dragFraction by remember { mutableFloatStateOf(fraction) }
    val currentOnScrubStart by rememberUpdatedState(onScrubStart)
    val currentOnScrubDelta by rememberUpdatedState(onScrubDelta)
    val currentOnScrubEnd by rememberUpdatedState(onScrubEnd)

    val trackScaleY by
        animateFloatAsState(
            targetValue = if (isScrubbing) 1.55f else 1f,
            animationSpec = Ios27Tokens.HudSpring,
            label = "Ios27ScrubScaleY",
        )

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(
            modifier =
                Modifier.fillMaxWidth()
                    .height(22.dp)
                    .onSizeChanged { trackWidthPx = it.width.coerceAtLeast(1) }
                    .pointerInput(enabled) {
                        if (!enabled) return@pointerInput
                        detectTapGestures { offset ->
                            val tapped = (offset.x / trackWidthPx.toFloat()).coerceIn(0f, 1f)
                            dragFraction = tapped
                            currentOnScrubStart(tapped)
                            currentOnScrubEnd(tapped)
                        }
                    }
                    .pointerInput(enabled) {
                        if (!enabled) return@pointerInput
                        detectHorizontalDragGestures(
                            onDragStart = { offset ->
                                val start = (offset.x / trackWidthPx.toFloat()).coerceIn(0f, 1f)
                                dragFraction = start
                                currentOnScrubStart(start)
                            },
                            onHorizontalDrag = { change, dragAmount ->
                                change.consume()
                                val delta = dragAmount / trackWidthPx.toFloat()
                                dragFraction = (dragFraction + delta).coerceIn(0f, 1f)
                                currentOnScrubDelta(dragFraction)
                            },
                            onDragEnd = { currentOnScrubEnd(dragFraction) },
                            onDragCancel = { currentOnScrubEnd(dragFraction) },
                        )
                    },
            contentAlignment = Alignment.CenterStart,
        ) {
            Box(
                modifier =
                    Modifier.fillMaxWidth()
                        .height(7.dp)
                        .graphicsLayer { scaleY = trackScaleY }
                        .clip(CircleShape)
                        .background(Color(0x38FFFFFF)),
            ) {
                Box(
                    modifier =
                        Modifier.fillMaxWidth(fraction.coerceIn(0f, 1f))
                            .fillMaxHeight()
                            .clip(CircleShape)
                            .background(Color.White.copy(alpha = if (enabled) 0.90f else 0.36f)),
                )
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = elapsedLabel,
                color = Color.White.copy(alpha = 0.52f),
                fontFamily = Ios27Fonts.sfuiMedium,
                fontSize = 11.5.sp,
            )
            Text(
                text = remainingLabel,
                color = Color.White.copy(alpha = 0.52f),
                fontFamily = Ios27Fonts.sfuiMedium,
                fontSize = 11.5.sp,
            )
        }
    }
}

@Composable
private fun Ios27MediaVolumeBar(
    fraction: Float,
    isScrubbing: Boolean,
    onScrubStart: (Float) -> Unit,
    onScrubDelta: (Float) -> Unit,
    onScrubEnd: (Float) -> Unit,
    modifier: Modifier = Modifier,
) {
    var trackWidthPx by remember { mutableIntStateOf(1) }
    var dragFraction by remember { mutableFloatStateOf(fraction) }
    val currentOnScrubStart by rememberUpdatedState(onScrubStart)
    val currentOnScrubDelta by rememberUpdatedState(onScrubDelta)
    val currentOnScrubEnd by rememberUpdatedState(onScrubEnd)

    val trackScaleY by
        animateFloatAsState(
            targetValue = if (isScrubbing) 1.55f else 1f,
            animationSpec = Ios27Tokens.HudSpring,
            label = "Ios27MediaVolScaleY",
        )

    Box(
        modifier =
            modifier
                .height(22.dp)
                .onSizeChanged { trackWidthPx = it.width.coerceAtLeast(1) }
                .pointerInput(Unit) {
                    detectTapGestures { offset ->
                        val tapped = (offset.x / trackWidthPx.toFloat()).coerceIn(0f, 1f)
                        dragFraction = tapped
                        currentOnScrubStart(tapped)
                        currentOnScrubEnd(tapped)
                    }
                }
                .pointerInput(Unit) {
                    detectHorizontalDragGestures(
                        onDragStart = { offset ->
                            val start = (offset.x / trackWidthPx.toFloat()).coerceIn(0f, 1f)
                            dragFraction = start
                            currentOnScrubStart(start)
                        },
                        onHorizontalDrag = { change, dragAmount ->
                            change.consume()
                            val delta = dragAmount / trackWidthPx.toFloat()
                            dragFraction = (dragFraction + delta).coerceIn(0f, 1f)
                            currentOnScrubDelta(dragFraction)
                        },
                        onDragEnd = { currentOnScrubEnd(dragFraction) },
                        onDragCancel = { currentOnScrubEnd(dragFraction) },
                    )
                },
        contentAlignment = Alignment.CenterStart,
    ) {
        Box(
            modifier =
                Modifier.fillMaxWidth()
                    .height(7.dp)
                    .graphicsLayer { scaleY = trackScaleY }
                    .ios27AgslControlSlider(
                        cornerRadius = 3.5.dp,
                        progressProvider = { fraction.coerceIn(0f, 1f) },
                        maxLuminance = 0.94f,
                        isHorizontal = true,
                        forceStandalone = true,
                    ),
        )
    }
}

@Composable
private fun Ios27PlayPauseButton(
    isPlaying: Boolean,
    enabled: Boolean,
    buttonSize: Dp,
    iconSize: Dp,
    tintAlpha: Float,
    onClick: () -> Unit,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val pressScale by
        animateFloatAsState(
            targetValue = if (pressed && enabled) 0.84f else 1f,
            animationSpec =
                if (pressed) Ios27Tokens.MediaSnapSpring else Ios27Tokens.MediaMorphSpring,
            label = "Ios27PlayPauseScale",
        )

    Box(
        modifier =
            Modifier.size(buttonSize)
                .yasSpringScaleLayer { pressScale }
                .clip(CircleShape)
                .clickable(
                    interactionSource = interactionSource,
                    indication = null,
                    enabled = enabled,
                    onClick = onClick,
                ),
        contentAlignment = Alignment.Center,
    ) {
        AnimatedContent(
            targetState = isPlaying,
            transitionSpec = {
                (fadeIn(animationSpec = Ios27Tokens.MediaSnapSpring) +
                    scaleIn(initialScale = 0.72f, animationSpec = Ios27Tokens.MediaSnapSpring))
                    .togetherWith(
                        fadeOut(animationSpec = Ios27Tokens.MediaSnapSpring) +
                            scaleOut(
                                targetScale = 0.72f,
                                animationSpec = Ios27Tokens.MediaSnapSpring,
                            )
                    )
            },
            label = "Ios27PlayPauseGlyphMorph",
        ) { playing ->
            Ios27SymbolIcon(
                symbol = if (playing) Ios27Symbol.PAUSE_FILL else Ios27Symbol.PLAY_FILL,
                tint = Color.White.copy(alpha = tintAlpha),
                contentDescription = if (playing) "Pause" else "Play",
                modifier = Modifier.size(iconSize),
            )
        }
    }
}

@Composable
private fun Ios27TransportButton(
    symbol: Ios27Symbol,
    contentDescription: String,
    buttonSize: Dp,
    iconSize: Dp,
    enabled: Boolean,
    tintAlpha: Float,
    useKickSpring: Boolean,
    onClick: () -> Unit,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val scale by
        animateFloatAsState(
            targetValue = if (pressed && enabled) 0.84f else 1f,
            animationSpec =
                when {
                    pressed -> Ios27Tokens.PressDownSpring
                    useKickSpring -> Ios27Tokens.SkipKickSpring
                    else -> Ios27Tokens.PressReleaseSpring
                },
            label = "Ios27TransportScale",
        )

    Box(
        modifier =
            Modifier.size(buttonSize)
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
            tint = Color.White.copy(alpha = tintAlpha),
            contentDescription = contentDescription,
            modifier = Modifier.size(iconSize),
        )
    }
}

@Composable
private fun AirPlayCircleButton(
    size: Dp,
    iconSize: Dp,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val scale by
        animateFloatAsState(
            targetValue = if (pressed && enabled) 1.06f else 1f,
            animationSpec =
                if (pressed) Ios27Tokens.PressDownSpring else Ios27Tokens.PressReleaseSpring,
            label = "Ios27AirPlayCircleScale",
        )

    Box(
        modifier =
            Modifier.size(size)
                .yasSpringScaleLayer { scale }
                .clip(CircleShape)
                .background(Color(0x1EFFFFFF))
                .clickable(
                    interactionSource = interactionSource,
                    indication = null,
                    enabled = enabled,
                    onClick = onClick,
                ),
        contentAlignment = Alignment.Center,
    ) {
        Ios27SymbolIcon(
            symbol = Ios27Symbol.AIRPLAY_AUDIO,
            tint = Color.White.copy(alpha = 0.94f),
            contentDescription = "Audio output",
            modifier = Modifier.size(iconSize),
        )
    }
}

@Composable
private fun AirPlayCapsuleChip(
    label: String,
    onClick: () -> Unit,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val scale by
        animateFloatAsState(
            targetValue = if (pressed) 0.93f else 1f,
            animationSpec =
                if (pressed) Ios27Tokens.PressDownSpring else Ios27Tokens.PressReleaseSpring,
            label = "Ios27AirPlayCapsuleScale",
        )

    Row(
        modifier =
            Modifier.yasSpringScaleLayer { scale }
                .clip(CircleShape)
                .background(Color(0x24FFFFFF))
                .clickable(
                    interactionSource = interactionSource,
                    indication = null,
                    onClick = onClick,
                )
                .padding(horizontal = 16.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(7.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Ios27SymbolIcon(
            symbol = Ios27Symbol.AIRPLAY_AUDIO,
            tint = Color.White.copy(alpha = 0.92f),
            modifier = Modifier.size(16.dp),
        )
        Text(
            text = label,
            color = Color.White.copy(alpha = 0.92f),
            fontFamily = Ios27Fonts.sfuiMedium,
            fontSize = 14.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
