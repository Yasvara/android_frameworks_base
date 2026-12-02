/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.yasvara.theme

import android.content.Context
import android.content.res.Configuration
import android.os.Looper
import android.os.SystemProperties
import android.util.Log
import androidx.compose.runtime.mutableIntStateOf
import com.android.systemui.CoreStartable
import com.android.systemui.dagger.SysUISingleton
import com.android.systemui.dagger.qualifiers.Application
import com.android.systemui.dagger.qualifiers.Background
import com.android.systemui.statusbar.policy.ConfigurationController
import com.android.systemui.utils.coroutines.flow.conflatedCallbackFlow
import javax.inject.Inject
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Mirrors `enum YasKacaArchetype` in `vendor/yasvara/theme-core/kaca/include/yasvara_kaca_ffi.h`.
 * Numeric codes MUST match the `#![no_std]` Rust SSOT 1:1.
 */
object YasKacaArchetypes {
    const val OFF = 0
    const val STOCK_AOSP = 1
    const val FROSTED_HAZE = 2
    const val HYPEROS_FROST = 3
    const val LIQUID_GLASS_REGULAR = 4
    const val LIQUID_GLASS_CLEAR = 5
    const val FLUENT_ACRYLIC = 6
    const val LIQUID_GLASS_PRISMATIC = 7
    const val CUSTOM = 8

    fun parse(raw: Any?, fallback: Int): Int {
        return when (raw) {
            is Number -> raw.toInt().takeIf { it in OFF..CUSTOM } ?: fallback
            is String ->
                when (raw.trim().lowercase()) {
                    "0", "off", "none", "disabled" -> OFF
                    "1", "stock", "stock_aosp", "aosp" -> STOCK_AOSP
                    "2", "frosted", "frosted_haze", "haze" -> FROSTED_HAZE
                    "3", "hyperos", "hyper_frost", "hyperos_frost", "hyperos4" -> HYPEROS_FROST
                    "4", "liquid", "liquid_regular", "liquid_glass", "liquid_glass_regular" ->
                        LIQUID_GLASS_REGULAR
                    "5", "liquid_clear", "liquid_glass_clear", "clear" -> LIQUID_GLASS_CLEAR
                    "6", "acrylic", "fluent_acrylic" -> FLUENT_ACRYLIC
                    "7", "liquid_prismatic", "liquid_glass_prismatic", "prismatic",
                    "prismatic_crown" -> LIQUID_GLASS_PRISMATIC
                    "8", "custom" -> CUSTOM
                    else -> fallback
                }
            else -> fallback
        }
    }

    fun nameOf(code: Int): String =
        when (code) {
            OFF -> "off"
            STOCK_AOSP -> "stock"
            FROSTED_HAZE -> "frosted_haze"
            HYPEROS_FROST -> "hyperos_frost"
            LIQUID_GLASS_REGULAR -> "liquid_regular"
            LIQUID_GLASS_CLEAR -> "liquid_clear"
            FLUENT_ACRYLIC -> "fluent_acrylic"
            LIQUID_GLASS_PRISMATIC -> "prismatic_crown"
            CUSTOM -> "custom"
            else -> "stock"
        }

    /**
     * Shade scrim alpha multiplier so Kaca optical tint/governor shaders stay luminous instead of
     * being smothered by AOSP's heavy opaque scrim. Stock AOSP / Off keep 1.0f (0% delta).
     */
    fun scrimAlphaScaleFor(backdrop: Int, surface: Int): Float {
        val dominant = if (backdrop == OFF || backdrop == STOCK_AOSP) surface else backdrop
        return when (dominant) {
            OFF, STOCK_AOSP -> 1.0f
            FROSTED_HAZE, FLUENT_ACRYLIC -> 0.42f
            HYPEROS_FROST -> 0.34f
            LIQUID_GLASS_REGULAR, LIQUID_GLASS_PRISMATIC -> 0.26f
            LIQUID_GLASS_CLEAR -> 0.18f
            CUSTOM -> 0.38f
            else -> 1.0f
        }
    }
}

/**
 * Mirrors `YasKacaConfig.flags` bitmask in `yasvara_kaca_ffi.h`:
 *   bit 0: `FLAG_DARK_MODE`
 */
