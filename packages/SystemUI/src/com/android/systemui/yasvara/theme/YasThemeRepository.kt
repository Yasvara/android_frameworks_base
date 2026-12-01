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
import com.android.systemui.yasvara.statusbar.StatusIconSets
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
    @Application scope: CoroutineScope,
    @Background background: CoroutineDispatcher,
) {
    private val theme: StateFlow<YasTheme> =
        combine(
                selectedUser.selectedUser.flatMapLatest { userId ->
                    secureSettings
                        .observerFlow(userId, YasThemeKeys.THEME)
                        .onStart { emit(Unit) }
                        .map { YasTheme.parse(secureSettings.getStringForUser(YasThemeKeys.THEME, userId)) }
                },
                safeMode.active,
            ) { theme, safe ->
                if (safe) YasTheme.DEFAULT else theme
            }
            .distinctUntilChanged()
            .flowOn(background)
            .stateIn(scope, SharingStarted.Eagerly, YasTheme.DEFAULT)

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
}

/** Supported pluggable Quick Settings style identifiers (`aosp`, `hyperos4`, `coloros`). */
object YasQsStyles {
    const val AOSP = "aosp"
    const val HYPEROS4 = "hyperos4"
    const val COLOROS = "coloros"

    val IDS = setOf(AOSP, HYPEROS4, COLOROS)
}

/** Supported pluggable Power Menu style identifiers (`aosp`, `hyperos4`, `coloros`). */
object YasPowerMenuStyles {
    const val AOSP = "aosp"
    const val HYPEROS4 = "hyperos4"
    const val COLOROS = "coloros"

    val IDS = setOf(AOSP, HYPEROS4, COLOROS)
}

/** Supported pluggable Volume Dialog style identifiers (`aosp`, `hyperos4`, `coloros`). */
object YasVolumeDialogStyles {
    const val AOSP = "aosp"
    const val HYPEROS4 = "hyperos4"
    const val COLOROS = "coloros"

    val IDS = setOf(AOSP, HYPEROS4, COLOROS)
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
    val wordlessTiles: Boolean = true,
    val colorMode: String = YasHyperColorModes.HYPEROS4_SEMANTIC,
    val cards: List<String> = DEFAULT_CARDS,
    val showDeviceRow: Boolean = false,
    val lockscreenExpand: Boolean = true,
    val columnsPortrait: Int = 4,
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

    companion object {
        val DEFAULT_CARDS = listOf("wifi", "cell")
        val DEFAULT = YasQsConfig()

        private val SPLIT_MODES = setOf("auto", "split", "unified")
        private val TILE_SHAPES = setOf("stock", "circle", "squircle", "rounded")
        private val BRIGHTNESS_POSITIONS = setOf("top", "bottom", "vertical", "hidden")
        private val MEDIA_STYLES = setOf("stock", "hyperos4_2x2", "compact")

        fun parse(obj: JSONObject?): YasQsConfig {
            if (obj == null) return DEFAULT
            val rawStyle = obj.optString("style").trim().lowercase()
            val style =
                when (rawStyle) {
                    "hyperos4", "hyperos" -> YasQsStyles.HYPEROS4
                    "coloros", "cos" -> YasQsStyles.COLOROS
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
                obj.optString("tileShape").takeIf { it in TILE_SHAPES } ?: DEFAULT.tileShape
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

/** The fields of `yasvara_theme` SystemUI applies (v1 and v2 backward-compatible). */
@Immutable
data class YasTheme(
    val statusIcons: String,
    val qs: YasQsConfig = YasQsConfig.DEFAULT,
    val blur: YasBlurConfig = YasBlurConfig.DEFAULT,
    val powerMenu: YasPowerMenuConfig = YasPowerMenuConfig.DEFAULT,
    val volumeDialog: YasVolumeDialogConfig = YasVolumeDialogConfig.DEFAULT,
) {
    companion object {
        val DEFAULT =
            YasTheme(
                statusIcons = StatusIconSets.AOSP,
                qs = YasQsConfig.DEFAULT,
                blur = YasBlurConfig.DEFAULT,
                powerMenu = YasPowerMenuConfig.DEFAULT,
                volumeDialog = YasVolumeDialogConfig.DEFAULT,
            )

        fun parse(raw: String?): YasTheme {
            if (raw.isNullOrBlank()) return DEFAULT
            val json =
                try {
                    JSONObject(raw)
                } catch (e: JSONException) {
                    return DEFAULT
                }
            return YasTheme(
                statusIcons =
                    json.optString("statusIcons").takeIf { it in StatusIconSets.IDS }
                        ?: DEFAULT.statusIcons,
                qs = YasQsConfig.parse(json.optJSONObject("qs")),
                blur = YasBlurConfig.parse(json.optJSONObject("blur")),
                powerMenu = YasPowerMenuConfig.parse(json.optJSONObject("powerMenu")),
                volumeDialog = YasVolumeDialogConfig.parse(json.optJSONObject("volumeDialog")),
            )
        }
    }
}

/**
 * Hands the icon set to the status bar binders, which are static and outside Dagger's reach
 * ([StatusIconSets.current]).
 */
@SysUISingleton
class StatusIconSetsStarter
@Inject
constructor(
    private val repository: YasThemeRepository,
    @Application private val scope: CoroutineScope,
) : CoreStartable {
    override fun start() {
        scope.launch { repository.statusIcons.collect { StatusIconSets.current.value = it } }
    }
}
