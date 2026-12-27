/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.yasvara.skins.ios27.qs

import android.service.quicksettings.Tile
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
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
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.android.systemui.qs.panels.ui.viewmodel.TileUiState
import com.android.systemui.qs.panels.ui.viewmodel.TileViewModel
import com.android.systemui.qs.panels.ui.viewmodel.toUiState
import com.android.systemui.yasvara.qs.engine.YasQsKeyguardGuard
import com.android.systemui.yasvara.skins.ios27.Ios27Fonts
import com.android.systemui.yasvara.skins.ios27.Ios27GlassSurface
import com.android.systemui.yasvara.skins.ios27.Ios27Symbol
import com.android.systemui.yasvara.skins.ios27.Ios27SymbolIcon
import com.android.systemui.yasvara.skins.ios27.Ios27Tokens
import com.android.systemui.yasvara.skins.ios27.core.ios27AgslDetailBackdrop
import com.android.systemui.yasvara.ui.yasSpringScaleLayer
import kotlinx.coroutines.launch

/** Resolved live AOSP connectivity [TileViewModel] slots for iOS 27 Connectivity Platter & Detail. */
private data class Ios27ConnectivitySlots(
    val airplane: TileViewModel?,
    val airdrop: TileViewModel?,
    val wifi: TileViewModel?,
    val cellular: TileViewModel?,
    val bluetooth: TileViewModel?,
    val hotspot: TileViewModel?,
    val vpn: TileViewModel?,
)

private fun resolveConnectivitySlots(tiles: List<TileViewModel>): Ios27ConnectivitySlots {
    val used = HashSet<TileViewModel>()

    fun findByKeywords(vararg keywords: String): TileViewModel? {
        for (keyword in keywords) {
            val exact =
                tiles.firstOrNull { it !in used && it.spec.spec.equals(keyword, ignoreCase = true) }
            if (exact != null) {
                used.add(exact)
                return exact
            }
        }
        for (keyword in keywords) {
            val partial =
                tiles.firstOrNull {
                    it !in used && it.spec.spec.lowercase().contains(keyword.lowercase())
                }
            if (partial != null) {
                used.add(partial)
                return partial
            }
        }
        return null
    }

    val airplane = findByKeywords("airplane")
    val wifi = findByKeywords("wifi", "internet")
    val cellular = findByKeywords("cell", "mobile", "mobiledata")
    val bluetooth = findByKeywords("bt", "bluetooth")
    val hotspot = findByKeywords("hotspot", "tether")
    val airdrop = findByKeywords("nearby", "quickshare", "nfc", "share")
    // 4th mini-cluster slot strictly binds VPN only (never Location, avoiding lower-grid duplicates).
    val vpn = findByKeywords("vpn")

    return Ios27ConnectivitySlots(
        airplane = airplane,
        airdrop = airdrop,
        wifi = wifi,
        cellular = cellular,
        bluetooth = bluetooth,
        hotspot = hotspot,
        vpn = vpn,
    )
}

@Composable
private fun rememberLiveTileUiState(tile: TileViewModel?): TileUiState? {
    val resources = LocalResources.current
    val state by
        produceState<TileUiState?>(
            initialValue = tile?.currentState?.toUiState(resources),
            key1 = tile,
            key2 = resources,
        ) {
            val target = tile
            if (target == null) {
                value = null
            } else {
                target.state.collect { value = it.toUiState(resources) }
            }
        }
    return state
}

private fun invokeTileToggle(tile: TileViewModel, uiState: TileUiState?) {
    if (uiState?.handlesToggleClick == true) {
        tile.toggleClick()
    } else {
        tile.mainClick(null)
    }
}