object YasKacaFlags {
    const val DARK_MODE = 1 shl 0

    const val DEFAULT = 0
}

/**
 * Lock-free static fast-path state read by `BlurUtils`, `WindowRootViewBlurRepositoryImpl`,
 * `NotificationShadeDepthController`, `ScrimController`, and `YasBlurRegionCollector` with
 * zero allocations and zero `SystemProperties` calls per frame.
 */
object YasKacaState {
    @Volatile @JvmField var blurDisabled: Boolean = false

    /** True when either backdrop or surface uses any Kaca archetype (2..8). */
    @Volatile @JvmField var isKacaActive: Boolean = false

    /** True when full-window backdrop blur is enabled (not OFF). */
    @Volatile @JvmField var isBackdropActive: Boolean = true

    /** True when rounded UI surfaces (QS tiles, sliders, cards) should register BlurRegions. */
    @Volatile @JvmField var isGlassSurface: Boolean = false

    @Volatile @JvmField var scrimAlphaScale: Float = 1.0f

    /** Latest shade window background blur radius (px) so QS BlurRegions reuse the same pyramid. */
    @Volatile @JvmField var shadeBlurRadius: Int = 0

    /** True while shade expansion is driving full-window backdrop blur (prevents 0->fallback flash). */
    @Volatile @JvmField var isShadeExpanding: Boolean = false

    /**
     * True during app-launch / unlock transitions when shade blur is suppressed so QS & notification
     * `BlurRegion`s clear immediately and never flash stamped pill shadows over launching apps.
     */
    @Volatile @JvmField var suppressShadeGlass: Boolean = false

    private val suppressListeners = java.util.concurrent.CopyOnWriteArrayList<Runnable>()

    fun setSuppressShadeGlass(suppressed: Boolean) {
        if (suppressShadeGlass == suppressed) return
        suppressShadeGlass = suppressed
        for (listener in suppressListeners) {
            listener.run()
        }
    }

    fun addSuppressShadeGlassListener(listener: Runnable) {
        suppressListeners.addIfAbsent(listener)
    }

    fun removeSuppressShadeGlassListener(listener: Runnable) {
        suppressListeners.remove(listener)
    }

    private val _blurDisabledFlow = MutableStateFlow(false)
    @JvmField val blurDisabledFlow: StateFlow<Boolean> = _blurDisabledFlow.asStateFlow()

    private val _scrimAlphaScaleFlow = MutableStateFlow(1.0f)
    @JvmField val scrimAlphaScaleFlow: StateFlow<Float> = _scrimAlphaScaleFlow.asStateFlow()

    private val _isGlassSurfaceFlow = MutableStateFlow(false)
    @JvmField val isGlassSurfaceFlow: StateFlow<Boolean> = _isGlassSurfaceFlow.asStateFlow()

    /** Lock-free QS config snapshot for Java hot-paths (QuickSettingsControllerImpl). */
    @Volatile @JvmField var qsConfig: YasQsConfig = YasQsConfig.DEFAULT

    /** True while a Brightness/Volume slider owns the active pointer (blocks shade/horizontal steal). */
    @Volatile @JvmField var isSliderDragging: Boolean = false

    /** Current horizontal page index in ColorOS 16 paged QS tile grid (0 = first page). */
    @Volatile @JvmField var ccTilePage: Int = 0

    /** True ONLY during an active/settling horizontal Notif <-> CC switch (eliminates 0.98 pull jitter). */
    @Volatile @JvmField var isHorizontalSwitching: Boolean = false

    /** True while finger is actively dragging a horizontal Notif <-> CC switch (prevents frame-0 reset). */
    @Volatile @JvmField var isHorizontalSwitchDragging: Boolean = false

    /** True from ACTION_DOWN when pulling directly into Control Center (blocks Notif bleed on frame 0). */
    @Volatile @JvmField var isPullingControlCenter: Boolean = false

    /**
     * Compose Snapshot revision bumped on every gesture-flag transition so draw-phase `graphicsLayer`
     * blocks invalidate immediately even when `panelExpansionFraction` / `qsExpansion` are idle!
     */
    val gestureStateRevision = mutableIntStateOf(0)

