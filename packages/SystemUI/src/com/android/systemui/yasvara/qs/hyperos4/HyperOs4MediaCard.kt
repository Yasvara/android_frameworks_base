/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.yasvara.qs.hyperos4

import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Podcasts
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.SkipPrevious
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.android.systemui.yasvara.qs.LocalYasBlurRegionCollector
import com.android.systemui.yasvara.qs.yasGlassRegion
import com.android.systemui.yasvara.skin.LocalYasSkinTokens
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 2x2 (`157.dp`, `r=24.dp`) HyperOS 4 Media Card.
 * Displays `42.dp` (`10.dp` radius) album cover art, output-switcher chip, marquee title/artist,
 * and `40.dp` prev / play-pause / next transport buttons.
 */
@Composable
fun HyperOs4MediaCard(
    mediaState: YasMediaUiState,
    onPlayPause: () -> Unit,
    onPrev: () -> Unit,
    onNext: () -> Unit,
    onOpenApp: () -> Unit,
    onOpenOutputSwitcher: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val hasGlass = LocalYasBlurRegionCollector.current != null
    val tokens = LocalYasSkinTokens.current
    val shape = RoundedCornerShape(HyperOs4Tokens.CardCornerRadius)
    val baseBg =
        if (hasGlass) tokens.inactiveGlassSurface else tokens.inactiveSurface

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
                        val sizePx = 192
                        val bmp = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
                        val canvas = Canvas(bmp)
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
                .height(HyperOs4Tokens.TallModuleHeight)
                .yasGlassRegion(cornerRadius = HyperOs4Tokens.CardCornerRadius)
                .clip(shape)
                .background(baseBg)
                .border(0.75.dp, HyperOs4Tokens.LuminousBorder, shape)
                .clickable(onClick = onOpenApp),
    ) {
        artworkBitmap?.let { art ->
            Image(
                bitmap = art,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                alpha = if (hasGlass) 0.42f else 0.52f,
                modifier = Modifier.fillMaxSize(),
            )
            Box(
                modifier =
                    Modifier.fillMaxSize()
                        .background(
                            Brush.verticalGradient(
                                colors = listOf(Color(0x33000000), Color(0xA6000000))
                            )
                        )
            )
        }

        Column(
            modifier = Modifier.fillMaxSize().padding(12.dp),
            verticalArrangement = Arrangement.SpaceBetween,
        ) {
            // Top Row: 42.dp cover (10.dp radius) + Output Switcher chip.
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.Top,
            ) {
                Box(
                    modifier =
                        Modifier.size(HyperOs4Tokens.MediaCoverSize)
                            .clip(RoundedCornerShape(HyperOs4Tokens.MediaCoverCornerRadius))
                            .background(Color(0x28FFFFFF)),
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
                            modifier = Modifier.size(22.dp),
                        )
                    }
                }

                Box(
                    modifier =
                        Modifier.size(30.dp)
                            .clip(CircleShape)
                            .background(Color(0x28FFFFFF))
                            .clickable(onClick = onOpenOutputSwitcher),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Podcasts,
                        contentDescription = "Audio output",
                        tint = Color.White,
                        modifier = Modifier.size(17.dp),
                    )
                }
            }

            // Middle: Song title & Artist / Idle copy.
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text =
                        if (mediaState.hasMedia && mediaState.title.isNotBlank()) {
                            mediaState.title
                        } else {
                            "Not playing"
                        },
                    color = Color.White,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.basicMarquee(iterations = 1),
                )
                val secondary =
                    when {
                        mediaState.artist.isNotBlank() -> mediaState.artist
                        mediaState.deviceName.isNotBlank() -> mediaState.deviceName
                        mediaState.appName.isNotBlank() -> mediaState.appName
                        else -> "Tap audio output"
                    }
                Text(
                    text = secondary,
                    color = Color(0xA6FFFFFF),
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.Normal,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.basicMarquee(iterations = 1),
                )
            }

            // Bottom: 40.dp Prev / Play-Pause / Next transport buttons.
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                MediaTransportIcon(
                    icon = Icons.Rounded.SkipPrevious,
                    contentDescription = "Previous",
                    enabled = mediaState.hasMedia,
                    onClick = onPrev,
                )
                val playInteraction = remember { MutableInteractionSource() }
                val playPressed by playInteraction.collectIsPressedAsState()
                val playScale by
                    animateFloatAsState(
                        targetValue = if (playPressed) 0.86f else 1f,
                        animationSpec =
                            if (playPressed) {
                                HyperOs4Tokens.ToggleSpring
                            } else {
                                HyperOs4Tokens.ReleaseSpring
                            },
                        label = "HyperPlayScale",
                    )
                Box(
                    modifier =
                        Modifier.size(HyperOs4Tokens.MediaTransportButtonSize)
                            .graphicsLayer {
                                scaleX = playScale
                                scaleY = playScale
                            }
                            .clip(CircleShape)
                            .background(
                                if (mediaState.hasMedia) Color(0x36FFFFFF) else Color(0x18FFFFFF)
                            )
                            .clickable(
                                interactionSource = playInteraction,
                                indication = null,
                                enabled = mediaState.hasMedia,
                                onClick = onPlayPause,
                            ),
                    contentAlignment = Alignment.Center,
                ) {
                    AnimatedContent(
                        targetState = mediaState.isPlaying,
                        label = "HyperPlayMorph",
                    ) { playing ->
                        Icon(
                            imageVector =
                                if (playing) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                            contentDescription = if (playing) "Pause" else "Play",
                            tint = Color.White.copy(alpha = if (mediaState.hasMedia) 1f else 0.45f),
                            modifier = Modifier.size(22.dp),
                        )
                    }
                }
                MediaTransportIcon(
                    icon = Icons.Rounded.SkipNext,
                    contentDescription = "Next",
                    enabled = mediaState.hasMedia,
                    onClick = onNext,
                )
            }
        }
    }
}

@Composable
private fun MediaTransportIcon(
    icon: ImageVector,
    contentDescription: String,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val scale by
        animateFloatAsState(
            targetValue = if (pressed) 0.86f else 1f,
            animationSpec =
                if (pressed) HyperOs4Tokens.ToggleSpring else HyperOs4Tokens.ReleaseSpring,
            label = "HyperTransportScale",
        )
    Box(
        modifier =
            Modifier.size(HyperOs4Tokens.MediaTransportButtonSize)
                .graphicsLayer {
                    scaleX = scale
                    scaleY = scale
                }
                .clip(CircleShape)
                .clickable(
                    interactionSource = interactionSource,
                    indication = null,
                    enabled = enabled,
                    onClick = onClick,
                ),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = Color.White.copy(alpha = if (enabled) 0.94f else 0.36f),
            modifier = Modifier.size(22.dp),
        )
    }
}
