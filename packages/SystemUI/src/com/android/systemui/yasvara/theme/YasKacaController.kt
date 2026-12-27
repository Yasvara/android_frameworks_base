/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.yasvara.theme

import android.content.Context
import android.content.res.Configuration
import android.os.Handler
import android.os.Looper
import android.os.SystemProperties
import android.util.Log
import java.util.concurrent.CopyOnWriteArrayList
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
    const val IOS27_GLASS = 9
    const val IOS27_PASSCODE = 10
    const val MAX_ARCHETYPE = IOS27_PASSCODE

    fun parse(raw: Any?, fallback: Int): Int {
        return when (raw) {
            is Number -> raw.toInt().takeIf { it in OFF..MAX_ARCHETYPE } ?: fallback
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
                    "9", "ios27_glass", "ios_glass" -> IOS27_GLASS
                    "10", "ios27_passcode", "ios_passcode" -> IOS27_PASSCODE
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
            IOS27_GLASS -> "ios27_glass"
            IOS27_PASSCODE -> "ios27_passcode"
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
            LIQUID_GLASS_REGULAR, LIQUID_GLASS_PRISMATIC, IOS27_GLASS -> 0.26f
            LIQUID_GLASS_CLEAR -> 0.18f
            IOS27_PASSCODE -> 0.30f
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
 * Shared SSOT morph curve helpers for shade pull-down/close and horizontal Notif <-> CC switch,
 * callable from both Kotlin and Java (`YasKacaController.verticalMorphProgress(...)`,
 * `YasKacaController.horizontalCcReveal(...)`).
 */
object YasKacaController {
    @JvmStatic
    fun verticalMorphProgress(fraction: Float): Float {
        if (!fraction.isFinite()) return 0f
        val t = (fraction / 0.92f).coerceIn(0f, 1f)
        val inv = 1f - t
        return (1f - inv * inv * inv).coerceIn(0f, 1f)
    }

    @JvmStatic
    fun horizontalCcReveal(qsProgress: Float): Float {
        if (!qsProgress.isFinite()) return 0f
        return qsProgress.coerceIn(0f, 1f)
    }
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

    private val stateChangeListeners = CopyOnWriteArrayList<Runnable>()
    private val mainHandler = Handler(Looper.getMainLooper())

    @JvmStatic
    fun addStateChangeListener(listener: Runnable) {
        stateChangeListeners.addIfAbsent(listener)
    }

    @JvmStatic
    fun removeStateChangeListener(listener: Runnable) {
        stateChangeListeners.remove(listener)
    }

    private fun notifyStateChanged() {
        val dispatch = Runnable {
            for (l in stateChangeListeners) {
                l.run()
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            dispatch.run()
        } else {
            mainHandler.post(dispatch)
        }
    }

    private val _blurDisabledFlow = MutableStateFlow(false)
    @JvmField val blurDisabledFlow: StateFlow<Boolean> = _blurDisabledFlow.asStateFlow()

    private val _scrimAlphaScaleFlow = MutableStateFlow(1.0f)
    @JvmField val scrimAlphaScaleFlow: StateFlow<Float> = _scrimAlphaScaleFlow.asStateFlow()

    private val _isGlassSurfaceFlow = MutableStateFlow(false)
    @JvmField val isGlassSurfaceFlow: StateFlow<Boolean> = _isGlassSurfaceFlow.asStateFlow()

    /** Lock-free QS config snapshot for Java hot-paths (QuickSettingsControllerImpl). */
    @Volatile @JvmField var qsConfig: YasQsConfig = YasQsConfig.DEFAULT

    /** True when a custom OEM QS skin (`coloros`, `hyperos4`, or `ios27`) is active; false for `aosp`. */
    @JvmStatic
    fun isCustomSkinActive(): Boolean {
        val style = qsConfig.style
        return style == YasQsStyles.COLOROS ||
            style == YasQsStyles.HYPEROS4 ||
            style == YasQsStyles.IOS27
    }

    /**
     * Smooth, immediate reveal alpha mapping from `1.0f` down to `0.0f` starting immediately as
     * drag moves below `0.98f` so slight upward swipes provide instant visual feedback.
     */
    @JvmStatic
    fun ccRevealAlpha(fraction: Float): Float {
        if (!fraction.isFinite() || fraction <= 0f) return 0f
        if (fraction >= 0.98f) return 1.0f
        val t = (fraction / 0.98f).coerceIn(0f, 1f)
        return (t * (0.85f + 0.15f * t)).coerceIn(0f, 1f)
    }

    @JvmStatic
    fun verticalMorphProgress(fraction: Float): Float =
        YasKacaController.verticalMorphProgress(fraction)

    @JvmStatic
    fun horizontalCcReveal(qsProgress: Float): Float =
        YasKacaController.horizontalCcReveal(qsProgress)

    /** True while a ColorOS / HyperOS secondary QS sheet is open. */
    @JvmStatic
    fun isSecondarySheetOpen(): Boolean =
        com.android.systemui.yasvara.qs.engine.YasQsKeyguardGuard.isSecondarySheetOpen.value

    /** True while a Brightness/Volume slider owns the active pointer (blocks shade/horizontal steal). */
    @Volatile @JvmField var isSliderDragging: Boolean = false

    /** Current horizontal page index in ColorOS 16 paged QS tile grid (0 = first page). */
    @Volatile @JvmField var ccTilePage: Int = 0

    /** Total horizontal page count in ColorOS 16 paged QS tile grid. */
    @Volatile @JvmField var ccTilePageCount: Int = 1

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
            } else {
                mainHandler.post {
                    gestureStateRevision.intValue = gestureStateRevision.intValue + 1
                }
            }
        }
    }

    @JvmStatic
    fun setPullingControlCenter(pulling: Boolean) {
        if (isPullingControlCenter != pulling) {
            isPullingControlCenter = pulling
            if (Looper.myLooper() == Looper.getMainLooper()) {
                gestureStateRevision.intValue = gestureStateRevision.intValue + 1
            } else {
                mainHandler.post {
                    gestureStateRevision.intValue = gestureStateRevision.intValue + 1
                }
            }
        }
    }

    /**
     * Zero-allocation 120 Hz live bounce channel syncing Control Center's baked `184 pt`
     * rubber-band over-pull & spring overshoot (`0x226588984`) directly to `ShadeHeaderController`
     * so the CC status bar (`Wi-Fi / Signal / 100%`) bounces in exact physical unison!
     */
    @Volatile @JvmField var ios27CcBounceOffsetPx: Float = 0f
    @Volatile @JvmField var ios27CcBounceStretch: Float = 0f

    private val ios27CcBounceListeners = CopyOnWriteArrayList<Runnable>()

    @JvmStatic
    fun addIos27CcBounceListener(listener: Runnable) {
        ios27CcBounceListeners.addIfAbsent(listener)
    }

    @JvmStatic
    fun removeIos27CcBounceListener(listener: Runnable) {
        ios27CcBounceListeners.remove(listener)
    }

    @JvmStatic
    fun setIos27CcBounce(offsetPx: Float, stretch: Float) {
        val safeOff = if (offsetPx.isFinite()) offsetPx else 0f
        val safeStr = if (stretch.isFinite()) stretch else 0f
        if (
            kotlin.math.abs(ios27CcBounceOffsetPx - safeOff) < 0.20f &&
                kotlin.math.abs(ios27CcBounceStretch - safeStr) < 0.0015f
        ) {
            return
        }
        ios27CcBounceOffsetPx = safeOff
        ios27CcBounceStretch = safeStr
        for (l in ios27CcBounceListeners) {
            l.run()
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

    private val ios27ShadersWarmedUp = java.util.concurrent.atomic.AtomicBoolean(false)

    internal fun updateThemeSurfaces(
        qs: YasQsConfig,
        powerMenu: YasPowerMenuConfig,
        volumeDialog: YasVolumeDialogConfig,
    ) {
        val changed =
            qsConfig.style != qs.style ||
                qsConfig.isSplitSwipeEffective != qs.isSplitSwipeEffective
        qsConfig = qs
        _qsConfigFlow.value = qs
        powerMenuConfig = powerMenu
        _powerMenuConfigFlow.value = powerMenu
        volumeDialogConfig = volumeDialog
        _volumeDialogConfigFlow.value = volumeDialog
        if (qs.style == YasQsStyles.IOS27 && ios27ShadersWarmedUp.compareAndSet(false, true)) {
            com.android.systemui.yasvara.skins.ios27.core.Ios27AgslShaderPool.warmUpAndVerifyAll()
        }
        if (changed) {
            notifyStateChanged()
        }
    }

    internal fun update(
        disabled: Boolean,
        kacaActive: Boolean,
        backdropActive: Boolean,
        glassSurface: Boolean,
        scale: Float,
    ) {
        val changed =
            blurDisabled != disabled ||
                isKacaActive != kacaActive ||
                isBackdropActive != backdropActive ||
                isGlassSurface != glassSurface ||
                scrimAlphaScale != scale
        blurDisabled = disabled
        isKacaActive = kacaActive
        isBackdropActive = backdropActive
        isGlassSurface = glassSurface
        scrimAlphaScale = scale
        _blurDisabledFlow.value = disabled
        _isGlassSurfaceFlow.value = glassSurface
        _scrimAlphaScaleFlow.value = scale
        if (changed) {
            notifyStateChanged()
        }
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
        val customSkin = payload.qs.isCustomSkinActive
        val kacaActive =
            customSkin &&
                (blur.backdrop >= YasKacaArchetypes.FROSTED_HAZE ||
                    blur.surface >= YasKacaArchetypes.FROSTED_HAZE)
        val glassSurface =
            customSkin && !disabled && blur.surface >= YasKacaArchetypes.FROSTED_HAZE
        val backdropActive = customSkin && blur.backdrop != YasKacaArchetypes.OFF
        val scale =
            if (customSkin) {
                YasKacaArchetypes.scrimAlphaScaleFor(blur.backdrop, blur.surface)
            } else {
                1.0f
            }
        if (!customSkin) {
            YasKacaState.shadeBlurRadius = 0
        }
        YasKacaState.updateThemeSurfaces(payload.qs, payload.powerMenu, payload.volumeDialog)
        YasKacaState.update(
            disabled = disabled,
            kacaActive = kacaActive,
            backdropActive = backdropActive,
            glassSurface = glassSurface,
            scale = scale,
        )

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