/**
 * 1:1 iOS 27.2.1 (`24B156`) 2×2 Connectivity Liquid Glass Platter
 * (`EXACT_LAYOUTS_AND_METRICS.md §1.4`, `ref/04_control_center_page1.png`):
 * - `155.9 dp` square (`Ios27Tokens.CcSliderHeight`), continuous `31.1 dp` corner radius
 *   (`Ios27Tokens.CcMediumModuleCorner`), `14.6 dp` inner padding (`Ios27Tokens.CcConnPadding`).
 * - Top-left: Airplane Mode `56.2 dp` disc (active = `SystemOrange` `#FF9F0A`, `AIRPLANE`).
 * - Top-right: AirDrop / Nearby / NFC `56.2 dp` disc (active = `SystemBlue` `#1888EB`, `AIRDROP`).
 * - Bottom-left: Wi-Fi `56.2 dp` disc (active = `SystemBlue` `#1888EB`, `WIFI`).
 * - Bottom-right: `56.2 dp` 2×2 mini-cluster containing 4 `26.0 dp` live radio badges spaced by
 *   `4.2 dp` (Cellular `CELLULARBARS`, Bluetooth `BLUETOOTH`, Hotspot `PERSONALHOTSPOT` /
 *   `PERSONALHOTSPOT_SLASH`, VPN `NETWORK`) — tapping the mini-cluster or long-pressing the
 *   platter invokes [onExpandDetail].
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun Ios27CcConnectivityPlatter(
    tiles: List<TileViewModel>,
    editMode: Boolean,
    onExpandDetail: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val haptics = LocalHapticFeedback.current
    val slots = remember(tiles) { resolveConnectivitySlots(tiles) }

    val airplaneState = rememberLiveTileUiState(slots.airplane)
    val airdropState = rememberLiveTileUiState(slots.airdrop)
    val wifiState = rememberLiveTileUiState(slots.wifi)
    val cellularState = rememberLiveTileUiState(slots.cellular)
    val bluetoothState = rememberLiveTileUiState(slots.bluetooth)
    val hotspotState = rememberLiveTileUiState(slots.hotspot)
    val vpnState = rememberLiveTileUiState(slots.vpn)

    val platterInteraction = remember { MutableInteractionSource() }
    val platterPressed by platterInteraction.collectIsPressedAsState()
    val platterScale by
        animateFloatAsState(
            targetValue = if (platterPressed && !editMode) 1.025f else 1f,
            animationSpec =
                if (platterPressed) Ios27Tokens.PressDownSpring else Ios27Tokens.PressReleaseSpring,
            label = "Ios27ConnPlatterScale",
        )

    Ios27GlassSurface(
        cornerRadius = Ios27Tokens.CcMediumModuleCorner,
        modifier =
            modifier
                .yasSpringScaleLayer { platterScale }
                .combinedClickable(
                    interactionSource = platterInteraction,
                    indication = null,
                    enabled = !editMode,
                    onClick = onExpandDetail,
                    onLongClick = {
                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                        onExpandDetail()
                    },
                ),
        contentAlignment = Alignment.Center,
    ) {
        BoxWithConstraints(
            modifier = Modifier.fillMaxSize(),
        ) {
            val side = minOf(maxWidth, maxHeight)
            val pad = (side * 0.094f).coerceIn(8.dp, Ios27Tokens.CcConnPadding)
            val innerSide = (side - pad * 2f).coerceAtLeast(64.dp)
            val discSize =
                Ios27Tokens.CcConnDiscSize.coerceAtMost(((innerSide - 8.dp) / 2f).coerceAtLeast(34.dp))
            val iconSz = (discSize * 0.445f).coerceIn(16.dp, 25.dp)
            val miniGap = if (discSize < 46.dp) 3.dp else 4.2.dp
            val miniDiscSize =
                if (discSize >= Ios27Tokens.CcConnDiscSize) {
                    Ios27Tokens.CcConnMiniDiscSize
                } else {
                    ((discSize - miniGap) / 2f).coerceAtLeast(15.dp)
                }

            Column(
                modifier = Modifier.fillMaxSize().padding(pad),
                verticalArrangement = Arrangement.SpaceBetween,
            ) {
                // Top Row: Airplane Mode (TL) + AirDrop / Nearby (TR)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    ConnectivityDiscToggle(
                        symbol = Ios27Symbol.AIRPLANE,
                        contentDescription = airplaneState?.label ?: "Airplane Mode",
                        active = airplaneState?.visualState == Tile.STATE_ACTIVE,
                        unavailable =
                            slots.airplane == null ||
                                airplaneState?.visualState == Tile.STATE_UNAVAILABLE,
                        activeColor = Ios27Tokens.SystemOrange,
                        editMode = editMode,
                        discSize = discSize,
                        iconSize = iconSz,
                        onClick = {
                            slots.airplane?.let { invokeTileToggle(it, airplaneState) }
                        },
                        onLongClick = {
                            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                            onExpandDetail()
                        },
                    )

                    ConnectivityDiscToggle(
                        symbol = Ios27Symbol.AIRDROP,
                        contentDescription = airdropState?.label ?: "AirDrop",
                        active = airdropState?.visualState == Tile.STATE_ACTIVE,
                        unavailable =
                            slots.airdrop == null ||
                                airdropState?.visualState == Tile.STATE_UNAVAILABLE,
                        activeColor = Ios27Tokens.SystemBlue,
                        editMode = editMode,
                        discSize = discSize,
                        iconSize = iconSz,
                        onClick = {
                            slots.airdrop?.let { invokeTileToggle(it, airdropState) }
                        },
                        onLongClick = {
                            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                            onExpandDetail()
                        },
                    )
                }

                // Bottom Row: Wi-Fi (BL) + 2×2 Mini-Cluster (BR → expands Connectivity Detail)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    ConnectivityDiscToggle(
                        symbol = Ios27Symbol.WIFI,
                        contentDescription = wifiState?.label ?: "Wi-Fi",
                        active = wifiState?.visualState == Tile.STATE_ACTIVE,
                        unavailable =
                            slots.wifi == null ||
                                wifiState?.visualState == Tile.STATE_UNAVAILABLE,
                        activeColor = Ios27Tokens.SystemBlue,
                        editMode = editMode,
                        discSize = discSize,
                        iconSize = iconSz,
                        onClick = {
                            slots.wifi?.let { invokeTileToggle(it, wifiState) }
                        },
                        onLongClick = {
                            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                            onExpandDetail()
                        },
                    )

                    ConnectivityMiniCluster(
                        clusterSize = discSize,
                        miniDiscSize = miniDiscSize,
                        miniGap = miniGap,
                        cellularActive = cellularState?.visualState == Tile.STATE_ACTIVE,
                        cellularAvailable =
                            slots.cellular != null &&
                                cellularState?.visualState != Tile.STATE_UNAVAILABLE,
                        bluetoothActive = bluetoothState?.visualState == Tile.STATE_ACTIVE,
                        bluetoothAvailable =
                            slots.bluetooth != null &&
                                bluetoothState?.visualState != Tile.STATE_UNAVAILABLE,
                        hotspotActive = hotspotState?.visualState == Tile.STATE_ACTIVE,
                        hotspotAvailable =
                            slots.hotspot != null &&
                                hotspotState?.visualState != Tile.STATE_UNAVAILABLE,
                        vpnActive = vpnState?.visualState == Tile.STATE_ACTIVE,
                        vpnAvailable =
                            slots.vpn != null &&
                                vpnState?.visualState != Tile.STATE_UNAVAILABLE,
                        editMode = editMode,
                        onExpand = onExpandDetail,
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ConnectivityDiscToggle(
    symbol: Ios27Symbol,
    contentDescription: String,
    active: Boolean,
    unavailable: Boolean,
    activeColor: Color,
    editMode: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    discSize: Dp = Ios27Tokens.CcConnDiscSize,
    iconSize: Dp = 25.dp,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val scale by
        animateFloatAsState(
            targetValue = if (pressed && !editMode) 1.045f else 1f,
            animationSpec =
                if (pressed) Ios27Tokens.PressDownSpring else Ios27Tokens.PressReleaseSpring,
            label = "Ios27ConnDiscScale",
        )
    val bgTarget =
        when {
            active -> activeColor
            unavailable -> Color(0x18FFFFFF)
            else -> Color(0x26FFFFFF)
        }
    val bgColor by
        animateColorAsState(
            targetValue = bgTarget,
            animationSpec = Ios27Tokens.ColorSpring,
            label = "Ios27ConnDiscBg",
        )
    val iconTint by
        animateColorAsState(
            targetValue =
                when {
                    active -> Color.White
                    unavailable -> Color.White.copy(alpha = 0.40f)
                    else -> Color.White.copy(alpha = 0.94f)
                },
            animationSpec = Ios27Tokens.ColorSpring,
            label = "Ios27ConnDiscTint",
        )

    Box(
        modifier =
            Modifier.size(discSize)
                .yasSpringScaleLayer { scale }
                .clip(CircleShape)
                .background(bgColor)
                .combinedClickable(
                    interactionSource = interactionSource,
                    indication = null,
                    enabled = !editMode,
                    onClick = { if (!unavailable) onClick() },
                    onLongClick = onLongClick,
                ),
        contentAlignment = Alignment.Center,
    ) {
        Ios27SymbolIcon(
            symbol = symbol,
            tint = iconTint,
            contentDescription = contentDescription,
            modifier = Modifier.size(iconSize),
        )
    }
}

@Composable
private fun ConnectivityMiniCluster(
    clusterSize: Dp,
    miniDiscSize: Dp,
    miniGap: Dp,
    cellularActive: Boolean,
    cellularAvailable: Boolean,
    bluetoothActive: Boolean,
    bluetoothAvailable: Boolean,
    hotspotActive: Boolean,
    hotspotAvailable: Boolean,
    vpnActive: Boolean,
    vpnAvailable: Boolean,
    editMode: Boolean,
    onExpand: () -> Unit,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val scale by
        animateFloatAsState(
            targetValue = if (pressed && !editMode) 0.90f else 1f,
            animationSpec =
                if (pressed) Ios27Tokens.PressDownSpring else Ios27Tokens.PressReleaseSpring,
            label = "Ios27ConnMiniClusterScale",
        )

    Column(
        modifier =
            Modifier.size(clusterSize)
                .yasSpringScaleLayer { scale }
                .clickable(
                    interactionSource = interactionSource,
                    indication = null,
                    enabled = !editMode,
                    onClick = onExpand,
                ),
        verticalArrangement = Arrangement.spacedBy(miniGap),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(miniGap, Alignment.CenterHorizontally),
        ) {
            MiniRadioBadge(
                symbol = Ios27Symbol.CELLULARBARS,
                active = cellularActive,
                available = cellularAvailable,
                activeColor = Ios27Tokens.SystemGreen,
                discSize = miniDiscSize,
            )
            MiniRadioBadge(
                symbol = Ios27Symbol.BLUETOOTH,
                active = bluetoothActive,
                available = bluetoothAvailable,
                activeColor = Ios27Tokens.SystemBlue,
                discSize = miniDiscSize,
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(miniGap, Alignment.CenterHorizontally),
        ) {
            MiniRadioBadge(
                symbol =
                    if (hotspotActive) Ios27Symbol.PERSONALHOTSPOT
                    else Ios27Symbol.PERSONALHOTSPOT_SLASH,
                active = hotspotActive,
                available = hotspotAvailable,
                activeColor = Ios27Tokens.SystemGreen,
                discSize = miniDiscSize,
            )
            MiniRadioBadge(
                symbol = Ios27Symbol.NETWORK,
                active = vpnActive,
                available = vpnAvailable,
                activeColor = Ios27Tokens.SystemBlue,
                discSize = miniDiscSize,
            )
        }
    }
}

@Composable
private fun MiniRadioBadge(
    symbol: Ios27Symbol,
    active: Boolean,
    available: Boolean,
    activeColor: Color,
    discSize: Dp = Ios27Tokens.CcConnMiniDiscSize,
) {
    val bgColor by
        animateColorAsState(
            targetValue = if (active) activeColor else Color(0x22FFFFFF),
            animationSpec = Ios27Tokens.ColorSpring,
            label = "Ios27MiniBadgeBg",
        )
    val iconAlpha =
        when {
            active -> 1f
            available -> 0.62f
            else -> 0.38f
        }

    Box(
        modifier = Modifier.size(discSize).clip(CircleShape).background(bgColor),
        contentAlignment = Alignment.Center,
    ) {
        Ios27SymbolIcon(
            symbol = symbol,
            tint = Color.White.copy(alpha = iconAlpha),
            modifier = Modifier.size(13.5.dp),
        )
    }
}

/**
 * 1:1 iOS 27.2.1 Connectivity Expanded Detail Overlay (`ref/05_cc_connectivity_detail.png`):
 * - Full-screen dimmed backdrop (`clickable { onDismiss() }`) hosting the centered `2×1` capsule
 *   and `2×2` square Liquid Glass connectivity cards (`Ios27GlassSurface`, zero wire border on
 *   live glass):
 *   1. `Airplane Mode` (`2×1` full capsule, `Ios27Tokens.CcExpandedCorner`)
 *   2. `Wi-Fi / WLAN` + `AirDrop` (`2×2` squares, `Ios27Tokens.CcMediumModuleCorner` = `31.1 dp`)
 *   3. `Cellular Data` + `Bluetooth` (`2×2` squares, `Ios27Tokens.CcMediumModuleCorner` = `31.1 dp`)
 *   4. `Personal Hotspot` (`2×1` full capsule, `Ios27Tokens.CcExpandedCorner`)
 *   5. `VPN` (`2×1` full capsule, `Ios27Tokens.CcExpandedCorner`)
 * - Constrained cleanly (`widthIn(max = 360.dp)`) with vertical scroll so it adapts crisply to
 *   landscape screens as well as portrait.
 */
