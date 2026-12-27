/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.yasvara.theme

import androidx.compose.runtime.Immutable
import com.android.systemui.CoreStartable
import com.android.systemui.dagger.SysUISingleton
import com.android.systemui.dagger.qualifiers.Application
import com.android.systemui.dagger.qualifiers.Background
import com.android.systemui.user.domain.interactor.SelectedUserInteractor
import com.android.systemui.util.settings.SecureSettings
import com.android.systemui.util.settings.SettingsProxyExt.observerFlow
import com.android.systemui.yasvara.effects.YasAodConfig
import com.android.systemui.yasvara.effects.YasLiveBootConfig
import com.android.systemui.yasvara.effects.YasNavbarConfig
import com.android.systemui.yasvara.effects.YasSoundSuiteConfig
import com.android.systemui.yasvara.effects.YasTransitionsConfig
import com.android.systemui.yasvara.effects.YasUdfpsConfig
import com.android.systemui.yasvara.qs.engine.YasQsKeyguardGuard
import com.android.systemui.yasvara.qs.engine.YasQsLayoutStore
import com.android.systemui.yasvara.statusbar.StatusIconSets
import com.android.systemui.yasvara.statusbar.YasStatusBarPolicy
import javax.inject.Inject
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import org.json.JSONException
import org.json.JSONObject

