/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.yasvara

import android.os.UserHandle
import android.provider.Settings
import com.android.systemui.CoreStartable
import com.android.systemui.dagger.SysUISingleton
import com.android.systemui.dagger.qualifiers.Application
import com.android.systemui.dagger.qualifiers.Background
import com.android.systemui.keyguard.domain.interactor.KeyguardBlueprintInteractor
import com.android.systemui.keyguard.ui.view.layout.blueprints.transitions.IntraBlueprintTransition
import com.android.systemui.util.settings.SecureSettings
import com.android.systemui.util.settings.SettingsProxyExt.observerFlow
import dagger.Lazy
import javax.inject.Inject
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import org.json.JSONException
import org.json.JSONObject

/** Where the clock sits on the lock screen. */
enum class ClockPlacement {
    TOP,
    /** Just above the lock icon or fingerprint sensor, within thumb reach. */
    BOTTOM,
}

/**
 * Continuous 8-point dynamic lock-screen layout & clock transform persisted in
 * `Settings.Secure.yasvara_lock_clock_transform`.
 *
 * Covers Clock (proportional scale, independent tall/wide stretch, free X/Y, visual effect),
 * Date/Smartspace (`dateOffsetXDp`, `dateOffsetYDp`), and Notifications (`notifOffsetYDp`).
 */