private enum class Ios27ConnPopover {
    WIFI,
    AIRDROP,
    BLUETOOTH,
}

@Composable
fun Ios27CcConnectivityDetailOverlay(
    tiles: List<TileViewModel>,
    onDismiss: () -> Unit,
    sourceRect: Rect? = null,
    modifier: Modifier = Modifier,
) {
    val slots = remember(tiles) { resolveConnectivitySlots(tiles) }
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    val reveal = remember { Animatable(0f) }
    var dismissing by remember { mutableStateOf(false) }
    var activePopover by remember { mutableStateOf<Ios27ConnPopover?>(null) }
    var airDropOption by remember { mutableStateOf(0) }

    LaunchedEffect(Unit) {
        reveal.animateTo(1f, Ios27Tokens.PosterSpring)
    }

    val openedAtMs = remember { android.os.SystemClock.uptimeMillis() }

    fun triggerDismiss() {
        if (dismissing) return
        if (android.os.SystemClock.uptimeMillis() - openedAtMs < 280L) return
        dismissing = true
        activePopover = null
        scope.launch {
            reveal.animateTo(0f, Ios27Tokens.PressDownSpring)
            onDismiss()
        }
    }

    DisposableEffect(Unit) {
        YasQsKeyguardGuard.setSecondarySheetOpen(true)
        onDispose { YasQsKeyguardGuard.setSecondarySheetOpen(false) }
    }
    BackHandler(enabled = true) {
        if (activePopover != null) {
            activePopover = null
        } else {
            triggerDismiss()
        }
    }

    val airplaneState = rememberLiveTileUiState(slots.airplane)
    val wifiState = rememberLiveTileUiState(slots.wifi)
    val airdropState = rememberLiveTileUiState(slots.airdrop)
    val cellularState = rememberLiveTileUiState(slots.cellular)
    val bluetoothState = rememberLiveTileUiState(slots.bluetooth)
    val hotspotState = rememberLiveTileUiState(slots.hotspot)
    val vpnState = rememberLiveTileUiState(slots.vpn)

    BoxWithConstraints(
        modifier = modifier.fillMaxSize(),
        contentAlignment = Alignment.Center,
    ) {
        val rootCenterX = with(density) { (maxWidth * 0.5f).toPx() }
        val rootCenterY = with(density) { (maxHeight * 0.5f).toPx() }
        val targetW = with(density) { maxWidth.coerceAtMost(360.dp).toPx() }.coerceAtLeast(1f)
        val targetH = with(density) { 580.dp.toPx() }.coerceAtLeast(1f)

        // Pure translucent dim veil (NEVER opaque PASSCODE_BACKDROP!) so ALL 7 individual Liquid
        // Glass cards shine with vivid live SurfaceFlinger Kaca `ARCH_IOS27_GLASS` refraction
        // matching `media_1798125672647_1c5a79e7.png` & `ref/05_cc_connectivity_detail.png` 1:1!
        Box(
            modifier =
                Modifier.fillMaxSize()
                    .graphicsLayer { alpha = reveal.value.coerceIn(0f, 1f) * 0.22f }
                    .background(Color.Black)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = {
                            if (activePopover != null) activePopover = null else triggerDismiss()
                        },
                    ),
        )

        Box(
            modifier =
                Modifier.padding(horizontal = Ios27Tokens.CcHorizontalMargin, vertical = 24.dp)
                    .widthIn(max = 360.dp)
                    .fillMaxWidth()
                    .graphicsLayer {
                        val p = reveal.value.coerceIn(0f, 1.06f)
                        val inv = 1f - p
                        val s = 0.86f + 0.14f * p
                        scaleX = s
                        scaleY = s
                        if (sourceRect != null && sourceRect.width > 1f && sourceRect.height > 1f) {
                            translationX = (sourceRect.center.x - rootCenterX) * inv * 0.50f
                            translationY = (sourceRect.center.y - rootCenterY) * inv * 0.50f
                        }
                        alpha = (p / 0.18f).coerceIn(0f, 1f)
                    },
        ) {
            Column(
                modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(Ios27Tokens.CcVerticalGutter),
            ) {
                // 1. Airplane Mode (full-width 4×1 pill capsule)
                ConnectivityDetailCapsuleCard(
                    tile = slots.airplane,
                    uiState = airplaneState,
                    fallbackTitle = "Airplane Mode",
                    fixedTitle = "Airplane Mode",
                    activeSymbol = Ios27Symbol.AIRPLANE,
                    inactiveSymbol = Ios27Symbol.AIRPLANE,
                    activeColor = Ios27Tokens.SystemOrange,
                )

                // 2. WLAN / Wi-Fi + AirDrop (side-by-side 2×2 squares)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(Ios27Tokens.CcGutter),
                ) {
                    ConnectivityDetailSquareCard(
                        tile = slots.wifi,
                        uiState = wifiState,
                        fallbackTitle = "Wi-Fi",
                        fixedTitle = "Wi-Fi",
                        activeSymbol = Ios27Symbol.WIFI,
                        inactiveSymbol = Ios27Symbol.WIFI,
                        activeColor = Ios27Tokens.SystemBlue,
                        showChevron = true,
                        onOpenMenu = { activePopover = Ios27ConnPopover.WIFI },
                        modifier = Modifier.weight(1f),
                    )
                    val isNfcSlot = slots.airdrop?.spec?.spec?.equals("nfc", ignoreCase = true) == true
                    ConnectivityDetailSquareCard(
                        tile = slots.airdrop,
                        uiState = airdropState,
                        fallbackTitle = if (isNfcSlot) "NFC" else "AirDrop",
                        fixedTitle = if (isNfcSlot) "NFC" else null,
                        inactiveSubtitleFallback =
                            if (isNfcSlot) {
                                "Off"
                            } else {
                                when (airDropOption) {
                                    1 -> "Contacts Only"
                                    2 -> "Everyone"
                                    else -> "Receiving Off"
                                }
                            },
                        activeSymbol = Ios27Symbol.AIRDROP,
                        inactiveSymbol = Ios27Symbol.AIRDROP,
                        activeColor = Ios27Tokens.SystemBlue,
                        showChevron = !isNfcSlot,
                        onOpenMenu = if (isNfcSlot) null else ({ activePopover = Ios27ConnPopover.AIRDROP }),
                        modifier = Modifier.weight(1f),
                    )
                }

                // 3. Cellular Data + Bluetooth (side-by-side 2×2 squares)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(Ios27Tokens.CcGutter),
                ) {
                    ConnectivityDetailSquareCard(
                        tile = slots.cellular,
                        uiState = cellularState,
                        fallbackTitle = "Cellular Data",
                        fixedTitle = "Cellular Data",
                        activeSymbol = Ios27Symbol.CELLULARBARS,
                        inactiveSymbol = Ios27Symbol.CELLULARBARS,
                        activeColor = Ios27Tokens.SystemGreen,
                        showChevron = false,
                        modifier = Modifier.weight(1f),
                    )
                    ConnectivityDetailSquareCard(
                        tile = slots.bluetooth,
                        uiState = bluetoothState,
                        fallbackTitle = "Bluetooth",
                        fixedTitle = "Bluetooth",
                        activeSymbol = Ios27Symbol.BLUETOOTH,
                        inactiveSymbol = Ios27Symbol.BLUETOOTH,
                        activeColor = Ios27Tokens.SystemBlue,
                        showChevron = true,
                        onOpenMenu = { activePopover = Ios27ConnPopover.BLUETOOTH },
                        modifier = Modifier.weight(1f),
                    )
                }

                // 4. Personal Hotspot (full-width 4×1 pill capsule)
                ConnectivityDetailCapsuleCard(
                    tile = slots.hotspot,
                    uiState = hotspotState,
                    fallbackTitle = "Personal Hotspot",
                    fixedTitle = "Personal Hotspot",
                    activeSymbol = Ios27Symbol.PERSONALHOTSPOT,
                    inactiveSymbol = Ios27Symbol.PERSONALHOTSPOT_SLASH,
                    activeColor = Ios27Tokens.SystemGreen,
                )

                // 5. VPN (full-width 4×1 pill capsule)
                ConnectivityDetailCapsuleCard(
                    tile = slots.vpn,
                    uiState = vpnState,
                    fallbackTitle = "VPN",
                    fixedTitle = "VPN",
                    activeSymbol = Ios27Symbol.NETWORK,
                    inactiveSymbol = Ios27Symbol.NETWORK,
                    activeColor = Ios27Tokens.SystemBlue,
                )
            }

            // Dim backdrop behind inline popover so popover text never collides with underlying cards
            if (activePopover != null) {
                Box(
                    modifier =
                        Modifier.matchParentSize()
                            .background(Color(0x66000000))
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null,
                                onClick = { activePopover = null },
                            ),
                )
            }

            // Inline Liquid Glass Popover matching iOS 27 WLAN / Bluetooth / AirDrop menu
            AnimatedVisibility(
                visible = activePopover != null,
                enter = fadeIn() + scaleIn(initialScale = 0.86f, animationSpec = Ios27Tokens.PosterSpring),
                exit = fadeOut() + scaleOut(targetScale = 0.90f),
                modifier =
                    Modifier.align(
                        when (activePopover) {
                            Ios27ConnPopover.WIFI -> Alignment.TopStart
                            Ios27ConnPopover.AIRDROP -> Alignment.TopEnd
                            Ios27ConnPopover.BLUETOOTH -> Alignment.CenterEnd
                            null -> Alignment.Center
                        }
                    )
                        .padding(
                            top =
                                when (activePopover) {
                                    Ios27ConnPopover.WIFI, Ios27ConnPopover.AIRDROP -> 88.dp
                                    else -> 0.dp
                                }
                        ),
            ) {
                when (activePopover) {
                    Ios27ConnPopover.WIFI -> {
                        val ssid =
                            wifiState?.secondaryLabel?.takeIf { it.isNotBlank() }
                                ?: if (wifiState?.visualState == Tile.STATE_ACTIVE) "Connected" else "Off"
                        Ios27ConnInlinePopover(
                            primaryRowTitle = ssid,
                            primaryRowSymbol = Ios27Symbol.WIFI,
                            primaryRowChecked = wifiState?.visualState == Tile.STATE_ACTIVE,
                            secondaryStatus =
                                if (wifiState?.visualState == Tile.STATE_ACTIVE) "Tap to toggle WLAN"
                                else "WLAN is off",
                            settingsLabel = "WLAN Settings...",
                            onPrimaryClick = {
                                slots.wifi?.let { invokeTileToggle(it, wifiState) }
                                activePopover = null
                            },
                            onOpenSettings = {
                                slots.wifi?.settingsClick(null)
                                triggerDismiss()
                            },
                        )
                    }
                    Ios27ConnPopover.BLUETOOTH -> {
                        val btDesc =
                            bluetoothState?.secondaryLabel?.takeIf { it.isNotBlank() }
                                ?: if (bluetoothState?.visualState == Tile.STATE_ACTIVE) "On" else "Off"
                        Ios27ConnInlinePopover(
                            primaryRowTitle = btDesc,
                            primaryRowSymbol = Ios27Symbol.BLUETOOTH,
                            primaryRowChecked = bluetoothState?.visualState == Tile.STATE_ACTIVE,
                            secondaryStatus =
                                if (bluetoothState?.visualState == Tile.STATE_ACTIVE) "Tap to turn off"
                                else "Bluetooth is off",
                            settingsLabel = "Bluetooth Settings...",
                            onPrimaryClick = {
                                slots.bluetooth?.let { invokeTileToggle(it, bluetoothState) }
                                activePopover = null
                            },
                            onOpenSettings = {
                                slots.bluetooth?.settingsClick(null)
                                triggerDismiss()
                            },
                        )
                    }
                    Ios27ConnPopover.AIRDROP -> {
                        Ios27AirDropInlinePopover(
                            selectedIndex = airDropOption,
                            onSelect = { idx ->
                                airDropOption = idx
                                val wantOn = idx > 0
                                val isOn = airdropState?.visualState == Tile.STATE_ACTIVE
                                if (wantOn != isOn) {
                                    slots.airdrop?.let { invokeTileToggle(it, airdropState) }
                                }
                                activePopover = null
                            },
                            onOpenSettings = {
                                slots.airdrop?.settingsClick(null)
                                triggerDismiss()
                            },
                        )
                    }
                    null -> Unit
                }
            }
        }
    }
}