/**
 * The theme components the current user chose in `yasvara_theme`. Every field
 * falls back to its default on its own: a missing, unknown or malformed value never takes the
 * others down, and while theme safe mode is on every field is at its default.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@SysUISingleton
class YasThemeRepository
@Inject
constructor(
    private val secureSettings: SecureSettings,
    selectedUser: SelectedUserInteractor,
    safeMode: ThemeSafeMode,
    private val themeState: YasThemeState,
    @Application scope: CoroutineScope,
    @Background background: CoroutineDispatcher,
) {
    @Volatile private var lastQsStyle: String = YasQsStyles.AOSP

    private val theme: StateFlow<YasTheme> =
        combine(
                selectedUser.selectedUser.flatMapLatest { userId ->
                    secureSettings
                        .observerFlow(userId, YasThemeKeys.THEME)
                        .onStart { emit(Unit) }
                        .map {
                            val raw = secureSettings.getStringForUser(YasThemeKeys.THEME, userId)
                            YasTheme.parse(raw) to parseQsJsonObject(raw)
                        }
                },
                safeMode.active,
            ) { (parsedTheme, qsObj), safe ->
                val effective = if (safe) YasTheme.DEFAULT else parsedTheme
                val effectiveQsObj = if (safe) null else qsObj
                syncQsAndStyleState(effective, effectiveQsObj)
                effective
            }
            .distinctUntilChanged()
            .flowOn(background)
            .stateIn(scope, SharingStarted.Eagerly, YasTheme.DEFAULT)

    private fun parseQsJsonObject(raw: String?): JSONObject? {
        if (raw.isNullOrBlank()) return null
        return try {
            JSONObject(raw).optJSONObject("qs")
        } catch (_: JSONException) {
            null
        }
    }

    private fun syncQsAndStyleState(effective: YasTheme, qsObj: JSONObject?) {
        YasQsLayoutStore.syncFromThemeJson(qsObj)
        val nextStyle = effective.qs.style
        if (lastQsStyle != nextStyle) {
            lastQsStyle = nextStyle
            YasKacaState.ccTilePage = 0
            YasKacaState.ccTilePageCount = 1
            YasKacaState.isSliderDragging = false
            YasKacaState.isHorizontalSwitchDragging = false
            YasKacaState.setHorizontalSwitching(false)
            YasKacaState.setPullingControlCenter(false)
            YasQsKeyguardGuard.teardownOnKeyguardOrCollapse {}
        }
        YasKacaState.updateThemeSurfaces(
            qs = effective.qs,
            powerMenu = effective.powerMenu,
            volumeDialog = effective.volumeDialog,
        )
        themeState.updateThemeSurfaces(
            qs = effective.qs,
            powerMenu = effective.powerMenu,
            volumeDialog = effective.volumeDialog,
            layoutStyles = YasQsLayoutStore.layouts.value.keys,
            lockscreen = effective.lockscreen,
        )
    }

    /** The status bar icon set id ([StatusIconSets]). */
    val statusIcons: StateFlow<String> =
        theme
            .map { it.statusIcons }
            .distinctUntilChanged()
            .stateIn(scope, SharingStarted.Eagerly, StatusIconSets.AOSP)

    /** Quick Settings / Control Center style and layout configuration. */
    val qs: StateFlow<YasQsConfig> =
        theme
            .map { it.qs }
            .distinctUntilChanged()
            .stateIn(scope, SharingStarted.Eagerly, YasQsConfig.DEFAULT)

    /** Yasvara Kaca Engine optical backdrop & glass surface configuration. */
    val blur: StateFlow<YasBlurConfig> =
        theme
            .map { it.blur }
            .distinctUntilChanged()
            .stateIn(scope, SharingStarted.Eagerly, YasBlurConfig.DEFAULT)

    /** Pluggable Power Menu style & options configuration. */
    val powerMenu: StateFlow<YasPowerMenuConfig> =
        theme
            .map { it.powerMenu }
            .distinctUntilChanged()
            .stateIn(scope, SharingStarted.Eagerly, YasPowerMenuConfig.DEFAULT)

    /** Pluggable Volume Dialog style configuration. */
    val volumeDialog: StateFlow<YasVolumeDialogConfig> =
        theme
            .map { it.volumeDialog }
            .distinctUntilChanged()
            .stateIn(scope, SharingStarted.Eagerly, YasVolumeDialogConfig.DEFAULT)

    /** Status Bar & Notification Bar Pro customization snapshot (`yasvara_theme` v3). */
    val statusBarPro: StateFlow<YasStatusBarProConfig> =
        theme
            .map { it.statusBarPro }
            .distinctUntilChanged()
            .stateIn(scope, SharingStarted.Eagerly, YasStatusBarProConfig.DEFAULT)

    /** Gesture Navbar geometry (`yasvara_theme` v3). */
    val navbar: StateFlow<YasNavbarConfig> =
        theme
            .map { it.navbar }
            .distinctUntilChanged()
            .stateIn(scope, SharingStarted.Eagerly, YasNavbarConfig.DEFAULT)

    /** Screen Off/On morphs & AOD edge lighting (`yasvara_theme` v3). */
    val transitions: StateFlow<YasTransitionsConfig> =
        theme
            .map { it.transitions }
            .distinctUntilChanged()
            .stateIn(scope, SharingStarted.Eagerly, YasTransitionsConfig.DEFAULT)

    /** Custom UDFPS icon & recognizing animation (`yasvara_theme` v3). */
    val udfps: StateFlow<YasUdfpsConfig> =
        theme
            .map { it.udfps }
            .distinctUntilChanged()
            .stateIn(scope, SharingStarted.Eagerly, YasUdfpsConfig.DEFAULT)

    /** Full-Screen vs Partial-Screen AOD & AOD Clock Morph (`yasvara_theme` v3). */
    val aod: StateFlow<YasAodConfig> =
        theme
            .map { it.aod }
            .distinctUntilChanged()
            .stateIn(scope, SharingStarted.Eagerly, YasAodConfig.DEFAULT)

    /** System Sound Effects Suite (`yasvara_theme` v3). */
    val sounds: StateFlow<YasSoundSuiteConfig> =
        theme
            .map { it.sounds }
            .distinctUntilChanged()
            .stateIn(scope, SharingStarted.Eagerly, YasSoundSuiteConfig.DEFAULT)

    /** Native LiveBoot config (`yasvara_theme` v3). */
    val liveBoot: StateFlow<YasLiveBootConfig> =
        theme
            .map { it.liveBoot }
            .distinctUntilChanged()
            .stateIn(scope, SharingStarted.Eagerly, YasLiveBootConfig.DEFAULT)

    /** Offline charging theme (`aosp`, `ring_watt`, `hyper_orb`, `minimal`). */
    val chargerTheme: StateFlow<String> =
        theme
            .map { it.chargerTheme }
            .distinctUntilChanged()
            .stateIn(scope, SharingStarted.Eagerly, "aosp")

    /** Lock screen live charging indication/effect (`none`, `ring_watt`, `hyper_orb`, `minimal`). */
    val lockChargingStyle: StateFlow<String> =
        theme
            .map { it.lockChargingStyle }
            .distinctUntilChanged()
            .stateIn(scope, SharingStarted.Eagerly, "none")

    /** Pluggable Lock Screen & Bouncer skin configuration (`aosp`, `ios27`). */
    val lockscreen: StateFlow<YasLockscreenConfig> =
        theme
            .map { it.lockscreen }
            .distinctUntilChanged()
            .stateIn(scope, SharingStarted.Eagerly, YasLockscreenConfig.DEFAULT)
}