data class ClockTransform(
    val biasY: Float = -1f, // < 0 means inherit ClockPlacement.largeClockBias()
    val offsetXDp: Float = 0f,
    val scaleX: Float = 1f,
    val scaleY: Float = 1f,
    val effect: String = "solid",
    val dateOffsetXDp: Float = 0f,
    val dateOffsetYDp: Float = 0f,
    val notifOffsetYDp: Float = 0f,
    val rotationDeg: Float = 0f,
    val resizeMode: String = "dynamic",
    val dateStyle: String = "stock",
) {
    fun effectiveBiasY(fallback: ClockPlacement): Float =
        if (biasY in 0f..1f) biasY else if (fallback == ClockPlacement.BOTTOM) 1f else 0.5f

    fun isIdentity(): Boolean =
        biasY < 0f &&
            offsetXDp == 0f &&
            scaleX == 1f &&
            scaleY == 1f &&
            effect == "solid" &&
            dateOffsetXDp == 0f &&
            dateOffsetYDp == 0f &&
            notifOffsetYDp == 0f &&
            rotationDeg == 0f &&
            resizeMode == "dynamic" &&
            dateStyle == "stock"

    fun toJsonString(): String =
        JSONObject()
            .apply {
                if (biasY in 0f..1f) put("by", biasY.toDouble())
                put("ox", offsetXDp.toDouble())
                put("sx", scaleX.toDouble())
                put("sy", scaleY.toDouble())
                put("ef", effect)
                if (dateOffsetXDp != 0f) put("dx", dateOffsetXDp.toDouble())
                if (dateOffsetYDp != 0f) put("dy", dateOffsetYDp.toDouble())
                if (notifOffsetYDp != 0f) put("ny", notifOffsetYDp.toDouble())
                if (rotationDeg != 0f) put("rot", rotationDeg.toDouble())
                if (resizeMode != "dynamic") put("rm", resizeMode)
                if (dateStyle != "stock") put("ds", dateStyle)
            }
            .toString()

    companion object {
        val DEFAULT = ClockTransform()
        private val EFFECTS = setOf("solid", "blend", "overlap", "gradient", "glass")
        private val RESIZE_MODES = setOf("dynamic", "stretch")
        private val DATE_STYLES = setOf("stock", "full", "pill", "stacked", "slash", "mono")

        fun parse(raw: String?): ClockTransform {
            if (raw.isNullOrBlank()) return DEFAULT
            return try {
                val j = JSONObject(raw)
                val by =
                    if (j.has("by")) j.optDouble("by", -1.0).toFloat().coerceIn(0f, 1f) else -1f
                val ox = j.optDouble("ox", 0.0).toFloat().coerceIn(-120f, 120f)
                val sx = j.optDouble("sx", 1.0).toFloat().coerceIn(0.65f, 1.55f)
                val sy = j.optDouble("sy", 1.0).toFloat().coerceIn(0.65f, 2.45f)
                val ef = j.optString("ef", "solid").takeIf { it in EFFECTS } ?: "solid"
                val dx = j.optDouble("dx", 0.0).toFloat().coerceIn(-140f, 140f)
                val dy = j.optDouble("dy", 0.0).toFloat().coerceIn(-160f, 260f)
                val ny = j.optDouble("ny", 0.0).toFloat().coerceIn(-120f, 260f)
                val rot = j.optDouble("rot", 0.0).toFloat().coerceIn(-180f, 180f)
                val rm = j.optString("rm", "dynamic").takeIf { it in RESIZE_MODES } ?: "dynamic"
                val ds = j.optString("ds", "stock").takeIf { it in DATE_STYLES } ?: "stock"
                ClockTransform(by, ox, sx, sy, ef, dx, dy, ny, rot, rm, ds)
            } catch (_: JSONException) {
                DEFAULT
            }
        }

        fun applyDateStyle(v: android.view.View, style: String) {
            if (v is com.android.keyguard.KeyguardSliceView) {
                v.setYasDateStyle(style)
            }
        }

        /**
         * Single authoritative visual applicator shared across real Lock Screen (`AodBurnInLayer`,
         * `KeyguardRootViewBinder`, `KeyguardBlueprintViewBinder`) and Preview
         * (`KeyguardPreviewClockViewBinder`) so both stay 100% identical frame-for-frame.
         */
        fun applyClockVisuals(
            v: android.view.View,
            t: ClockTransform,
            baseScaleX: Float = 1f,
            baseScaleY: Float = 1f,
            txPx: Float = 0f,
            tyPx: Float = 0f,
            applyAlpha: Boolean = true,
            baseAlpha: Float = 1f,
        ) {
            val d = v.resources.displayMetrics.density
            if (v.width > 0 && v.height > 0) {
                v.pivotX = v.width * 0.5f
                v.pivotY = v.height * 0.5f
            }
            val dynamic = t.resizeMode == "dynamic"
            val isYasClock = v is org.yasvara.clocks.ClockFaceView
            if (isYasClock) {
                (v as org.yasvara.clocks.ClockFaceView).setDynamicTransform(
                    t.scaleX,
                    t.scaleY,
                    dynamic,
                    t.effect,
                )
            }
            if (isYasClock && dynamic) {
                v.scaleX = baseScaleX
                v.scaleY = baseScaleY
            } else {
                v.scaleX = baseScaleX * t.scaleX
                v.scaleY = baseScaleY * t.scaleY
            }
            v.translationX = txPx
            v.translationY = tyPx
            v.rotation = t.rotationDeg

            val effAlpha = effectAlpha(t.effect)
            if (applyAlpha) {
                v.alpha = baseAlpha * effAlpha
            }
            v.setRenderEffect(buildEffectRender(t.effect, d, isGlassDesign = isYasClock && (v as org.yasvara.clocks.ClockFaceView).design.id == "YAS_GLASS_STRETCH"))
        }

        fun effectAlpha(effect: String): Float =
            when (effect) {
                "blend" -> 0.66f
                "overlap" -> 0.88f
                "glass" -> 0.84f
                else -> 1f
            }

        private fun buildEffectRender(
            effect: String,
            density: Float,
            isGlassDesign: Boolean,
        ): android.graphics.RenderEffect? =
            when (effect) {
                "gradient" ->
                    android.graphics.RenderEffect.createColorFilterEffect(
                        android.graphics.PorterDuffColorFilter(
                            0x3360A5FA,
                            android.graphics.PorterDuff.Mode.SRC_ATOP,
                        )
                    )
                "overlap" ->
                    android.graphics.RenderEffect.createOffsetEffect(3f * density, 2f * density)
                "glass" ->
                    if (isGlassDesign) {
                        null
                    } else {
                        // Universal Liquid Glass frosted highlight tint for any clock face
                        val matrix =
                            android.graphics.ColorMatrix(
                                floatArrayOf(
                                    0.86f, 0f, 0f, 0f, 44f,
                                    0f, 0.90f, 0f, 0f, 52f,
                                    0f, 0f, 0.98f, 0f, 64f,
                                    0f, 0f, 0f, 0.88f, 0f,
                                )
                            )
                        android.graphics.RenderEffect.createColorFilterEffect(
                            android.graphics.ColorMatrixColorFilter(matrix)
                        )
                    }
                else -> null
            }
    }
}

