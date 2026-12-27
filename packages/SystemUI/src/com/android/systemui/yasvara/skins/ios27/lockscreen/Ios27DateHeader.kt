/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.yasvara.skins.ios27.lockscreen

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.text.format.DateFormat
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.android.systemui.yasvara.skins.ios27.Ios27Fonts
import com.android.systemui.yasvara.skins.ios27.Ios27Tokens
import com.android.systemui.yasvara.skins.ios27.core.Ios27SpringSpec
import com.android.systemui.yasvara.skins.ios27.core.Ios27SpringValue
import com.android.systemui.yasvara.skins.ios27.core.ios27AgslStatusBarFeather
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * 1:1 iOS 27.2.1 (`24B156`) Lock Screen Cover Sheet date & lock-shackle header calibrated against
 * `02_lockscreen_coversheet.png` & `EXACT_LAYOUTS_AND_METRICS.md §2.1`:
 * - Genuine AGSL `coverSheetStatusBarFeatherBlur` (`blurRadius = 3 pt`, variable `sb_blur_notch`
 *   gradient mask via [ios27AgslStatusBarFeather]) replacing Compose `Brush.verticalGradient`.
 * - Zero-GC `Choreographer` spring padlock shackle ([Ios27LockShackleGlyph]) driven by
 *   `SpringBoardUIServices/lock@3x-d73.ca` (`k=300, c=50, m=2`) with 0 recompositions during unlock.
 * - Binary-proven `CSProminentSubtitleDateView` + `PosterKit.loctable` date format (`"EEE MMM d"`,
 *   comma omitted -> exact `Thu Dec 24`) driven by broadcast receiver (zero polling).
 */
@Composable
fun Ios27DateHeader(
    useLightGlass: Boolean,
    isLocked: Boolean,
    modifier: Modifier = Modifier,
    showDateLine: Boolean = true,
    showPadlock: Boolean = false,
    featherStrengthProvider: () -> Float = { 1f },
) {
    val contentColor by
        animateColorAsState(
            targetValue = if (useLightGlass) Color(0xD9141414) else Color(0xE0FFFFFF),
            animationSpec = Ios27Tokens.ColorSpring,
            label = "Ios27DateHeaderColor",
        )
    val shadowColor = if (useLightGlass) Color(0x26FFFFFF) else Color(0x38000000)

    Box(modifier = modifier.fillMaxWidth()) {
        // Genuine AGSL `coverSheetStatusBarFeatherBlur` (blurRadius = 3 pt + sb_blur_notch mask)
        Box(
            modifier =
                Modifier.fillMaxWidth()
                    .height(STATUS_BAR_FEATHER_HEIGHT)
                    .ios27AgslStatusBarFeather(
                        strengthProvider = featherStrengthProvider,
                        blurRadius = 3.dp,
                        useLightGlass = useLightGlass,
                        darkScrimAlpha = if (useLightGlass) 0.14f else 0.24f,
                    ),
        )

        if (showPadlock && isLocked) {
            Box(
                modifier =
                    Modifier.fillMaxWidth()
                        .padding(top = PADLOCK_TOP_INSET),
                contentAlignment = Alignment.TopCenter,
            ) {
                Ios27LockShackleGlyph(
                    isLocked = true,
                    tint = contentColor,
                )
            }
        }

        if (showDateLine) {
            val dateText = rememberLiveIos27DateText()
            Row(
                modifier =
                    Modifier.fillMaxWidth()
                        .padding(top = DATE_HEADER_TOP_INSET),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = dateText,
                    style =
                        TextStyle(
                            fontFamily = Ios27Fonts.sfuiSemiBold,
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 21.5.sp,
                            letterSpacing = (-0.2).sp,
                            color = contentColor,
                            shadow =
                                Shadow(
                                    color = shadowColor,
                                    offset = Offset(0f, 1.5f),
                                    blurRadius = 4f,
                                ),
                        ),
                    maxLines = 1,
                )
            }
        }
    }
}

/**
 * 16 dp iOS 27 padlock glyph driven by zero-GC [Ios27SpringValue] (`k=300, c=50, m=2`) in
 * `drawBehind` with pre-allocated [Path] and [Stroke] cache — 0 heap allocations per frame.
 */