/** Supported pluggable Lock Screen skin identifiers (`aosp`, `ios27`). */
object YasLockscreenStyles {
    const val AOSP = "aosp"
    const val IOS27 = "ios27"

    val IDS = setOf(AOSP, IOS27)
}

/** CoverSheet notification presentation modes for iOS 27 Lock Screen. */
object YasLockscreenNotifModes {
    const val STACK = "stack"
    const val COUNT = "count"
    const val LIST = "list"

    val IDS = setOf(STACK, COUNT, LIST)
}

/** Immutable Lock Screen & Bouncer skin snapshot from `yasvara_theme` v4. */
@Immutable
data class YasLockscreenConfig(
    val style: String = YasLockscreenStyles.AOSP,
    val notifMode: String = YasLockscreenNotifModes.STACK,
    val clockGlass: Boolean = true,
    val adaptiveStretch: Boolean = true,
    val homeIndicator: Boolean = true,
) {
    val isCustomSkinActive: Boolean
        get() = style != YasLockscreenStyles.AOSP

    companion object {
        val DEFAULT = YasLockscreenConfig()

        fun parse(obj: JSONObject?): YasLockscreenConfig {
            if (obj == null) return DEFAULT
            val rawStyle = obj.optString("style").trim().lowercase()
            val style =
                when (rawStyle) {
                    "ios27", "ios" -> YasLockscreenStyles.IOS27
                    "aosp", "stock" -> YasLockscreenStyles.AOSP
                    else -> DEFAULT.style
                }
            val notifMode =
                obj.optString("notifMode").trim().lowercase()
                    .takeIf { it in YasLockscreenNotifModes.IDS } ?: DEFAULT.notifMode
            return YasLockscreenConfig(
                style = style,
                notifMode = notifMode,
                clockGlass = obj.optBoolean("clockGlass", DEFAULT.clockGlass),
                adaptiveStretch = obj.optBoolean("adaptiveStretch", DEFAULT.adaptiveStretch),
                homeIndicator = obj.optBoolean("homeIndicator", DEFAULT.homeIndicator),
            )
        }
    }
}

/** Supported pluggable Quick Settings style identifiers (`aosp`, `hyperos4`, `coloros`, `ios27`). */
object YasQsStyles {
    const val AOSP = "aosp"
    const val HYPEROS4 = "hyperos4"
    const val COLOROS = "coloros"
    const val IOS27 = "ios27"

    val IDS = setOf(AOSP, HYPEROS4, COLOROS, IOS27)
}

/** Supported pluggable Power Menu style identifiers (`aosp`, `hyperos4`, `coloros`, `ios27`). */
object YasPowerMenuStyles {
    const val AOSP = "aosp"
    const val HYPEROS4 = "hyperos4"
    const val COLOROS = "coloros"
    const val IOS27 = "ios27"

    val IDS = setOf(AOSP, HYPEROS4, COLOROS, IOS27)
}

/** Supported pluggable Volume Dialog style identifiers (`aosp`, `hyperos4`, `coloros`, `ios27`). */
object YasVolumeDialogStyles {
    const val AOSP = "aosp"
    const val HYPEROS4 = "hyperos4"
    const val COLOROS = "coloros"
    const val IOS27 = "ios27"

    val IDS = setOf(AOSP, HYPEROS4, COLOROS, IOS27)
}

