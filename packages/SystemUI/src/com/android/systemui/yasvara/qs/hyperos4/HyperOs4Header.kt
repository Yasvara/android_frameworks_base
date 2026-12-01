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
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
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
 * 1:1 HyperOS 4 (`OS4.0.4.0.XOLCNXM`) Control Center top header (`control_center_header_view.xml`):
 * Sits cleanly BELOW the camera punch-hole (`WindowInsets.statusBars`):
 * - Row 1 right: Carrier label (`Emergency calls only` / `Indosat Ooredoo`, `12sp`).
 * - Row 2 left: Localized Date (`Tue, Oct 27`, `14sp` medium white); Row 2 right holds AOSP's live
 *   Status Icons + Battery translated cleanly below the punch-hole by `ShadeHeaderController`.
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

    // Starts at 42dp below y=0 (clears 40dp camera cutout -> Row 1 Carrier 42..60dp,
    // Row 2 Date 66..92dp aligned 1:1 with `ShadeHeaderController` live status icons!).
    Column(
        modifier = modifier.fillMaxWidth().padding(top = 42.dp, bottom = 2.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().height(18.dp),
            horizontalArrangement = Arrangement.End,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (carrierText.isNotEmpty()) {
                Text(
                    text = carrierText,
                    color = Color(0xCCFFFFFF),
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Normal,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth().height(26.dp),
            horizontalArrangement = Arrangement.Start,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = dateText,
                color = Color(0xF5FFFFFF),
                fontSize = 14.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/**
 * 1:1 Notification Shade Big-Clock Header (Photo 4 — left = ColorOS 16, right = HyperOS 4):
 * - HyperOS 4 (`isColorOs = false`): Big `48sp` tabular white Clock top-left + `14sp` Date below +
 *   right-aligned Carrier (`miui_ns_notification_header_view.xml`).
 * - ColorOS 16 (`isColorOs = true`): `13sp` Date ABOVE `42sp` bold Clock ABOVE `12sp` Carrier on
 *   left + frosted glass notification-bell emblem on top-right.
 */
@Composable
fun YasNotificationShadeHeader(
    isColorOs: Boolean,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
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
        // 1:1 HyperOS 4 Notification Shade Header (Photo 1 right — top=42dp clears 40dp cutout!)
        Column(
            modifier =
                modifier.fillMaxWidth().padding(start = 24.dp, end = 24.dp, top = 42.dp, bottom = 8.dp),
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
        // 1:1 ColorOS 16 Notification Shade Header (`COS_CPH2841`: notification_center_header_top_margin=34dp!):
        // Bell (34..72dp) aligns 1:1 with CC Edit/Settings (34..72dp), and Carrier + StatusIcons
        // sit at EXACTLY y=86..110dp in BOTH Notif Shade & CC (0px vertical jump on horizontal switch!).
        Row(
            modifier =
                modifier.fillMaxWidth().padding(start = 22.dp, end = 22.dp, top = 34.dp, bottom = 8.dp),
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
                Box(
                    modifier = Modifier.height(24.dp),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    if (carrierText.isNotEmpty()) {
                        Text(
                            text = carrierText,
                            color = Color(0xCCFFFFFF),
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }

            Box(
                modifier =
                    Modifier.size(38.dp)
                        .clip(CircleShape)
                        .background(Color(0x2EFFFFFF))
                        .border(0.75.dp, Color(0x52FFFFFF), CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Rounded.NotificationsNone,
                    contentDescription = "Notifications",
                    tint = Color.White,
                    modifier = Modifier.size(20.dp),
                )
            }
        }
    }
}