    @JvmStatic
    fun setHorizontalSwitching(active: Boolean) {
        if (isHorizontalSwitching != active) {
            isHorizontalSwitching = active
            if (Looper.myLooper() == Looper.getMainLooper()) {
                gestureStateRevision.intValue = gestureStateRevision.intValue + 1
            }
        }
    }

    @JvmStatic
    fun setPullingControlCenter(pulling: Boolean) {
        if (isPullingControlCenter != pulling) {
            isPullingControlCenter = pulling
            if (Looper.myLooper() == Looper.getMainLooper()) {
                gestureStateRevision.intValue = gestureStateRevision.intValue + 1
            }
        }
    }

    private val _qsConfigFlow = MutableStateFlow(YasQsConfig.DEFAULT)
    @JvmField val qsConfigFlow: StateFlow<YasQsConfig> = _qsConfigFlow.asStateFlow()

    /** Lock-free Power Menu config snapshot for GlobalActionsDialogLite. */
    @Volatile @JvmField var powerMenuConfig: YasPowerMenuConfig = YasPowerMenuConfig.DEFAULT

    private val _powerMenuConfigFlow = MutableStateFlow(YasPowerMenuConfig.DEFAULT)
    @JvmField val powerMenuConfigFlow: StateFlow<YasPowerMenuConfig> =
        _powerMenuConfigFlow.asStateFlow()

    /** Lock-free Volume Dialog config snapshot for VolumeDialog. */
    @Volatile @JvmField var volumeDialogConfig: YasVolumeDialogConfig = YasVolumeDialogConfig.DEFAULT

    private val _volumeDialogConfigFlow = MutableStateFlow(YasVolumeDialogConfig.DEFAULT)
    @JvmField val volumeDialogConfigFlow: StateFlow<YasVolumeDialogConfig> =
        _volumeDialogConfigFlow.asStateFlow()

    internal fun updateThemeSurfaces(
        qs: YasQsConfig,
        powerMenu: YasPowerMenuConfig,
        volumeDialog: YasVolumeDialogConfig,
    ) {
        qsConfig = qs
        _qsConfigFlow.value = qs
        powerMenuConfig = powerMenu
        _powerMenuConfigFlow.value = powerMenu
        volumeDialogConfig = volumeDialog
        _volumeDialogConfigFlow.value = volumeDialog
    }

    internal fun update(
        disabled: Boolean,
        kacaActive: Boolean,
        backdropActive: Boolean,
        glassSurface: Boolean,
        scale: Float,
    ) {
        blurDisabled = disabled
        isKacaActive = kacaActive
        isBackdropActive = backdropActive
        isGlassSurface = glassSurface
        scrimAlphaScale = scale
        _blurDisabledFlow.value = disabled
        _isGlassSurfaceFlow.value = glassSurface
        _scrimAlphaScaleFlow.value = scale
    }
}

/**
 * Synchronizes `yasvara_theme` blur/QS configuration, dark mode, and power-saver state to
 * SurfaceFlinger's lock-free `persist.yasvara.kaca.*` properties and [YasKacaState].
 *
 * Writes sysprops on [background] strictly on discrete setting/mode changes — never per frame,
 * and performs zero sysprop writes on stock boot.
 */