/** Color modes for HyperOS 4 Control Center tiles & sliders. */
object YasHyperColorModes {
    const val HYPEROS4_SEMANTIC = "hyperos4_semantic"
    const val YASVARA_MONET = "yasvara_monet"
    const val HYPEROS_CLASSIC = "hyperos_classic"

    val IDS = setOf(HYPEROS4_SEMANTIC, YASVARA_MONET, HYPEROS_CLASSIC)
}

/** Immutable Quick Settings customization snapshot from `yasvara_theme` v2. */
@Immutable
data class YasQsConfig(
    val style: String = YasQsStyles.AOSP,
    val splitMode: String = "auto",
    val splitSwipe: Boolean = true,
    val splitRatio: Float = 0.5f,
    val swapSplitSides: Boolean = false,
    val tileShape: String = "stock",
    val brightnessPosition: String = "top",
    val mediaPlayer: String = "stock",
    val showLabels: Boolean = true,
    val wordlessTiles: Boolean = false,
    val colorMode: String = YasHyperColorModes.HYPEROS4_SEMANTIC,
    val cards: List<String> = DEFAULT_CARDS,
    val showDeviceRow: Boolean = false,
    val lockscreenExpand: Boolean = true,
    val columnsPortrait: Int = 4,
    val layoutsJson: String? = null,
) {
    /** True when split notification-vs-control-center swipe should be active (any custom OEM skin). */
    val isSplitSwipeEffective: Boolean
        get() =
            style != YasQsStyles.AOSP &&
                splitSwipe &&
                splitMode != "unified"

    /** True when a custom OEM skin (`hyperos4`, `coloros`) owns the QS / Notification surface. */
    val isCustomSkinActive: Boolean
        get() = style != YasQsStyles.AOSP

    /** Returns a parsed copy of the preserved `qs.layouts` JSON object, if present. */
    fun layoutsJsonObject(): JSONObject? =
        layoutsJson?.let {
            try {
                JSONObject(it)
            } catch (_: JSONException) {
                null
            }
        }

    companion object {
        val DEFAULT_CARDS = listOf("wifi", "cell")
        val DEFAULT = YasQsConfig()

        private val SPLIT_MODES = setOf("auto", "split", "unified")
        private val TILE_SHAPES = setOf("stock", "circle", "squircle", "rounded", "pill")
        private val BRIGHTNESS_POSITIONS = setOf("top", "bottom", "vertical", "hidden")
        private val MEDIA_STYLES = setOf("stock", "hyperos4_2x2", "compact")

        fun parse(obj: JSONObject?): YasQsConfig {
            if (obj == null) return DEFAULT
            val rawStyle = obj.optString("style").trim().lowercase()
            val style =
                when (rawStyle) {
                    "hyperos4", "hyperos" -> YasQsStyles.HYPEROS4
                    "coloros", "cos" -> YasQsStyles.COLOROS
                    "ios27", "ios" -> YasQsStyles.IOS27
                    "aosp", "stock" -> YasQsStyles.AOSP
                    else -> DEFAULT.style
                }
            val splitMode =
                obj.optString("splitMode").takeIf { it in SPLIT_MODES } ?: DEFAULT.splitMode
            val splitSwipe = obj.optBoolean("splitSwipe", DEFAULT.splitSwipe)
            val splitRatio =
                obj.optDouble("splitRatio", DEFAULT.splitRatio.toDouble())
                    .toFloat()
                    .coerceIn(0.25f, 0.75f)
            val swapSplitSides = obj.optBoolean("swapSplitSides", DEFAULT.swapSplitSides)
            val tileShape =
                obj.optString("tileShape").trim().lowercase().takeIf { it in TILE_SHAPES }
                    ?: DEFAULT.tileShape
            val brightnessPosition =
                obj.optString("brightnessPosition").takeIf { it in BRIGHTNESS_POSITIONS }
                    ?: DEFAULT.brightnessPosition
            val mediaPlayer =
                obj.optString("mediaPlayer").takeIf { it in MEDIA_STYLES } ?: DEFAULT.mediaPlayer
            val showLabels = obj.optBoolean("showLabels", DEFAULT.showLabels)
            val wordlessTiles =
                if (obj.has("wordlessTiles")) {
                    obj.optBoolean("wordlessTiles", DEFAULT.wordlessTiles)
                } else if (obj.has("showLabels")) {
                    !showLabels
                } else {
                    DEFAULT.wordlessTiles
                }
            val colorMode =
                obj.optString("colorMode").takeIf { it in YasHyperColorModes.IDS }
                    ?: DEFAULT.colorMode
            val cardsArr = obj.optJSONArray("cards")
            val cards =
                if (cardsArr != null && cardsArr.length() >= 2) {
                    List(2) { idx -> cardsArr.optString(idx, DEFAULT_CARDS[idx]).trim() }
                        .filter { it.isNotEmpty() }
                        .ifEmpty { DEFAULT_CARDS }
                } else {
                    DEFAULT_CARDS
                }
            val showDeviceRow = obj.optBoolean("showDeviceRow", DEFAULT.showDeviceRow)
            val lockscreenExpand = obj.optBoolean("lockscreenExpand", DEFAULT.lockscreenExpand)
            val columnsPortrait =
                obj.optInt("columnsPortrait", DEFAULT.columnsPortrait).coerceIn(3, 5)
            val layoutsJson = obj.optJSONObject("layouts")?.toString()
            return YasQsConfig(
                style = style,
                splitMode = splitMode,
                splitSwipe = splitSwipe,
                splitRatio = splitRatio,
                swapSplitSides = swapSplitSides,
                tileShape = tileShape,
                brightnessPosition = brightnessPosition,
                mediaPlayer = mediaPlayer,
                showLabels = showLabels,
                wordlessTiles = wordlessTiles,
                colorMode = colorMode,
                cards = cards,
                showDeviceRow = showDeviceRow,
                lockscreenExpand = lockscreenExpand,
                columnsPortrait = columnsPortrait,
                layoutsJson = layoutsJson,
            )
        }
    }
}

