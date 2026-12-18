/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.yasvara.qs.hyperos4

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.telephony.TelephonyManager
import android.text.format.DateFormat
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.NotificationsNone
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
private fun rememberLiveClockMillis(): Long {
    val context = LocalContext.current
    var nowMillis by remember { mutableLongStateOf(System.currentTimeMillis()) }
    DisposableEffect(context) {
        val receiver =
            object : BroadcastReceiver() {
                override fun onReceive(ctx: Context?, intent: Intent?) {
                    nowMillis = System.currentTimeMillis()
                }
            }
        val filter =
            IntentFilter().apply {
                addAction(Intent.ACTION_TIME_TICK)
                addAction(Intent.ACTION_TIME_CHANGED)
                addAction(Intent.ACTION_TIMEZONE_CHANGED)
                addAction(Intent.ACTION_LOCALE_CHANGED)
            }
        context.registerReceiver(receiver, filter)
        onDispose { runCatching { context.unregisterReceiver(receiver) } }
    }
    return nowMillis
}

@Composable
private fun rememberCarrierName(): String {
    val context = LocalContext.current
    return remember(context) {
        runCatching {
                val tm = context.getSystemService(TelephonyManager::class.java)
                tm?.networkOperatorName?.takeIf { it.isNotBlank() }
                    ?: tm?.simOperatorName?.takeIf { it.isNotBlank() }
                    ?: ""
            }
            .getOrDefault("")
    }
}

/**
 * 1:1 HyperOS 4 (`OS4.0.4.0.XOLCNXM`) Control Center header (`125.dp` height):
 * - Top-end: `12.sp` carrier label (clears camera cutout).
 * - Bottom-start: `14.sp` bold localized date.
 * - No edit or settings buttons in the header.
 */
@Composable
fun HyperOs4Header(
    modifier: Modifier = Modifier,
) {
    val nowMillis = rememberLiveClockMillis()
    val carrierText = rememberCarrierName()
    val dateText =
        remember(nowMillis) {
            val pattern = DateFormat.getBestDateTimePattern(Locale.getDefault(), "EEEMMMd")
            SimpleDateFormat(pattern, Locale.getDefault()).format(Date(nowMillis))
        }

    Box(
        modifier =
            modifier
                .fillMaxWidth()
                .height(HyperOs4Tokens.HeaderHeight)
                .padding(top = 42.dp, bottom = 10.dp),
    ) {
        if (carrierText.isNotEmpty()) {
            Text(
                text = carrierText,
                color = Color(0xCCFFFFFF),
                fontSize = HyperOs4Tokens.HeaderCarrierSize,
                fontWeight = FontWeight.Normal,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.align(Alignment.TopEnd),
            )
        }

        Text(
            text = dateText,
            color = Color(0xF5FFFFFF),
            fontSize = HyperOs4Tokens.HeaderDateSize,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.align(Alignment.BottomStart),
        )
    }
}

/**
 * Notification Shade Big-Clock Header:
 * - HyperOS 4 (`isColorOs = false`): Big `48sp` tabular white Clock top-left + `13.5sp` Date below
 *   + right-aligned Carrier, starting below the display cutout.
 * - ColorOS 16 (`isColorOs = true`): Starts below the display cutout (`>= 40dp`), with Band 1
 *   (`54dp`) holding `12sp` Date + `36sp` bold Clock on the left and a `34dp` frosted glass
 *   notification-bell emblem on the right, followed by a `2dp` spacer and Row 2 (`22dp`) holding
 *   `12.5sp` Carrier with `140dp` end clearance to align horizontally with the right-side status
 *   icons without overlap.
 */
@Composable
fun YasNotificationShadeHeader(
    isColorOs: Boolean,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val view = LocalView.current
    val density = LocalDensity.current
    val cutoutBottomDp =
        remember(view, density) {
            val cutoutTopPx = view.rootWindowInsets?.displayCutout?.safeInsetTop ?: 0
            val minCutoutPx = with(density) { 40.dp.roundToPx() }
            with(density) { maxOf(cutoutTopPx, minCutoutPx).toDp() }
        }
    val appliedStatusBarTopDp = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    val effectiveTopPadDp = (cutoutBottomDp - appliedStatusBarTopDp).coerceAtLeast(0.dp)

    val nowMillis = rememberLiveClockMillis()
    val carrierText = rememberCarrierName()
    val is24Hour = DateFormat.is24HourFormat(context)

    val timeText =
        remember(nowMillis, is24Hour) {
            SimpleDateFormat(if (is24Hour) "HH:mm" else "h:mm", Locale.getDefault())
                .format(Date(nowMillis))
        }
    val dateText =
        remember(nowMillis) {
            val pattern = DateFormat.getBestDateTimePattern(Locale.getDefault(), "EEEMMMd")
            SimpleDateFormat(pattern, Locale.getDefault()).format(Date(nowMillis))
        }

    if (!isColorOs) {
        Column(
            modifier =
                modifier
                    .fillMaxWidth()
                    .padding(
                        start = 24.dp,
                        end = 24.dp,
                        top = effectiveTopPadDp + 10.dp,
                        bottom = 8.dp,
                    ),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = timeText,
                style =
                    TextStyle(
                        color = Color.White,
                        fontSize = 48.sp,
                        lineHeight = 50.sp,
                        fontWeight = FontWeight.Medium,
                        fontFeatureSettings = "tnum",
                    ),
                maxLines = 1,
            )
            Row(
                modifier = Modifier.fillMaxWidth().height(20.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = dateText,
                    color = Color(0xE6FFFFFF),
                    fontSize = 13.5.sp,
                    letterSpacing = 0.4.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                )
                if (carrierText.isNotEmpty()) {
                    Text(
                        text = carrierText,
                        color = Color(0xCCFFFFFF),
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.Normal,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    } else {
        Column(
            modifier =
                modifier
                    .fillMaxWidth()
                    .padding(
                        start = 22.dp,
                        end = 22.dp,
                        top = effectiveTopPadDp,
                        bottom = 8.dp,
                    ),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().height(54.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.Top,
            ) {
                Column {
                    Text(
                        text = dateText,
                        style =
                            TextStyle(
                                color = Color(0xE6FFFFFF),
                                fontSize = 12.sp,
                                lineHeight = 14.sp,
                                fontWeight = FontWeight.Medium,
                            ),
                        maxLines = 1,
                    )
                    Text(
                        text = timeText,
                        style =
                            TextStyle(
                                color = Color.White,
                                fontSize = 36.sp,
                                lineHeight = 38.sp,
                                fontWeight = FontWeight.Bold,
                                fontFeatureSettings = "tnum",
                            ),
                        maxLines = 1,
                    )
                }

                Box(
                    modifier =
                        Modifier.size(34.dp)
                            .clip(CircleShape)
                            .background(Color(0x2EFFFFFF))
                            .border(0.75.dp, Color(0x52FFFFFF), CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.NotificationsNone,
                        contentDescription = "Notifications",
                        tint = Color.White,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }

            Spacer(modifier = Modifier.height(2.dp))

            Box(
                modifier = Modifier.fillMaxWidth().height(22.dp).padding(end = 140.dp),
                contentAlignment = Alignment.CenterStart,
            ) {
                if (carrierText.isNotEmpty()) {
                    Text(
                        text = carrierText,
                        color = Color(0xCCFFFFFF),
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}