@Composable
private fun Ios27LockShackleGlyph(
    isLocked: Boolean,
    tint: Color,
    modifier: Modifier = Modifier,
) {
    val drawTick = remember { mutableIntStateOf(0) }
    val unlockSpring = remember {
        Ios27SpringValue(
            initialValue = if (isLocked) 0f else 1f,
            spec = Ios27SpringSpec.StateSettle,
            onUpdate = { drawTick.intValue = drawTick.intValue + 1 },
        )
    }
    DisposableEffect(Unit) { onDispose { unlockSpring.cancel() } }
    LaunchedEffect(isLocked) {
        unlockSpring.animateTo(if (isLocked) 0f else 1f, Ios27SpringSpec.StateSettle)
    }

    val shacklePath = remember { Path() }
    var cachedStrokeWidth = remember { -1f }
    var cachedStroke = remember { Stroke(width = 2f, cap = StrokeCap.Round, join = StrokeJoin.Round) }

    Box(
        modifier =
            modifier.size(width = 14.dp, height = 16.dp).drawBehind {
                drawTick.intValue
                val unlockProgress = unlockSpring.value.coerceIn(0f, 1f)
                val w = size.width
                val h = size.height
                val strokePx = (w * 0.135f).coerceAtLeast(1.4f)
                if (strokePx != cachedStrokeWidth) {
                    cachedStrokeWidth = strokePx
                    cachedStroke =
                        Stroke(
                            width = strokePx,
                            cap = StrokeCap.Round,
                            join = StrokeJoin.Round,
                        )
                }

                val bodyW = w * 0.80f
                val bodyH = h * 0.48f
                val bodyLeft = (w - bodyW) * 0.5f
                val bodyTop = h - bodyH
                val bodyCorner = w * 0.17f

                val shackleW = bodyW * 0.62f
                val shackleRadius = shackleW * 0.5f
                val shackleLeft = (w - shackleW) * 0.5f
                val shackleRight = shackleLeft + shackleW
                val shackleArcTop = strokePx * 0.6f
                val shackleArcCenterY = shackleArcTop + shackleRadius
                val shackleBaseY = bodyTop + strokePx * 0.4f

                val liftY = -h * 0.14f * unlockProgress
                val swingDeg = 28f * unlockProgress
                withTransform({
                    translate(left = 0f, top = liftY)
                    rotate(
                        degrees = swingDeg,
                        pivot = Offset(x = shackleRight, y = shackleBaseY),
                    )
                }) {
                    shacklePath.reset()
                    shacklePath.moveTo(shackleLeft, shackleBaseY - h * 0.08f * unlockProgress)
                    shacklePath.lineTo(shackleLeft, shackleArcCenterY)
                    shacklePath.cubicTo(
                        shackleLeft,
                        shackleArcTop,
                        shackleRight,
                        shackleArcTop,
                        shackleRight,
                        shackleArcCenterY,
                    )
                    shacklePath.lineTo(shackleRight, shackleBaseY)
                    drawPath(path = shacklePath, color = tint, style = cachedStroke)
                }

                drawRoundRect(
                    color = tint,
                    topLeft = Offset(bodyLeft, bodyTop),
                    size = Size(bodyW, bodyH),
                    cornerRadius = CornerRadius(bodyCorner, bodyCorner),
                )
            },
    )
}

@Composable
private fun rememberLiveIos27DateText(): String {
    val context = LocalContext.current
    var dateText by remember { mutableStateOf(formatCurrentIos27Date()) }

    DisposableEffect(context) {
        dateText = formatCurrentIos27Date()

        val receiver =
            object : BroadcastReceiver() {
                override fun onReceive(ctx: Context?, intent: Intent?) {
                    val updated = formatCurrentIos27Date()
                    if (updated != dateText) {
                        dateText = updated
                    }
                }
            }
        val filter =
            IntentFilter().apply {
                addAction(Intent.ACTION_TIME_TICK)
                addAction(Intent.ACTION_DATE_CHANGED)
                addAction(Intent.ACTION_TIME_CHANGED)
                addAction(Intent.ACTION_TIMEZONE_CHANGED)
                addAction(Intent.ACTION_LOCALE_CHANGED)
            }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            context.registerReceiver(receiver, filter)
        }
        onDispose {
            runCatching { context.unregisterReceiver(receiver) }
        }
    }

    return dateText
}

private fun formatCurrentIos27Date(): String {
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
    return formatted.replace(",", "").replace(MULTI_SPACE_REGEX, " ").trim()
}

private val MULTI_SPACE_REGEX = Regex("\\s{2,}")
private val STATUS_BAR_FEATHER_HEIGHT = 64.dp
private val PADLOCK_TOP_INSET = 38.dp
private val DATE_HEADER_TOP_INSET = 56.dp