/** Immutable Power Menu customization snapshot from `yasvara_theme` v2. */
@Immutable
data class YasPowerMenuConfig(
    val style: String = YasPowerMenuStyles.AOSP,
    val showAdvancedReboot: Boolean = true,
    val showEmergency: Boolean = true,
) {
    companion object {
        val DEFAULT = YasPowerMenuConfig()

        fun parse(obj: JSONObject?): YasPowerMenuConfig {
            if (obj == null) return DEFAULT
            val rawStyle = obj.optString("style").trim().lowercase()
            val style =
                when (rawStyle) {
                    "hyperos4", "hyperos" -> YasPowerMenuStyles.HYPEROS4
                    "coloros", "cos" -> YasPowerMenuStyles.COLOROS
                    "ios27", "ios" -> YasPowerMenuStyles.IOS27
                    "aosp", "stock" -> YasPowerMenuStyles.AOSP
                    else -> DEFAULT.style
                }
            val showAdvancedReboot =
                obj.optBoolean("showAdvancedReboot", DEFAULT.showAdvancedReboot)
            val showEmergency = obj.optBoolean("showEmergency", DEFAULT.showEmergency)
            return YasPowerMenuConfig(
                style = style,
                showAdvancedReboot = showAdvancedReboot,
                showEmergency = showEmergency,
            )
        }
    }
}

/** Immutable Volume Dialog customization snapshot from `yasvara_theme` v2. */
@Immutable
data class YasVolumeDialogConfig(
    val style: String = YasVolumeDialogStyles.AOSP,
) {
    companion object {
        val DEFAULT = YasVolumeDialogConfig()

        fun parse(obj: JSONObject?): YasVolumeDialogConfig {
            if (obj == null) return DEFAULT
            val rawStyle = obj.optString("style").trim().lowercase()
            val style =
                when (rawStyle) {
                    "hyperos4", "hyperos" -> YasVolumeDialogStyles.HYPEROS4
                    "coloros", "cos" -> YasVolumeDialogStyles.COLOROS
                    "ios27", "ios" -> YasVolumeDialogStyles.IOS27
                    "aosp", "stock" -> YasVolumeDialogStyles.AOSP
                    else -> DEFAULT.style
                }
            return YasVolumeDialogConfig(style = style)
        }
    }
}

