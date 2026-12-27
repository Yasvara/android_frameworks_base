/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.yasvara.skins.ios27.lockscreen

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Notifications
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.android.systemui.yasvara.qs.LocalYasBlurRegionCollector
import com.android.systemui.yasvara.skin.YasLockscreenChromeState
import com.android.systemui.yasvara.skins.ios27.Ios27GlassCircleButton
import com.android.systemui.yasvara.skins.ios27.Ios27GlassSurface
import com.android.systemui.yasvara.skins.ios27.Ios27Tokens
import com.android.systemui.yasvara.skins.ios27.core.ios27AgslControlCenterTile
import com.android.systemui.yasvara.theme.YasLockscreenNotifModes
import com.android.systemui.yasvara.ui.yasSpringScaleLayer
import kotlinx.coroutines.launch

/**
 * 1:1 iOS 27.2.1 (`24B156`) CoverSheet notification presentation (`COUNT` / `STACK` / `LIST`).
 *
 * Calibrated against `UserNotificationsUIKit.framework` (`stackDimmingDark.visualstyleset`,
 * `stackDimmingLight.visualstyleset`) and `VISUAL_AUDIT.md §2`:
 * - **COUNT**: Centered compact Liquid Glass pill (`20 dp` corner radius) with subtle bell glyph,
 *   SemiBold count label, and [Ios27Tokens.PosterSpring] press feedback.
 * - **STACK** (default): 3-layer bottom-up Liquid Glass deck with back cards scaled (`0.94×` /
 *   `0.88×`), shifted (`+7 dp` / `+14 dp`), and dimmed using `stackDimmingDark` (`0.24` / `0.12`)
 *   or `stackDimmingLight` (`0.18` / `0.12`) overlays, plus zero-recomposition vertical swipe-up
 *   drag (`graphicsLayer` + `Ios27Tokens.PosterSpring`) triggering [onExpand] past `32 dp`.
 * - **LIST**: `"Notification Center"` header (`18 sp` SemiBold + `28 dp` circular Liquid Glass
 *   `"×"` action button) above up to 3 stacked Liquid Glass notification cards (`8 dp` spacing).
 */
@Composable
fun Ios27NotificationStack(
    state: YasLockscreenChromeState,
    onExpand: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (state.notificationCount <= 0) return

    when (state.config.notifMode) {
        YasLockscreenNotifModes.COUNT ->
            NotificationCountPill(
                count = state.notificationCount,
                useLightGlass = state.useLightGlass,
                onExpand = onExpand,
                modifier = modifier,
            )
        YasLockscreenNotifModes.LIST ->
            NotificationListPresentation(
                count = state.notificationCount,
                useLightGlass = state.useLightGlass,
                onExpand = onExpand,
                modifier = modifier,
            )
        else ->
            NotificationStackedDeck(
                count = state.notificationCount,
                useLightGlass = state.useLightGlass,
                onExpand = onExpand,
                modifier = modifier,
            )
    }
}

/**
 * Compact centered Liquid Glass notification counter pill (`COUNT` display mode).
 */