@Composable
private fun Ios27ConnInlinePopover(
    primaryRowTitle: String,
    primaryRowSymbol: Ios27Symbol,
    primaryRowChecked: Boolean,
    secondaryStatus: String,
    settingsLabel: String,
    onPrimaryClick: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    Ios27GlassSurface(
        cornerRadius = 26.dp,
        forceRimBorder = true,
        modifier =
            Modifier.widthIn(min = 236.dp, max = 276.dp)
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = {},
                ),
    ) {
        Column(
            modifier =
                Modifier.fillMaxWidth()
                    .background(Color(0x6E14171E))
                    .padding(vertical = 8.dp),
        ) {
            Row(
                modifier =
                    Modifier.fillMaxWidth()
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = onPrimaryClick,
                        )
                        .padding(horizontal = 18.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Box(modifier = Modifier.size(16.dp), contentAlignment = Alignment.Center) {
                    if (primaryRowChecked) {
                        Ios27SymbolIcon(
                            symbol = Ios27Symbol.CHECKMARK,
                            tint = Color.White,
                            modifier = Modifier.size(14.dp),
                        )
                    }
                }
                Ios27SymbolIcon(
                    symbol = primaryRowSymbol,
                    tint = Color.White,
                    modifier = Modifier.size(18.dp),
                )
                Text(
                    text = primaryRowTitle,
                    color = Color.White,
                    fontFamily = Ios27Fonts.sfuiSemiBold,
                    fontSize = 15.5.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth().padding(start = 46.dp, end = 18.dp, bottom = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = secondaryStatus,
                    color = Color(0x99FFFFFF),
                    fontFamily = Ios27Fonts.sfuiRegular,
                    fontSize = 14.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            Box(
                modifier =
                    Modifier.fillMaxWidth()
                        .height(0.6.dp)
                        .background(Color(0x33FFFFFF)),
            )

            Row(
                modifier =
                    Modifier.fillMaxWidth()
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = onOpenSettings,
                        )
                        .padding(horizontal = 24.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = settingsLabel,
                    color = Color.White,
                    fontFamily = Ios27Fonts.sfuiRegular,
                    fontSize = 16.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun Ios27AirDropInlinePopover(
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    onOpenSettings: () -> Unit,
) {
    val options = listOf("Receiving Off", "Contacts Only", "Everyone for 10 Minutes")
    Ios27GlassSurface(
        cornerRadius = 26.dp,
        forceRimBorder = true,
        modifier =
            Modifier.widthIn(min = 240.dp, max = 280.dp)
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = {},
                ),
    ) {
        Column(
            modifier =
                Modifier.fillMaxWidth()
                    .background(Color(0x6E14171E))
                    .padding(vertical = 8.dp),
        ) {
            options.forEachIndexed { idx, label ->
                Row(
                    modifier =
                        Modifier.fillMaxWidth()
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null,
                            ) { onSelect(idx) }
                            .padding(horizontal = 18.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Box(modifier = Modifier.size(16.dp), contentAlignment = Alignment.Center) {
                        if (selectedIndex == idx) {
                            Ios27SymbolIcon(
                                symbol = Ios27Symbol.CHECKMARK,
                                tint = Color.White,
                                modifier = Modifier.size(14.dp),
                            )
                        }
                    }
                    Text(
                        text = label,
                        color = Color.White,
                        fontFamily = Ios27Fonts.sfuiRegular,
                        fontSize = 15.5.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Box(
                modifier =
                    Modifier.fillMaxWidth()
                        .height(0.6.dp)
                        .background(Color(0x33FFFFFF)),
            )
            Row(
                modifier =
                    Modifier.fillMaxWidth()
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = onOpenSettings,
                        )
                        .padding(horizontal = 24.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "Quick Share Settings...",
                    color = Color.White,
                    fontFamily = Ios27Fonts.sfuiRegular,
                    fontSize = 15.5.sp,
                    maxLines = 1,
                )
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ConnectivityDetailCapsuleCard(
    tile: TileViewModel?,
    uiState: TileUiState?,
    fallbackTitle: String,
    activeSymbol: Ios27Symbol,
    inactiveSymbol: Ios27Symbol,
    activeColor: Color,
    fixedTitle: String? = null,
    modifier: Modifier = Modifier,
) {
    val haptics = LocalHapticFeedback.current
    val isActive = uiState?.visualState == Tile.STATE_ACTIVE
    val isUnavailable = tile == null || uiState?.visualState == Tile.STATE_UNAVAILABLE

    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val scale by
        animateFloatAsState(
            targetValue = if (pressed && !isUnavailable) 1.025f else 1f,
            animationSpec =
                if (pressed) Ios27Tokens.PressDownSpring else Ios27Tokens.PressReleaseSpring,
            label = "Ios27ConnDetailCapsuleScale",
        )
    val iconCircleBg by
        animateColorAsState(
            targetValue =
                when {
                    isActive -> activeColor
                    isUnavailable -> Color(0x18FFFFFF)
                    else -> Color(0x28FFFFFF)
                },
            animationSpec = Ios27Tokens.ColorSpring,
            label = "Ios27ConnDetailCapsuleCircleBg",
        )

    val title = fixedTitle ?: uiState?.label?.takeIf { it.isNotBlank() } ?: fallbackTitle
    val secondary =
        uiState?.secondaryLabel?.takeIf { it.isNotBlank() }
            ?: when {
                isUnavailable -> "Off"
                isActive -> "On"
                else -> "Off"
            }

    Ios27GlassSurface(
        cornerRadius = 36.dp,
        modifier =
            modifier
                .fillMaxWidth()
                .height(72.dp)
                .yasSpringScaleLayer { scale }
                .combinedClickable(
                    interactionSource = interactionSource,
                    indication = null,
                    enabled = !isUnavailable,
                    onClick = { tile?.let { invokeTileToggle(it, uiState) } },
                    onLongClick = {
                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                        tile?.settingsClick(null)
                    },
                ),
        contentAlignment = Alignment.CenterStart,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Box(
                modifier = Modifier.size(46.dp).clip(CircleShape).background(iconCircleBg),
                contentAlignment = Alignment.Center,
            ) {
                Ios27SymbolIcon(
                    symbol = if (isActive) activeSymbol else inactiveSymbol,
                    tint = Color.White.copy(alpha = if (isUnavailable) 0.38f else 0.96f),
                    contentDescription = title,
                    modifier = Modifier.size(22.dp),
                )
            }

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(1.dp),
            ) {
                Text(
                    text = title,
                    color = Color.White.copy(alpha = if (isUnavailable) 0.48f else 0.96f),
                    fontFamily = Ios27Fonts.sfuiSemiBold,
                    fontSize = 15.5.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = secondary,
                    color = Color.White.copy(alpha = if (isUnavailable) 0.36f else 0.68f),
                    fontFamily = Ios27Fonts.sfuiRegular,
                    fontSize = 13.5.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ConnectivityDetailSquareCard(
    tile: TileViewModel?,
    uiState: TileUiState?,
    fallbackTitle: String,
    activeSymbol: Ios27Symbol,
    inactiveSymbol: Ios27Symbol,
    activeColor: Color,
    showChevron: Boolean,
    modifier: Modifier = Modifier,
    fixedTitle: String? = null,
    inactiveSubtitleFallback: String = "Off",
    onOpenMenu: (() -> Unit)? = null,
) {
    val haptics = LocalHapticFeedback.current
    val isActive = uiState?.visualState == Tile.STATE_ACTIVE
    val isUnavailable = tile == null || uiState?.visualState == Tile.STATE_UNAVAILABLE

    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val scale by
        animateFloatAsState(
            targetValue = if (pressed && !isUnavailable) 1.025f else 1f,
            animationSpec =
                if (pressed) Ios27Tokens.PressDownSpring else Ios27Tokens.PressReleaseSpring,
            label = "Ios27ConnDetailSquareScale",
        )
    val iconCircleBg by
        animateColorAsState(
            targetValue =
                when {
                    isActive -> activeColor
                    isUnavailable -> Color(0x18FFFFFF)
                    else -> Color(0x28FFFFFF)
                },
            animationSpec = Ios27Tokens.ColorSpring,
            label = "Ios27ConnDetailSquareCircleBg",
        )

    // Keep iOS canonical card title (e.g. "Bluetooth" / "Wi-Fi") and promote any live AOSP
    // connected device/network label cleanly into the ellipsized subtitle.
    val rawLabel = uiState?.label?.takeIf { it.isNotBlank() }
    val rawSecondary = uiState?.secondaryLabel?.takeIf { it.isNotBlank() }
    val title = fixedTitle ?: rawLabel ?: fallbackTitle
    val secondary =
        when {
            fixedTitle != null &&
                rawLabel != null &&
                !rawLabel.equals(fixedTitle, ignoreCase = true) &&
                !rawLabel.equals("WLAN", ignoreCase = true) &&
                !rawLabel.equals("Mobile data", ignoreCase = true) -> rawLabel
            rawSecondary != null -> rawSecondary
            isActive -> "On"
            else -> inactiveSubtitleFallback
        }

    Ios27GlassSurface(
        cornerRadius = Ios27Tokens.CcMediumModuleCorner,
        modifier =
            modifier
                .height(Ios27Tokens.CcSliderHeight)
                .yasSpringScaleLayer { scale }
                .combinedClickable(
                    interactionSource = interactionSource,
                    indication = null,
                    enabled = !isUnavailable || onOpenMenu != null,
                    onClick = {
                        if (onOpenMenu != null) {
                            onOpenMenu()
                        } else if (!isUnavailable) {
                            tile?.let { invokeTileToggle(it, uiState) }
                        }
                    },
                    onLongClick = {
                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                        if (onOpenMenu != null) {
                            onOpenMenu()
                        } else {
                            tile?.settingsClick(null)
                        }
                    },
                ),
        contentAlignment = Alignment.TopStart,
    ) {
        Column(
            modifier = Modifier.fillMaxSize().padding(16.dp),
            verticalArrangement = Arrangement.SpaceBetween,
        ) {
            Box(
                modifier =
                    Modifier.size(48.dp)
                        .clip(CircleShape)
                        .background(iconCircleBg)
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            enabled = !isUnavailable,
                            onClick = { tile?.let { invokeTileToggle(it, uiState) } },
                        ),
                contentAlignment = Alignment.Center,
            ) {
                Ios27SymbolIcon(
                    symbol = if (isActive) activeSymbol else inactiveSymbol,
                    tint = Color.White.copy(alpha = if (isUnavailable) 0.38f else 0.96f),
                    contentDescription = title,
                    modifier = Modifier.size(23.dp),
                )
            }

            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = title,
                    color = Color.White.copy(alpha = if (isUnavailable) 0.48f else 0.96f),
                    fontFamily = Ios27Fonts.sfuiSemiBold,
                    fontSize = 15.5.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = secondary,
                        color = Color.White.copy(alpha = if (isUnavailable) 0.36f else 0.68f),
                        fontFamily = Ios27Fonts.sfuiRegular,
                        fontSize = 13.5.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    if (showChevron && !isUnavailable) {
                        Ios27SymbolIcon(
                            symbol = Ios27Symbol.CHEVRON_UP_CHEVRON_DOWN,
                            tint = Color.White.copy(alpha = 0.62f),
                            modifier = Modifier.size(11.dp),
                        )
                    }
                }
            }
        }
    }
}