/** Immutable Yasvara Kaca Engine blur/glass configuration snapshot from `yasvara_theme` v2. */
@Immutable
data class YasBlurConfig(
    val backdrop: Int = YasKacaArchetypes.STOCK_AOSP,
    val surface: Int = YasKacaArchetypes.STOCK_AOSP,
    val flags: Int = YasKacaFlags.DEFAULT,
    val customSpec: String = "",
) {
    companion object {
        val DEFAULT = YasBlurConfig()

        fun parse(obj: JSONObject?): YasBlurConfig {
            if (obj == null) return DEFAULT
            val backdrop =
                YasKacaArchetypes.parse(obj.opt("backdrop"), YasKacaArchetypes.STOCK_AOSP)
            val surface = YasKacaArchetypes.parse(obj.opt("surface"), backdrop)
            val explicitFlags = if (obj.has("flags")) obj.optInt("flags", -1) else -1
            val flags = if (explicitFlags >= 0) explicitFlags and 0x1 else YasKacaFlags.DEFAULT
            val customSpec = obj.optString("custom", "").take(90)
            return YasBlurConfig(
                backdrop = backdrop,
                surface = surface,
                flags = flags,
                customSpec = customSpec,
            )
        }
    }
}

/** Immutable Status Bar & Notification Bar Pro snapshot from `yasvara_theme` v3. */
@Immutable
data class YasStatusBarProConfig(
    val syncWithQs: Boolean = false,
    val signalSet: String? = null,
    val wifiSet: String? = null,
    val slotsSet: String? = null,
    val volteStyle: String = "hyperos_hd",
    val hideNetworkType: Boolean = false,
    val hideNotifIcons: Boolean = false,
    val trafficMode: String = "off",
    val trafficDirection: String = "total",
    val trafficUnit: String = "auto_bytes",
    val trafficAutoHide: Boolean = false,
    val trafficAutoHideKbps: Int = 0,
    val trafficIntervalMs: Int = 1000,
    val trafficShowArrows: Boolean = false,
    val showChargingWatt: Boolean = false,
    val brightnessSlide: Boolean = false,
    val batteryBarDp: Int = 0,
    val cutoutRing: Boolean = false,
    val clockSeconds: Boolean = false,
    val clockChip: Boolean = false,
) {
    companion object {
        val DEFAULT = YasStatusBarProConfig()
        private val VOLTE_STYLES =
            setOf("hyperos_hd", "coloros_hd", "filled_hd", "volte_box", "hd_minimal", "hidden")
        private val TRAFFIC_MODES = setOf("off", "compact_stack", "dual_stack", "single_line")
        private val TRAFFIC_DIRECTIONS = setOf("total", "max", "download", "upload", "both")
        private val TRAFFIC_UNITS = setOf("auto_bytes", "auto_bits", "kbps", "mbps", "mbits")

        fun parse(obj: JSONObject?): YasStatusBarProConfig {
            if (obj == null) return DEFAULT
            val perIcon = obj.optJSONObject("perIconTheme")
            fun optIconSet(key: String): String? =
                perIcon?.optString(key)?.takeIf { it in StatusIconSets.IDS }
            val rawVolte = obj.optString("volteStyle").trim().lowercase()
            val volte =
                when (rawVolte) {
                    "pill_hd", "hyperos_hd" -> "hyperos_hd"
                    "coloros_hd" -> "coloros_hd"
                    "filled_hd" -> "filled_hd"
                    "volte", "volte_box" -> "volte_box"
                    "hd_minimal" -> "hd_minimal"
                    "hidden", "off" -> "hidden"
                    else -> DEFAULT.volteStyle
                }
            val rawTraffic = obj.optString("trafficMode").trim().lowercase()
            val traffic =
                when (rawTraffic) {
                    "dynamic", "compact", "compact_stack" -> "compact_stack"
                    "stacked", "dual", "dual_stack" -> "dual_stack"
                    "single", "single_line" -> "single_line"
                    "off", "" -> "off"
                    else -> rawTraffic.takeIf { it in TRAFFIC_MODES } ?: DEFAULT.trafficMode
                }
            val trafficDir =
                obj.optString("trafficDirection").trim().lowercase()
                    .takeIf { it in TRAFFIC_DIRECTIONS } ?: DEFAULT.trafficDirection
            val trafficUnit =
                obj.optString("trafficUnit").trim().lowercase()
                    .takeIf { it in TRAFFIC_UNITS } ?: DEFAULT.trafficUnit
            val interval =
                obj.optInt("trafficIntervalMs", DEFAULT.trafficIntervalMs)
                    .let { if (it in listOf(500, 1000, 2000)) it else 1000 }
            return YasStatusBarProConfig(
                syncWithQs = obj.optBoolean("syncWithQs", DEFAULT.syncWithQs),
                signalSet = optIconSet("signal"),
                wifiSet = optIconSet("wifi"),
                slotsSet = optIconSet("slots"),
                volteStyle = volte,
                hideNetworkType = obj.optBoolean("hideNetworkType", DEFAULT.hideNetworkType),
                hideNotifIcons = obj.optBoolean("hideNotifIcons", DEFAULT.hideNotifIcons),
                trafficMode = traffic,
                trafficDirection = trafficDir,
                trafficUnit = trafficUnit,
                trafficAutoHide = obj.optBoolean("trafficAutoHide", DEFAULT.trafficAutoHide),
                trafficAutoHideKbps =
                    obj.optInt("trafficAutoHideKbps", DEFAULT.trafficAutoHideKbps).coerceIn(0, 1024),
                trafficIntervalMs = interval,
                trafficShowArrows = obj.optBoolean("trafficShowArrows", DEFAULT.trafficShowArrows),
                showChargingWatt = obj.optBoolean("showChargingWatt", DEFAULT.showChargingWatt),
                brightnessSlide = obj.optBoolean("brightnessSlide", DEFAULT.brightnessSlide),
                batteryBarDp = obj.optInt("batteryBarDp", DEFAULT.batteryBarDp).coerceIn(0, 3),
                cutoutRing = obj.optBoolean("cutoutRing", DEFAULT.cutoutRing),
                clockSeconds = obj.optBoolean("clockSeconds", DEFAULT.clockSeconds),
                clockChip = obj.optBoolean("clockChip", DEFAULT.clockChip),
            )
        }
    }
}