@Composable
private fun NotificationCountPill(
    count: Int,
    useLightGlass: Boolean,
    onExpand: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val scaleState =
        animateFloatAsState(
            targetValue = if (pressed) 0.94f else 1f,
            animationSpec = Ios27Tokens.PosterSpring,
            label = "Ios27NotifCountPillScale",
        )
    val labelColor = primaryLabelColor(useLightGlass)
    val iconTint = labelColor.copy(alpha = 0.86f)
    val countLabel = if (count == 1) "1 Notification" else "$count Notifications"

    Box(
        modifier = modifier.fillMaxWidth(),
        contentAlignment = Alignment.Center,
    ) {
        Ios27GlassSurface(
            cornerRadius = COUNT_PILL_CORNER,
            useLightGlass = useLightGlass,
            modifier =
                Modifier.yasSpringScaleLayer { scaleState.value }
                    .clickable(
                        interactionSource = interactionSource,
                        indication = null,
                        onClick = onExpand,
                    ),
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 9.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(7.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Notifications,
                    contentDescription = null,
                    tint = iconTint,
                    modifier = Modifier.size(15.dp),
                )
                Text(
                    text = countLabel,
                    color = labelColor,
                    fontSize = 13.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/**
 * 3-layer bottom-up iOS 27 Liquid Glass notification deck (`STACK` display mode).
 *
 * All swipe drag translation and lift scale are applied strictly inside `graphicsLayer` using an
 * [Animatable] snapped/animated from the pointer coroutine — guaranteeing 0 recompositions during
 * 120 Hz vertical drag and spring settle.
 */
@Composable
private fun NotificationStackedDeck(
    count: Int,
    useLightGlass: Boolean,
    onExpand: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val density = LocalDensity.current
    val haptic = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    val currentOnExpand by rememberUpdatedState(onExpand)

    val expandThresholdPx = with(density) { SWIPE_EXPAND_THRESHOLD.toPx() }
    val maxUpDragPx = with(density) { MAX_UPWARD_DRAG.toPx() }
    val maxDownDragPx = with(density) { MAX_DOWNWARD_DRAG.toPx() }
    val backCard1OffsetPx = with(density) { BACK_CARD_1_OFFSET_Y.toPx() }
    val backCard2OffsetPx = with(density) { BACK_CARD_2_OFFSET_Y.toPx() }

    val dragOffsetPx = remember { Animatable(0f) }

    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val pressScaleState =
        animateFloatAsState(
            targetValue = if (pressed) 0.975f else 1f,
            animationSpec = Ios27Tokens.PosterSpring,
            label = "Ios27NotifStackPressScale",
        )

    val hasLiveGlass = LocalYasBlurRegionCollector.current != null
    val bottomDeckClearance =
        when {
            count >= 3 -> BACK_CARD_2_OFFSET_Y
            count == 2 -> BACK_CARD_1_OFFSET_Y
            else -> 0.dp
        }
    val backCard2Alpha = if (useLightGlass) STACK_DIM_TIER2_LIGHT else STACK_DIM_TIER2_DARK
    val backCard1Alpha = STACK_DIM_TIER1_ALPHA

    Box(
        modifier =
            modifier
                .fillMaxWidth()
                .padding(horizontal = DECK_HORIZONTAL_PADDING)
                .padding(bottom = bottomDeckClearance),
        contentAlignment = Alignment.BottomCenter,
    ) {
        // Back card 2 (depth layer 2 when 3+ notifications are queued)
        if (count >= 3) {
            StackedBackCard(
                useLightGlass = useLightGlass,
                hasLiveGlass = hasLiveGlass,
                dimOverlayAlpha = backCard2Alpha,
                modifier =
                    Modifier.fillMaxWidth()
                        .height(STACK_BACK_CARD_HEIGHT)
                        .graphicsLayer {
                            val pull = (-dragOffsetPx.value / expandThresholdPx).coerceIn(0f, 1.2f)
                            transformOrigin = TransformOrigin(0.5f, 1f)
                            scaleX = BACK_CARD_2_SCALE_X + pull * 0.03f
                            scaleY = 1f
                            translationY = backCard2OffsetPx + dragOffsetPx.value * 0.42f
                        },
            )
        }

        // Back card 1 (depth layer 1 when 2+ notifications are queued)
        if (count >= 2) {
            StackedBackCard(
                useLightGlass = useLightGlass,
                hasLiveGlass = hasLiveGlass,
                dimOverlayAlpha = backCard1Alpha,
                modifier =
                    Modifier.fillMaxWidth()
                        .height(STACK_BACK_CARD_HEIGHT)
                        .graphicsLayer {
                            val pull = (-dragOffsetPx.value / expandThresholdPx).coerceIn(0f, 1.2f)
                            transformOrigin = TransformOrigin(0.5f, 1f)
                            scaleX = BACK_CARD_1_SCALE_X + pull * 0.025f
                            scaleY = 1f
                            translationY = backCard1OffsetPx + dragOffsetPx.value * 0.68f
                        },
            )
        }

        // Front primary Liquid Glass notification card
        val summarySubtitle =
            if (count == 1) "1 new notification" else "$count recent notifications"
        NotificationGlassCard(
            title = "Notifications",
            timestamp = "now",
            subtitle = summarySubtitle,
            badgeCount = if (count > 1) count else null,
            useLightGlass = useLightGlass,
            hasLiveGlass = hasLiveGlass,
            accentColor = Ios27Tokens.SystemBlue,
            modifier =
                Modifier.fillMaxWidth()
                    .graphicsLayer {
                        val dragY = dragOffsetPx.value
                        val liftProgress = (-dragY / expandThresholdPx).coerceIn(0f, 1f)
                        val s = pressScaleState.value + liftProgress * 0.015f
                        scaleX = s
                        scaleY = s
                        translationY = dragY
                    }
                    .pointerInput(expandThresholdPx, maxUpDragPx, maxDownDragPx) {
                        detectVerticalDragGestures(
                            onDragEnd = {
                                val pulledUp = dragOffsetPx.value <= -expandThresholdPx
                                if (pulledUp) {
                                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                    currentOnExpand()
                                }
                                scope.launch {
                                    dragOffsetPx.animateTo(
                                        targetValue = 0f,
                                        animationSpec = Ios27Tokens.PosterSpring,
                                    )
                                }
                            },
                            onDragCancel = {
                                scope.launch {
                                    dragOffsetPx.animateTo(
                                        targetValue = 0f,
                                        animationSpec = Ios27Tokens.PosterSpring,
                                    )
                                }
                            },
                            onVerticalDrag = { _, dragAmount ->
                                val next = dragOffsetPx.value + dragAmount
                                // Rubber-band resistance when dragging downward or well past threshold
                                val damped =
                                    when {
                                        next > 0f -> (next * 0.35f).coerceAtMost(maxDownDragPx)
                                        next < -expandThresholdPx -> {
                                            val excess = -next - expandThresholdPx
                                            -(expandThresholdPx + excess * 0.45f)
                                                .coerceAtMost(maxUpDragPx)
                                        }
                                        else -> next
                                    }
                                scope.launch { dragOffsetPx.snapTo(damped) }
                            },
                        )
                    }
                    .clickable(
                        interactionSource = interactionSource,
                        indication = null,
                        onClick = onExpand,
                    ),
        )
    }
}

/**
 * Expanded CoverSheet list mode (`LIST`): iOS 27 `"Notification Center"` header with circular
 * `28 dp` Liquid Glass action disc above up to 3 stacked Liquid Glass notification cards.
 */
@Composable
private fun NotificationListPresentation(
    count: Int,
    useLightGlass: Boolean,
    onExpand: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val hasLiveGlass = LocalYasBlurRegionCollector.current != null
    val headerColor = primaryLabelColor(useLightGlass)
    val visibleCards = count.coerceIn(1, MAX_LIST_CARDS)

    Column(
        modifier = modifier.fillMaxWidth().padding(horizontal = DECK_HORIZONTAL_PADDING),
        verticalArrangement = Arrangement.spacedBy(LIST_CARD_SPACING),
    ) {
        // iOS 27 Notification Center header row
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 2.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "Notification Center",
                color = headerColor,
                fontSize = 18.sp,
                fontWeight = FontWeight.SemiBold,
                letterSpacing = (-0.2).sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )

            Ios27GlassCircleButton(
                size = LIST_HEADER_BUTTON_SIZE,
                onClick = onExpand,
                useLightGlass = useLightGlass,
                pressScaleTarget = 0.88f,
            ) {
                Icon(
                    imageVector = Icons.Rounded.Close,
                    contentDescription = "Expand Notification Center",
                    tint = headerColor.copy(alpha = 0.88f),
                    modifier = Modifier.size(15.dp),
                )
            }
        }

        // Up to 3 stacked Liquid Glass notification cards
        for (index in 0 until visibleCards) {
            val isSummaryRow = index == visibleCards - 1 && count > visibleCards
            val remaining = count - index
            val (title, timestamp, subtitle, accent) =
                when {
                    index == 0 ->
                        ListCardSpec(
                            title = "Notifications",
                            timestamp = "now",
                            subtitle =
                                if (count == 1) "1 new notification"
                                else "$count recent notifications",
                            accent = Ios27Tokens.SystemBlue,
                        )
                    isSummaryRow ->
                        ListCardSpec(
                            title = "More Notifications",
                            timestamp = "earlier",
                            subtitle = "$remaining more notifications waiting",
                            accent = Ios27Tokens.SystemIndigo,
                        )
                    index == 1 ->
                        ListCardSpec(
                            title = "Recent Alert",
                            timestamp = "2m ago",
                            subtitle = "Tap to view all notifications",
                            accent = Ios27Tokens.SystemGreen,
                        )
                    else ->
                        ListCardSpec(
                            title = "Earlier Today",
                            timestamp = "15m ago",
                            subtitle = "Tap to open Notification Center",
                            accent = Ios27Tokens.SystemOrange,
                        )
                }

            ListNotificationCardItem(
                title = title,
                timestamp = timestamp,
                subtitle = subtitle,
                badgeCount = if (isSummaryRow) remaining else null,
                useLightGlass = useLightGlass,
                hasLiveGlass = hasLiveGlass,
                accentColor = accent,
                onClick = onExpand,
            )
        }
    }
}

@Composable
private fun ListNotificationCardItem(
    title: String,
    timestamp: String,
    subtitle: String,
    badgeCount: Int?,
    useLightGlass: Boolean,
    hasLiveGlass: Boolean,
    accentColor: Color,
    onClick: () -> Unit,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val scaleState =
        animateFloatAsState(
            targetValue = if (pressed) 0.975f else 1f,
            animationSpec = Ios27Tokens.PosterSpring,
            label = "Ios27ListNotifPressScale",
        )

    NotificationGlassCard(
        title = title,
        timestamp = timestamp,
        subtitle = subtitle,
        badgeCount = badgeCount,
        useLightGlass = useLightGlass,
        hasLiveGlass = hasLiveGlass,
        accentColor = accentColor,
        modifier =
            Modifier.fillMaxWidth()
                .yasSpringScaleLayer { scaleState.value }
                .clickable(
                    interactionSource = interactionSource,
                    indication = null,
                    onClick = onClick,
                ),
    )
}

/**
 * Depth-dimmed back card for the iOS 27 notification stack deck, calibrated to
 * `UserNotificationsUIKit.framework` `stackDimmingDark` / `stackDimmingLight`.
 */
@Composable
private fun StackedBackCard(
    useLightGlass: Boolean,
    hasLiveGlass: Boolean,
    dimOverlayAlpha: Float,
    modifier: Modifier = Modifier,
) {
    // Match `stackDimmingDark` (negative luminance bias -> charcoal veil) and
    // `stackDimmingLight` (vibrant luminance compress -> cool shadow veil)
    val dimTint =
        if (useLightGlass) {
            Color(0xFF1C1C22).copy(alpha = if (hasLiveGlass) dimOverlayAlpha * 0.85f else dimOverlayAlpha)
        } else {
            Color(0xFF0A0C12).copy(alpha = if (hasLiveGlass) dimOverlayAlpha * 0.92f else dimOverlayAlpha)
        }

    Ios27GlassSurface(
        cornerRadius = Ios27Tokens.NotificationCardCorner,
        useLightGlass = useLightGlass,
        borderWidth = 0.75.dp,
        modifier = modifier,
    ) {
        Box(modifier = Modifier.fillMaxWidth().height(STACK_BACK_CARD_HEIGHT).background(dimTint))
    }
}

/**
 * Primary iOS 27 Liquid Glass notification platter (`cornerRadius = 26 dp`,
 * `padding(horizontal = 16.dp, vertical = 14.dp)`) with continuous-radius `38 dp` app icon tile,
 * bold title + trailing timestamp, and unread summary subtitle.
 */
@Composable
private fun NotificationGlassCard(
    title: String,
    timestamp: String,
    subtitle: String,
    badgeCount: Int?,
    useLightGlass: Boolean,
    hasLiveGlass: Boolean,
    accentColor: Color,
    modifier: Modifier = Modifier,
) {
    val primaryColor = primaryLabelColor(useLightGlass)
    val secondaryColor =
        if (useLightGlass) Color(0xB3141414) else Color(0xCCFFFFFF)
    val timestampColor =
        if (useLightGlass) Color(0x8A141414) else Color(0x99FFFFFF)

    Ios27GlassSurface(
        cornerRadius = Ios27Tokens.NotificationCardCorner,
        useLightGlass = useLightGlass,
        modifier = modifier,
        contentAlignment = Alignment.CenterStart,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            NotificationAppIconTile(
                accentColor = accentColor,
                useLightGlass = useLightGlass,
                hasLiveGlass = hasLiveGlass,
            )

            Spacer(modifier = Modifier.width(12.dp))

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = title,
                        color = primaryColor,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = timestamp,
                        color = timestampColor,
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.Normal,
                        maxLines = 1,
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = subtitle,
                        color = secondaryColor,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Normal,
                        lineHeight = 18.sp,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )

                    if (badgeCount != null) {
                        Spacer(modifier = Modifier.width(8.dp))
                        val badgeBg =
                            if (useLightGlass) Color(0x1F141414) else Color(0x2EFFFFFF)
                        Box(
                            modifier =
                                Modifier.clip(RoundedCornerShape(10.dp))
                                    .background(badgeBg)
                                    .padding(horizontal = 7.dp, vertical = 2.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = badgeCount.toString(),
                                color = primaryColor,
                                fontSize = 11.5.sp,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * iOS 27 continuous-radius (`10 dp`) `38 dp` rounded-square app icon container with subtle
 * glossy vertical gradient and Dark/LightStandard specular edge bevel.
 */
@Composable
private fun NotificationAppIconTile(
    accentColor: Color,
    useLightGlass: Boolean,
    hasLiveGlass: Boolean,
) {
    val iconShape = RoundedCornerShape(APP_ICON_CORNER)
    Box(
        modifier =
            Modifier.size(APP_ICON_SIZE)
                .ios27AgslControlCenterTile(
                    cornerRadius = APP_ICON_CORNER,
                    useLightGlass = useLightGlass,
                    tint = accentColor.copy(alpha = if (hasLiveGlass) 0.88f else 0.94f),
                    forceStandalone = true,
                )
                .clip(iconShape),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = Icons.Rounded.Notifications,
            contentDescription = null,
            tint = Color.White,
            modifier = Modifier.size(21.dp),
        )
    }
}

private data class ListCardSpec(
    val title: String,
    val timestamp: String,
    val subtitle: String,
    val accent: Color,
)

private fun primaryLabelColor(useLightGlass: Boolean): Color =
    if (useLightGlass) Color(0xEB141414) else Color(0xF5FFFFFF)

private val COUNT_PILL_CORNER: Dp = 20.dp
private val DECK_HORIZONTAL_PADDING: Dp = 14.dp
private val LIST_CARD_SPACING: Dp = 8.dp
private val LIST_HEADER_BUTTON_SIZE: Dp = 28.dp
private val APP_ICON_SIZE: Dp = 38.dp
private val APP_ICON_CORNER: Dp = 10.dp
private val STACK_BACK_CARD_HEIGHT: Dp = 68.dp
private val BACK_CARD_1_OFFSET_Y: Dp = 7.dp
private val BACK_CARD_2_OFFSET_Y: Dp = 14.dp
private val SWIPE_EXPAND_THRESHOLD: Dp = 32.dp
private val MAX_UPWARD_DRAG: Dp = 84.dp
private val MAX_DOWNWARD_DRAG: Dp = 18.dp
private const val BACK_CARD_1_SCALE_X: Float = 0.94f
private const val BACK_CARD_2_SCALE_X: Float = 0.88f
private const val STACK_DIM_TIER1_ALPHA: Float = 0.12f
private const val STACK_DIM_TIER2_DARK: Float = 0.24f
private const val STACK_DIM_TIER2_LIGHT: Float = 0.18f
private const val MAX_LIST_CARDS: Int = 3