@SysUISingleton
class YasKacaSyncStarter
@Inject
constructor(
    private val repository: YasThemeRepository,
    private val configurationController: ConfigurationController,
    @Application private val context: Context,
    private val themeState: YasThemeState,
    @Application private val scope: CoroutineScope,
    @Background private val background: CoroutineDispatcher,
) : CoreStartable {

    private data class KacaSyncPayload(
        val blur: YasBlurConfig,
        val qs: YasQsConfig,
        val powerMenu: YasPowerMenuConfig,
        val volumeDialog: YasVolumeDialogConfig,
        val isDark: Boolean,
    )

    override fun start() {
        val darkModeFlow = conflatedCallbackFlow {
            fun currentDark(): Boolean =
                (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                    Configuration.UI_MODE_NIGHT_YES

            val listener =
                object : ConfigurationController.ConfigurationListener {
                    override fun onConfigChanged(newConfig: Configuration) {
                        val dark =
                            (newConfig.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                                Configuration.UI_MODE_NIGHT_YES
                        trySend(dark)
                    }

                    override fun onUiModeChanged() {
                        trySend(currentDark())
                    }

                    override fun onThemeChanged() {
                        trySend(currentDark())
                    }
                }
            configurationController.addCallback(listener)
            trySend(currentDark())
            awaitClose { configurationController.removeCallback(listener) }
        }

        scope.launch {
            combine(
                    repository.blur,
                    repository.qs,
                    repository.powerMenu,
                    repository.volumeDialog,
                    darkModeFlow.distinctUntilChanged(),
                ) { blur, qs, powerMenu, volumeDialog, isDark ->
                    KacaSyncPayload(blur, qs, powerMenu, volumeDialog, isDark)
                }
                .distinctUntilChanged()
                .collect { payload -> applyPayload(payload) }
        }
    }

    private suspend fun applyPayload(payload: KacaSyncPayload) {
        val blur = payload.blur
        val disabled =
            blur.backdrop == YasKacaArchetypes.OFF && blur.surface == YasKacaArchetypes.OFF
        val kacaActive =
            blur.backdrop >= YasKacaArchetypes.FROSTED_HAZE ||
                blur.surface >= YasKacaArchetypes.FROSTED_HAZE
        val glassSurface = !disabled && blur.surface >= YasKacaArchetypes.FROSTED_HAZE
        val backdropActive = blur.backdrop != YasKacaArchetypes.OFF
        val scale = YasKacaArchetypes.scrimAlphaScaleFor(blur.backdrop, blur.surface)
        YasKacaState.update(
            disabled = disabled,
            kacaActive = kacaActive,
            backdropActive = backdropActive,
            glassSurface = glassSurface,
            scale = scale,
        )
        YasKacaState.updateThemeSurfaces(payload.qs, payload.powerMenu, payload.volumeDialog)

        val effectiveFlags = if (payload.isDark) YasKacaFlags.DARK_MODE else 0

        themeState.qsStyle = payload.qs.style
        themeState.powerMenuStyle = payload.powerMenu.style
        themeState.volumeDialogStyle = payload.volumeDialog.style
        themeState.blurSummary =
            "backdrop=${YasKacaArchetypes.nameOf(blur.backdrop)} " +
                "surface=${YasKacaArchetypes.nameOf(blur.surface)} " +
                "flags=0x${effectiveFlags.toString(16)} scrimScale=$scale"

        withContext(background) {
            setPropIfChanged(PROP_BACKDROP, blur.backdrop.toString(), defaultWhenUnset = "1")
            setPropIfChanged(PROP_SURFACE, blur.surface.toString(), defaultWhenUnset = "1")
            setPropIfChanged(
                PROP_FLAGS,
                effectiveFlags.toString(),
                defaultWhenUnset =
                    if (!kacaActive && !disabled) {
                        effectiveFlags.toString()
                    } else {
                        null
                    },
            )
            if (
                blur.backdrop == YasKacaArchetypes.CUSTOM ||
                    blur.surface == YasKacaArchetypes.CUSTOM
            ) {
                setPropIfChanged(PROP_CUSTOM, blur.customSpec.take(90), defaultWhenUnset = "")
            }
        }
    }

    private fun setPropIfChanged(key: String, desired: String, defaultWhenUnset: String?) {
        val current = SystemProperties.get(key, "")
        if (current == desired) return
        if (current.isEmpty() && defaultWhenUnset == desired) return
        try {
            SystemProperties.set(key, desired)
        } catch (e: RuntimeException) {
            Log.w(TAG, "Failed to update $key=$desired", e)
        }
    }

    companion object {
        private const val TAG = "YasKacaSync"
        const val PROP_BACKDROP = "persist.yasvara.kaca.backdrop"
        const val PROP_SURFACE = "persist.yasvara.kaca.surface"
        const val PROP_FLAGS = "persist.yasvara.kaca.flags"
        const val PROP_CUSTOM = "persist.yasvara.kaca.custom"
    }
}