/** The fields of `yasvara_theme` SystemUI applies (v1, v2, and v3 backward-compatible). */
@Immutable
data class YasTheme(
    val statusIcons: String,
    val qs: YasQsConfig = YasQsConfig.DEFAULT,
    val blur: YasBlurConfig = YasBlurConfig.DEFAULT,
    val powerMenu: YasPowerMenuConfig = YasPowerMenuConfig.DEFAULT,
    val volumeDialog: YasVolumeDialogConfig = YasVolumeDialogConfig.DEFAULT,
    val statusBarPro: YasStatusBarProConfig = YasStatusBarProConfig.DEFAULT,
    val navbar: YasNavbarConfig = YasNavbarConfig.DEFAULT,
    val transitions: YasTransitionsConfig = YasTransitionsConfig.DEFAULT,
    val udfps: YasUdfpsConfig = YasUdfpsConfig.DEFAULT,
    val aod: YasAodConfig = YasAodConfig.DEFAULT,
    val sounds: YasSoundSuiteConfig = YasSoundSuiteConfig.DEFAULT,
    val liveBoot: YasLiveBootConfig = YasLiveBootConfig.DEFAULT,
    val chargerTheme: String = "aosp",
    val lockChargingStyle: String = "none",
    val lockscreen: YasLockscreenConfig = YasLockscreenConfig.DEFAULT,
) {
    companion object {
        private val VALID_CHARGER_THEMES = setOf("aosp", "ring_watt", "hyper_orb", "minimal")
        private val VALID_LOCK_CHARGING = setOf("none", "ring_watt", "hyper_orb", "minimal")

        val DEFAULT =
            YasTheme(
                statusIcons = StatusIconSets.AOSP,
                qs = YasQsConfig.DEFAULT,
                blur = YasBlurConfig.DEFAULT,
                powerMenu = YasPowerMenuConfig.DEFAULT,
                volumeDialog = YasVolumeDialogConfig.DEFAULT,
                statusBarPro = YasStatusBarProConfig.DEFAULT,
                navbar = YasNavbarConfig.DEFAULT,
                transitions = YasTransitionsConfig.DEFAULT,
                udfps = YasUdfpsConfig.DEFAULT,
                aod = YasAodConfig.DEFAULT,
                sounds = YasSoundSuiteConfig.DEFAULT,
                liveBoot = YasLiveBootConfig.DEFAULT,
                chargerTheme = "aosp",
                lockChargingStyle = "none",
                lockscreen = YasLockscreenConfig.DEFAULT,
            )

        fun parse(raw: String?): YasTheme {
            if (raw.isNullOrBlank()) return DEFAULT
            val json =
                try {
                    JSONObject(raw)
                } catch (e: JSONException) {
                    return DEFAULT
                }
            val chargerObj = json.optJSONObject("charger")
            val rawCharger =
                chargerObj?.optString("style", "aosp")?.trim()?.lowercase()
                    ?: "aosp"
            val rawLockCharger =
                chargerObj?.optString("lockStyle", "none")?.trim()?.lowercase()
                    ?: "none"
            return YasTheme(
                statusIcons =
                    json.optString("statusIcons").takeIf { it in StatusIconSets.IDS }
                        ?: DEFAULT.statusIcons,
                qs = YasQsConfig.parse(json.optJSONObject("qs")),
                blur = YasBlurConfig.parse(json.optJSONObject("blur")),
                powerMenu = YasPowerMenuConfig.parse(json.optJSONObject("powerMenu")),
                volumeDialog = YasVolumeDialogConfig.parse(json.optJSONObject("volumeDialog")),
                statusBarPro = YasStatusBarProConfig.parse(json.optJSONObject("statusBarPro")),
                navbar = YasNavbarConfig.parse(json.optJSONObject("navbar")),
                transitions = YasTransitionsConfig.parse(json.optJSONObject("transitions")),
                udfps = YasUdfpsConfig.parse(json.optJSONObject("udfps")),
                aod = YasAodConfig.parse(json.optJSONObject("aod")),
                sounds = YasSoundSuiteConfig.parse(json.optJSONObject("sounds")),
                liveBoot = YasLiveBootConfig.parse(json.optJSONObject("liveboot")),
                chargerTheme = rawCharger.takeIf { it in VALID_CHARGER_THEMES } ?: "aosp",
                lockChargingStyle = rawLockCharger.takeIf { it in VALID_LOCK_CHARGING } ?: "none",
                lockscreen = YasLockscreenConfig.parse(json.optJSONObject("lockscreen")),
            )
        }
    }
}