/**
 * The user's arrangement of the lock screen (see docs/specs/0001, placement). Sections read it
 * when they build their constraints, and a change re-applies the keyguard blueprint so the
 * elements animate to their new places.
 */
@SysUISingleton
class LockLayout
@Inject
constructor(
    private val secureSettings: SecureSettings,
    private val safeMode: LockSafeMode,
    private val blueprintInteractor: Lazy<KeyguardBlueprintInteractor>,
    @Application private val scope: CoroutineScope,
    @Background private val background: CoroutineDispatcher,
) : CoreStartable {

    val clockPlacement: StateFlow<ClockPlacement> =
        secureSettings
            .observerFlow(UserHandle.USER_ALL, KEY_CLOCK_PLACEMENT)
            .map { readClockPlacement() }
            .flowOn(background)
            .stateIn(scope, SharingStarted.Eagerly, readClockPlacement())

    val clockTransform: StateFlow<ClockTransform> =
        secureSettings
            .observerFlow(UserHandle.USER_ALL, KEY_CLOCK_TRANSFORM)
            .map { readClockTransform() }
            .flowOn(background)
            .stateIn(scope, SharingStarted.Eagerly, readClockTransform())

    override fun start() {
        liveTransform.value = clockTransform.value
        scope.launch {
            clockTransform.collect { liveTransform.value = it }
        }
        scope.launch {
            combine(clockPlacement, clockTransform) { p, t -> p to t }.drop(1).collect { refresh() }
        }
        // A clock face places itself when constraints are built; a restyle that moves it (such
        // as the small clock's size or alignment) needs them built again.
        scope.launch {
            secureSettings
                .observerFlow(UserHandle.USER_ALL, Settings.Secure.LOCK_SCREEN_CUSTOM_CLOCK_FACE)
                .flowOn(background)
                .collect { refresh() }
        }
    }

    private fun refresh() {
        blueprintInteractor.get().refreshBlueprint(IntraBlueprintTransition.Type.DefaultTransition)
    }

    private fun readClockPlacement(): ClockPlacement {
        if (safeMode.isActive) return ClockPlacement.TOP
        val raw = secureSettings.getIntForUser(KEY_CLOCK_PLACEMENT, 0, UserHandle.USER_CURRENT)
        return ClockPlacement.entries.getOrElse(raw) { ClockPlacement.TOP }
    }

    private fun readClockTransform(): ClockTransform {
        if (safeMode.isActive) return ClockTransform.DEFAULT
        return ClockTransform.parse(
            secureSettings.getStringForUser(KEY_CLOCK_TRANSFORM, UserHandle.USER_CURRENT)
        )
    }

    companion object {
        const val KEY_CLOCK_PLACEMENT = "yasvara_lock_clock_placement"
        const val KEY_CLOCK_TRANSFORM = "yasvara_lock_clock_transform"

        /** Live static state flow observed directly by KeyguardRootViewBinder at 120 Hz. */
        val liveTransform = MutableStateFlow(ClockTransform.DEFAULT)

        /** Vertical bias of the large clock between the top of the screen and the lock icon. */
        fun ClockPlacement.largeClockBias() = if (this == ClockPlacement.BOTTOM) 1f else 0.5f
    }
}