/**
 * Hands the icon set & status bar pro policy to the status bar binders, which are static and
 * outside Dagger's reach ([StatusIconSets.current], [YasStatusBarPolicy.state]).
 */
@SysUISingleton
class StatusIconSetsStarter
@Inject
constructor(
    private val repository: YasThemeRepository,
    @Application private val scope: CoroutineScope,
) : CoreStartable {
    override fun start() {
        scope.launch {
            combine(repository.statusIcons, repository.qs, repository.statusBarPro) {
                explicitIconSet,
                qs,
                sbPro ->
                val effectiveBase =
                    if (explicitIconSet == StatusIconSets.AOSP && sbPro.syncWithQs) {
                        when (qs.style) {
                            YasQsStyles.HYPEROS4 -> StatusIconSets.HYPEROS4
                            YasQsStyles.COLOROS -> StatusIconSets.COLOROS16
                            YasQsStyles.IOS27 -> StatusIconSets.IOS
                            else -> StatusIconSets.AOSP
                        }
                    } else {
                        explicitIconSet
                    }
                Triple(effectiveBase, sbPro, qs)
            }.collect { (effectiveBase, sbPro, _) ->
                StatusIconSets.current.value = effectiveBase
                StatusIconSets.signalOverride.value = sbPro.signalSet
                StatusIconSets.wifiOverride.value = sbPro.wifiSet
                StatusIconSets.slotsOverride.value = sbPro.slotsSet
                YasStatusBarPolicy.state.value = sbPro
            }
        }
    }
}
